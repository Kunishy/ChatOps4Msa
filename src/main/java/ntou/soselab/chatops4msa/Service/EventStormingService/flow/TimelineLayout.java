package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.Frame;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Mode;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;

import java.util.*;

/**
 * Turns a {@link TimelinePlan} into sticky positions (a pure function, testable without Miro).
 * <ul>
 *   <li>Events go left to right in one lane: one column per point in time, stacked when they mean the same or
 *       happen together, with a wider gap between phases.</li>
 *   <li>Other stickies attached to an event (a Hot Spot about it, ...) go in the same column, under its events.</li>
 *   <li>Orange stickies that are not events, other stickies attached to nothing and events added after the
 *       proposal go in a row under the timeline; nothing is deleted.</li>
 *   <li>Only stickies in the frame that holds most of the events move. When the timeline does not fit, the frame
 *       grows to the right and down; its top-left corner stays where it is.</li>
 * </ul>
 * Positions of stickies in a frame are relative to the frame's top-left corner, as Miro returns them.
 */
public final class TimelineLayout {

    static final double MARGIN = 100;
    static final double COLUMN_GAP = 30;
    static final double ROW_GAP = 20;
    static final double PHASE_GAP = 120;
    static final double SIDE_ROW_GAP = 260;

    public record Move(String id, double x, double y, double fromX, double fromY) {
    }

    /** frameId null: the stickies are not in a frame. newWidth/newHeight 0: the frame keeps its size. */
    public record Result(String frameId, List<Move> moves, double newWidth, double newHeight, double oldWidth,
                         double oldHeight, List<String> sideRow, List<String> notInFrame, List<String> gone) {
        public boolean growsFrame() {
            return newWidth > 0;
        }
    }

    private TimelineLayout() {
    }

    public static Result compute(TimelinePlan plan, List<Sticky> board, Map<String, Frame> frames) {
        Map<String, Sticky> byId = new HashMap<>();
        for (Sticky s : board) byId.put(s.id, s);

        List<String> planned = plan.eventIdsInOrder();
        List<String> gone = new ArrayList<>();
        Map<String, Integer> perFrame = new HashMap<>();
        for (String id : planned) {
            Sticky s = byId.get(id);
            if (s == null) gone.add(id);
            else perFrame.merge(String.valueOf(s.parentFrameId), 1, Integer::sum);
        }
        String frameKey = perFrame.isEmpty() ? "null"
                : Collections.max(perFrame.entrySet(), Map.Entry.comparingByValue()).getKey();
        String frameId = "null".equals(frameKey) ? null : frameKey;
        Frame frame = frameId == null ? null : frames.get(frameId);

        List<String> notInFrame = new ArrayList<>();
        List<Sticky> inFrame = new ArrayList<>();
        for (Sticky s : board) {
            if (String.valueOf(s.parentFrameId).equals(frameKey)) inFrame.add(s);
            else if (planned.contains(s.id)) notInFrame.add(s.id);
        }
        Set<String> movable = new HashSet<>();
        inFrame.forEach(s -> movable.add(s.id));

        double w = 0, h = 0;
        for (Sticky s : inFrame) {
            w = Math.max(w, size(s)[0]);
            h = Math.max(h, size(s)[1]);
        }
        if (w == 0) return new Result(frameId, List.of(), 0, 0, 0, 0, List.of(), notInFrame, gone);
        double columnWidth = w + COLUMN_GAP;
        double rowHeight = h + ROW_GAP;

        List<Sticky> laneEvents = new ArrayList<>();
        for (String id : planned) if (movable.contains(id)) laneEvents.add(byId.get(id));
        double left = Math.max(MARGIN + w / 2, laneEvents.stream().mapToDouble(s -> s.x).min().orElse(MARGIN + w / 2));
        double top = Math.max(MARGIN + h / 2, laneEvents.stream().mapToDouble(s -> s.y).min().orElse(MARGIN + h / 2));
        if (frameId == null) {
            left = laneEvents.stream().mapToDouble(s -> s.x).min().orElse(0);
            top = laneEvents.stream().mapToDouble(s -> s.y).min().orElse(0);
        }

        Map<String, List<String>> attachedTo = new LinkedHashMap<>();
        for (Map.Entry<String, String> a : plan.attach().entrySet())
            if (movable.contains(a.getKey())) attachedTo.computeIfAbsent(a.getValue(), k -> new ArrayList<>()).add(a.getKey());

        Map<String, double[]> target = new LinkedHashMap<>();
        double x = left;
        double bottom = top;
        boolean firstPhase = true;
        for (TimelinePlan.Phase phase : plan.phases()) {
            boolean placedAny = false;
            for (List<String> column : phase.columns()) {
                List<String> here = column.stream().filter(movable::contains).toList();
                if (here.isEmpty()) continue;
                if (!placedAny && !firstPhase) x += PHASE_GAP;
                placedAny = true;
                double y = top;
                for (String id : here) {
                    target.put(id, new double[]{x, y});
                    bottom = Math.max(bottom, y);
                    y += rowHeight;
                }
                boolean gap = false;
                for (String id : here) for (String other : attachedTo.getOrDefault(id, List.of())) {
                    if (!gap) y += ROW_GAP;
                    gap = true;
                    target.put(other, new double[]{x, y});
                    bottom = Math.max(bottom, y);
                    y += rowHeight;
                }
                x += columnWidth;
            }
            if (placedAny) firstPhase = false;
        }
        double timelineRight = x - columnWidth;

        // everything else in the frame: a row under the timeline, in its current left-to-right order
        Set<String> offIds = new HashSet<>();
        plan.off().forEach(n -> offIds.add(n.id()));
        List<Sticky> rest = new ArrayList<>();
        for (Sticky s : inFrame) if (!target.containsKey(s.id)) rest.add(s);
        rest.sort(Comparator.comparing((Sticky s) -> offIds.contains(s.id) ? 0 : s.type == StickyType.EVENT ? 1 : 2)
                .thenComparingDouble(s -> s.x));
        List<String> sideRow = new ArrayList<>();
        double rowRight = Math.max(timelineRight, frame == null ? timelineRight : frame.width() - MARGIN - w / 2);
        double sx = left;
        double sy = bottom + SIDE_ROW_GAP + rowHeight / 2;
        for (Sticky s : rest) {
            if (sx > rowRight && sx > left) {
                sx = left;
                sy += rowHeight;
            }
            target.put(s.id, new double[]{sx, sy});
            sideRow.add(s.id);
            sx += columnWidth;
        }

        List<Move> moves = new ArrayList<>();
        double needRight = 0, needBottom = 0;
        for (Map.Entry<String, double[]> t : target.entrySet()) {
            Sticky s = byId.get(t.getKey());
            double[] p = t.getValue();
            double[] sz = size(s);
            needRight = Math.max(needRight, p[0] + sz[0] / 2 + MARGIN);
            needBottom = Math.max(needBottom, p[1] + sz[1] / 2 + MARGIN);
            if (Math.abs(p[0] - s.x) >= 1 || Math.abs(p[1] - s.y) >= 1)
                moves.add(new Move(s.id, p[0], p[1], s.x, s.y));
        }
        double newWidth = 0, newHeight = 0;
        if (frame != null && (needRight > frame.width() || needBottom > frame.height())) {
            newWidth = Math.ceil(Math.max(frame.width(), needRight));
            newHeight = Math.ceil(Math.max(frame.height(), needBottom));
        }
        return new Result(frameId, moves, newWidth, newHeight,
                frame == null ? 0 : frame.width(), frame == null ? 0 : frame.height(), sideRow, notInFrame, gone);
    }

    private static double[] size(Sticky s) {
        double w = s.width > 0 ? s.width : 160;
        double h = s.height > 0 ? s.height : Math.round(w * 1.15);
        return new double[]{w, h};
    }

    // ---------- what the room reads in Discord ----------

    private static final int PHASE_LINE_LIMIT = 160;

    /** The proposal message: phases with their events, what will not go on the timeline, what is unsure. */
    public static String proposalText(TimelinePlan plan, List<Sticky> board, Result layout, Mode mode) {
        Map<String, Sticky> byId = new HashMap<>();
        for (Sticky s : board) byId.put(s.id, s);
        StringBuilder sb = new StringBuilder();
        sb.append("我建議的時間軸：").append(plan.phases().size()).append(" 段，共 ").append(plan.eventCount())
                .append(" 張事件，由左到右。");
        int n = 1;
        for (TimelinePlan.Phase p : plan.phases()) {
            List<String> columns = new ArrayList<>();
            int count = 0;
            for (List<String> c : p.columns()) {
                List<String> texts = c.stream().map(id -> text(byId, id)).toList();
                columns.add(String.join("／", texts));
                count += c.size();
            }
            String line = String.join(" → ", columns);
            if (line.length() > PHASE_LINE_LIMIT) line = line.substring(0, PHASE_LINE_LIMIT) + "…";
            sb.append("\n**").append(n++).append(". ").append(p.name()).append("**（").append(count).append("）：").append(line);
        }
        if (mode == Mode.NOVICE)
            sb.append("\n（「／」表示放在同一欄、上下疊：意思相同或同時發生。重複的便利貼不會被刪掉，之後再討論要不要合併。）");

        if (!plan.off().isEmpty()) {
            sb.append("\n\n不排進時間軸的 ").append(plan.off().size()).append(" 張（套用後放到時間軸下方，不會刪除）：");
            for (TimelinePlan.Note o : plan.off())
                sb.append("\n・").append(text(byId, o.id())).append(o.reason().isBlank() ? "" : "：" + o.reason());
        }
        if (!plan.unsure().isEmpty()) {
            sb.append("\n\n位置不確定，請大家看一下：");
            for (TimelinePlan.Note u : plan.unsure())
                sb.append("\n・").append(text(byId, u.id())).append(u.reason().isBlank() ? "" : "：" + u.reason());
        }
        if (!plan.wrongColor().isEmpty()) {
            sb.append("\n\n這幾張不是橙色，但讀起來是事件，所以排進了時間軸（顏色沒有改，要不要改由大家決定）：");
            for (String id : plan.wrongColor()) {
                Sticky s = byId.get(id);
                sb.append("\n・").append(text(byId, id)).append(s == null ? "" : "（" + s.color + "）");
            }
        }
        int attached = (int) plan.attach().keySet().stream().filter(byId::containsKey).count();
        long others = board.stream().filter(s -> s.type != StickyType.EVENT && !plan.wrongColor().contains(s.id)
                && String.valueOf(s.parentFrameId).equals(String.valueOf(layout.frameId()))).count();
        if (others > 0)
            sb.append("\n\n其他顏色的便利貼 ").append(others).append(" 張：").append(attached)
                    .append(" 張會跟著它在講的事件一起移動，其餘放到時間軸下方。");
        sb.append("\n\n套用後會移動 ").append(layout.moves().size()).append(" 張，只改位置，不改內容、不刪除。");
        if (layout.growsFrame())
            sb.append("時間軸比白板框長，白板框會從 ").append(Math.round(layout.oldWidth())).append("×").append(Math.round(layout.oldHeight()))
                    .append(" 加大到 ").append(Math.round(layout.newWidth())).append("×").append(Math.round(layout.newHeight())).append("（左上角不動）。");
        if (!layout.notInFrame().isEmpty())
            sb.append("有 ").append(layout.notInFrame().size()).append(" 張事件不在同一個白板框裡，不會移動。");
        return sb.toString();
    }

    private static String text(Map<String, Sticky> byId, String id) {
        Sticky s = byId.get(id);
        return s == null ? "（已不在白板上）" : s.text;
    }
}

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
 *   <li>Above each phase goes its title (number, name, start and end), and between two phases a vertical line
 *       after the pivotal event the timeline is cut at.</li>
 * </ul>
 * Positions of stickies in a frame are relative to the frame's top-left corner, as Miro returns them.
 */
public final class TimelineLayout {

    static final double MARGIN = 100;
    static final double COLUMN_GAP = 30;
    static final double ROW_GAP = 20;
    static final double PHASE_GAP = 120;
    static final double SIDE_ROW_GAP = 260;
    /** Room above the lane for the phase titles. */
    static final double TITLE_ROW = 160;
    static final double DIVIDER_WIDTH = 12;

    public record Move(String id, double x, double y, double fromX, double fromY) {
    }

    /** A phase title ("title": text) or the line between two phases ("divider": a thin shape); x and y are its center. */
    public record Label(String kind, String text, double x, double y, double width, double height) {
    }

    /** frameId null: the stickies are not in a frame. newWidth/newHeight 0: the frame keeps its size. */
    public record Result(String frameId, List<Move> moves, double newWidth, double newHeight, double oldWidth,
                         double oldHeight, List<String> sideRow, List<String> notInFrame, List<String> gone,
                         List<Label> labels) {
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
        if (w == 0) return new Result(frameId, List.of(), 0, 0, 0, 0, List.of(), notInFrame, gone, List.of());
        double columnWidth = w + COLUMN_GAP;
        double rowHeight = h + ROW_GAP;

        List<Sticky> laneEvents = new ArrayList<>();
        for (String id : planned) if (movable.contains(id)) laneEvents.add(byId.get(id));
        double left = Math.max(MARGIN + w / 2, laneEvents.stream().mapToDouble(s -> s.x).min().orElse(MARGIN + w / 2));
        double top = Math.max(MARGIN + TITLE_ROW + h / 2, laneEvents.stream().mapToDouble(s -> s.y).min().orElse(MARGIN + TITLE_ROW + h / 2));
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
        List<double[]> spans = new ArrayList<>();          // per placed phase: first and last column x
        List<TimelinePlan.Phase> placedPhases = new ArrayList<>();
        for (TimelinePlan.Phase phase : plan.phases()) {
            boolean placedAny = false;
            for (List<String> column : phase.columns()) {
                List<String> here = column.stream().filter(movable::contains).toList();
                if (here.isEmpty()) continue;
                if (!placedAny && !firstPhase) x += PHASE_GAP;
                if (!placedAny) {
                    spans.add(new double[]{x, x});
                    placedPhases.add(phase);
                }
                spans.get(spans.size() - 1)[1] = x;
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

        // titles above the phases, lines between them
        List<Label> labels = new ArrayList<>();
        double titleY = top - h / 2 - TITLE_ROW / 2;
        for (int i = 0; i < spans.size(); i++) {
            double[] span = spans.get(i);
            TimelinePlan.Phase phase = placedPhases.get(i);
            int number = plan.phases().indexOf(phase) + 1;
            String title = number + ". " + phase.name() + (phase.scope().isEmpty() ? "" : "\n" + phase.scope());
            labels.add(new Label("title", title, (span[0] + span[1]) / 2, titleY, Math.max(w, span[1] - span[0] + w), TITLE_ROW - 40));
            if (i + 1 < spans.size()) {
                double lineX = (span[1] + spans.get(i + 1)[0]) / 2;
                double lineTop = top - h / 2 - TITLE_ROW, lineBottom = bottom + h / 2;
                labels.add(new Label("divider", "", lineX, (lineTop + lineBottom) / 2, DIVIDER_WIDTH, lineBottom - lineTop));
            }
        }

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
        for (Label l : labels) {
            needRight = Math.max(needRight, l.x() + l.width() / 2 + MARGIN);
            needBottom = Math.max(needBottom, l.y() + l.height() / 2 + MARGIN);
        }
        if (frame != null && (needRight > frame.width() || needBottom > frame.height())) {
            newWidth = Math.ceil(Math.max(frame.width(), needRight));
            newHeight = Math.ceil(Math.max(frame.height(), needBottom));
        }
        return new Result(frameId, moves, newWidth, newHeight,
                frame == null ? 0 : frame.width(), frame == null ? 0 : frame.height(), sideRow, notInFrame, gone, labels);
    }

    private static double[] size(Sticky s) {
        double w = s.width > 0 ? s.width : 160;
        double h = s.height > 0 ? s.height : Math.round(w * 1.15);
        return new double[]{w, h};
    }

    // ---------- what the room reads in Discord ----------

    private static final int PHASE_LINE_LIMIT = 120;

    /**
     * The proposal message: each phase with where it starts and ends, who does it, what it produces and why
     * it is cut there, what the bot already fixed itself, what will not go on the timeline, and what applying
     * will move. People only decide (the buttons and menus under it).
     */
    public static String proposalText(TimelinePlan plan, List<Sticky> board, Result layout, Mode mode) {
        Map<String, Sticky> byId = new HashMap<>();
        for (Sticky s : board) byId.put(s.id, s);
        StringBuilder sb = new StringBuilder();
        sb.append("我把流程切成 ").append(plan.phases().size()).append(" 段，共 ").append(plan.eventCount())
                .append(" 張事件，由左到右：");
        int n = 1;
        for (TimelinePlan.Phase p : plan.phases()) {
            sb.append("\n\n**").append(n).append(". ").append(p.name()).append("**（").append(p.size()).append(" 張）");
            if (!p.scope().isEmpty()) sb.append(p.scope());
            if (p.size() > TimelinePlan.MAX_PHASE) sb.append("　⚠ 偏大，可以再切");
            else if (p.size() < TimelinePlan.MIN_PHASE && plan.phases().size() > 1) sb.append("　⚠ 偏小，可以和隔壁合併");
            List<String> facts = new ArrayList<>();
            if (!p.owners().isEmpty()) facts.add("主要的人：" + p.owners());
            if (!p.outcome().isEmpty()) facts.add("成果：" + p.outcome());
            if (!facts.isEmpty()) sb.append("\n　").append(String.join("｜", facts));
            List<String> columns = new ArrayList<>();
            for (List<String> c : p.columns()) columns.add(String.join("／", c.stream().map(id -> text(byId, id)).toList()));
            String line = String.join(" → ", columns);
            if (line.length() > PHASE_LINE_LIMIT) line = line.substring(0, PHASE_LINE_LIMIT) + "…";
            sb.append("\n　事件：").append(line);
            if (n < plan.phases().size() && !p.to().isEmpty())
                sb.append("\n　✂ 切在「").append(text(byId, p.to())).append("」之後").append(p.cut().isEmpty() ? "" : "：" + p.cut());
            n++;
        }
        if (mode == Mode.NOVICE)
            sb.append("\n\n（「／」表示放在同一欄、上下疊：意思相同或同時發生。重複的便利貼不會被刪掉，之後再討論要不要合併。✂ 的地方就是關鍵事件：流程在那裡轉折。）");

        if (!plan.fixes().isEmpty()) {
            sb.append("\n\n我先自己修正了：");
            for (String f : plan.fixes()) sb.append("\n・").append(f);
        }
        if (!plan.off().isEmpty()) {
            sb.append("\n\n不排進時間軸的 ").append(plan.off().size()).append(" 張（感想、需求、問句、系統名稱或超出主軸；套用後放到時間軸下方，不會刪除）：");
            sb.append(String.join("、", plan.off().stream().map(o -> text(byId, o.id())).toList()));
        }
        if (!plan.wrongColor().isEmpty()) {
            sb.append("\n\n這幾張不是橙色，但讀起來是事件，所以排進了時間軸（顏色沒有改）：");
            sb.append(String.join("、", plan.wrongColor().stream().map(id -> text(byId, id)).toList()));
        }
        if (!plan.unsure().isEmpty()) {
            sb.append("\n\n段內先後我拿不準的 ").append(plan.unsure().size()).append(" 張，套用後可以直接在白板上調：");
            sb.append(String.join("、", plan.unsure().stream().map(u -> text(byId, u.id())).toList()));
        }
        int attached = (int) plan.attach().keySet().stream().filter(byId::containsKey).count();
        long others = board.stream().filter(s -> s.type != StickyType.EVENT && !plan.wrongColor().contains(s.id)
                && String.valueOf(s.parentFrameId).equals(String.valueOf(layout.frameId()))).count();
        if (others > 0)
            sb.append("\n\n其他顏色的便利貼 ").append(others).append(" 張：").append(attached)
                    .append(" 張會跟著它在講的事件一起移動，其餘放到時間軸下方。");
        sb.append("\n\n套用後會移動 ").append(layout.moves().size()).append(" 張，並在每段上方加段名、段和段之間畫分隔線；只改位置，不改內容、不刪除。");
        if (layout.growsFrame())
            sb.append("時間軸比白板框長，白板框會從 ").append(Math.round(layout.oldWidth())).append("×").append(Math.round(layout.oldHeight()))
                    .append(" 加大到 ").append(Math.round(layout.newWidth())).append("×").append(Math.round(layout.newHeight())).append("（左上角不動）。");
        if (!layout.notInFrame().isEmpty())
            sb.append("有 ").append(layout.notInFrame().size()).append(" 張事件不在同一個白板框裡，不會移動。");
        sb.append("\n主持人決定：全部照這樣、拿掉某個切點（兩段合併）、或某段再切。");
        return sb.toString();
    }

    /** The questions only people can answer: which of two phases an event belongs to. Null when there are none. */
    public static String questionsText(TimelinePlan plan, List<Sticky> board) {
        List<TimelinePlan.Question> open = plan.openQuestions();
        if (open.isEmpty()) return null;
        Map<String, Sticky> byId = new HashMap<>();
        for (Sticky s : board) byId.put(s.id, s);
        StringBuilder sb = new StringBuilder("需要大家決定的 " + open.size() + " 題（參加的人都可以按；沒人回答就照我的判斷）：");
        int n = 1;
        for (TimelinePlan.Question q : plan.questions()) {
            if (q.answered()) continue;
            TimelinePlan.Phase a = plan.phases().get(q.phase()), b = plan.phases().get(q.alt());
            sb.append("\n").append(n++).append(". 「").append(text(byId, q.id())).append("」放第 ").append(q.phase() + 1)
                    .append(" 段「").append(a.name()).append("」還是第 ").append(q.alt() + 1).append(" 段「").append(b.name()).append("」？")
                    .append(q.why().isEmpty() ? "" : "（" + q.why() + "）");
        }
        return sb.toString();
    }

    private static String text(Map<String, Sticky> byId, String id) {
        Sticky s = byId.get(id);
        return s == null ? "（已不在白板上）" : s.text;
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.Frame;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor.Label;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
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

    /** frameId null: the stickies are not in a frame. newWidth/newHeight 0: the frame keeps its size. */
    public record Result(String frameId, List<Move> moves, double newWidth, double newHeight, double oldWidth,
                         double oldHeight, List<String> sideRow, List<String> notInFrame, List<String> gone,
                         List<Label> labels) {
        public boolean growsFrame() {
            return newWidth > 0;
        }
    }

    /** A phase that is on the board, and the x of its first and last column. */
    private record Placed(int number, TimelinePlan.Phase phase, double first, double last) {
        Placed upTo(double x) {
            return new Placed(number, phase, first, x);
        }
    }

    private final TimelinePlan plan;
    private final Map<String, Sticky> byId = new HashMap<>();
    /** The frame that holds most of the events, or null; only the stickies in it move. */
    private final String frameId;
    private final Frame frame;
    private final List<Sticky> inFrame = new ArrayList<>();
    private final List<String> notInFrame = new ArrayList<>(), gone = new ArrayList<>(), sideRow = new ArrayList<>();
    private final Map<String, List<String>> attachedTo = new LinkedHashMap<>();
    private final Map<String, double[]> target = new LinkedHashMap<>();
    private final List<Label> labels = new ArrayList<>();
    /** The biggest sticky; every column and row is made for it. */
    private double width, height;
    /** Center of the first sticky of the timeline, and the lowest and the rightmost one so far. */
    private double left, top, bottom, right;

    public static Result compute(TimelinePlan plan, List<Sticky> board, Map<String, Frame> frames) {
        TimelineLayout l = new TimelineLayout(plan, board, frames);
        if (l.inFrame.isEmpty()) return new Result(l.frameId, List.of(), 0, 0, 0, 0, List.of(), l.notInFrame, l.gone, List.of());
        l.label(l.placePhases());
        l.placeRest();
        return l.result();
    }

    private TimelineLayout(TimelinePlan plan, List<Sticky> board, Map<String, Frame> frames) {
        this.plan = plan;
        for (Sticky s : board) byId.put(s.id, s);
        List<String> planned = plan.eventIdsInOrder();
        for (String id : planned) if (!byId.containsKey(id)) gone.add(id);
        this.frameId = mainFrame(planned);
        this.frame = frameId == null ? null : frames.get(frameId);
        for (Sticky s : board) {
            if (Objects.equals(s.parentFrameId, frameId)) inFrame.add(s);
            else if (planned.contains(s.id)) notInFrame.add(s.id);
        }
        for (Sticky s : inFrame) {
            width = Math.max(width, size(s)[0]);
            height = Math.max(height, size(s)[1]);
        }
        plan.attach().forEach((sticky, event) -> {
            if (movable(sticky)) attachedTo.computeIfAbsent(event, k -> new ArrayList<>()).add(sticky);
        });
        List<Sticky> lane = planned.stream().filter(this::movable).map(byId::get).toList();
        double minX = frameId == null ? 0 : MARGIN + width / 2, minY = frameId == null ? 0 : MARGIN + TITLE_ROW + height / 2;
        left = lane.stream().mapToDouble(s -> s.x).min().orElse(minX);
        top = lane.stream().mapToDouble(s -> s.y).min().orElse(minY);
        if (frameId != null) {
            left = Math.max(minX, left);
            top = Math.max(minY, top);
        }
        bottom = top;
    }

    private String mainFrame(List<String> planned) {
        Map<String, Integer> perFrame = new HashMap<>();
        for (String id : planned) if (byId.containsKey(id)) perFrame.merge(String.valueOf(byId.get(id).parentFrameId), 1, Integer::sum);
        if (perFrame.isEmpty()) return null;
        String most = Collections.max(perFrame.entrySet(), Map.Entry.comparingByValue()).getKey();
        return "null".equals(most) ? null : most;
    }

    private boolean movable(String id) {
        return byId.containsKey(id) && Objects.equals(byId.get(id).parentFrameId, frameId);
    }

    /** One column per point in time, left to right, with a wider gap between phases. */
    private List<Placed> placePhases() {
        List<Placed> placed = new ArrayList<>();
        double x = left;
        for (int k = 0; k < plan.phases().size(); k++) {
            TimelinePlan.Phase phase = plan.phases().get(k);
            Placed here = null;
            for (List<String> column : phase.columns()) {
                List<String> stickies = column.stream().filter(this::movable).toList();
                if (stickies.isEmpty()) continue;
                if (here == null) {
                    if (!placed.isEmpty()) x += PHASE_GAP;
                    here = new Placed(k + 1, phase, x, x);
                }
                here = here.upTo(x);
                placeColumn(stickies, x);
                x += width + COLUMN_GAP;
            }
            if (here != null) placed.add(here);
        }
        right = x - width - COLUMN_GAP;
        return placed;
    }

    /** The events on top of each other, then the stickies attached to them. */
    private void placeColumn(List<String> events, double x) {
        double y = top;
        for (String id : events) y = place(id, x, y);
        List<String> attached = events.stream().flatMap(id -> attachedTo.getOrDefault(id, List.of()).stream()).toList();
        if (!attached.isEmpty()) y += ROW_GAP;
        for (String id : attached) y = place(id, x, y);
    }

    /** Returns the y of the next row. */
    private double place(String id, double x, double y) {
        target.put(id, new double[]{x, y});
        bottom = Math.max(bottom, y);
        return y + height + ROW_GAP;
    }

    /** Titles above the phases, lines between them. */
    private void label(List<Placed> placed) {
        double titleY = top - height / 2 - TITLE_ROW / 2;
        for (int i = 0; i < placed.size(); i++) {
            Placed p = placed.get(i);
            String title = p.number() + ". " + p.phase().name() + (p.phase().scope().isEmpty() ? "" : "\n" + p.phase().scope());
            labels.add(new Label("title", title, (p.first() + p.last()) / 2, titleY, p.last() - p.first() + width, TITLE_ROW - 40));
            if (i + 1 == placed.size()) break;
            double lineX = (p.last() + placed.get(i + 1).first()) / 2;
            double lineTop = top - height / 2 - TITLE_ROW, lineBottom = bottom + height / 2;
            labels.add(new Label("divider", "", lineX, (lineTop + lineBottom) / 2, DIVIDER_WIDTH, lineBottom - lineTop));
        }
    }

    /** Everything else in the frame: rows under the timeline, in their current left-to-right order. */
    private void placeRest() {
        Set<String> off = new HashSet<>();
        plan.off().forEach(n -> off.add(n.id()));
        List<Sticky> rest = inFrame.stream().filter(s -> !target.containsKey(s.id))
                .sorted(Comparator.comparing((Sticky s) -> off.contains(s.id) ? 0 : s.type == StickyType.EVENT ? 1 : 2)
                        .thenComparingDouble(s -> s.x)).toList();
        double rowRight = frame == null ? right : Math.max(right, frame.width() - MARGIN - width / 2);
        double x = left, y = bottom + SIDE_ROW_GAP + (height + ROW_GAP) / 2;
        for (Sticky s : rest) {
            if (x > rowRight && x > left) {
                x = left;
                y += height + ROW_GAP;
            }
            target.put(s.id, new double[]{x, y});
            sideRow.add(s.id);
            x += width + COLUMN_GAP;
        }
    }

    private Result result() {
        List<Move> moves = new ArrayList<>();
        double needRight = 0, needBottom = 0;
        for (Map.Entry<String, double[]> t : target.entrySet()) {
            Sticky s = byId.get(t.getKey());
            double x = t.getValue()[0], y = t.getValue()[1];
            needRight = Math.max(needRight, x + size(s)[0] / 2 + MARGIN);
            needBottom = Math.max(needBottom, y + size(s)[1] / 2 + MARGIN);
            if (Math.abs(x - s.x) >= 1 || Math.abs(y - s.y) >= 1) moves.add(new Move(s.id, x, y, s.x, s.y));
        }
        for (Label l : labels) {
            needRight = Math.max(needRight, l.x() + l.width() / 2 + MARGIN);
            needBottom = Math.max(needBottom, l.y() + l.height() / 2 + MARGIN);
        }
        double oldWidth = frame == null ? 0 : frame.width(), oldHeight = frame == null ? 0 : frame.height();
        boolean grows = frame != null && (needRight > oldWidth || needBottom > oldHeight);
        return new Result(frameId, moves, grows ? Math.ceil(Math.max(oldWidth, needRight)) : 0,
                grows ? Math.ceil(Math.max(oldHeight, needBottom)) : 0, oldWidth, oldHeight, sideRow, notInFrame, gone, labels);
    }

    private static double[] size(Sticky s) {
        double w = s.width > 0 ? s.width : 160;
        double h = s.height > 0 ? s.height : Math.round(w * 1.15);
        return new double[]{w, h};
    }
}

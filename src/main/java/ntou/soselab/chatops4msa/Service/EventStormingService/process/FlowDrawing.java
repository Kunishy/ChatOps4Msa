package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import java.util.*;

/**
 * Where a flow chart goes on the Miro board: a frame under the wall with one part per phase of the timeline, one
 * under the other, each with a lane per role, boxes, diamonds, bars and arrows. The main line runs straight along
 * the top row of its lanes, the ways that leave it under it. An arrow to another part, or back to an earlier step,
 * would cross everything between: a small grey box says where it goes instead. Positions only; MiroEditor draws them.
 */
public final class FlowDrawing {

    private FlowDrawing() {
    }

    /**
     * One thing to draw, x and y its center relative to the frame's top-left. kind: legend, phase, lane, title, node,
     * note. key: what arrows refer to (node id, or "end:", "to:" + the node before an end or a jump, "from:" + the
     * node after one).
     */
    public record Box(String kind, String key, String shape, String text, boolean bold, String fill, String border,
                      int fontSize, double x, double y, double width, double height) {
        double left() {
            return x - width / 2;
        }

        double right() {
            return x + width / 2;
        }

        double top() {
            return y - height / 2;
        }

        double bottom() {
            return y + height / 2;
        }
    }

    /** captionAt: where on the arrow its condition goes, in percent of its length. */
    public record Arrow(String from, String to, String fromSide, String toSide, String caption, int captionAt) {
    }

    public record Layout(double width, double height, List<Box> boxes, List<Arrow> arrows) {
    }

    static final double MARGIN = 60, HEADER = 130, TITLE_W = 200, PHASE_H = 90, PHASE_GAP = 70, ROW_PAD = 25,
            NODE_W = 280, NODE_H = 140, DIAMOND = 230, CIRCLE = 64, BAR_W = 24, BAR_H = 180, JUMP_W = 250, JUMP_H = 90,
            GAP = 100, GAP_AFTER_DIAMOND = 380;

    public static final String LEGEND = "UML 活動圖（由事件牆整理）　● 開始　◎ 結束　◇ 分岔，箭頭上寫條件　▮ 同時進行／都完成後　灰色小框：接到別的地方\n"
            + "橫條是誰在做；淺藍：指令與它產生的事件　淺橘：還沒有指令的事件　粉紅：Hot Spot　淺綠：要看的畫面或資料";

    public static Layout layout(FlowChart c) {
        List<Part> parts = new ArrayList<>();
        double y = MARGIN + HEADER, width = 0;
        for (int k = 0; k < Math.max(1, c.phases.size()); k++) {
            Part p = new Part(c, k, y);
            if (p.places.isEmpty()) continue;
            parts.add(p);
            y = p.bottom + PHASE_GAP;
            width = Math.max(width, p.right);
        }
        double inner = width - MARGIN;
        List<Box> boxes = new ArrayList<>();
        boxes.add(new Box("legend", "legend", null, LEGEND, false, null, null, 22, MARGIN + inner / 2, MARGIN + 45, inner, 90));
        List<Arrow> arrows = new ArrayList<>();
        for (Part p : parts) {
            p.background(boxes, inner);
            boxes.addAll(p.nodes.values());
            boxes.addAll(p.notes);
            arrows.addAll(p.arrows());
        }
        return new Layout(width + MARGIN, y - PHASE_GAP + MARGIN, boxes, arrows);
    }

    /** Something in a part that arrows join: a node of the chart, an end, or a jump to or from somewhere else. */
    private static final class Place {
        final String key, kind, text, lane;
        final FlowNode node;
        /** On the main line: these keep the top row. */
        final boolean main;
        int rank, row;

        Place(String key, String kind, String text, String lane, FlowNode node, boolean main) {
            this.key = key;
            this.kind = kind;
            this.text = text;
            this.lane = lane;
            this.node = node;
            this.main = main;
        }

        double width() {
            return switch (kind) {
                case "START" -> CIRCLE;
                case "END" -> CIRCLE + 16;
                case "DECISION" -> DIAMOND;
                case "FORK", "JOIN" -> BAR_W;
                case "JUMP" -> JUMP_W;
                default -> NODE_W;
            };
        }

        double height() {
            return switch (kind) {
                case "START" -> CIRCLE;
                case "END" -> CIRCLE + 16;
                case "DECISION" -> DIAMOND;
                case "FORK", "JOIN" -> BAR_H;
                case "JUMP" -> JUMP_H;
                default -> NODE_H;
            };
        }

        String noteText() {
            return node == null ? "" : String.join("\n", node.notes.stream().limit(3).map(x -> Texts.oneLine(x, 30)).toList());
        }

        /** Room under the center line, with the notes that hang under a step. */
        double below() {
            return height() / 2 + (noteText().isEmpty() ? 0 : 10 + noteHeight());
        }

        double noteHeight() {
            return 24 + 28 * noteText().lines().mapToInt(x -> x.length() > 13 ? x.length() > 26 ? 3 : 2 : 1).sum();
        }
    }

    /** One phase: its places in columns (longest path) and rows (per lane), then their boxes. */
    private static final class Part {
        private final FlowChart c;
        private final int number;
        private final double top;
        private final Map<String, Place> places = new LinkedHashMap<>();
        private final List<FlowEdge> edges = new ArrayList<>();
        private final List<FlowLane> lanes;
        private final Map<String, double[]> laneAt = new LinkedHashMap<>();   // lane → top, height
        private final Map<String, Box> nodes = new LinkedHashMap<>();
        private final List<Box> notes = new ArrayList<>();
        private double right, bottom;

        Part(FlowChart c, int number, double top) {
            this.c = c;
            this.number = number;
            this.top = top;
            collect();
            lanes = c.lanes.stream().filter(l -> places.values().stream().anyMatch(p -> l.id.equals(p.lane))).toList();
            places.values().forEach(p -> p.rank = rank(p.key));
            // a jump into this part stands right before the step it leads to
            for (FlowEdge e : edges) if (e.from.startsWith("from:")) places.get(e.from).rank = places.get(e.to).rank - 1;
            rows();
            position();
        }

        private void collect() {
            FlowText.Ranks r = FlowText.ranks(c);
            for (FlowNode n : FlowText.reading(c, r))
                if (n.phase == number && !"END".equals(n.kind)) places.put(n.id, new Place(n.id, n.kind, n.text, n.lane, n, !n.side));
            Map<String, List<String>> comingIn = new LinkedHashMap<>();
            for (FlowEdge e : c.edges) {
                FlowNode from = FlowPaths.node(c, e.from), to = FlowPaths.node(c, e.to);
                boolean here = from.phase == number, end = "END".equals(to.kind), jump = !end && (r.isBack(e) || to.phase != from.phase);
                if (!here) {
                    if (jump && !r.isBack(e) && to.phase == number) comingIn.computeIfAbsent(e.to, k -> new ArrayList<>()).add(e.from);
                    continue;
                }
                String key = end ? "end:" + e.from : jump ? "to:" + e.from : e.to;
                if (end) places.put(key, new Place(key, "END", "結束", from.lane, null, !from.side));
                if (jump) {
                    String where = r.isBack(e) ? "回到" : "接第 " + (to.phase + 1) + " 段";
                    places.put(key, new Place(key, "JUMP", where + "\n「" + Texts.oneLine(name(to), 14) + "」", from.lane, null, !from.side));
                }
                edges.add(edge(e.from, key, e.guard));
            }
            comingIn.forEach((to, from) -> {
                String key = "from:" + to, parts = String.join("、", from.stream()
                        .map(x -> String.valueOf(FlowPaths.node(c, x).phase + 1)).distinct().toList());
                FlowNode target = FlowPaths.node(c, to);
                places.put(key, new Place(key, "JUMP", "從第 " + parts + " 段接來", target.lane, null, !target.side));
                edges.add(edge(key, to, null));
            });
        }

        /** What people know a node by: its event; a bar by the events after it. */
        private String name(FlowNode n) {
            if ("ACTION".equals(n.kind)) return n.eventText;
            return FlowPaths.out(c, n.id).stream().map(e -> FlowPaths.node(c, e.to)).filter(x -> "ACTION".equals(x.kind))
                    .findFirst().map(x -> x.eventText).orElse(n.text);
        }

        private static FlowEdge edge(String from, String to, String guard) {
            FlowEdge e = new FlowEdge();
            e.from = from;
            e.to = to;
            e.guard = guard;
            return e;
        }

        private final Map<String, Integer> ranks = new HashMap<>();

        /** Column: the longest way here from where this part starts. */
        private int rank(String key) {
            Integer known = ranks.get(key);
            if (known != null) return known;
            int rank = 0;
            for (FlowEdge e : edges) if (e.to.equals(key)) rank = Math.max(rank, rank(e.from) + 1);
            ranks.put(key, rank);
            return rank;
        }

        /** The main line on the top row of its lanes; a way under it, all its steps in one row where it can. */
        private void rows() {
            Set<String> taken = new HashSet<>();
            Set<String> withMain = new HashSet<>();
            places.values().stream().filter(p -> p.main).forEach(p -> withMain.add(p.lane));
            Map<String, String> before = new HashMap<>();
            for (FlowEdge e : edges) before.putIfAbsent(e.to, e.from);
            List<Place> order = new ArrayList<>(places.values());
            order.sort(Comparator.comparing((Place p) -> !p.main).thenComparingInt(p -> p.rank));
            for (Place p : order) {
                Place b = places.get(before.get(p.key));
                int row = p.main ? 0 : b != null && !b.main && b.lane.equals(p.lane) ? b.row : withMain.contains(p.lane) ? 1 : 0;
                while (!taken.add(p.lane + ":" + p.rank + ":" + row)) row++;
                p.row = row;
            }
        }

        private void position() {
            int columns = places.values().stream().mapToInt(p -> p.rank).max().orElse(-1) + 1;
            double[] center = new double[columns];
            double x = MARGIN + TITLE_W + 40;
            for (int i = 0; i < columns; i++) {
                int rank = i;
                List<Place> here = places.values().stream().filter(p -> p.rank == rank).toList();
                double width = here.stream().mapToDouble(Place::width).max().orElse(0);
                center[i] = x + width / 2;
                x += width + (here.stream().anyMatch(p -> "DECISION".equals(p.kind)) ? GAP_AFTER_DIAMOND : GAP);
            }
            right = x - GAP + ROW_PAD;
            double y = top + (c.phases.isEmpty() ? 0 : PHASE_H);
            for (FlowLane lane : lanes) {
                List<Place> mine = places.values().stream().filter(p -> lane.id.equals(p.lane)).toList();
                double laneTop = y;
                int rows = mine.stream().mapToInt(p -> p.row).max().orElse(0) + 1;
                for (int k = 0; k < rows; k++) {
                    int row = k;
                    List<Place> inRow = mine.stream().filter(p -> p.row == row).toList();
                    double middle = y + ROW_PAD + inRow.stream().mapToDouble(p -> p.height() / 2).max().orElse(0);
                    inRow.forEach(p -> box(p, center[p.rank], middle));
                    y = middle + inRow.stream().mapToDouble(Place::below).max().orElse(0) + ROW_PAD;
                }
                laneAt.put(lane.id, new double[]{laneTop, y - laneTop});
            }
            bottom = y;
        }

        private void box(Place p, double x, double y) {
            double w = p.width(), h = p.height();
            nodes.put(p.key, switch (p.kind) {
                case "START" -> new Box("node", p.key, "circle", "", false, "#111827", "#111827", 14, x, y, w, h);
                case "END" -> new Box("node", p.key, "circle", p.text, false, "#ffffff", "#111827", 18, x, y, w, h);
                case "DECISION" -> new Box("node", p.key, "rhombus", p.text, false, "#ffffff", "#374151", 20, x, y, w, h);
                case "FORK", "JOIN" -> new Box("node", p.key, "rectangle", "", false, "#111827", "#111827", 14, x, y, w, h);
                case "JUMP" -> new Box("node", p.key, "round_rectangle", p.text, false, "#f3f4f6", "#9ca3af", 18, x, y, w, h);
                default -> step(p, x, y);
            });
            if (p.noteText().isEmpty()) return;
            boolean hot = p.node.notes.stream().anyMatch(t -> t.startsWith("⚠"));
            notes.add(new Box("note", "note:" + p.key, "rectangle", p.noteText(), false, hot ? "#fce7f3" : "#dcfce7",
                    hot ? "#db2777" : "#16a34a", 18, x, y + h / 2 + 10 + p.noteHeight() / 2, w, p.noteHeight()));
        }

        private static Box step(Place p, double x, double y) {
            FlowNode n = p.node;
            boolean command = n.commandId != null;
            String text = command ? Texts.oneLine(n.text, 28) + "\n→ " + Texts.oneLine(n.eventText, 28) : Texts.oneLine(n.eventText, 28);
            if (n.policy != null) text += "\n（自動：" + Texts.oneLine(n.policy, 20) + "）";
            return new Box("node", p.key, "round_rectangle", text, command, command ? "#dbeafe" : "#ffedd5",
                    command ? "#2563eb" : "#ea580c", command ? 20 : 24, x, y, NODE_W, NODE_H);
        }

        /** The phase's title and the lanes behind the nodes. */
        void background(List<Box> boxes, double inner) {
            if (!c.phases.isEmpty())
                boxes.add(new Box("phase", "phase:" + number, null, c.phases.get(number), true, null, null, 36, MARGIN + inner / 2, top + 40, inner, 50));
            for (int i = 0; i < lanes.size(); i++) {
                double[] at = laneAt.get(lanes.get(i).id);
                String key = number + ":" + i;
                boxes.add(new Box("lane", "lane:" + key, "rectangle", "", false, i % 2 == 0 ? "#f9fafb" : "#f3f4f6", "#d1d5db", 16,
                        MARGIN + inner / 2, at[0] + at[1] / 2, inner, at[1]));
                boxes.add(new Box("title", "title:" + key, null, lanes.get(i).name, true, null, null, 28,
                        MARGIN + 20 + TITLE_W / 2, at[0] + at[1] / 2, TITLE_W, 0));
            }
        }

        List<Arrow> arrows() {
            List<Box> shapes = new ArrayList<>(nodes.values());
            shapes.addAll(notes);
            Map<String, Integer> leaving = new HashMap<>();
            edges.forEach(e -> leaving.merge(e.from, 1, Integer::sum));
            return edges.stream().map(e -> Route.between(nodes.get(e.from), nodes.get(e.to), shapes).arrow(e, leaving.get(e.from) > 1)).toList();
        }
    }

    /** An arrow with right angles as Miro draws it between two sides; the first way that runs through no shape. */
    private record Route(String fromSide, String toSide, List<double[]> points) {

        static Route between(Box from, Box to, List<Box> shapes) {
            double[] p = {from.right(), from.y()}, q = {to.left(), to.y()};
            double middle = (p[0] + q[0]) / 2;
            boolean down = to.y() > from.y();
            Route straight = new Route("right", "left", List.of(p, new double[]{middle, p[1]}, new double[]{middle, q[1]}, q));
            double[] below = {from.x(), down ? from.bottom() : from.top()}, above = {to.x(), down ? to.top() : to.bottom()};
            for (Route r : List.of(straight,
                    new Route("right", down ? "top" : "bottom", List.of(p, new double[]{above[0], p[1]}, above)),
                    new Route(down ? "bottom" : "top", "left", List.of(below, new double[]{below[0], q[1]}, q))))
                if (shapes.stream().noneMatch(s -> s != from && s != to && r.crosses(s))) return r;
            return straight;
        }

        private boolean crosses(Box s) {
            for (int i = 0; i + 1 < points.size(); i++) {
                double[] a = points.get(i), b = points.get(i + 1);
                if (Math.max(a[0], b[0]) > s.left() && Math.min(a[0], b[0]) < s.right()
                        && Math.max(a[1], b[1]) > s.top() && Math.min(a[1], b[1]) < s.bottom()) return true;
            }
            return false;
        }

        /** shared: other arrows leave the same node, so the condition goes past the point where they part. */
        Arrow arrow(FlowEdge e, boolean shared) {
            double length = 0, before = 0, last = 0;
            for (int i = 0; i + 1 < points.size(); i++) {
                double d = Math.abs(points.get(i)[0] - points.get(i + 1)[0]) + Math.abs(points.get(i)[1] - points.get(i + 1)[1]);
                before = length;
                length += d;
                last = d;
            }
            // the last piece is level, unless the arrow comes in from above or below: then the first one is
            double at = "left".equals(toSide) ? before + last / 2 : before / 2;
            return new Arrow(e.from, e.to, fromSide, toSide, e.guard, shared && length > 0 ? (int) Math.round(100 * at / length) : 50);
        }
    }

    /**
     * Center of the new frame: under the wall frame, left edges lined up, below any frame in the way; without
     * a wall frame, under everything on the board.
     */
    public static double[] placement(BoardSnapshot snap, String wallFrameId, Layout layout) {
        BoardReader.Frame wall = wallFrameId == null ? null : snap.frames().get(wallFrameId);
        double left, bottom = Double.NEGATIVE_INFINITY;
        if (wall != null) {
            left = wall.x() - wall.width() / 2;
            for (BoardReader.Frame f : snap.frames().values()) {
                double fl = f.x() - f.width() / 2, fr = f.x() + f.width() / 2;
                if (fr > left && fl < left + layout.width()) bottom = Math.max(bottom, f.y() + f.height() / 2);
            }
        } else {
            left = Double.POSITIVE_INFINITY;
            for (BoardReader.Frame f : snap.frames().values()) {
                left = Math.min(left, f.x() - f.width() / 2);
                bottom = Math.max(bottom, f.y() + f.height() / 2);
            }
            for (Sticky s : snap.stickies())
                if (s.parentFrameId == null) {
                    left = Math.min(left, s.x - s.width / 2);
                    bottom = Math.max(bottom, s.y + s.height / 2);
                }
            if (left == Double.POSITIVE_INFINITY) left = 0;
        }
        if (bottom == Double.NEGATIVE_INFINITY) bottom = 0;
        return new double[]{left + layout.width() / 2, bottom + 400 + layout.height() / 2};
    }
}

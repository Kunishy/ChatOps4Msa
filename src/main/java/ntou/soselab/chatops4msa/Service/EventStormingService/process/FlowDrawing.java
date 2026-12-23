package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import java.util.*;

/**
 * Where a flow chart goes on the Miro board: a frame under the wall, one lane per role, boxes, diamonds, bars and
 * arrows. Positions only; MiroEditor draws them.
 */
public final class FlowDrawing {

    private FlowDrawing() {
    }

    /**
     * One thing to draw, x and y its center relative to the frame's top-left. kind: lane, title, legend, node,
     * note. key: what arrows refer to (node id, or "end:" + the node before an end).
     */
    public record Box(String kind, String key, String shape, String text, boolean bold, String fill, String border,
                      int fontSize, double x, double y, double width, double height) {
    }

    public record Arrow(String from, String to, String fromSide, String toSide, String caption) {
    }

    public record Layout(double width, double height, List<Box> boxes, List<Arrow> arrows) {
    }

    static final double MARGIN = 60, HEADER = 170, TITLE_W = 240, COL_W = 380, NODE_W = 280, NODE_H = 150, NOTE_H = 110,
            ROW_H = 330, LANE_PAD = 30, DIAMOND = 220, CIRCLE = 64, BAR_W = 24, BAR_H = 200;

    public static final String LEGEND = "UML 活動圖（由事件牆整理）　● 開始　◎ 結束　◇ 分岔，箭頭上寫條件　▮ 同時進行／都完成後\n"
            + "橫條是誰在做；淺藍：指令與它產生的事件　淺橘：還沒有指令的事件　粉紅：Hot Spot　淺綠：要看的畫面或資料";

    /**
     * Columns left to right by the longest path from the start, a lane (row band) per actor; two nodes in the
     * same lane and column stack. Each path that ends gets its own end circle next to it (UML allows several).
     */
    public static Layout layout(FlowChart c) {
        FlowText.Ranks r = FlowText.ranks(c);
        Map<String, Integer> laneIndex = new HashMap<>();
        for (int i = 0; i < c.lanes.size(); i++) laneIndex.put(c.lanes.get(i).id, i);
        // ends: one per node that ends, in its lane, one column later
        // before: the node the arrow into it comes from (in the same lane it keeps that node's row)
        record Place(String key, FlowNode node, int lane, int rank, String before) {
        }
        Map<String, String> firstIn = new HashMap<>();
        for (FlowEdge e : c.edges) if (!r.isBack(e)) firstIn.putIfAbsent(e.to, e.from);
        List<Place> places = new ArrayList<>();
        for (FlowNode n : FlowText.reading(c, r)) {
            if ("END".equals(n.kind)) continue;
            places.add(new Place(n.id, n, laneIndex.getOrDefault(n.lane, 0), r.rank().get(n.id), firstIn.get(n.id)));
        }
        for (FlowEdge e : c.edges)
            if ("end".equals(e.to)) {
                FlowNode before = FlowPaths.node(c, e.from);
                places.add(new Place("end:" + e.from, FlowPaths.node(c, "end"), laneIndex.getOrDefault(before.lane, 0), r.rank().get(e.from) + 1, e.from));
            }
        int lanes = Math.max(1, c.lanes.size());
        Map<String, Integer> rowOf = new HashMap<>();
        Map<String, Integer> laneOfKey = new HashMap<>();
        int[] rowsInLane = new int[lanes];
        Map<String, Set<Integer>> taken = new HashMap<>();
        int maxRank = 0;
        for (Place p : places) {
            Set<Integer> used = taken.computeIfAbsent(p.lane() + ":" + p.rank(), k -> new HashSet<>());
            int row = p.before() != null && rowOf.containsKey(p.before()) && laneOfKey.get(p.before()) == p.lane() ? rowOf.get(p.before()) : 0;
            while (used.contains(row)) row++;
            laneOfKey.put(p.key(), p.lane());
            used.add(row);
            rowOf.put(p.key(), row);
            rowsInLane[p.lane()] = Math.max(rowsInLane[p.lane()], row + 1);
            maxRank = Math.max(maxRank, p.rank());
        }
        double width = MARGIN + TITLE_W + 40 + (maxRank + 1) * COL_W + MARGIN;
        double[] laneTop = new double[lanes], laneH = new double[lanes];
        double y = MARGIN + HEADER;
        for (int i = 0; i < lanes; i++) {
            laneTop[i] = y;
            laneH[i] = Math.max(1, rowsInLane[i]) * ROW_H + 2 * LANE_PAD;
            y += laneH[i];
        }
        double height = y + MARGIN;

        List<Box> boxes = new ArrayList<>();
        boxes.add(new Box("legend", "legend", null, LEGEND, false, null, null, 22, MARGIN + (width - 2 * MARGIN) / 2,
                MARGIN + HEADER / 2 - 10, width - 2 * MARGIN, HEADER - 40));
        for (int i = 0; i < lanes; i++) {
            String name = c.lanes.isEmpty() ? "" : c.lanes.get(i).name;
            boxes.add(new Box("lane", "lane:" + i, "rectangle", "", false, i % 2 == 0 ? "#f9fafb" : "#f3f4f6", "#d1d5db", 16,
                    MARGIN + (width - 2 * MARGIN) / 2, laneTop[i] + laneH[i] / 2, width - 2 * MARGIN, laneH[i]));
            boxes.add(new Box("title", "title:" + i, null, name, true, null, null, 26, MARGIN + TITLE_W / 2,
                    laneTop[i] + laneH[i] / 2, TITLE_W - 40, 0));
        }
        for (Place p : places) {
            double cx = MARGIN + TITLE_W + 40 + p.rank() * COL_W + COL_W / 2;
            double cy = laneTop[p.lane()] + LANE_PAD + rowOf.get(p.key()) * ROW_H + NODE_H / 2 + 10;
            FlowNode n = p.node();
            switch (n.kind) {
                case "START" -> boxes.add(new Box("node", p.key(), "circle", "", false, "#111827", "#111827", 14, cx, cy, CIRCLE, CIRCLE));
                case "END" -> boxes.add(new Box("node", p.key(), "circle", "結束", false, "#ffffff", "#111827", 14, cx, cy, CIRCLE + 16, CIRCLE + 16));
                case "DECISION" -> boxes.add(new Box("node", p.key(), "rhombus", Texts.oneLine(n.text, 30), false, "#ffffff", "#374151", 14, cx, cy, DIAMOND, DIAMOND));
                case "FORK", "JOIN" -> boxes.add(new Box("node", p.key(), "rectangle", "", false, "#111827", "#111827", 14, cx, cy, BAR_W, BAR_H));
                default -> {
                    boolean cmd = n.commandId != null;
                    String text = cmd ? Texts.oneLine(n.text, 28) + "\n→ " + Texts.oneLine(n.eventText, 28) : Texts.oneLine(n.eventText, 28);
                    if (n.policy != null) text += "\n（自動：" + Texts.oneLine(n.policy, 20) + "）";
                    boxes.add(new Box("node", p.key(), "round_rectangle", text, cmd, cmd ? "#dbeafe" : "#ffedd5",
                            cmd ? "#2563eb" : "#ea580c", 16, cx, cy, NODE_W, NODE_H));
                    if (!n.notes.isEmpty()) {
                        boolean hot = n.notes.stream().anyMatch(x -> x.startsWith("⚠"));
                        String text2 = String.join("\n", n.notes.stream().limit(3).map(x -> Texts.oneLine(x, 30)).toList());
                        boxes.add(new Box("note", "note:" + n.id, "rectangle", text2, false, hot ? "#fce7f3" : "#dcfce7",
                                hot ? "#db2777" : "#16a34a", 14, cx, cy + NODE_H / 2 + 15 + NOTE_H / 2, NODE_W, NOTE_H));
                    }
                }
            }
        }
        List<Arrow> arrows = new ArrayList<>();
        for (FlowEdge e : c.edges) {
            String to = "end".equals(e.to) ? "end:" + e.from : e.to;
            boolean back = r.isBack(e);
            arrows.add(new Arrow(e.from, to, back ? "bottom" : "right", back ? "bottom" : "left", e.guard));
        }
        return new Layout(width, height, boxes, arrows);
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

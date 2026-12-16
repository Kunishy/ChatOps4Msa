package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Version;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * Big Picture to Process Modelling, as pure functions: the segments of a locked Big Picture version, the texts
 * the bot posts about them, and where the stickies of one segment go in a new frame. No Discord, no Miro.
 * <p>
 * Segments come from a timeline plan, never from positions alone: on a board nobody arranged, the events of one
 * segment are spread over the whole board. Stickies the plan never saw (written after the timeline was applied,
 * usually people, systems and Hot Spots) go with the nearest event in the same frame.
 */
public final class StormBridge {

    private StormBridge() {
    }

    /** Copied to the Process Modelling board. Green means opportunity in Big Picture but data on a process wall. */
    static final Set<StickyType> COPIED_BESIDE = EnumSet.of(StickyType.HOTSPOT, StickyType.ACTOR, StickyType.EXTERNAL);

    /**
     * One segment. columns: stickies on the timeline, left to right, stacked ones together; above: Hot Spots of
     * each column; below: people and systems of each column; notCopied: other stickies about this segment.
     */
    public record Segment(int number, String name, String scope, List<List<Sticky>> columns, List<List<Sticky>> above,
                          List<List<Sticky>> below, List<Sticky> notCopied, int votes) {

        public int eventCount() {
            return columns.stream().mapToInt(List::size).sum();
        }

        public List<Sticky> hotspots() {
            List<Sticky> out = new ArrayList<>();
            above.forEach(out::addAll);
            return out;
        }

        public List<Sticky> people() {
            List<Sticky> out = new ArrayList<>();
            below.forEach(out::addAll);
            return out;
        }

        public List<Sticky> copied() {
            List<Sticky> out = new ArrayList<>();
            columns.forEach(out::addAll);
            out.addAll(hotspots());
            out.addAll(people());
            return out;
        }

        /**
         * The one-line 主軸: name and where it starts and ends, as the model wrote it when splitting. Not the first and
         * the last column: the last one is often a branch (「候選人已退件」), which reads like the end of the segment.
         */
        public String focusLine() {
            return scope == null || scope.isBlank() ? name : name + "（" + scope + "）";
        }

        public String frameTitle() {
            return "流程牆：" + name;
        }
    }

    // =====================================================================
    // segments
    // =====================================================================

    /** The input of the LLM when the version has no timeline: events by x, and the rest in the frames of events. */
    public static List<Sticky> llmEvents(Version v) {
        return StormRules.byX(v.stickies.stream().filter(s -> s.type == StickyType.EVENT).toList());
    }

    public static List<Sticky> llmOthers(Version v) {
        Set<String> eventFrames = new HashSet<>();
        llmEvents(v).forEach(e -> eventFrames.add(String.valueOf(e.parentFrameId)));
        return StormRules.byX(v.stickies.stream()
                .filter(s -> s.type != StickyType.EVENT && eventFrames.contains(String.valueOf(s.parentFrameId))).toList());
    }

    /** A plan's JSON with the ids it was made from, so later stickies can be told apart from ones it left out. */
    public static String withSeen(String planJson, Collection<Sticky> seen) {
        JSONObject o = new JSONObject(planJson);
        JSONArray ids = new JSONArray();
        seen.forEach(s -> ids.put(s.id));
        return o.put("seen", ids).toString();
    }

    /** Ids the plan was made from; for plans stored without them, every id the plan mentions. */
    static Set<String> seen(String planJson, TimelinePlan plan) {
        Set<String> out = new HashSet<>();
        JSONArray ids = new JSONObject(planJson).optJSONArray("seen");
        if (ids != null) for (int i = 0; i < ids.length(); i++) out.add(ids.getString(i));
        else {
            out.addAll(plan.eventIdsInOrder());
            out.addAll(plan.attach().keySet());
            plan.off().forEach(n -> out.add(n.id()));
        }
        return out;
    }

    public static List<Segment> segments(Version v, String planJson, Map<String, Integer> votes) {
        TimelinePlan plan = TimelinePlan.fromJson(planJson);
        Set<String> seen = seen(planJson, plan);
        Map<String, Sticky> byId = new LinkedHashMap<>();
        v.stickies.forEach(s -> byId.put(s.id, s));

        // columns of the plan, without stickies that are gone; where each placed sticky is
        List<List<List<Sticky>>> phases = new ArrayList<>();
        Map<String, int[]> where = new HashMap<>();
        for (TimelinePlan.Phase p : plan.phases()) {
            List<List<Sticky>> cols = new ArrayList<>();
            for (List<String> c : p.columns()) {
                List<Sticky> col = new ArrayList<>();
                for (String id : c) if (byId.containsKey(id) && !where.containsKey(id)) {
                    col.add(byId.get(id));
                    where.put(id, new int[]{0, 0});
                }
                if (!col.isEmpty()) cols.add(col);
            }
            phases.add(cols);
        }
        reindex(phases, where);

        // events written after the plan: their own column right after the nearest placed sticky
        for (Sticky s : StormRules.byX(new ArrayList<>(byId.values()))) {
            if (s.type != StickyType.EVENT || where.containsKey(s.id) || seen.contains(s.id)) continue;
            Sticky near = nearest(s, byId, where);
            if (near == null) continue;
            int[] at = where.get(near.id);
            phases.get(at[0]).add(at[1] + 1, new ArrayList<>(List.of(s)));
            where.put(s.id, new int[]{0, 0});
            reindex(phases, where);
        }

        // everything else goes with an event: the one the plan says, or for stickies it never saw, the nearest
        List<List<List<Sticky>>> above = empty(phases), below = empty(phases);
        List<List<Sticky>> notCopied = new ArrayList<>();
        phases.forEach(p -> notCopied.add(new ArrayList<>()));
        for (Sticky s : byId.values()) {
            if (where.containsKey(s.id) || s.type == StickyType.EVENT) continue;
            String to = plan.attach().get(s.id);
            Sticky target = to != null && where.containsKey(to) ? byId.get(to)
                    : !seen.contains(s.id) ? nearest(s, byId, where) : null;
            if (target == null) continue;
            int[] at = where.get(target.id);
            if (s.type == StickyType.HOTSPOT) above.get(at[0]).get(at[1]).add(s);
            else if (COPIED_BESIDE.contains(s.type)) below.get(at[0]).get(at[1]).add(s);
            else notCopied.get(at[0]).add(s);
        }

        List<Segment> out = new ArrayList<>();
        for (int p = 0; p < phases.size(); p++) {
            if (phases.get(p).isEmpty()) continue;
            int sum = 0;
            for (List<Sticky> col : above.get(p)) for (Sticky h : col) sum += votes.getOrDefault(h.id, 0);
            TimelinePlan.Phase phase = plan.phases().get(p);
            out.add(new Segment(out.size() + 1, phase.name(), phase.scope(), phases.get(p), above.get(p), below.get(p),
                    notCopied.get(p), sum));
        }
        return out;
    }

    private static void reindex(List<List<List<Sticky>>> phases, Map<String, int[]> where) {
        for (int p = 0; p < phases.size(); p++)
            for (int c = 0; c < phases.get(p).size(); c++)
                for (Sticky s : phases.get(p).get(c)) where.put(s.id, new int[]{p, c});
    }

    private static List<List<List<Sticky>>> empty(List<List<List<Sticky>>> phases) {
        List<List<List<Sticky>>> out = new ArrayList<>();
        for (List<List<Sticky>> p : phases) {
            List<List<Sticky>> cols = new ArrayList<>();
            p.forEach(c -> cols.add(new ArrayList<>()));
            out.add(cols);
        }
        return out;
    }

    /** The nearest sticky on the timeline in the same frame, or null. */
    private static Sticky nearest(Sticky s, Map<String, Sticky> byId, Map<String, int[]> where) {
        Sticky best = null;
        double bestD = Double.MAX_VALUE;
        for (String id : where.keySet()) {
            Sticky o = byId.get(id);
            if (!Objects.equals(o.parentFrameId, s.parentFrameId)) continue;
            double d = Math.hypot(o.x - s.x, o.y - s.y);
            if (d < bestD) {
                bestD = d;
                best = o;
            }
        }
        return best;
    }

    // =====================================================================
    // texts
    // =====================================================================

    /**
     * Picking does something unless both are true: the facilitator wrote the 主軸 (picking does not replace it) and
     * the board is one the bot only shows as an example (nothing is copied). Then the segments are listed only.
     */
    public static boolean pickable(String keptFocus, String demoOnlyBoard) {
        return keptFocus == null || demoOnlyBoard == null;
    }

    /**
     * The picker posted at the start. keptFocus: the 主軸 the facilitator wrote, which picking does not replace;
     * demoOnlyBoard: label of a board the bot only shows as an example, where nothing is copied.
     */
    public static String pickerText(String versionId, List<Segment> segs, boolean fromStoredTimeline, boolean hasVotes,
                                    String keptFocus, String demoOnlyBoard) {
        StringBuilder sb = new StringBuilder("上一場「" + versionId + "」的時間軸分成 " + segs.size() + " 段"
                + (pickable(keptFocus, demoOnlyBoard) ? "，這場要拉近哪一段？" : "："));
        int max = segs.stream().mapToInt(Segment::votes).max().orElse(0);
        for (Segment g : segs) {
            sb.append("\n").append(g.number()).append(". ").append(g.name()).append("｜").append(counts(g, hasVotes));
            if (hasVotes && max > 0 && g.votes() == max) sb.append(" ← 票數最多");
        }
        sb.append("\n").append(fromStoredTimeline ? "分段照上一場套用的 /storming timeline arrange。"
                : "上一場沒有套用 /storming timeline arrange，這是我剛剛分的段，只是建議。");
        if (!pickable(keptFocus, demoOnlyBoard))
            sb.append("\n主軸維持你寫的「").append(keptFocus).append("」。這場的白板是「").append(demoOnlyBoard)
                    .append("」，bot 只提供範例、不搬便利貼，所以不用選段。");
        else if (keptFocus != null) sb.append("\n主軸維持你寫的「").append(keptFocus).append("」；選一段只決定要搬哪些便利貼。");
        else if (demoOnlyBoard != null) sb.append("\n這場的白板是「").append(demoOnlyBoard).append("」，選一段只會設定主軸，不搬便利貼。");
        if (demoOnlyBoard == null) sb.append("\n選一段之後，我會先列出要搬到白板上的便利貼；主持人按［搬到白板］才會動白板。");
        return sb.toString();
    }

    /** "事件 18・Hot Spot 2・7 票" for the list and the menu. */
    public static String counts(Segment g, boolean hasVotes) {
        return "事件 " + g.eventCount() + "・Hot Spot " + g.hotspots().size() + (hasVotes ? "・" + g.votes() + " 票" : "");
    }

    /** What picking a segment means, posted for everyone before anything moves. focusNote: the 主軸 line. */
    public static String previewText(Segment g, String focusNote, boolean demoOnly) {
        StringBuilder sb = new StringBuilder("選了第 " + g.number() + " 段「" + g.name() + "」。\n" + focusNote);
        if (demoOnly) return sb.toString();
        sb.append("\n要搬到白板上的，顏色和文字都照舊：");
        sb.append("\n・事件 ").append(g.eventCount()).append(" 張（同一欄上下疊的，排法跟上一場一樣）");
        if (!g.hotspots().isEmpty()) sb.append("\n・Hot Spot ").append(g.hotspots().size()).append(" 張：").append(texts(g.hotspots()));
        if (!g.people().isEmpty()) sb.append("\n・人和外部系統 ").append(g.people().size()).append(" 張：").append(texts(g.people()));
        if (!g.notCopied().isEmpty())
            sb.append("\n不搬（只搬事件、Hot Spot、人和外部系統）：").append(texts(g.notCopied()));
        sb.append("\n會新開一個白板框「").append(g.frameTitle()).append("」，放在白板上現有東西的右邊；")
                .append("事件之間留空位，給大家補指令、Policy 和看到的資料。")
                .append("\n搬過去之後，這場我只讀這個白板框裡的便利貼。");
        return sb.toString();
    }

    private static String texts(List<Sticky> stickies) {
        List<String> parts = new ArrayList<>();
        for (Sticky s : stickies) parts.add(StormingService.truncate(s.text, 30));
        String joined = String.join("、", parts);
        return joined.length() <= 400 ? joined : joined.substring(0, 399) + "…";
    }

    // =====================================================================
    // layout of the new frame
    // =====================================================================

    /** A sticky to create: x and y are its center, relative to the frame's top-left corner. */
    public record Placement(Sticky source, double x, double y) {
    }

    public record Layout(String title, double width, double height, List<Placement> placements) {
    }

    static final double DEFAULT_SIZE = 160, GAP = 40, MARGIN = 120, BOARD_GAP = 400;

    /**
     * Events in one row, stacked columns kept, with two free slots between columns (policy, then the next command)
     * and one before the first and after the last. Hot Spots above their column, people and systems below, and
     * one free row at the bottom.
     */
    public static Layout layout(Segment g) {
        double cell = DEFAULT_SIZE;
        for (Sticky s : g.copied()) cell = Math.max(cell, Math.max(s.width, s.height));
        double step = cell + GAP, pitch = 3 * step;
        int rowsAbove = 1, rowsEvents = 1, rowsBelow = 1;
        for (int c = 0; c < g.columns().size(); c++) {
            rowsAbove = Math.max(rowsAbove, g.above().get(c).size());
            rowsEvents = Math.max(rowsEvents, g.columns().get(c).size());
            rowsBelow = Math.max(rowsBelow, g.below().get(c).size());
        }
        double eventTop = MARGIN + rowsAbove * step + step / 2;
        double belowTop = eventTop + rowsEvents * step + step / 2;
        List<Placement> out = new ArrayList<>();
        for (int c = 0; c < g.columns().size(); c++) {
            double x = MARGIN + step + cell / 2 + c * pitch;
            List<Sticky> up = g.above().get(c);
            for (int k = 0; k < up.size(); k++)   // the first one nearest to the events
                out.add(new Placement(up.get(k), x, MARGIN + (rowsAbove - 1 - k) * step + cell / 2));
            List<Sticky> col = g.columns().get(c);
            for (int k = 0; k < col.size(); k++) out.add(new Placement(col.get(k), x, eventTop + k * step + cell / 2));
            List<Sticky> down = g.below().get(c);
            for (int k = 0; k < down.size(); k++) out.add(new Placement(down.get(k), x, belowTop + k * step + cell / 2));
        }
        double width = 2 * MARGIN + 2 * step + (g.columns().size() - 1) * pitch + cell;
        double height = belowTop + rowsBelow * step + step + MARGIN - GAP;
        return new Layout(g.frameTitle(), width, height, out);
    }

    /** Center of the new frame on the board: right of everything there, top aligned with the highest frame. */
    public static double[] frameCenter(Layout layout, Collection<BoardReader.Frame> frames, Collection<Sticky> stickies) {
        double right = Double.NEGATIVE_INFINITY, top = Double.POSITIVE_INFINITY;
        for (BoardReader.Frame f : frames) {
            right = Math.max(right, f.x() + f.width() / 2);
            top = Math.min(top, f.y() - f.height() / 2);
        }
        for (Sticky s : stickies) {
            if (s.parentFrameId != null) continue;   // inside a frame: already counted with the frame
            right = Math.max(right, s.x + s.width / 2);
            if (frames.isEmpty()) top = Math.min(top, s.y - s.height / 2);
        }
        if (right == Double.NEGATIVE_INFINITY) right = -BOARD_GAP - layout.width() / 2;   // empty board: centered at 0
        if (top == Double.POSITIVE_INFINITY) top = -layout.height() / 2;
        return new double[]{right + BOARD_GAP + layout.width() / 2, top + layout.height() / 2};
    }
}

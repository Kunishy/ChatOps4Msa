package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;

/**
 * The Process Modelling wall a flow chart is made from: the frame with the most events, its columns left to right
 * (stacked stickies together, in the order the timeline laid them out), and for each event the command that
 * creates it, who issues it and the policy that runs it. Also what the LLM is told about the wall, and the text
 * helpers the other flow chart parts share. Pure functions: no Discord, no Miro calls.
 */
public final class FlowWall {

    private FlowWall() {
    }

    public static final String FRAME_PREFIX = BoardReader.FLOW_FRAME;

    static final double NEAR = 350;

    static final String SYSTEM_LANE = "系統（自動）", NO_LANE = "還沒寫誰";

    /** One event on the wall with what belongs to it; command, actor, external and policy may be null. */
    public record Step(Sticky event, Sticky command, boolean byPosition, Sticky actor, Sticky external, Sticky policy,
                       List<Sticky> notes) {
    }

    /** The wall in timeline order: columns of events left to right, stacked ones together (top first). */
    public record Wall(List<List<Step>> columns, List<String> warnings) {
        public List<Step> steps() {
            List<Step> out = new ArrayList<>();
            columns.forEach(out::addAll);
            return out;
        }
    }

    /**
     * Reads the wall. A command belongs to an event when a connector joins them, otherwise when it sits left of
     * the event (after the previous column) in about the same row. Who issues it: a person or system joined to
     * it or near it. A policy joined to the command, or between the previous column and the command, runs it.
     */
    public static Wall wall(BoardSnapshot snap) {
        List<String> warnings = new ArrayList<>();
        // positions are relative to the frame a sticky is in, so only one frame can be read as one row
        Map<String, Integer> perFrame = new LinkedHashMap<>();
        for (Sticky e : snap.ofType(StickyType.EVENT)) perFrame.merge(frameOf(e), 1, Integer::sum);
        String frame = perFrame.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
        int elsewhere = perFrame.values().stream().mapToInt(Integer::intValue).sum() - perFrame.getOrDefault(frame, 0);
        if (elsewhere > 0) warnings.add("只畫了同一個白板框裡的事件；另外 " + elsewhere + " 張在別的框，沒有畫進來。");
        List<Sticky> mine = snap.stickies().stream().filter(x -> frameOf(x).equals(frame)).toList();

        List<Sticky> events = new ArrayList<>(of(mine, StickyType.EVENT));
        events.sort(Comparator.comparingDouble((Sticky x) -> x.x).thenComparingDouble(x -> x.y));
        List<List<Sticky>> cols = new ArrayList<>();
        List<Double> colX = new ArrayList<>();
        for (Sticky e : events) {
            if (!cols.isEmpty() && Math.abs(e.x - colX.get(colX.size() - 1)) <= 0.5 * Math.max(size(e), 100)) {
                cols.get(cols.size() - 1).add(e);
            } else {
                cols.add(new ArrayList<>(List.of(e)));
                colX.add(e.x);
            }
        }
        cols.forEach(c -> c.sort(Comparator.comparingDouble(x -> x.y)));

        Map<String, Set<String>> linked = new HashMap<>();
        for (Link l : snap.links()) {
            linked.computeIfAbsent(l.fromId, k -> new HashSet<>()).add(l.toId);
            linked.computeIfAbsent(l.toId, k -> new HashSet<>()).add(l.fromId);
        }
        List<Sticky> commands = of(mine, StickyType.COMMAND), actors = of(mine, StickyType.ACTOR),
                externals = of(mine, StickyType.EXTERNAL), policies = of(mine, StickyType.POLICY);
        Set<String> usedCommands = new HashSet<>();
        List<String> noCommand = new ArrayList<>();
        List<List<Step>> columns = new ArrayList<>();
        for (int c = 0; c < cols.size(); c++) {
            double left = c == 0 ? Double.NEGATIVE_INFINITY : colX.get(c - 1);
            List<Step> col = new ArrayList<>();
            for (Sticky e : cols.get(c)) {
                Sticky cmd = nearest(linkedTo(e, commands, linked), e);
                boolean byPosition = false;
                if (cmd == null) {
                    cmd = nearest(commands.stream().filter(k -> k.x > left && k.x < e.x - 0.4 * size(e)
                            && Math.abs(k.y - e.y) <= 1.2 * Math.max(size(e), 100)
                            && linkedTo(k, events, linked).isEmpty()).toList(), e);
                    byPosition = cmd != null;
                }
                if (cmd != null) usedCommands.add(cmd.id);
                else noCommand.add(e.text);
                Sticky anchor = cmd != null ? cmd : e;
                Sticky actor = nearest(linkedTo(anchor, actors, linked), anchor);
                if (actor == null) actor = nearest(linkedTo(e, actors, linked), e);
                if (actor == null) actor = nearestWithin(actors, anchor, NEAR);
                if (actor == null && cmd != null) actor = nearestWithin(actors, e, NEAR);
                Sticky external = nearest(linkedTo(anchor, externals, linked), anchor);
                if (external == null) external = nearest(linkedTo(e, externals, linked), e);
                if (external == null) external = nearestWithin(externals, anchor, NEAR);
                Sticky policy = cmd == null ? null : nearest(linkedTo(cmd, policies, linked), cmd);
                if (policy == null) {
                    policy = nearest(policies.stream().filter(p -> p.x > left && p.x < anchor.x - 0.4 * size(anchor)
                            && Math.abs(p.y - anchor.y) <= 1.2 * Math.max(size(anchor), 100)).toList(), anchor);
                }
                col.add(new Step(e, cmd, byPosition, actor, external, policy, new ArrayList<>()));
            }
            columns.add(col);
        }

        // Hot Spots and read models go with the nearest event or command
        List<Step> all = new ArrayList<>();
        columns.forEach(all::addAll);
        for (Sticky n : mine) {
            if (n.type != StickyType.HOTSPOT && n.type != StickyType.READ_MODEL) continue;
            Step best = null;
            double bestD = NEAR;
            for (Step st : all) {
                double d = dist(n, st.event());
                if (st.command() != null) d = Math.min(d, dist(n, st.command()));
                if (d <= bestD) {
                    bestD = d;
                    best = st;
                }
            }
            if (best != null) best.notes().add(n);
        }

        if (!noCommand.isEmpty())
            warnings.add("這些事件還沒有指令（藍色），圖上先只寫事件：" + quoted(noCommand, 6) + "。");
        List<String> unused = commands.stream().filter(k -> !usedCommands.contains(k.id)).map(k -> k.text).toList();
        if (!unused.isEmpty())
            warnings.add("這些指令沒有對到事件（放在事件左邊同一列，或用線連到事件）：" + quoted(unused, 6) + "。");
        return new Wall(columns, warnings);
    }

    static String laneName(Step st) {
        if (st.actor() != null) return clean(st.actor().text);
        if (st.policy() != null) return SYSTEM_LANE;
        if (st.external() != null) return clean(st.external().text);
        return NO_LANE;
    }

    static String laneKind(Step st) {
        if (st.actor() != null) return "ACTOR";
        if (st.policy() != null) return "SYSTEM";
        if (st.external() != null) return "EXTERNAL";
        return "NONE";
    }

    // what the LLM gets
    /** The wall as columns of e1.. with command, who and policy. */
    public static String llmColumns(Wall w) {
        JSONArray out = new JSONArray();
        int n = 0;
        for (int c = 0; c < w.columns().size(); c++) {
            JSONArray evs = new JSONArray();
            for (Step st : w.columns().get(c)) {
                n++;
                JSONObject o = new JSONObject().put("id", "e" + n).put("event", st.event().text);
                if (st.command() != null) o.put("command", st.command().text);
                o.put("who", laneName(st));
                if (st.policy() != null) o.put("policy", st.policy().text);
                evs.put(o);
            }
            JSONObject col = new JSONObject().put("column", c + 1);
            if (evs.length() > 1) col.put("stacked", true);
            out.put(col.put("events", evs));
        }
        return out.toString();
    }

    /** Hot Spots and read models with the event they are next to. */
    public static String llmNotes(Wall w) {
        JSONArray out = new JSONArray();
        List<Step> steps = w.steps();
        for (int i = 0; i < steps.size(); i++)
            for (Sticky n : steps.get(i).notes())
                out.put(new JSONObject().put("near", "e" + (i + 1)).put("type", n.type == StickyType.HOTSPOT ? "Hot Spot" : "Read Model")
                        .put("text", n.text));
        return out.toString();
    }

    private static String frameOf(Sticky s) {
        return s.parentFrameId == null ? "" : s.parentFrameId;
    }

    private static List<Sticky> of(List<Sticky> stickies, StickyType type) {
        return stickies.stream().filter(s -> s.type == type).toList();
    }

    private static double size(Sticky s) {
        return Math.max(s.width, s.height);
    }

    private static double dist(Sticky a, Sticky b) {
        return Math.hypot(a.x - b.x, a.y - b.y);
    }

    private static List<Sticky> linkedTo(Sticky s, List<Sticky> candidates, Map<String, Set<String>> linked) {
        Set<String> ids = linked.getOrDefault(s.id, Set.of());
        return candidates.stream().filter(k -> ids.contains(k.id)).toList();
    }

    private static Sticky nearest(List<Sticky> candidates, Sticky to) {
        Sticky best = null;
        for (Sticky k : candidates) if (best == null || dist(k, to) < dist(best, to)) best = k;
        return best;
    }

    private static Sticky nearestWithin(List<Sticky> candidates, Sticky to, double max) {
        Sticky best = nearest(candidates, to);
        return best != null && dist(best, to) <= max ? best : null;
    }

    static String clean(String s) {
        return s == null ? "" : s.replace("\n", " ").trim();
    }

    static String oneLine(String s, int max) {
        String t = clean(s);
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }

    private static String quoted(List<String> texts, int max) {
        List<String> shown = texts.stream().limit(max).map(t -> "「" + t + "」").toList();
        return String.join("、", shown) + (texts.size() > max ? " 等 " + texts.size() + " 張" : "");
    }
}

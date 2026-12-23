package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardText;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;
import java.util.function.Function;

/**
 * The Process Modelling wall a flow chart is made from: the frame with the most events, its columns left to right
 * (stacked stickies together, in the order the timeline laid them out), and for each event the command that
 * creates it, who issues it and the policy that runs it. The row under a timeline the bot arranged (what is no
 * event or has no place yet) is not part of the process. Also what the LLM is told about the wall, and the text
 * helpers the other flow chart parts share. Pure functions: no Discord, no Miro calls.
 */
public final class FlowWall {

    private FlowWall() {
    }

    public static final String FRAME_PREFIX = BoardReader.FLOW_FRAME;

    static final double NEAR = 350;

    static final String SYSTEM_LANE = "系統（自動）", NO_LANE = "還沒寫誰";

    /**
     * One event on the wall with what belongs to it; command, actor, external and policy may be null. id: e1.. in
     * the order of the wall, what the LLM calls it.
     */
    public record Step(String id, Sticky event, Sticky command, boolean byPosition, Sticky actor, Sticky external, Sticky policy,
                       List<Sticky> notes) {
        /** This one with everything written at others that mean the same. */
        Step with(List<Step> same) {
            List<Sticky> all = new ArrayList<>();
            same.forEach(x -> all.addAll(x.notes()));
            return new Step(id, event, command, byPosition, first(actor, same, Step::actor), first(external, same, Step::external),
                    first(policy, same, Step::policy), all);
        }

        private static Sticky first(Sticky mine, List<Step> same, Function<Step, Sticky> what) {
            return mine != null ? mine : same.stream().map(what).filter(Objects::nonNull).findFirst().orElse(null);
        }
    }

    /** A phase of the timeline, as titled on the board: its first and last column, from 0. */
    public record Phase(String name, int first, int last) {
    }

    /**
     * The wall in timeline order: columns of events left to right, stacked ones together (top first). phases:
     * none when the board has no phase titles. people: the yellow stickies that name someone.
     */
    public record Wall(List<List<Step>> columns, List<String> warnings, List<Phase> phases, List<Sticky> people) {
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
        return wall(snap, List.of());
    }

    /** texts: the texts on the board, for the titles the bot wrote above the phases of the timeline. */
    public static Wall wall(BoardSnapshot snap, List<BoardText> texts) {
        List<String> warnings = new ArrayList<>();
        // positions are relative to the frame a sticky is in, so only one frame can be read as one row
        Map<String, Integer> perFrame = new LinkedHashMap<>();
        for (Sticky e : snap.ofType(StickyType.EVENT)) perFrame.merge(frameOf(e), 1, Integer::sum);
        String frame = perFrame.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
        int elsewhere = perFrame.values().stream().mapToInt(Integer::intValue).sum() - perFrame.getOrDefault(frame, 0);
        if (elsewhere > 0) warnings.add("只畫了同一個白板框裡的事件；另外 " + elsewhere + " 張在別的框，沒有畫進來。");
        List<Sticky> inFrame = snap.stickies().stream().filter(x -> frameOf(x).equals(frame)).toList();
        List<BoardText> titles = texts.stream().filter(t -> frame.equals(t.frameId() == null ? "" : t.frameId()) && t.isPhaseTitle())
                .sorted(Comparator.comparingDouble(BoardText::x)).toList();
        boolean arranged = !titles.isEmpty();   // by the bot: straight columns, who does it under the events
        double sideRow = arranged ? sideRow(inFrame) : Double.POSITIVE_INFINITY;
        List<Sticky> mine = inFrame.stream().filter(x -> x.y < sideRow).toList();
        List<String> aside = of(inFrame, StickyType.EVENT).stream().filter(x -> x.y >= sideRow).map(x -> Texts.oneLine(x.text)).toList();
        if (!aside.isEmpty())
            warnings.add("時間軸下面那一排（還沒排進時間軸的 " + aside.size() + " 張）沒有畫進來：" + quoted(aside, 5) + "。要畫就把它移到時間軸上再重畫。");

        List<Sticky> events = of(mine, StickyType.EVENT);
        List<List<Sticky>> cols = columns(events);
        List<Double> colX = cols.stream().map(c -> c.stream().min(Comparator.comparingDouble(x -> x.x)).orElseThrow().x).toList();

        Map<String, Set<String>> linked = new HashMap<>();
        for (Link l : snap.links()) {
            linked.computeIfAbsent(l.fromId, k -> new HashSet<>()).add(l.toId);
            linked.computeIfAbsent(l.toId, k -> new HashSet<>()).add(l.fromId);
        }
        List<Sticky> commands = of(mine, StickyType.COMMAND), actors = people(mine),
                externals = of(mine, StickyType.EXTERNAL), policies = of(mine, StickyType.POLICY);
        Set<String> usedCommands = new HashSet<>();
        List<String> noCommand = new ArrayList<>();
        List<List<Step>> columns = new ArrayList<>();
        int n = 0;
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
                if (actor == null) actor = arranged ? inColumn(actors, e) : nearestWithin(actors, anchor, NEAR);
                if (actor == null && cmd != null) actor = nearestWithin(actors, e, NEAR);
                Sticky external = nearest(linkedTo(anchor, externals, linked), anchor);
                if (external == null) external = nearest(linkedTo(e, externals, linked), e);
                if (external == null) external = arranged ? inColumn(externals, e) : nearestWithin(externals, anchor, NEAR);
                Sticky policy = cmd == null ? null : nearest(linkedTo(cmd, policies, linked), cmd);
                if (policy == null) {
                    policy = nearest(policies.stream().filter(p -> p.x > left && p.x < anchor.x - 0.4 * size(anchor)
                            && Math.abs(p.y - anchor.y) <= 1.2 * Math.max(size(anchor), 100)).toList(), anchor);
                }
                col.add(new Step("e" + (++n), e, cmd, byPosition, actor, external, policy, new ArrayList<>()));
            }
            columns.add(col);
        }

        // Hot Spots and read models go with the nearest event or command
        List<Step> all = new ArrayList<>();
        columns.forEach(all::addAll);
        for (Sticky note : mine) {
            if (note.type != StickyType.HOTSPOT && note.type != StickyType.READ_MODEL) continue;
            Step best = null;
            double bestD = NEAR;
            for (Step st : all) {
                double d = dist(note, st.event());
                if (st.command() != null) d = Math.min(d, dist(note, st.command()));
                if (d <= bestD) {
                    bestD = d;
                    best = st;
                }
            }
            if (best != null) best.notes().add(note);
        }

        if (usedCommands.isEmpty() && !noCommand.isEmpty())
            warnings.add("白板上的事件都還沒有指令（藍色），圖上先只寫事件。");
        else if (!noCommand.isEmpty())
            warnings.add("這些事件還沒有指令（藍色），圖上先只寫事件：" + quoted(noCommand, 6) + "。");
        List<String> unused = commands.stream().filter(k -> !usedCommands.contains(k.id)).map(k -> k.text).toList();
        if (!unused.isEmpty())
            warnings.add("這些指令沒有對到事件（放在事件左邊同一列，或用線連到事件）：" + quoted(unused, 6) + "。");
        List<String> noPeople = of(mine, StickyType.ACTOR).stream().filter(x -> !isPerson(x.text)).map(x -> Texts.oneLine(x.text)).toList();
        if (!noPeople.isEmpty()) warnings.add("這些黃色便利貼看起來不是人或職務，沒有當成橫條：" + quoted(noPeople, 5) + "。");
        return new Wall(columns, warnings, phases(titles, colX), actors);
    }

    /** Events left to right in columns (stacked ones together, top first). */
    private static List<List<Sticky>> columns(List<Sticky> events) {
        List<Sticky> sorted = new ArrayList<>(events);
        sorted.sort(Comparator.comparingDouble((Sticky x) -> x.x).thenComparingDouble(x -> x.y));
        List<List<Sticky>> cols = new ArrayList<>();
        for (Sticky e : sorted) {
            if (!cols.isEmpty() && Math.abs(e.x - cols.get(cols.size() - 1).get(0).x) <= 0.5 * Math.max(size(e), 100))
                cols.get(cols.size() - 1).add(e);
            else cols.add(new ArrayList<>(List.of(e)));
        }
        cols.forEach(c -> c.sort(Comparator.comparingDouble(x -> x.y)));
        return cols;
    }

    /**
     * Where the row under an arranged timeline starts (see TimelineLayout): events that are below every sticky that
     * hangs together with the timeline, with more space above them than between two stacked ones. Infinity: no such row.
     */
    private static double sideRow(List<Sticky> inFrame) {
        List<Sticky> events = of(inFrame, StickyType.EVENT);
        // people and systems were put next to the events later, so they say nothing about the rows
        List<Sticky> placed = inFrame.stream().filter(x -> x.type != StickyType.ACTOR && x.type != StickyType.EXTERNAL).toList();
        double height = placed.stream().mapToDouble(FlowWall::size).max().orElse(0), stacked = 1.25 * (height + 20);
        double top = events.stream().mapToDouble(x -> x.y).min().orElse(0), bottom = top;
        List<Sticky> loose = new ArrayList<>();
        for (List<Sticky> column : columns(events)) {
            double x = column.get(0).x, y = top;
            for (Sticky s : placed.stream().filter(p -> Math.abs(p.x - x) <= 0.5 * height).sorted(Comparator.comparingDouble(p -> p.y)).toList()) {
                if (s.y - y <= stacked) y = Math.max(y, s.y);
                else if (s.type == StickyType.EVENT) loose.add(s);
            }
            bottom = Math.max(bottom, y);
        }
        double lowest = bottom;
        return loose.stream().mapToDouble(x -> x.y).filter(y -> y > lowest).min().orElse(Double.POSITIVE_INFINITY);
    }

    /** The columns under each phase title. */
    private static List<Phase> phases(List<BoardText> titles, List<Double> colX) {
        List<Phase> out = new ArrayList<>();
        int next = 0;
        for (int i = 0; i < titles.size() && next < colX.size(); i++) {
            // up to where the next title starts; the last one has all the rest
            double until = i + 1 < titles.size() ? titles.get(i + 1).left() : Double.POSITIVE_INFINITY;
            int first = next;
            while (next < colX.size() && colX.get(next) < until) next++;
            if (next > first) out.add(new Phase(titles.get(i).firstLine(), first, next - 1));
        }
        return out;
    }

    /** People stickies that name someone: yellow, and not something that happened or a meeting. */
    static List<Sticky> people(List<Sticky> stickies) {
        return of(stickies, StickyType.ACTOR).stream().filter(x -> isPerson(x.text)).toList();
    }

    private static boolean isPerson(String text) {
        String t = Texts.oneLine(text);
        return !t.isEmpty() && t.length() <= 12 && List.of("已", "開會", "會議", "？", "?").stream().noneMatch(t::contains) && !t.endsWith("了");
    }

    static String laneName(Step st) {
        if (st.actor() != null) return Texts.oneLine(st.actor().text);
        if (st.policy() != null) return SYSTEM_LANE;
        if (st.external() != null) return Texts.oneLine(st.external().text);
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
        for (int c = 0; c < w.columns().size(); c++) {
            JSONArray evs = new JSONArray();
            for (Step st : w.columns().get(c)) {
                JSONObject o = new JSONObject().put("id", st.id()).put("event", st.event().text);
                if (st.command() != null) o.put("command", st.command().text);
                o.put("who", laneName(st));
                if (st.policy() != null) o.put("policy", st.policy().text);
                evs.put(o);
            }
            JSONObject col = new JSONObject().put("column", c + 1);
            int column = c;
            w.phases().stream().filter(p -> p.first() <= column && column <= p.last()).findFirst().ifPresent(p -> col.put("phase", p.name()));
            if (evs.length() > 1) col.put("stacked", true);
            out.put(col.put("events", evs));
        }
        return out.toString();
    }

    /** Hot Spots and read models with the event they are next to. */
    public static String llmNotes(Wall w) {
        JSONArray out = new JSONArray();
        for (Step st : w.steps())
            for (Sticky n : st.notes())
                out.put(new JSONObject().put("near", st.id()).put("type", n.type == StickyType.HOTSPOT ? "Hot Spot" : "Read Model")
                        .put("text", n.text));
        return out.toString();
    }

    /** The events that read like an exception: none of them belongs on the main line. */
    public static String llmExceptions(Wall w) {
        return new JSONArray(w.steps().stream().filter(st -> FlowPlan.exception(st.event().text)).map(Step::id).toList()).toString();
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

    /** In an arranged timeline the next column is so near that only stickies in the event's own column count. */
    private static Sticky inColumn(List<Sticky> candidates, Sticky event) {
        return nearest(candidates.stream().filter(k -> Math.abs(k.x - event.x) <= 0.5 * size(event)).toList(), event);
    }

    static String quoted(List<String> texts, int max) {
        List<String> shown = texts.stream().limit(max).map(t -> "「" + t + "」").toList();
        return String.join("、", shown) + (texts.size() > max ? " 等 " + texts.size() + " 張" : "");
    }
}

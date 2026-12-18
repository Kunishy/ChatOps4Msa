package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * A Process Modelling wall as a UML activity diagram, in pure functions. The wall is read in the order the
 * timeline laid it out (columns left to right, stacked stickies together); each event gets the command that
 * creates it, who issues it and the policy that runs it. The paths between the events come from the LLM, or
 * from the columns alone when it gives nothing usable, and are checked here: every event is on a path from the
 * start, every path ends, a diamond has a condition on each way out, and where a path goes is asked instead of
 * guessed. Also the text people read, the buttons, the layout drawn on Miro and a Mermaid copy.
 * No Discord, no Miro calls.
 */
public final class FlowCharts {

    private FlowCharts() {
    }

    public static final String FRAME_PREFIX = BoardReader.FLOW_FRAME;
    public static final int MAX_QUESTIONS = 4;
    static final double NEAR = 350;
    static final String SYSTEM_LANE = "系統（自動）", NO_LANE = "還沒寫誰";

    // =====================================================================
    // the wall
    // =====================================================================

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

    // =====================================================================
    // what the LLM gets
    // =====================================================================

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

    /**
     * The steps a person does (written on the board or not yet): these are put in the roles the LLM makes up.
     * Steps a policy runs or an external system does keep their own lanes.
     */
    static List<String> assignable(Wall w) {
        List<String> ids = new ArrayList<>();
        int n = 0;
        for (Step st : w.steps()) {
            n++;
            String kind = laneKind(st);
            if ("ACTOR".equals(kind) || "NONE".equals(kind)) ids.add("e" + n);
        }
        return ids;
    }

    /** The ids of {@link #assignable} for the LLM. */
    public static String llmAssign(Wall w) {
        return new JSONArray(assignable(w)).toString();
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

    // =====================================================================
    // paths
    // =====================================================================

    /** The diagram and what was fixed in the LLM's answer (for the call log). */
    public record Built(FlowChart chart, List<String> fixes) {
    }

    /**
     * Roles (lanes) the LLM made for the number of people the facilitator gave: step id → role name.
     * asked: the number given; names: the roles that got at least one step, in the LLM's order.
     */
    public record Roles(int asked, Map<String, String> roleOf, List<String> names, List<String> fixes) {
    }

    /**
     * Checks the LLM's roles: named, each step in one role only. A step it left out goes with the step before it
     * (most likely the same person carries on). Null when nothing usable came back, or when it made more than n
     * roles: putting a role's steps into another one would give them to the wrong people.
     */
    public static Roles roles(Wall w, JSONObject out, int n) {
        JSONArray rs = out == null ? null : out.optJSONArray("roles");
        if (rs == null || rs.isEmpty()) return null;
        List<String> assignable = assignable(w);
        Set<String> wanted = new HashSet<>(assignable);
        Map<String, String> roleOf = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        List<String> fixes = new ArrayList<>();
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            String name = r == null ? "" : oneLine(r.optString("name"), 12);
            if (name.isBlank() || name.equals(SYSTEM_LANE) || name.equals(NO_LANE)) {
                fixes.add("role " + (i + 1) + ": no usable name");
                continue;
            }
            List<String> mine = new ArrayList<>();
            JSONArray steps = r.optJSONArray("steps");
            if (steps != null) for (int k = 0; k < steps.length(); k++) {
                String id = steps.optString(k).trim();
                if (!wanted.contains(id)) fixes.add(name + ": " + id + " is not a step to assign");
                else if (roleOf.containsKey(id) || mine.contains(id)) fixes.add(id + ": in two roles, kept " + roleOf.getOrDefault(id, name));
                else mine.add(id);
            }
            if (mine.isEmpty()) {
                fixes.add(name + ": no steps, left out");
                continue;
            }
            String role = names.stream().filter(x -> x.equalsIgnoreCase(name)).findFirst().orElse(null);
            if (role == null) {
                if (names.size() >= n) return null;
                names.add(name);
                role = name;
            }
            for (String id : mine) roleOf.put(id, role);
        }
        if (roleOf.isEmpty()) return null;
        String first = assignable.stream().filter(roleOf::containsKey).map(roleOf::get).findFirst().orElseThrow();
        String last = null;
        for (String id : assignable) {
            if (roleOf.containsKey(id)) {
                last = roleOf.get(id);
                continue;
            }
            String to = last != null ? last : first;
            fixes.add(id + ": left out, put with " + to);
            roleOf.put(id, to);
        }
        names.removeIf(name -> !roleOf.containsValue(name));
        return new Roles(n, roleOf, names, fixes);
    }

    /** For the call log: what was fixed in the roles, or null when there is nothing usable in them. */
    public static String checkRoles(Wall w, JSONObject out, int n) {
        Roles r = roles(w, out, n);
        return r == null ? null : r.names().size() + " roles for " + r.roleOf().size() + " steps"
                + (r.fixes().isEmpty() ? "" : ", fixed: " + String.join("; ", r.fixes()));
    }

    /** For the call log: what build fixes in the output, or null when there is nothing usable in it. */
    public static String check(Wall w, JSONObject out) {
        if (!usable(out)) return null;
        Built b = build(w, out, "");
        return b.chart().edges.size() + " edges, " + b.chart().questions.size() + " questions"
                + (b.fixes().isEmpty() ? "" : "; fixed: " + String.join("; ", new LinkedHashSet<>(b.fixes())));
    }

    static boolean usable(JSONObject out) {
        return out != null && (out.optJSONArray("columns") != null || out.optJSONArray("events") != null);
    }

    /** Branches that end the flow by their nature; not asked about when they already end it. */
    static final List<String> ENDING = List.of("未錄取", "不錄取", "婉拒", "拒絕", "放棄", "撤回", "取消", "作廢");

    /** How a column of stacked events goes on: one of them (a diamond), all at once (bars) or one after another. */
    static final Set<String> KINDS = Set.of("choice", "parallel", "sequence");

    /**
     * The diagram. The columns stay in the order people put them on the timeline; between them the arrows
     * are made here, not by the LLM. The LLM (or, without it, the branch words) only says how each column of
     * stacked events goes on, the condition on each way out of a diamond, and where an event leads when it is
     * not simply the next column: the end, or back to an earlier event. Where a branch leads is asked.
     */
    public static Built build(Wall w, JSONObject out, String name) {
        return build(w, out, name, null);
    }

    /** roles: null keeps the lanes written on the board. */
    public static Built build(Wall w, JSONObject out, String name, Roles roles) {
        FlowChart c = new FlowChart();
        if (roles != null) c.roles = roles.asked();
        c.name = name;
        c.warnings.addAll(w.warnings());
        List<String> fixes = new ArrayList<>();
        G g = new G(c);
        g.node("start", "START", "開始").column = 0;
        List<List<String>> cols = new ArrayList<>();
        List<String> order = new ArrayList<>();
        Map<String, Integer> colOf = new HashMap<>();
        Map<String, String[]> laneOf = new HashMap<>();   // event node → lane name and kind
        int n = 0;
        for (int col = 0; col < w.columns().size(); col++) {
            List<String> ids = new ArrayList<>();
            for (Step st : w.columns().get(col)) {
                n++;
                String id = "e" + n;
                FlowNode a = g.node(id, "ACTION", st.command() != null ? clean(st.command().text) : clean(st.event().text));
                a.column = col + 1;
                a.eventId = st.event().id;
                a.eventText = clean(st.event().text);
                a.commandId = st.command() == null ? null : st.command().id;
                a.policy = st.policy() == null ? null : clean(st.policy().text);
                a.byPosition = st.byPosition();
                for (Sticky note : st.notes())
                    a.notes.add((note.type == StickyType.HOTSPOT ? "⚠ " : "看：") + clean(note.text));
                String role = roles == null ? null : roles.roleOf().get(id);
                laneOf.put(id, role != null ? new String[]{role, "ACTOR"} : new String[]{laneName(st), laneKind(st)});
                ids.add(id);
                order.add(id);
                colOf.put(id, col);
            }
            cols.add(ids);
        }
        g.node("end", "END", "結束").column = Integer.MAX_VALUE;

        boolean llm = usable(out);
        c.byLlm = llm;
        Plan p = plan(g, cols, colOf, llm ? out : null, fixes);
        wire(g, cols, p);
        List<FlowQuestion> generated = new ArrayList<>();
        repair(g, order, fixes, generated);
        lanes(c, g, order, laneOf);

        // questions: what the checks needed, then the LLM's doubts, then where every branch leads
        List<FlowQuestion> qs = new ArrayList<>(generated);
        qs.addAll(p.asked);
        for (String id : order) {
            String text = g.nodes.get(id).eventText;
            if (!TimelinePlan.branch(text) || !"choice,single".contains(p.kind[colOf.get(id)])) continue;
            if (ENDING.stream().anyMatch(text::contains) && "end".equals(p.then.get(id))) continue;   // ends, as one expects
            FlowQuestion q = new FlowQuestion();
            q.about = id;
            q.options.add("end");
            int col = colOf.get(id);
            if (col > 0) q.options.add(cols.get(col - 1).get(0));
            q.options.add("next");
            qs.add(q);
        }
        Set<String> seen = new HashSet<>();
        for (FlowQuestion q : qs) {
            if (c.questions.size() >= MAX_QUESTIONS || !seen.add(q.about)) continue;
            FlowNode about = g.nodes.get(q.about);
            List<FlowEdge> outs = g.out(q.about);
            if (about == null || !"ACTION".equals(about.kind) || outs.size() != 1 || "JOIN".equals(g.nodes.get(outs.get(0).to).kind)) {
                fixes.add("question about " + q.about + " dropped (not a single way out)");
                continue;
            }
            int col = colOf.get(q.about);
            if (p.onlyWayOn(q.about, col, cols)) {
                fixes.add("question about " + q.about + " dropped (the only way on)");
                continue;
            }
            List<String> options = new ArrayList<>(List.of(outs.get(0).to));
            for (String o : q.options) {
                String to = "next".equals(o) ? p.next(col, cols) : o;
                if (to != null && !options.contains(to) && !to.equals(q.about) && g.nodes.containsKey(to)
                        && !"START".equals(g.nodes.get(to).kind) && !"JOIN".equals(g.nodes.get(to).kind) && options.size() < 3)
                    options.add(to);
            }
            if (options.size() < 2) {
                fixes.add("question about " + q.about + " dropped (one option)");
                continue;
            }
            q.options = options;
            q.text = q.text == null || q.text.isBlank() ? "「" + about.eventText + "」之後接到哪裡？" : oneLine(q.text, 60);
            c.questions.add(q);
        }
        return new Built(c, fixes);
    }

    /** What the LLM (or the branch words) said: how each column goes on, conditions, where events lead. */
    private static final class Plan {
        final String[] kind;                       // single, choice, parallel, sequence
        final String[] question;                   // a diamond's question
        final Map<String, String> guard = new HashMap<>();
        final Map<String, String> then = new HashMap<>();   // next, end or an event id
        final List<FlowQuestion> asked = new ArrayList<>();

        Plan(int columns) {
            kind = new String[columns];
            question = new String[columns];
        }

        /** Where column col goes on to: the next column's first node, or the end. */
        String next(int col, List<List<String>> cols) {
            if (col + 1 >= cols.size()) return "end";
            int k = col + 1;
            return switch (kind[k]) {
                case "choice" -> "d" + (k + 1);
                case "parallel" -> "f" + (k + 1);
                default -> cols.get(k).get(0);
            };
        }

        /** The one event in its column that leads on (asking where it goes could cut the rest off). */
        boolean onlyWayOn(String id, int col, List<List<String>> cols) {
            if (col + 1 >= cols.size()) return false;
            List<String> ids = cols.get(col);
            if ("sequence".equals(kind[col])) return id.equals(ids.get(ids.size() - 1));
            return "next".equals(then.get(id)) && ids.stream().filter(x -> "next".equals(then.get(x))).count() == 1;
        }
    }

    private static Plan plan(G g, List<List<String>> cols, Map<String, Integer> colOf, JSONObject out, List<String> fixes) {
        Plan p = new Plan(cols.size());
        Map<Integer, JSONObject> byColumn = new HashMap<>();
        Map<String, JSONObject> byEvent = new HashMap<>();
        if (out != null) {
            JSONArray cs = out.optJSONArray("columns");
            if (cs != null) for (int i = 0; i < cs.length(); i++) {
                JSONObject o = cs.optJSONObject(i);
                if (o != null && o.optInt("column", 0) >= 1 && o.optInt("column") <= cols.size()) byColumn.put(o.getInt("column") - 1, o);
                else fixes.add("unknown column " + (o == null ? "?" : o.opt("column")));
            }
            JSONArray es = out.optJSONArray("events");
            if (es != null) for (int i = 0; i < es.length(); i++) {
                JSONObject o = es.optJSONObject(i);
                String id = o == null ? "" : o.optString("id").trim();
                if (g.nodes.containsKey(id) && "ACTION".equals(g.nodes.get(id).kind)) byEvent.put(id, o);
                else fixes.add("unknown event " + id);
            }
        }
        for (int col = 0; col < cols.size(); col++) {
            List<String> ids = cols.get(col);
            boolean branchy = ids.stream().anyMatch(id -> TimelinePlan.branch(g.nodes.get(id).eventText));
            String kind = ids.size() == 1 ? "single" : branchy ? "choice" : "parallel";
            JSONObject o = byColumn.get(col);
            if (o != null && ids.size() > 1) {
                String k = o.optString("kind").trim();
                if (!KINDS.contains(k)) fixes.add("column " + (col + 1) + ": unknown kind " + k);
                else if (!"choice".equals(k) && branchy) fixes.add("column " + (col + 1) + ": " + k + " but has branch events, made it a choice");
                else kind = k;
                p.question[col] = oneLine(o.optString("question"), 30);
            }
            p.kind[col] = kind;
            if (p.question[col] == null || p.question[col].isBlank()) p.question[col] = "接下來是哪一種？";
            for (String id : ids) {
                JSONObject e = byEvent.get(id);
                String guard = e == null ? "" : oneLine(e.optString("guard"), 16);
                p.guard.put(id, guard.isBlank() ? oneLine(g.nodes.get(id).eventText, 16) : guard);
                String then = e == null ? "" : e.optString("then").trim();
                if (then.isEmpty()) {
                    // without a word from the LLM: a branch ends the flow (and is asked), the rest go on
                    then = "choice".equals(kind) && TimelinePlan.branch(g.nodes.get(id).eventText) ? "end" : "next";
                } else if (!"next".equals(then) && !"end".equals(then) && !(g.nodes.containsKey(then) && "ACTION".equals(g.nodes.get(then).kind))) {
                    fixes.add(id + ": unknown then " + then);
                    then = "next";
                } else if (then.equals(id)) {
                    fixes.add(id + ": leads to itself");
                    then = "next";
                }
                p.then.put(id, then);
            }
            // a column every path leaves early would cut the rest of the timeline off
            if (col + 1 < cols.size() && ("single".equals(kind) || "choice".equals(kind))
                    && ids.stream().noneMatch(id -> "next".equals(p.then.get(id)))) {
                String keep = ids.stream().filter(id -> !TimelinePlan.branch(g.nodes.get(id).eventText)).findFirst().orElse(ids.get(0));
                fixes.add("column " + (col + 1) + ": no way on to the next column, " + keep + " goes on");
                p.then.put(keep, "next");
            }
        }
        if (out != null) {
            JSONArray us = out.optJSONArray("unsure");
            if (us != null) for (int i = 0; i < us.length(); i++) {
                JSONObject u = us.optJSONObject(i);
                String about = u == null ? "" : u.optString("about").trim();
                if (!colOf.containsKey(about)) {
                    fixes.add("unsure about unknown " + about);
                    continue;
                }
                FlowQuestion q = new FlowQuestion();
                q.about = about;
                q.text = u.optString("question");
                JSONArray os = u.optJSONArray("options");
                if (os != null) for (int k = 0; k < os.length(); k++) q.options.add(os.optString(k).trim());
                p.asked.add(q);
            }
        }
        return p;
    }

    /** The arrows: start → the first column → … → the end, with diamonds and bars where columns branch. */
    private static void wire(G g, List<List<String>> cols, Plan p) {
        if (cols.isEmpty()) {
            g.add("start", "end", null);
            return;
        }
        g.add("start", entry(cols, p, 0), null);
        for (int col = 0; col < cols.size(); col++) {
            List<String> ids = cols.get(col);
            String next = p.next(col, cols);
            switch (p.kind[col]) {
                case "choice" -> {
                    FlowNode d = g.node("d" + (col + 1), "DECISION", p.question[col]);
                    d.column = col + 1;
                    for (String id : ids) {
                        g.add(d.id, id, p.guard.get(id));
                        g.add(id, resolve(p.then.get(id), next), null);
                    }
                }
                case "parallel" -> {
                    FlowNode f = g.node("f" + (col + 1), "FORK", "");
                    FlowNode j = g.node("j" + (col + 1), "JOIN", "");
                    f.column = j.column = col + 1;
                    for (String id : ids) {
                        g.add(f.id, id, null);
                        g.add(id, j.id, null);
                    }
                    g.add(j.id, next, null);
                }
                case "sequence" -> {
                    for (int i = 0; i + 1 < ids.size(); i++) g.add(ids.get(i), ids.get(i + 1), null);
                    String last = ids.get(ids.size() - 1);
                    g.add(last, resolve(p.then.get(last), next), null);
                }
                default -> g.add(ids.get(0), resolve(p.then.get(ids.get(0)), next), null);
            }
        }
    }

    private static String entry(List<List<String>> cols, Plan p, int col) {
        return switch (p.kind[col]) {
            case "choice" -> "d" + (col + 1);
            case "parallel" -> "f" + (col + 1);
            default -> cols.get(col).get(0);
        };
    }

    private static String resolve(String then, String next) {
        return then == null || "next".equals(then) ? next : then;
    }

    /**
     * A last check that the paths are whole (the wiring above should already make them so): every node on
     * a path from the start that ends, one way out of an action, diamonds and bars that really branch.
     */
    private static void repair(G g, List<String> order, List<String> fixes, List<FlowQuestion> questions) {
        int auto = 100;
        for (int round = 0; round < 6; round++) {
            boolean changed = collapse(g, fixes);
            for (String id : new ArrayList<>(g.nodes.keySet())) {
                FlowNode x = g.nodes.get(id);
                if ("DECISION".equals(x.kind) || "FORK".equals(x.kind) || g.out(id).size() < 2) continue;
                String dec = "d" + (auto++);
                FlowNode d = g.node(dec, "DECISION", "接下來走哪一條？");
                d.column = x.column;
                for (FlowEdge e : g.out(id)) e.from = dec;
                g.add(id, dec, null);
                fixes.add(id + " had several ways out, added a diamond");
                changed = true;
            }
            Set<String> reach = g.reach("start", true);
            for (int i = 0; i < order.size(); i++) {
                String id = order.get(i);
                if (reach.contains(id)) continue;
                String prev = "start";
                for (int k = i - 1; k >= 0; k--)
                    if (reach.contains(order.get(k))) {
                        prev = order.get(k);
                        break;
                    }
                for (FlowEdge e : g.out(prev)) if ("end".equals(e.to)) e.to = id;
                if (g.in(id).isEmpty()) g.add(prev, id, null);
                fixes.add(id + " could not be reached, put after " + prev);
                reach = g.reach("start", true);
                changed = true;
            }
            for (String id : new ArrayList<>(g.nodes.keySet()))
                if (!reach.contains(id) && !"END".equals(g.nodes.get(id).kind)) {
                    g.remove(id);
                    fixes.add(id + " could not be reached, removed");
                    changed = true;
                }
            Set<String> ends = g.reach("end", false);
            for (String id : new ArrayList<>(g.nodes.keySet())) {
                if (ends.contains(id) || "END".equals(g.nodes.get(id).kind)) continue;
                if (g.out(id).isEmpty()) {
                    g.add(id, "end", null);
                    if ("ACTION".equals(g.nodes.get(id).kind)) {
                        FlowQuestion q = new FlowQuestion();
                        q.about = id;
                        q.options.add("end");
                        questions.add(q);
                    }
                    fixes.add(id + " had no way out");
                } else {
                    g.add(id, "end", null);
                    fixes.add(id + " was in a loop with no way out, added an end");
                }
                ends = g.reach("end", false);
                changed = true;
            }
            for (FlowNode x : g.nodes.values())
                if ("DECISION".equals(x.kind))
                    for (FlowEdge e : g.out(x.id))
                        if (e.guard == null || e.guard.isBlank()) e.guard = oneLine(label(g.nodes.get(e.to)), 16);
            if (!changed) break;
        }
    }

    /** Diamonds and bars with too few ways in or out are taken out, joining what was before and after. */
    private static boolean collapse(G g, List<String> fixes) {
        boolean changed = false;
        for (String id : new ArrayList<>(g.nodes.keySet())) {
            FlowNode x = g.nodes.get(id);
            boolean few = switch (x.kind) {
                case "DECISION", "FORK" -> g.out(id).size() < 2;
                case "JOIN" -> g.in(id).size() < 2 || g.out(id).isEmpty();
                default -> false;
            };
            if (!few) continue;
            List<String> before = g.in(id).stream().map(e -> e.from).toList();
            List<String> after = g.out(id).stream().map(e -> e.to).toList();
            g.remove(id);
            for (String b : before) for (String a : after) if (!b.equals(a)) g.add(b, a, null);
            fixes.add(id + " had too few ways in or out, removed");
            changed = true;
        }
        return changed;
    }

    /** Lanes in the order people first act; diamonds and bars go in the lane of what comes before them. */
    private static void lanes(FlowChart c, G g, List<String> order, Map<String, String[]> laneOf) {
        Map<String, FlowLane> byName = new LinkedHashMap<>();
        for (String id : order) {
            FlowNode a = g.nodes.get(id);
            String[] nk = laneOf.get(id);
            FlowLane lane = byName.get(nk[0]);
            if (lane == null) {
                lane = new FlowLane();
                lane.id = "L" + (byName.size() + 1);
                lane.name = nk[0];
                lane.kind = nk.length > 1 ? nk[1] : "NONE";
                byName.put(nk[0], lane);
            }
            a.lane = lane.id;
        }
        c.lanes.addAll(byName.values());
        String firstLane = c.lanes.isEmpty() ? null : c.lanes.get(0).id;
        for (int round = 0; round < g.nodes.size(); round++) {
            boolean changed = false;
            for (FlowNode x : g.nodes.values()) {
                if (x.lane != null || "END".equals(x.kind)) continue;
                String lane = null;
                if ("START".equals(x.kind)) {
                    for (FlowEdge e : g.out(x.id)) if (g.nodes.get(e.to).lane != null) lane = g.nodes.get(e.to).lane;
                } else {
                    for (FlowEdge e : g.in(x.id))
                        if (lane == null && g.nodes.get(e.from).lane != null && !"START".equals(g.nodes.get(e.from).kind))
                            lane = g.nodes.get(e.from).lane;
                }
                if (lane != null) {
                    x.lane = lane;
                    changed = true;
                }
            }
            if (!changed) break;
        }
        for (FlowNode x : g.nodes.values()) if (x.lane == null && !"END".equals(x.kind)) x.lane = firstLane;
    }

    // =====================================================================
    // what people decide
    // =====================================================================

    /** Answers question i with option k: the path from that event now goes there. */
    public static String answer(FlowChart c, int i, int k, String who) {
        FlowQuestion q = c.questions.get(i);
        String to = q.options.get(k);
        q.answer = to;
        q.answeredBy = who;
        c.edges.removeIf(e -> e.from.equals(q.about));
        FlowEdge e = new FlowEdge();
        e.from = q.about;
        e.to = to;
        c.edges.add(e);
        return "「" + node(c, q.about).eventText + "」之後 → " + optionText(c, q, to);
    }

    /** Answers to the same question (same event, same place to go) carry over to a new draft. */
    public static int carryOver(FlowChart from, FlowChart to) {
        if (from == null) return 0;
        int carried = 0;
        for (int i = 0; i < to.questions.size(); i++) {
            FlowQuestion q = to.questions.get(i);
            if (q.answer != null) continue;
            String event = key(to, q.about);
            for (FlowQuestion old : from.questions) {
                if (old.answer == null || !Objects.equals(key(from, old.about), event)) continue;
                String target = key(from, old.answer);
                for (int k = 0; k < q.options.size(); k++) {
                    if (Objects.equals(key(to, q.options.get(k)), target)) {
                        answer(to, i, k, old.answeredBy);
                        carried++;
                        break;
                    }
                }
            }
        }
        return carried;
    }

    /** What a node stands for across drafts: its event on the board; diamonds and bars by their column. */
    private static String key(FlowChart c, String id) {
        FlowNode n = node(c, id);
        if (n == null) return "?" + id;
        return n.eventId != null ? n.eventId : n.id;
    }

    public static boolean pending(FlowChart c) {
        return c.questions.stream().anyMatch(q -> q.answer == null);
    }

    /** The newest drawn diagram, else the newest proposal (skipped and replaced ones never). */
    public static FlowChart latest(List<FlowChart> flows) {
        FlowChart drawn = null, proposed = null;
        for (FlowChart c : flows) {
            if ("DRAWN".equals(c.status)) drawn = c;
            if ("PROPOSED".equals(c.status)) proposed = c;
        }
        return drawn != null ? drawn : proposed;
    }

    // =====================================================================
    // order and text
    // =====================================================================

    /** Column of every node left to right (longest path from the start, loops back not counted). */
    public record Ranks(Map<String, Integer> rank, Set<String> back) {
        boolean isBack(FlowEdge e) {
            return back.contains(e.from + ">" + e.to);
        }
    }

    public static Ranks ranks(FlowChart c) {
        Map<String, List<FlowEdge>> outs = new HashMap<>();
        for (FlowEdge e : c.edges) outs.computeIfAbsent(e.from, k -> new ArrayList<>()).add(e);
        Set<String> back = new HashSet<>(), done = new HashSet<>(), onStack = new HashSet<>();
        Deque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{"start", 0});
        onStack.add("start");
        while (!stack.isEmpty()) {
            Object[] top = stack.peek();
            String id = (String) top[0];
            int i = (int) top[1];
            List<FlowEdge> es = outs.getOrDefault(id, List.of());
            if (i < es.size()) {
                top[1] = i + 1;
                String to = es.get(i).to;
                if (onStack.contains(to)) back.add(id + ">" + to);
                else if (!done.contains(to)) {
                    stack.push(new Object[]{to, 0});
                    onStack.add(to);
                }
            } else {
                stack.pop();
                onStack.remove(id);
                done.add(id);
            }
        }
        Map<String, Integer> rank = new HashMap<>(), indeg = new HashMap<>();
        for (FlowNode n : c.nodes) indeg.put(n.id, 0);
        for (FlowEdge e : c.edges) if (!back.contains(e.from + ">" + e.to)) indeg.merge(e.to, 1, Integer::sum);
        Deque<String> queue = new ArrayDeque<>();
        for (FlowNode n : c.nodes)
            if (indeg.get(n.id) == 0) {
                queue.add(n.id);
                rank.put(n.id, 0);
            }
        while (!queue.isEmpty()) {
            String id = queue.poll();
            for (FlowEdge e : outs.getOrDefault(id, List.of())) {
                if (back.contains(e.from + ">" + e.to)) continue;
                rank.merge(e.to, rank.get(id) + 1, Math::max);
                if (indeg.merge(e.to, -1, Integer::sum) == 0) queue.add(e.to);
            }
        }
        for (FlowNode n : c.nodes) rank.putIfAbsent(n.id, 0);
        return new Ranks(rank, back);
    }

    /** Nodes in reading order: by column, then lane, then as drafted. */
    static List<FlowNode> reading(FlowChart c, Ranks r) {
        Map<String, Integer> laneIndex = new HashMap<>();
        for (int i = 0; i < c.lanes.size(); i++) laneIndex.put(c.lanes.get(i).id, i);
        List<FlowNode> out = new ArrayList<>(c.nodes);
        Map<String, Integer> pos = new HashMap<>();
        for (int i = 0; i < c.nodes.size(); i++) pos.put(c.nodes.get(i).id, i);
        out.sort(Comparator.comparingInt((FlowNode n) -> r.rank().get(n.id))
                .thenComparingInt(n -> laneIndex.getOrDefault(n.lane, 99)).thenComparingInt(n -> pos.get(n.id)));
        return out;
    }

    private static final String NUMBERS = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳";

    static Map<String, String> numbers(FlowChart c, Ranks r) {
        Map<String, String> out = new HashMap<>();
        int n = 0;
        for (FlowNode x : reading(c, r))
            if ("ACTION".equals(x.kind)) {
                n++;
                out.put(x.id, n <= NUMBERS.length() ? String.valueOf(NUMBERS.charAt(n - 1)) : "(" + n + ")");
            }
        return out;
    }

    /** The draft as people read it in Discord. */
    public static String text(FlowChart c) {
        Ranks r = ranks(c);
        Map<String, String> num = numbers(c, r);
        Map<String, String> laneName = new HashMap<>();
        c.lanes.forEach(l -> laneName.put(l.id, l.name));
        StringBuilder sb = new StringBuilder("**流程圖草稿：" + c.name + "**（UML 活動圖）\n");
        if (!c.byLlm) sb.append("（這次 LLM 沒有給出可用的結果，路徑只照事件牆的欄位排。）\n");
        sb.append("橫條（誰在做）：").append(String.join("｜", c.lanes.stream().map(l -> l.name).toList())).append("\n");
        if (c.roles != null)
            sb.append("（主持人說這個流程有 ").append(c.roles).append(" 個人參與，角色和誰做哪一步由 AI 分配，白板上寫的「誰」只當參考。")
                    .append("要改人數打 /storming uml roles:人數，roles:0 改回照白板寫的。）\n");
        List<FlowNode> read = reading(c, r);
        for (int i = 0; i < read.size(); i++) {
            FlowNode x = read.get(i);
            String next = i + 1 < read.size() ? read.get(i + 1).id : null;
            switch (x.kind) {
                case "ACTION" -> {
                    sb.append(num.get(x.id)).append(" 〔").append(laneName.getOrDefault(x.lane, "")).append("〕");
                    if (x.commandId != null) sb.append(x.text).append(" → ").append(x.eventText);
                    else sb.append(x.eventText).append("（還沒有指令）");
                    if (x.policy != null) sb.append("（自動：").append(x.policy).append("）");
                    List<FlowEdge> outs = out(c, x.id);
                    if (outs.size() == 1 && !outs.get(0).to.equals(next)) sb.append(" → ").append(target(c, outs.get(0), r, num));
                    sb.append("\n");
                    for (String note : x.notes) sb.append("　　").append(note).append("\n");
                }
                case "DECISION" -> {
                    sb.append("◇ ").append(x.text).append("\n　");
                    List<String> ways = new ArrayList<>();
                    for (FlowEdge e : out(c, x.id)) ways.add("［" + e.guard + "］→ " + target(c, e, r, num));
                    sb.append(String.join("　", ways)).append("\n");
                }
                case "FORK" -> sb.append("▮ 同時進行：").append(String.join("、",
                        out(c, x.id).stream().map(e -> target(c, e, r, num)).toList())).append("\n");
                case "JOIN" -> sb.append("▮ 都完成後 → ").append(String.join("、",
                        out(c, x.id).stream().map(e -> target(c, e, r, num)).toList())).append("\n");
                default -> {
                }
            }
        }
        if (!c.warnings.isEmpty()) {
            sb.append("\n想一想：\n");
            c.warnings.forEach(w -> sb.append("- ").append(w).append("\n"));
        }
        List<FlowQuestion> open = c.questions.stream().filter(q -> q.answer == null).toList();
        if (!open.isEmpty()) {
            sb.append("\n❓ 待確認（照下面按鈕的順序，大家都可以按）：\n");
            int k = 0;
            for (FlowQuestion q : c.questions) {
                k++;
                if (q.answer != null) continue;
                FlowEdge now = out(c, q.about).stream().findFirst().orElse(null);
                sb.append(k).append(". ").append(q.text)
                        .append(now == null ? "" : "（圖上先畫成：" + optionText(c, q, now.to) + "）").append("\n");
            }
        }
        sb.append("\n主持人按［畫到白板］會開一個「").append(FRAME_PREFIX).append(c.name).append("」白板框來畫；")
                .append("順序照事件牆由左到右，要改順序請先用 /storming timeline arrange 重排，再用 /storming uml 重新起草。");
        return sb.toString();
    }

    private static String target(FlowChart c, FlowEdge e, Ranks r, Map<String, String> num) {
        FlowNode t = node(c, e.to);
        return switch (t.kind) {
            case "END" -> "◎ 結束";
            case "ACTION" -> (r.isBack(e) ? "回到 " : "") + num.get(t.id);
            case "DECISION" -> "◇ " + t.text;
            case "FORK" -> "▮ 同時進行";
            case "JOIN" -> "▮ 匯合";
            default -> t.id;
        };
    }

    /** Words on a button and in a reply for one place a path can go. */
    static String optionText(FlowChart c, FlowQuestion q, String to) {
        if ("end".equals(to)) return "流程結束";
        FlowNode t = node(c, to), about = node(c, q.about);
        if ("DECISION".equals(t.kind)) return "往下到「" + oneLine(t.text, 12) + "」";
        if ("FORK".equals(t.kind)) return "往下到同時進行的那一段";
        return (t.column < about.column ? "回到「" : "接到「") + oneLine(t.text, 12) + "」";
    }

    /**
     * Rows of buttons: one row per open question (st:{session}:fl:{flow}:q:{i}:{k}), then draw or skip.
     * Discord allows five rows, so at most four questions.
     */
    public static List<ActionRow> rows(Session s, FlowChart c) {
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < c.questions.size() && rows.size() < MAX_QUESTIONS; i++) {
            FlowQuestion q = c.questions.get(i);
            if (q.answer != null) continue;
            List<Button> bs = new ArrayList<>();
            for (int k = 0; k < q.options.size() && k < 4; k++)
                bs.add(Button.secondary(StormIds.button(s, "fl", c.id, "q", String.valueOf(i), String.valueOf(k)),
                        (i + 1) + ". " + StormKit.truncate(optionText(c, q, q.options.get(k)), 70)));
            rows.add(ActionRow.of(bs));
        }
        rows.add(ActionRow.of(Button.primary(StormIds.button(s, "fl", c.id, "apply"), "畫到白板"),
                Button.secondary(StormIds.button(s, "fl", c.id, "skip"), "先不畫")));
        return rows;
    }

    // =====================================================================
    // layout on the board
    // =====================================================================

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
        Ranks r = ranks(c);
        Map<String, Integer> laneIndex = new HashMap<>();
        for (int i = 0; i < c.lanes.size(); i++) laneIndex.put(c.lanes.get(i).id, i);
        // ends: one per node that ends, in its lane, one column later
        // before: the node the arrow into it comes from (in the same lane it keeps that node's row)
        record Place(String key, FlowNode node, int lane, int rank, String before) {
        }
        Map<String, String> firstIn = new HashMap<>();
        for (FlowEdge e : c.edges) if (!r.isBack(e)) firstIn.putIfAbsent(e.to, e.from);
        List<Place> places = new ArrayList<>();
        for (FlowNode n : reading(c, r)) {
            if ("END".equals(n.kind)) continue;
            places.add(new Place(n.id, n, laneIndex.getOrDefault(n.lane, 0), r.rank().get(n.id), firstIn.get(n.id)));
        }
        for (FlowEdge e : c.edges)
            if ("end".equals(e.to)) {
                FlowNode before = node(c, e.from);
                places.add(new Place("end:" + e.from, node(c, "end"), laneIndex.getOrDefault(before.lane, 0), r.rank().get(e.from) + 1, e.from));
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
                case "DECISION" -> boxes.add(new Box("node", p.key(), "rhombus", oneLine(n.text, 30), false, "#ffffff", "#374151", 14, cx, cy, DIAMOND, DIAMOND));
                case "FORK", "JOIN" -> boxes.add(new Box("node", p.key(), "rectangle", "", false, "#111827", "#111827", 14, cx, cy, BAR_W, BAR_H));
                default -> {
                    boolean cmd = n.commandId != null;
                    String text = cmd ? oneLine(n.text, 28) + "\n→ " + oneLine(n.eventText, 28) : oneLine(n.eventText, 28);
                    if (n.policy != null) text += "\n（自動：" + oneLine(n.policy, 20) + "）";
                    boxes.add(new Box("node", p.key(), "round_rectangle", text, cmd, cmd ? "#dbeafe" : "#ffedd5",
                            cmd ? "#2563eb" : "#ea580c", 16, cx, cy, NODE_W, NODE_H));
                    if (!n.notes.isEmpty()) {
                        boolean hot = n.notes.stream().anyMatch(x -> x.startsWith("⚠"));
                        String text2 = String.join("\n", n.notes.stream().limit(3).map(x -> oneLine(x, 30)).toList());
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

    // =====================================================================
    // Mermaid copy
    // =====================================================================

    /** The diagram as a Mermaid flowchart (lanes as subgraphs), for the Markdown export. */
    public static String mermaid(FlowChart c) {
        StringBuilder sb = new StringBuilder("flowchart LR\n");
        Map<String, List<FlowNode>> byLane = new LinkedHashMap<>();
        c.lanes.forEach(l -> byLane.put(l.id, new ArrayList<>()));
        for (FlowNode n : c.nodes) if (!"END".equals(n.kind)) byLane.computeIfAbsent(n.lane, k -> new ArrayList<>()).add(n);
        Map<String, String> laneName = new HashMap<>();
        c.lanes.forEach(l -> laneName.put(l.id, l.name));
        Map<String, String> endLane = new HashMap<>();
        for (FlowEdge e : c.edges) if ("end".equals(e.to)) endLane.put("fin_" + e.from, node(c, e.from).lane);
        for (Map.Entry<String, List<FlowNode>> e : byLane.entrySet()) {
            sb.append("  subgraph ").append(e.getKey()).append("[\"").append(esc(laneName.getOrDefault(e.getKey(), ""))).append("\"]\n");
            for (FlowNode n : e.getValue()) sb.append("    ").append(mermaidNode(n)).append("\n");
            endLane.forEach((id, lane) -> {
                if (lane != null && lane.equals(e.getKey())) sb.append("    ").append(id).append("(((\"結束\")))\n");
            });
            sb.append("  end\n");
        }
        for (FlowEdge e : c.edges) {
            String to = "end".equals(e.to) ? "fin_" + e.from : mid(e.to);
            sb.append("  ").append(mid(e.from)).append(" -->")
                    .append(e.guard == null || e.guard.isBlank() ? " " : "|\"" + esc(e.guard) + "\"| ").append(to).append("\n");
        }
        return sb.toString();
    }

    private static String mermaidNode(FlowNode n) {
        String id = mid(n.id);
        return switch (n.kind) {
            case "START" -> id + "((\"開始\"))";
            case "DECISION" -> id + "{\"" + esc(n.text) + "\"}";
            case "FORK" -> id + "{{\"同時進行\"}}";
            case "JOIN" -> id + "{{\"都完成後\"}}";
            default -> id + "[\"" + esc(n.commandId != null ? n.text + "<br/>→ " + n.eventText : n.eventText)
                    + (n.policy != null ? "<br/>（自動：" + esc(n.policy) + "）" : "") + "\"]";
        };
    }

    /** "end" is a Mermaid keyword; node ids get a prefix. */
    private static String mid(String id) {
        return "n_" + id;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\"", "#quot;").replace("\n", " ");
    }

    /** The Markdown file attached when a diagram is drawn, and the section in the version export. */
    public static String markdown(FlowChart c) {
        return markdown(c, "流程圖：" + c.name);
    }

    public static String markdown(FlowChart c, String heading) {
        StringBuilder sb = new StringBuilder("## " + heading + "\n\n");
        sb.append("UML 活動圖風格：橫條是誰在做，◇ 是分岔（箭頭上寫條件），▮ 是同時進行。\n\n");
        sb.append("```mermaid\n").append(mermaid(c)).append("```\n");
        List<FlowQuestion> open = c.questions.stream().filter(q -> q.answer == null).toList();
        if (!open.isEmpty()) {
            sb.append("\n還沒確認的路徑：\n");
            for (FlowQuestion q : open) {
                FlowEdge now = out(c, q.about).stream().findFirst().orElse(null);
                sb.append("- ").append(q.text).append(now == null ? "" : "（先畫成：" + optionText(c, q, now.to) + "）").append("\n");
            }
        }
        if (!c.warnings.isEmpty()) {
            sb.append("\n想一想：\n");
            c.warnings.forEach(w -> sb.append("- ").append(w).append("\n"));
        }
        return sb.toString();
    }

    // =====================================================================
    // helpers
    // =====================================================================

    /** The nodes and arrows while they are being built. */
    private static final class G {
        final FlowChart c;
        final Map<String, FlowNode> nodes = new LinkedHashMap<>();

        G(FlowChart c) {
            this.c = c;
        }

        FlowNode node(String id, String kind, String text) {
            FlowNode n = new FlowNode();
            n.id = id;
            n.kind = kind;
            n.text = text;
            nodes.put(id, n);
            c.nodes.add(n);
            return n;
        }

        boolean add(String from, String to, String guard) {
            for (FlowEdge e : c.edges) if (e.from.equals(from) && e.to.equals(to)) return false;
            FlowEdge e = new FlowEdge();
            e.from = from;
            e.to = to;
            e.guard = guard;
            c.edges.add(e);
            return true;
        }

        List<FlowEdge> out(String id) {
            return c.edges.stream().filter(e -> e.from.equals(id)).toList();
        }

        List<FlowEdge> in(String id) {
            return c.edges.stream().filter(e -> e.to.equals(id)).toList();
        }

        void remove(String id) {
            c.edges.removeIf(e -> e.from.equals(id) || e.to.equals(id));
            nodes.remove(id);
            c.nodes.removeIf(n -> n.id.equals(id));
        }

        /** Nodes reachable from id, following arrows forward or backward. */
        Set<String> reach(String id, boolean forward) {
            Set<String> seen = new HashSet<>(List.of(id));
            Deque<String> todo = new ArrayDeque<>(List.of(id));
            while (!todo.isEmpty()) {
                String x = todo.poll();
                for (FlowEdge e : c.edges) {
                    String next = forward ? (e.from.equals(x) ? e.to : null) : (e.to.equals(x) ? e.from : null);
                    if (next != null && seen.add(next)) todo.add(next);
                }
            }
            return seen;
        }
    }

    static FlowNode node(FlowChart c, String id) {
        for (FlowNode n : c.nodes) if (n.id.equals(id)) return n;
        return null;
    }

    static List<FlowEdge> out(FlowChart c, String id) {
        return c.edges.stream().filter(e -> e.from.equals(id)).toList();
    }

    private static String label(FlowNode n) {
        if (n == null) return "";
        return switch (n.kind) {
            case "END" -> "結束";
            case "ACTION" -> n.eventText;
            default -> n.text;
        };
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

    private static String clean(String s) {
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

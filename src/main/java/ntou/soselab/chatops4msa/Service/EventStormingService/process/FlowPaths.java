package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PhaseChecks;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;

/**
 * The paths of the diagram. The columns stay in the order people put them on the timeline and the arrows are
 * made here, not by the LLM: it (or, without it, the branch words) only says how each column of stacked events
 * goes on, the condition on each way out of a diamond, and where an event leads when it is not simply the next
 * column. Checked here: every event is on a path from the start, every path ends, a diamond has a condition on
 * each way out; where a path goes is asked instead of guessed. Also people's answers to those questions.
 */
public final class FlowPaths {

    private FlowPaths() {
    }

    public static final int MAX_QUESTIONS = 4;

    /** The diagram and what was fixed in the LLM's answer (for the call log). */
    public record Built(FlowChart chart, List<String> fixes) {
    }

    /** For the call log: what build fixes in the output, or null when there is nothing usable in it. */
    public static String check(FlowWall.Wall w, JSONObject out) {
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
    public static Built build(FlowWall.Wall w, JSONObject out, String name) {
        return build(w, out, name, null);
    }

    /** roles: null keeps the lanes written on the board. */
    public static Built build(FlowWall.Wall w, JSONObject out, String name, FlowRoles.Roles roles) {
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
            for (FlowWall.Step st : w.columns().get(col)) {
                n++;
                String id = "e" + n;
                FlowNode a = g.node(id, "ACTION", st.command() != null ? Texts.oneLine(st.command().text) : Texts.oneLine(st.event().text));
                a.column = col + 1;
                a.eventId = st.event().id;
                a.eventText = Texts.oneLine(st.event().text);
                a.commandId = st.command() == null ? null : st.command().id;
                a.policy = st.policy() == null ? null : Texts.oneLine(st.policy().text);
                a.byPosition = st.byPosition();
                for (Sticky note : st.notes())
                    a.notes.add((note.type == StickyType.HOTSPOT ? "⚠ " : "看：") + Texts.oneLine(note.text));
                String role = roles == null ? null : roles.roleOf().get(id);
                laneOf.put(id, role != null ? new String[]{role, "ACTOR"} : new String[]{FlowWall.laneName(st), FlowWall.laneKind(st)});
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
            if (!PhaseChecks.branch(text) || !"choice,single".contains(p.kind[colOf.get(id)])) continue;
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
            q.text = q.text == null || q.text.isBlank() ? "「" + about.eventText + "」之後接到哪裡？" : Texts.oneLine(q.text, 60);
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
            boolean branchy = ids.stream().anyMatch(id -> PhaseChecks.branch(g.nodes.get(id).eventText));
            String kind = ids.size() == 1 ? "single" : branchy ? "choice" : "parallel";
            JSONObject o = byColumn.get(col);
            if (o != null && ids.size() > 1) {
                String k = o.optString("kind").trim();
                if (!KINDS.contains(k)) fixes.add("column " + (col + 1) + ": unknown kind " + k);
                else if (!"choice".equals(k) && branchy) fixes.add("column " + (col + 1) + ": " + k + " but has branch events, made it a choice");
                else kind = k;
                p.question[col] = Texts.oneLine(o.optString("question"), 30);
            }
            p.kind[col] = kind;
            if (p.question[col] == null || p.question[col].isBlank()) p.question[col] = "接下來是哪一種？";
            for (String id : ids) {
                JSONObject e = byEvent.get(id);
                String guard = e == null ? "" : Texts.oneLine(e.optString("guard"), 16);
                p.guard.put(id, guard.isBlank() ? Texts.oneLine(g.nodes.get(id).eventText, 16) : guard);
                String then = e == null ? "" : e.optString("then").trim();
                if (then.isEmpty()) {
                    // without a word from the LLM: a branch ends the flow (and is asked), the rest go on
                    then = "choice".equals(kind) && PhaseChecks.branch(g.nodes.get(id).eventText) ? "end" : "next";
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
                String keep = ids.stream().filter(id -> !PhaseChecks.branch(g.nodes.get(id).eventText)).findFirst().orElse(ids.get(0));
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
                        if (e.guard == null || e.guard.isBlank()) e.guard = Texts.oneLine(label(g.nodes.get(e.to)), 16);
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
        return "「" + node(c, q.about).eventText + "」之後 → " + FlowText.optionText(c, q, to);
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
}

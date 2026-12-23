package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONObject;
import java.util.*;

/**
 * The paths of the diagram: {@link FlowPlan} says what is on the main line and which ways leave it, and here it
 * becomes nodes and arrows. The main line keeps the order people put on the timeline; a diamond stands where ways
 * leave it, bars around what happens at the same time. Where a way leads is asked when nobody said it. Also
 * people's answers to those questions.
 */
public final class FlowPaths {

    private FlowPaths() {
    }

    public static final int MAX_QUESTIONS = 4;

    /** Main-line steps in one part of the drawing when the board has no phase titles; more make it hard to read. */
    static final int PART = 10;

    /** The diagram and what was fixed in the LLM's answer (for the call log). */
    public record Built(FlowChart chart, List<String> fixes) {
    }

    /** For the call log: what build fixes in the output, or null when there is nothing usable in it. */
    public static String check(FlowWall.Wall w, JSONObject out, boolean scoped) {
        if (!FlowPlan.usable(out)) return null;
        Built b = build(w, out, scoped, "", null);
        return b.chart().nodes.stream().filter(n -> "ACTION".equals(n.kind)).count() + " steps, " + b.chart().questions.size() + " questions"
                + (b.fixes().isEmpty() ? "" : "; fixed: " + String.join("; ", new LinkedHashSet<>(b.fixes())));
    }

    /** From the LLM's answer (null: the branch words decide), with the lanes written on the board. */
    public static Built build(FlowWall.Wall w, JSONObject out, String name) {
        return build(w, out, false, name, null);
    }

    /** scoped: only the range people confirmed. roles: null keeps the lanes written on the board. */
    public static Built build(FlowWall.Wall w, JSONObject out, boolean scoped, String name, FlowRoles.Roles roles) {
        return build(w, FlowPlan.of(w, out, scoped), name, roles);
    }

    static Built build(FlowWall.Wall w, FlowPlan p, String name, FlowRoles.Roles roles) {
        FlowChart c = new FlowChart();
        if (roles != null) c.roles = roles.asked();
        c.name = name;
        c.byLlm = p.byLlm;
        c.warnings.addAll(w.warnings());
        c.warnings.addAll(p.notes);
        new Wiring(c, w, p, roles).run();
        return new Built(c, p.fixes);
    }

    /** Turns the plan into the chart's nodes, arrows, lanes, parts and questions. */
    private static final class Wiring {
        private final FlowChart c;
        private final FlowWall.Wall w;
        private final FlowPlan p;
        private final FlowRoles.Roles roles;
        private final Map<String, FlowNode> nodes = new LinkedHashMap<>();
        /** The first node of each main-line step: the event, or the bar before several. */
        private final List<String> entry = new ArrayList<>();

        Wiring(FlowChart c, FlowWall.Wall w, FlowPlan p, FlowRoles.Roles roles) {
            this.c = c;
            this.w = w;
            this.p = p;
            this.roles = roles;
        }

        void run() {
            int[] part = parts();
            node("start", "START", "開始", 0, 0);
            for (int i = 0; i < p.main.size(); i++) {
                FlowPlan.Unit u = p.main.get(i);
                entry.add(u.ids().size() > 1 ? "f_" + u.last() : u.last());
            }
            // the main line, with a diamond where ways leave it
            String from = branch(-1, "start", 0);
            for (int i = 0; i < p.main.size(); i++) {
                FlowPlan.Unit u = p.main.get(i);
                edge(from, entry.get(i), goOn(i - 1));
                for (String id : u.ids()) event(id, part[i], false);
                String last = u.last();
                if (u.ids().size() > 1) {
                    node(entry.get(i), "FORK", "", u.column() + 1, part[i]);
                    last = node("j_" + u.last(), "JOIN", "", u.column() + 1, part[i]).id;
                    for (String id : u.ids()) {
                        edge(entry.get(i), id, null);
                        edge(id, last, null);
                    }
                }
                from = branch(i, last, part[i]);
            }
            edge(from, "end", goOn(p.main.size() - 1));
            node("end", "END", "結束", Integer.MAX_VALUE, 0);
            // the ways, now that every node they may lead to is there
            p.forks.forEach((after, fork) -> fork.ways.forEach(way -> way(after, way, after < 0 ? 0 : part[after])));
            lanes();
            questions();
        }

        /** Which part of the drawing each main-line step goes in: its phase on the board, else even parts when there are many. */
        private int[] parts() {
            int n = p.main.size();
            int[] part = new int[n];
            Map<Integer, Integer> number = new TreeMap<>();   // phase on the board → part, without phases nothing is left of
            for (int i = 0; i < n; i++) {
                int column = p.main.get(i).column();
                for (int k = 0; k < w.phases().size(); k++)
                    if (w.phases().get(k).first() <= column && column <= w.phases().get(k).last()) {
                        part[i] = number.computeIfAbsent(k, x -> number.size());
                    }
            }
            number.keySet().forEach(k -> c.phases.add(w.phases().get(k).name()));
            if (!c.phases.isEmpty() || n <= PART + PART / 2) return part;
            int count = (n + PART - 1) / PART;
            for (int i = 0; i < n; i++) part[i] = i * count / n;
            for (int k = 1; k <= count; k++) c.phases.add("第 " + k + " 段");
            return part;
        }

        /** The diamond after main-line step i, when ways leave there; returns where the main line goes on from. */
        private String branch(int i, String last, int part) {
            FlowPlan.Fork f = p.forks.get(i);
            if (f == null) return last;
            String at = i < 0 ? "start" : p.main.get(i).last();
            String d = node("d_" + at, "DECISION", f.question, i < 0 ? 0 : p.main.get(i).column() + 1, part).id;
            edge(last, d, null);
            return d;
        }

        private String goOn(int i) {
            FlowPlan.Fork f = p.forks.get(i);
            return f == null ? null : f.goOn;
        }

        private void way(int after, FlowPlan.Way way, int part) {
            String from = "d_" + (after < 0 ? "start" : p.main.get(after).last()), guard = way.when;
            for (String id : way.steps) {
                event(id, part, true);
                edge(from, id, guard);
                from = id;
                guard = null;
            }
            edge(from, target(after, way.then), null);
        }

        /** The node "next", "end" or an event of the main line stands for, seen from the ways after step i. */
        private String target(int i, String then) {
            if ("next".equals(then)) return i + 1 < entry.size() ? entry.get(i + 1) : "end";
            int unit = p.unitOf(then);
            return unit < 0 ? "end" : entry.get(unit);
        }

        private void event(String id, int part, boolean side) {
            FlowWall.Step st = p.step(id);
            FlowNode a = node(id, "ACTION", Texts.oneLine(st.command() != null ? st.command().text : st.event().text), p.column(id) + 1, part);
            a.side = side;
            a.eventId = st.event().id;
            a.eventText = Texts.oneLine(st.event().text);
            a.commandId = st.command() == null ? null : st.command().id;
            a.policy = st.policy() == null ? null : Texts.oneLine(st.policy().text);
            a.byPosition = st.byPosition();
            for (Sticky note : st.notes())
                a.notes.add((note.type == StickyType.HOTSPOT ? "⚠ " : "看：") + Texts.oneLine(note.text));
        }

        private FlowNode node(String id, String kind, String text, int column, int part) {
            FlowNode n = new FlowNode();
            n.id = id;
            n.kind = kind;
            n.text = text;
            n.column = column;
            n.phase = part;
            nodes.put(id, n);
            c.nodes.add(n);
            return n;
        }

        private void edge(String from, String to, String guard) {
            FlowEdge e = new FlowEdge();
            e.from = from;
            e.to = to;
            e.guard = guard;
            c.edges.add(e);
        }

        /** Lanes in the order people first act; the start, diamonds and bars go in the lane of what is next to them. */
        private void lanes() {
            Map<String, FlowLane> byName = new LinkedHashMap<>();
            for (FlowWall.Step st : p.steps()) {
                String role = roles == null ? null : roles.roleOf().get(st.id());
                String name = role != null ? role : FlowWall.laneName(st);
                nodes.get(st.id()).lane = byName.computeIfAbsent(name, x -> {
                    FlowLane lane = new FlowLane();
                    lane.id = "L" + (byName.size() + 1);
                    lane.name = x;
                    lane.kind = role != null ? "ACTOR" : FlowWall.laneKind(st);
                    return lane;
                }).id;
            }
            c.lanes.addAll(byName.values());
            String first = nodes.get(p.main.get(0).ids().get(0)).lane;
            for (int i = 0; i < p.main.size(); i++) {
                String own = nodes.get(p.main.get(i).ids().get(0)).lane, id = p.main.get(i).last();
                for (String x : List.of("f_" + id, "j_" + id, "d_" + id)) if (nodes.containsKey(x)) nodes.get(x).lane = own;
            }
            for (String x : List.of("start", "d_start")) if (nodes.containsKey(x)) nodes.get(x).lane = first;
        }

        /** What the LLM was not sure of, then the ways nobody said the end of. */
        private void questions() {
            List<FlowQuestion> asked = new ArrayList<>();
            for (FlowPlan.Doubt d : p.doubts) if (!surelyEnds(d.way())) asked.add(question(d.way().last(), d.question(), d.options()));
            p.forks.values().forEach(f -> f.ways.forEach(way -> {
                boolean follows = way.steps.size() > 1;   // the LLM found what happens next
                if (!surelyEnds(way) && (way.guessed || !follows && FlowPlan.exception(nodes.get(way.last()).eventText)))
                    asked.add(question(way.last(), "", List.of()));
            }));
            Set<String> seen = new HashSet<>();
            for (FlowQuestion q : asked) {
                if (c.questions.size() >= MAX_QUESTIONS || !seen.add(q.about) || q.options.size() < 2) continue;
                c.questions.add(q);
            }
        }

        /** It ends, and by its nature: nothing to ask. */
        private boolean surelyEnds(FlowPlan.Way way) {
            return "end".equals(way.then) && way.steps.stream().anyMatch(id -> FlowPlan.ENDING.stream().anyMatch(nodes.get(id).eventText::contains));
        }

        /** The first option is how it is drawn now. */
        private FlowQuestion question(String about, String text, List<String> options) {
            int after = p.forks.entrySet().stream().filter(f -> f.getValue().ways.stream().anyMatch(x -> x.last().equals(about)))
                    .map(Map.Entry::getKey).findFirst().orElse(-1);
            FlowQuestion q = new FlowQuestion();
            q.about = about;
            q.text = text.isBlank() ? "「" + nodes.get(about).eventText + "」之後接到哪裡？" : Texts.oneLine(text, 60);
            List<String> to = new ArrayList<>(List.of(out(c, about).get(0).to));
            for (String o : options) {
                String id = "end".equals(o) || "next".equals(o) ? o : p.resolve(o);
                if (id != null && (!"end".equals(id) && !"next".equals(id) && p.unitOf(id) < 0)) continue;
                if (id != null) to.add(target(after, id));
            }
            // always at least: it ends, the step before is done again, the main line goes on
            to.add("end");
            if (after >= 0) to.add(entry.get(after));
            to.add(target(after, "next"));
            q.options = to.stream().distinct().limit(3).toList();
            return q;
        }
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

    static FlowNode node(FlowChart c, String id) {
        for (FlowNode n : c.nodes) if (n.id.equals(id)) return n;
        return null;
    }

    static List<FlowEdge> out(FlowChart c, String id) {
        return c.edges.stream().filter(e -> e.from.equals(id)).toList();
    }
}

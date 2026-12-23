package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * Bounded contexts from the accepted Aggregates: how the Aggregates lead into each other on the board, what the
 * AI is shown, its answer checked, and the texts. No Discord, no Miro.
 */
public final class ContextPlan {

    static final int MAX_NAME = 12, MAX_WHY = 60;

    private ContextPlan() {
    }

    /**
     * An event of one Aggregate that makes another Aggregate's command run: event → Policy → command on the board
     * (policy is null when the event is linked to the command itself).
     */
    public record Flow(String from, String to, String event, String policy, String command) {
    }

    /** aliasOf: Aggregate name → a1..; nameOf the other way. */
    public record Input(List<String> names, Map<String, String> aliasOf, Map<String, String> nameOf, List<Flow> flows,
                        String aggregatesJson, String flowsJson) {
    }

    public record Context(String name, List<String> aggregates, String why) {
    }

    /** The contexts in the AI's order; left: Aggregates the AI did not place, each made a context of its own. */
    public record Draft(List<Context> contexts, List<String> left, List<String> fixes) {

        public String toJson() {
            JSONArray arr = new JSONArray();
            for (Context c : contexts)
                arr.put(new JSONObject().put("name", c.name()).put("aggregates", new JSONArray(c.aggregates())).put("why", c.why()));
            return new JSONObject().put("contexts", arr).put("left", new JSONArray(left)).toString();
        }

        public static Draft fromJson(String json) {
            JSONObject o = new JSONObject(json);
            List<Context> out = new ArrayList<>();
            JSONArray arr = o.optJSONArray("contexts");
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.getJSONObject(i);
                List<String> names = new ArrayList<>();
                JSONArray a = c.optJSONArray("aggregates");
                if (a != null) for (int k = 0; k < a.length(); k++) names.add(a.getString(k));
                out.add(new Context(c.optString("name"), names, c.optString("why")));
            }
            List<String> left = new ArrayList<>();
            JSONArray l = o.optJSONArray("left");
            if (l != null) for (int i = 0; i < l.length(); i++) left.add(l.getString(i));
            return new Draft(out, left, List.of());
        }

        public Map<String, String> contextOf() {
            Map<String, String> out = new HashMap<>();
            for (Context c : contexts) c.aggregates().forEach(a -> out.put(a, c.name()));
            return out;
        }
    }

    /**
     * How the accepted Aggregates lead into each other. A command belongs to the Aggregate whose events it creates
     * (as on its design canvas); a policy to the Aggregate of the command it runs, the side that reacts.
     */
    public static List<Flow> flows(List<Group> accepted, BoardSnapshot snap) {
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        Map<String, Set<String>> adj = new HashMap<>(), outOf = new HashMap<>();
        for (Link l : snap.links()) {
            adj.computeIfAbsent(l.fromId, k -> new LinkedHashSet<>()).add(l.toId);
            adj.computeIfAbsent(l.toId, k -> new LinkedHashSet<>()).add(l.fromId);
            outOf.computeIfAbsent(l.fromId, k -> new LinkedHashSet<>()).add(l.toId);
        }
        Map<String, String> eventOf = new HashMap<>(), commandOf = new HashMap<>();
        for (Group g : accepted) {
            g.stickyIds.forEach(id -> eventOf.putIfAbsent(id, g.name));
            AggregateCanvases.wall(g, snap, accepted).commands().forEach(c -> commandOf.putIfAbsent(c.id, g.name));
        }
        List<Flow> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Sticky e : StormRules.byX(snap.ofType(StickyType.EVENT))) {
            String from = eventOf.get(e.id);
            if (from == null) continue;
            for (String n : adj.getOrDefault(e.id, Set.of())) {
                Sticky x = byId.get(n);
                if (x == null) continue;
                if (x.type == StickyType.POLICY) {
                    for (String m : adj.getOrDefault(x.id, Set.of())) {
                        Sticky c = byId.get(m);
                        String to = c == null || c.type != StickyType.COMMAND ? null : commandOf.get(c.id);
                        if (to != null && !to.equals(from) && seen.add(e.id + ">" + c.id))
                            out.add(new Flow(from, to, e.text, x.text, c.text));
                    }
                } else if (x.type == StickyType.COMMAND && outOf.getOrDefault(e.id, Set.of()).contains(x.id)) {
                    // the event points at another Aggregate's command: that command runs because of it
                    String to = commandOf.get(x.id);
                    if (to != null && !to.equals(from) && seen.add(e.id + ">" + x.id)) out.add(new Flow(from, to, e.text, null, x.text));
                }
            }
        }
        return out;
    }

    public static Input input(List<Group> accepted, BoardSnapshot snap) {
        Map<String, String> aliasOf = new LinkedHashMap<>(), nameOf = new LinkedHashMap<>();
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        JSONArray aggs = new JSONArray();
        List<String> names = new ArrayList<>();
        for (Group g : accepted) {
            if (aliasOf.containsKey(g.name)) continue;
            String alias = "a" + (aliasOf.size() + 1);
            aliasOf.put(g.name, alias);
            nameOf.put(alias, g.name);
            names.add(g.name);
            AggregateCanvases.Wall w = AggregateCanvases.wall(g, snap, accepted);
            // who works with it: the people stickies around it, as on its design canvas
            List<String> people = w.context().stream().filter(x -> x.type == StickyType.ACTOR)
                    .map(x -> Texts.oneLine(x.text)).filter(x -> !x.isEmpty()).distinct().toList();
            aggs.put(new JSONObject().put("id", alias).put("name", g.name)
                    .put("events", new JSONArray(w.events().stream().map(x -> Texts.oneLine(x.text)).toList()))
                    .put("commands", new JSONArray(w.commands().stream().map(x -> Texts.oneLine(x.text)).toList()))
                    .put("people", new JSONArray(people)));
        }
        List<Flow> flows = flows(accepted, snap);
        JSONArray fl = new JSONArray();
        for (Flow f : flows) {
            JSONObject o = new JSONObject().put("from", aliasOf.get(f.from())).put("to", aliasOf.get(f.to()))
                    .put("event", f.event()).put("command", f.command());
            if (f.policy() != null) o.put("policy", f.policy());
            fl.put(o);
        }
        return new Input(names, aliasOf, nameOf, flows, aggs.toString(), fl.toString());
    }

    /** A draft as the AI is shown it again with a suggestion (aliases, not names). */
    public static String llmCurrent(Draft d, Input in) {
        JSONArray arr = new JSONArray();
        for (Context c : d.contexts()) {
            JSONArray a = new JSONArray();
            c.aggregates().stream().map(in.aliasOf()::get).filter(Objects::nonNull).forEach(a::put);
            arr.put(new JSONObject().put("name", c.name()).put("aggregates", a).put("why", c.why()));
        }
        return new JSONObject().put("contexts", arr).toString();
    }

    /**
     * The AI's answer, checked: names short and different, each Aggregate in one context; an Aggregate it left
     * out becomes a context of its own. Null when there is no usable context at all.
     */
    public static Draft read(JSONObject out, Input in) {
        JSONArray arr = out == null ? null : out.optJSONArray("contexts");
        if (arr == null) return null;
        List<Context> contexts = new ArrayList<>();
        List<String> fixes = new ArrayList<>();
        Set<String> placed = new HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            String name = Texts.oneLine(c.optString("name"));
            if (name.toLowerCase().endsWith("context")) name = name.substring(0, name.length() - 7).trim();
            if (name.isEmpty()) {
                fixes.add("context " + (i + 1) + ": no name");
                continue;
            }
            if (name.length() > MAX_NAME) {
                fixes.add(name + ": name cut");
                name = name.substring(0, MAX_NAME);
            }
            String n = name;
            if (contexts.stream().anyMatch(x -> x.name().equals(n))) {
                fixes.add(name + ": twice, merged");
            }
            List<String> mine = new ArrayList<>();
            JSONArray a = c.optJSONArray("aggregates");
            if (a != null) for (int k = 0; k < a.length(); k++) {
                String agg = in.nameOf().get(a.optString(k).trim());
                if (agg == null) fixes.add(name + ": " + a.optString(k) + " is not an Aggregate");
                else if (!placed.add(agg)) fixes.add(agg + ": in two contexts, kept the first");
                else mine.add(agg);
            }
            if (mine.isEmpty()) {
                fixes.add(name + ": no Aggregate, left out");
                continue;
            }
            String why = Texts.oneLine(c.optString("why"));
            if (why.length() > MAX_WHY) why = why.substring(0, MAX_WHY) + "…";
            Context same = contexts.stream().filter(x -> x.name().equals(n)).findFirst().orElse(null);
            if (same != null) {
                List<String> both = new ArrayList<>(same.aggregates());
                both.addAll(mine);
                contexts.set(contexts.indexOf(same), new Context(n, both, same.why()));
            } else contexts.add(new Context(name, mine, why));
        }
        if (contexts.isEmpty()) return null;
        List<String> left = new ArrayList<>();
        for (String agg : in.names())
            if (!placed.contains(agg)) {
                left.add(agg);
                String own = contexts.stream().anyMatch(x -> x.name().equals(agg)) ? agg + "（另）" : agg;
                contexts.add(new Context(own, List.of(agg), ""));
                fixes.add(agg + ": left out, its own context");
            }
        return new Draft(contexts, left, fixes);
    }

    public static String check(JSONObject out, Input in) {
        Draft d = read(out, in);
        return d == null ? null : d.contexts().size() + " contexts for " + in.names().size() + " Aggregates"
                + (d.fixes().isEmpty() ? "" : ", fixed: " + String.join("; ", d.fixes()));
    }

    /** Flows whose two Aggregates sit in different contexts. */
    public static List<Flow> crossing(List<Flow> flows, Map<String, String> contextOf) {
        return flows.stream().filter(f -> contextOf.containsKey(f.from()) && contextOf.containsKey(f.to())
                && !contextOf.get(f.from()).equals(contextOf.get(f.to()))).toList();
    }

    /** The draft as posted: one line per context, then where the boundaries are crossed. */
    public static String text(Draft d, List<Flow> flows) {
        StringBuilder sb = new StringBuilder("🧭 **Bounded Context 草稿**（AI 依 Aggregate 和它們之間的連線起草，還沒定案）");
        for (Context c : d.contexts())
            sb.append("\n> **").append(c.name()).append("**：").append(String.join("、", c.aggregates()))
                    .append(c.why().isEmpty() ? "" : "　— " + c.why());
        if (!d.left().isEmpty()) sb.append("\n（AI 沒分到的「").append(String.join("」「", d.left())).append("」先各自一個 Context。）");
        List<Flow> cross = crossing(flows, d.contextOf());
        if (cross.isEmpty()) sb.append("\n跨界：沒有（白板上 Context 之間沒有 Policy 或指令的連線）。");
        else {
            Map<String, String> ctx = d.contextOf();
            sb.append("\n跨界 ").append(cross.size()).append(" 處：");
            cross.stream().limit(6).forEach(f -> sb.append("\n- ").append(ctx.get(f.from())).append(" → ").append(ctx.get(f.to()))
                    .append("：「").append(f.event()).append("」→「").append(f.command()).append("」"));
            if (cross.size() > 6) sb.append("\n- 等 ").append(cross.size() - 6).append(" 處");
        }
        return sb.toString();
    }

    /** After contexts are set: what each crossing needs, one line each. */
    public static List<String> crossingNotes(List<Flow> flows, Map<String, String> contextOf) {
        List<String> out = new ArrayList<>();
        for (Flow f : crossing(flows, contextOf)) {
            String from = contextOf.get(f.from()), to = contextOf.get(f.to());
            out.add(from + " → " + to + "：「" + f.event() + "」讓「" + f.command() + "」執行"
                    + (f.policy() == null ? "" : "（Policy：" + f.policy() + "）")
                    + "。" + to + " 訂閱這個事件，或提供 API `POST /" + f.command().replaceAll("\\s+", "-") + "`。");
        }
        return out;
    }

    /** Mermaid flowchart: one node per context, one edge per crossing event. */
    public static String mermaid(List<BoundedContext> contexts, List<Flow> flows) {
        Map<String, String> contextOf = new HashMap<>();
        for (BoundedContext c : contexts) c.groupNames.forEach(g -> contextOf.putIfAbsent(g, c.name));
        StringBuilder sb = new StringBuilder("```mermaid\nflowchart LR\n");
        Map<String, String> ids = new LinkedHashMap<>();
        for (BoundedContext c : contexts) {
            if (ids.containsKey(c.name)) continue;
            String id = "C" + (ids.size() + 1);
            ids.put(c.name, id);
            sb.append("  ").append(id).append("[\"").append(c.name.replace("\"", "'")).append("\"]\n");
        }
        Set<String> seen = new HashSet<>();
        for (Flow f : crossing(flows, contextOf)) {
            String a = contextOf.get(f.from()), b = contextOf.get(f.to());
            String label = f.event().replace("\"", "'");
            if (!seen.add(a + "|" + b + "|" + label)) continue;
            sb.append("  ").append(ids.get(a)).append(" -- \"").append(label).append("\" --> ").append(ids.get(b)).append("\n");
        }
        return sb.append("```").toString();
    }
}

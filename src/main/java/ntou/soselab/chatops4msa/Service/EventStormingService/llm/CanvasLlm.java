package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.llm.LlmRunner.Raw;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.AggregateCanvas;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.CanvasRule;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Estimate;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Transition;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.objects;
import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.oneLine;
import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.strings;

/**
 * Draft of one Aggregate Design Canvas: description, states, rules (each with stickies as evidence; a rule the board
 * does not show becomes a question), corrective policies, throughput and size. Commands and events are not asked for:
 * the caller takes them from the board.
 */
public final class CanvasLlm {

    public static final int MAX_RULES = 4, MAX_POLICIES = 3, MAX_STATES = 9;

    /**
     * What the draft is made from: the Aggregate's events (in time order), the commands that create them (from
     * connectors), and the stickies around them with what each is linked to.
     */
    public record Input(String name, String reason, List<Sticky> events, List<Sticky> commands,
                        Map<String, List<String>> creates, List<Sticky> context, Map<String, List<String>> linked,
                        List<String> others) {
    }

    private final LlmRunner runner;
    private final StormContextBuilder ctx;

    CanvasLlm(LlmRunner runner, StormContextBuilder ctx) {
        this.runner = runner;
        this.ctx = ctx;
    }

    /** Null when the LLM gave nothing usable. */
    AggregateCanvas draft(Session session, Input in) {
        Map<String, String> alias = new LinkedHashMap<>(), idOf = new HashMap<>();
        number(in.events(), "e", alias);
        number(in.commands(), "c", alias);
        number(in.context(), "o", alias);
        alias.forEach((id, a) -> idOf.put(a, id));

        Map<String, String> values = ctx.base(session);
        values.put("aggregate", new JSONObject().put("name", in.name()).put("reason", in.reason() == null ? "" : in.reason()).toString());
        values.put("events", events(in, alias).toString());
        values.put("commands", commands(in, alias).toString());
        values.put("context", context(in, alias).toString());
        values.put("others", ctx.lines(in.others()));
        Raw raw = runner.call(session.id, "aggregate_canvas", values);
        if (raw == null) return null;

        Set<String> notes = new LinkedHashSet<>();
        AggregateCanvas c = new AggregateCanvas();
        c.name = in.name();
        c.description = oneLine(raw.json.optString("description"));
        readStates(raw.json, idOf, c, notes);
        readRules(raw.json, in, idOf, c, notes);
        c.throughput = estimate(raw.json.optJSONObject("throughput"), "rate", "clients", false);
        c.size = estimate(raw.json.optJSONObject("size"), "events", "lifetime", true);
        boolean usable = c.states.size() >= 2 || !c.rules.isEmpty();
        raw.log((usable ? "ok" : "unusable") + ": " + c.states.size() + " states, " + c.rules.size() + " rules ("
                + c.rules.stream().filter(r -> r.ask).count() + " asked), " + c.policies.size() + " policies"
                + (notes.isEmpty() ? "" : "; " + String.join("; ", notes)));
        return usable ? c : null;
    }

    // ---------------- what is asked ----------------

    private static void number(List<Sticky> stickies, String letter, Map<String, String> alias) {
        for (int i = 0; i < stickies.size(); i++) alias.put(stickies.get(i).id, letter + (i + 1));
    }

    private static JSONArray events(Input in, Map<String, String> alias) {
        JSONArray out = new JSONArray();
        for (Sticky e : in.events()) out.put(new JSONObject().put("id", alias.get(e.id)).put("text", e.text));
        return out;
    }

    private static JSONArray commands(Input in, Map<String, String> alias) {
        JSONArray out = new JSONArray();
        for (Sticky c : in.commands()) {
            JSONArray creates = new JSONArray();
            for (String ev : in.creates().getOrDefault(c.id, List.of())) if (alias.containsKey(ev)) creates.put(alias.get(ev));
            out.put(new JSONObject().put("id", alias.get(c.id)).put("text", c.text).put("creates", creates));
        }
        return out;
    }

    private static JSONArray context(Input in, Map<String, String> alias) {
        JSONArray out = new JSONArray();
        for (Sticky o : in.context()) {
            JSONObject item = new JSONObject().put("id", alias.get(o.id)).put("type", typeName(o.type)).put("text", o.text);
            JSONArray after = new JSONArray(), triggers = new JSONArray(), about = new JSONArray();
            for (String other : in.linked().getOrDefault(o.id, List.of())) {
                String a = alias.get(other);
                if (a == null) continue;
                if (o.type == StickyType.POLICY && a.startsWith("e")) after.put(a);
                else if (o.type == StickyType.POLICY && a.startsWith("c")) triggers.put(a);
                else about.put(a);
            }
            if (!after.isEmpty()) item.put("after", after);
            if (!triggers.isEmpty()) item.put("triggers", triggers);
            if (!about.isEmpty()) item.put("about", about);
            out.put(item);
        }
        return out;
    }

    private static String typeName(StickyType t) {
        return switch (t) {
            case POLICY -> "Policy";
            case HOTSPOT -> "Hot Spot";
            case ACTOR -> "Actor";
            case READ_MODEL -> "Read Model";
            case EXTERNAL -> "外部系統";
            case COMMAND -> "Command";
            case EVENT -> "Event";
            default -> "其他";
        };
    }

    // ---------------- what came back ----------------

    private static void readStates(JSONObject out, Map<String, String> idOf, AggregateCanvas c, Set<String> notes) {
        for (String st : strings(out.optJSONArray("states"))) {
            String name = oneLine(st);
            if (!c.states.contains(name) && c.states.size() < MAX_STATES) c.states.add(name);
        }
        for (JSONObject t : objects(out.optJSONArray("transitions"))) {
            String from = oneLine(t.optString("from")), to = oneLine(t.optString("to"));
            if (!c.states.contains(to) || (!from.isEmpty() && !c.states.contains(from))) {
                notes.add("transition to unknown state dropped");
                continue;
            }
            Transition x = new Transition();
            x.from = from;
            x.to = to;
            x.by = idOf.getOrDefault(t.optString("by").trim(), "");
            c.transitions.add(x);
        }
    }

    /** Rules with evidence first, then those to ask people about; the corrective policies. */
    private static void readRules(JSONObject out, Input in, Map<String, String> idOf, AggregateCanvas c, Set<String> notes) {
        List<CanvasRule> asks = new ArrayList<>();
        Set<String> hotspots = new HashSet<>();
        for (Sticky o : in.context()) if (o.type == StickyType.HOTSPOT) hotspots.add(o.id);
        for (CanvasRule r : rules(out.optJSONArray("invariants"), idOf, hotspots, notes, "invariant")) {
            if (r.ask) asks.add(r);
            else if (c.rules.size() < MAX_RULES) c.rules.add(r);
        }
        for (String q : strings(out.optJSONArray("questions"))) {
            CanvasRule r = new CanvasRule();
            r.text = oneLine(q);
            r.ask = true;
            asks.add(r);
        }
        // "是／不是" only answers a rule; a question ("誰可以…？") is shown as a question instead
        for (CanvasRule r : asks) {
            if (isQuestion(r.text)) {
                if (c.openQuestions.size() < MAX_POLICIES) c.openQuestions.add(r.text);
                notes.add("question kept as an open question");
            } else if (c.rules.size() < MAX_RULES) c.rules.add(r);
        }
        for (CanvasRule r : rules(out.optJSONArray("policies"), idOf, Set.of(), notes, "policy"))
            if (!r.ask && c.policies.size() < MAX_POLICIES) c.policies.add(r);
    }

    /**
     * Rules with evidence; one without a sticky behind it, or with only open questions (Hot Spots) behind it,
     * is kept as a question (ask), never as a rule.
     */
    private static List<CanvasRule> rules(JSONArray arr, Map<String, String> idOf, Set<String> questionsOnly, Set<String> notes, String what) {
        List<CanvasRule> out = new ArrayList<>();
        for (JSONObject o : objects(arr)) {
            if (oneLine(o.optString("text")).isEmpty()) continue;
            CanvasRule r = new CanvasRule();
            r.text = oneLine(o.optString("text"));
            r.basis = oneLine(o.optString("basis"));
            for (String a : strings(o.optJSONArray("evidence"))) {
                String id = idOf.get(a.trim());
                if (id != null && !r.evidenceIds.contains(id)) r.evidenceIds.add(id);
            }
            if (r.evidenceIds.isEmpty() || questionsOnly.containsAll(r.evidenceIds)) {
                notes.add(what + (r.evidenceIds.isEmpty() ? " without evidence" : " backed only by a Hot Spot") + " asked instead");
                r.ask = true;
                r.basis = "";
                r.evidenceIds.clear();
            }
            out.add(r);
        }
        return out;
    }

    /** "誰可以…？", "是否…", "…嗎": a question, not a rule that "是／不是" can answer. */
    private static boolean isQuestion(String text) {
        String t = text.trim();
        return t.endsWith("？") || t.endsWith("?") || t.endsWith("嗎") || t.contains("是否") || t.startsWith("誰") || t.contains("有沒有");
    }

    private static Estimate estimate(JSONObject o, String a, String b, boolean size) {
        Estimate e = new Estimate();
        if (o == null) o = new JSONObject();
        e.a = oneLine(o.optString(a));
        e.b = oneLine(o.optString(b));
        e.why = oneLine(o.optString("why"));
        e.level = switch (o.optString("level").trim().toUpperCase(Locale.ROOT)) {
            case "SMALL", "LOW" -> size ? "SMALL" : "LOW";
            case "LARGE", "HIGH" -> size ? "LARGE" : "HIGH";
            default -> "MEDIUM";
        };
        return e;
    }
}

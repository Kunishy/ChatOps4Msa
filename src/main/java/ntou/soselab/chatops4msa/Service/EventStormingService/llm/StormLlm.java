package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.AggregateCanvas;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.CanvasRule;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Estimate;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Transition;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.LlmRunner.Raw;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * The Storming LLM toolkit. Each function returns proposals or questions only; it never posts to
 * Discord and never edits Miro. The caller (speech gate + a person's decision) decides what happens.
 * Every function works without Discord, so it can be run offline against the answer-key board.
 */
@Component
public class StormLlm {

    private final StormContextBuilder ctx;
    private final LlmCallLog callLog;
    private final OutputValidator validator;
    private final double minConfidence;
    private final LlmRunner runner;

    public StormLlm(StormLlmClient client, PromptRegistry prompts, StormContextBuilder ctx,
                    LlmCallLog callLog, OutputValidator validator, Environment env) {
        this.ctx = ctx;
        this.callLog = callLog;
        this.validator = validator;
        this.runner = new LlmRunner(client, prompts, callLog);
        // provisional, to be set from E1 data; applied here in code, not in the prompt
        this.minConfidence = Double.parseDouble(env.getProperty("storming.llm.min-confidence", "0.6"));
    }

    public record Label(String stickyId, List<String> labels, double confidence, String evidence) {
    }

    public record GapQuestion(String question, String afterStickyId, String reason) {
    }

    public record OrderIssue(String stickyId, String question) {
    }

    public record GroupProposal(String name, List<String> stickyIds, String reason) {
    }

    public record Summary(String summary, List<String> decisionCandidates, List<String> termCandidates) {
    }

    public record Story(String commandId, String story, List<String> criteria) {
    }

    /**
     * A proposed timeline for the "整理並排時間軸" step, in two calls: (1) phases, and every sticky to a phase, off
     * the timeline, or attached to an event; (2) the order inside each phase. Asking for one 75-item order in
     * one call made models leave out branch events and push them to the end. Stickies go out under short
     * aliases (e1, o1): 19-digit Miro ids made the model drop or repeat ids. Nothing moves until a person applies it.
     */
    public TimelinePlan planTimeline(Session session, List<Sticky> eventsByX, List<Sticky> others) {
        return planTimeline(session, session.focus, eventsByX, others);
    }

    /**
     * The same for a locked Big Picture version read at the start of a Process Modelling session: the 主軸 that
     * decides what is out of scope is the version's, not the new session's narrower one.
     */
    public TimelinePlan planTimeline(Session session, String focus, List<Sticky> eventsByX, List<Sticky> others) {
        String focusLine = focus == null || focus.isBlank() ? "（未提供）" : focus;
        TimelinePlan.Draft draft = new TimelinePlan.Draft(eventsByX, others);
        Map<String, String> values = ctx.base(session);
        values.put("focus", focusLine);
        values.put("events", draft.eventLines());
        values.put("others", draft.otherLines());
        Raw phases = call(session, "timeline_phases", values);
        if (phases == null) return null;
        boolean ok = draft.readPhases(phases.json);
        phases.log(callLog, session, !ok ? "rejected: no phases or fewer than half of the events answered"
                : draft.problems().isEmpty() ? "ok" : String.join("; ", draft.problems()));
        if (!ok) return null;

        Map<String, String> orderValues = ctx.base(session);
        orderValues.put("focus", focusLine);
        orderValues.put("phases", draft.phaseLines());
        Raw order = call(session, "timeline_order", orderValues);
        int before = draft.problems().size();
        draft.readOrder(order == null ? null : order.json);   // without an answer, each phase keeps board order
        if (order != null) {
            List<String> added = draft.problems().subList(before, draft.problems().size());
            order.log(callLog, session, added.isEmpty() ? "ok" : String.join("; ", added));
        }
        TimelinePlan plan = draft.finish();
        // a phase too big to talk about in one go: the bot cuts it again itself (people can merge it back)
        Map<String, String> texts = new HashMap<>();
        eventsByX.forEach(s -> texts.put(s.id, s.text));
        others.forEach(s -> texts.put(s.id, s.text));
        java.util.function.Function<String, String> textOf = id -> texts.getOrDefault(id, "");
        for (int k = plan.phases().size() - 1; k >= 0; k--) {
            TimelinePlan.Phase big = plan.phases().get(k);
            if (big.size() <= TimelinePlan.MAX_PHASE) continue;
            TimelinePlan split = splitPhase(session, focus, plan, k, textOf);
            if (split == null) continue;
            List<String> fixes = new ArrayList<>(plan.fixes());
            int parts = split.phases().size() - plan.phases().size() + 1;
            fixes.add("「" + big.name() + "」有 " + big.size() + " 張，太大，我先把它再切成 " + parts + " 段（"
                    + String.join("、", split.phases().subList(k, k + parts).stream().map(TimelinePlan.Phase::name).toList()) + "）");
            fixes.addAll(split.fixes());
            plan = split.withFixes(fixes);
        }
        return plan;
    }

    /**
     * Cuts phase k of a plan again (the facilitator found it too big): the model only says where, in the
     * order already on the timeline. Null when it did not answer or the answer cannot be used.
     */
    private static final int MAX_SPLIT = 3;

    public TimelinePlan splitPhase(Session session, String focus, TimelinePlan plan, int k, java.util.function.Function<String, String> textOf) {
        if (k < 0 || k >= plan.phases().size()) return null;
        TimelinePlan.SplitInput input = plan.splitInput(k, textOf);
        Map<String, String> values = ctx.base(session);
        values.put("focus", focus == null || focus.isBlank() ? "（未提供）" : focus);
        values.put("segment", input.text());
        Raw raw = call(session, "timeline_split", values);
        if (raw == null) return null;
        TimelinePlan split = plan.splitBy(k, raw.json, input.idOf(), textOf);
        int parts = split == null ? 0 : split.phases().size() - plan.phases().size() + 1;
        raw.log(callLog, session, split == null ? "rejected: parts missing, unknown or out of order"
                : parts > MAX_SPLIT ? "ok, " + parts + " parts merged down to " + MAX_SPLIT : "ok");
        // asked for 2 or 3: more pieces are merged back, the smallest neighbours first
        while (split != null && parts > MAX_SPLIT) {
            int best = k;
            for (int j = k; j + 1 < k + parts; j++)
                if (split.phases().get(j).size() + split.phases().get(j + 1).size()
                        < split.phases().get(best).size() + split.phases().get(best + 1).size()) best = j;
            List<String> fixes = split.fixes();
            split = split.merge(best, textOf).withFixes(fixes);
            parts--;
        }
        return split;
    }

    // ---------- tasks ----------

    /** Noise labels for a batch of stickies (scope, granularity, question, not event, unclear, color, external). */
    public List<Label> classifyStickies(Session session, List<Sticky> stickies) {
        List<Label> out = new ArrayList<>();
        for (int from = 0; from < stickies.size(); from += 30) {
            List<Sticky> batch = stickies.subList(from, Math.min(stickies.size(), from + 30));
            Map<String, String> values = ctx.base(session);
            values.put("decided", ctx.decided(session, batch));
            values.put("stickies", ctx.stickies(batch));
            Raw raw = call(session, "classify_stickies", values);
            if (raw == null) continue;
            OutputValidator.Checked<JSONObject> checked = validator.labels(raw.json, ids(batch));
            raw.log(callLog, session, checked.summary());
            for (JSONObject it : checked.items()) {
                List<String> labels = new ArrayList<>();
                JSONArray arr = it.getJSONArray("labels");
                for (int i = 0; i < arr.length(); i++) labels.add(arr.getString(i));
                double c = it.optDouble("confidence", 0);
                if (!labels.isEmpty() && c >= minConfidence)
                    out.add(new Label(it.getString("id"), labels, c, it.optString("evidence")));
            }
        }
        return out;
    }

    /** At most 3 questions about parts of the flow nobody wrote about. Never fills the gap itself. */
    public List<GapQuestion> findGaps(Session session, List<Sticky> eventsByX) {
        Map<String, String> values = ctx.base(session);
        values.put("events", ctx.stickies(eventsByX));
        Raw raw = call(session, "find_gaps", values);
        if (raw == null) return List.of();
        OutputValidator.Checked<JSONObject> checked = validator.questions(raw.json, "gaps", ids(eventsByX), 3);
        raw.log(callLog, session, checked.summary());
        return checked.items().stream()
                .map(g -> new GapQuestion(g.getString("question"), g.optString("afterStickyId", null), g.optString("reason", "")))
                .toList();
    }

    /** Events that may sit in the wrong place on the timeline, phrased as questions. */
    public List<OrderIssue> checkOrder(Session session, List<Sticky> eventsByX) {
        Map<String, String> values = ctx.base(session);
        values.put("events", ctx.stickies(eventsByX));
        Raw raw = call(session, "check_order", values);
        if (raw == null) return List.of();
        OutputValidator.Checked<JSONObject> checked = validator.questions(raw.json, "issues", ids(eventsByX), 5);
        raw.log(callLog, session, checked.summary());
        return checked.items().stream().map(i -> new OrderIssue(i.optString("stickyId"), i.getString("question"))).toList();
    }

    /** Aggregate candidates with a reason each (P3). Rejected reasons from people are passed back in. */
    public List<GroupProposal> proposeGroups(Session session, List<Sticky> events, List<String> rejectedReasons) {
        Map<String, String> values = ctx.base(session);
        values.put("events", ctx.stickies(events));
        values.put("rejected", ctx.lines(rejectedReasons));
        Raw raw = call(session, "propose_groups", values);
        if (raw == null) return List.of();
        OutputValidator.Checked<JSONObject> checked = validator.groups(raw.json, ids(events));
        raw.log(callLog, session, checked.summary());
        List<GroupProposal> out = new ArrayList<>();
        for (JSONObject g : checked.items()) {
            List<String> idList = new ArrayList<>();
            JSONArray arr = g.getJSONArray("stickyIds");
            for (int i = 0; i < arr.length(); i++) idList.add(arr.getString(i));
            out.add(new GroupProposal(g.getString("name"), idList, g.getString("reason")));
        }
        return out;
    }

    /** Short summary of the thread plus candidates that people may confirm as decisions or terms. */
    public Summary summarizeThread(Session session, List<String> messages) {
        Map<String, String> values = ctx.base(session);
        values.put("messages", ctx.lines(messages));
        Raw raw = call(session, "summarize_thread", values);
        if (raw == null) return new Summary("", List.of(), List.of());
        raw.log(callLog, session, raw.json.has("summary") ? "ok" : "no summary");
        return new Summary(raw.json.optString("summary", ""),
                strings(raw.json.optJSONArray("decisionCandidates")), strings(raw.json.optJSONArray("termCandidates")));
    }

    /** User story and Given-When-Then drafts for commands (SD5). Every draft must be reviewed by people. */
    public List<Story> draftBacklog(Session session, List<Sticky> commands, List<Sticky> context) {
        return draftBacklog(session, commands, context, Map.of());
    }

    /**
     * As above; rulesByCommand holds, per command id, the rules people kept on the canvas of the Aggregate that
     * handles it, so the acceptance criteria check them.
     */
    public List<Story> draftBacklog(Session session, List<Sticky> commands, List<Sticky> context, Map<String, List<String>> rulesByCommand) {
        Map<String, String> values = ctx.base(session);
        values.put("commands", ctx.stickies(commands));
        values.put("context", ctx.stickies(context));
        JSONArray rules = new JSONArray();
        for (Sticky c : commands) {
            List<String> r = rulesByCommand.getOrDefault(c.id, List.of());
            if (!r.isEmpty()) rules.put(new JSONObject().put("commandId", c.id).put("rules", new JSONArray(r)));
        }
        values.put("rules", rules.toString());
        Raw raw = call(session, "draft_backlog", values);
        if (raw == null) return List.of();
        Set<String> known = ids(commands);
        List<Story> out = new ArrayList<>();
        JSONArray stories = raw.json.optJSONArray("stories");
        if (stories != null) for (int i = 0; i < stories.length(); i++) {
            JSONObject s = stories.optJSONObject(i);
            if (s == null || !known.contains(s.optString("commandId")) || s.optString("story").isBlank()) continue;
            out.add(new Story(s.getString("commandId"), s.getString("story"), strings(s.optJSONArray("criteria"))));
        }
        raw.log(callLog, session, out.size() + " stories kept");
        return out;
    }

    /**
     * What the canvas draft is made from: the Aggregate's events (in time order), the commands that create
     * them (from connectors), and the stickies around them with what each is linked to.
     */
    public record CanvasInput(String name, String reason, List<Sticky> events, List<Sticky> commands,
                              Map<String, List<String>> creates, List<Sticky> context, Map<String, List<String>> linked,
                              List<String> others) {
    }

    public static final int MAX_CANVAS_RULES = 4, MAX_CANVAS_POLICIES = 3, MAX_CANVAS_STATES = 9;

    /**
     * Draft of one Aggregate Design Canvas: description, states, rules (each with stickies as evidence; a rule
     * the board does not show becomes a question), corrective policies, throughput and size. Commands and
     * events are not asked for: the caller takes them from the board. Null when the LLM gave nothing usable.
     */
    public AggregateCanvas draftCanvas(Session session, CanvasInput in) {
        Map<String, String> alias = new LinkedHashMap<>(), idOf = new HashMap<>();
        for (int i = 0; i < in.events().size(); i++) alias.put(in.events().get(i).id, "e" + (i + 1));
        for (int i = 0; i < in.commands().size(); i++) alias.put(in.commands().get(i).id, "c" + (i + 1));
        for (int i = 0; i < in.context().size(); i++) alias.put(in.context().get(i).id, "o" + (i + 1));
        alias.forEach((id, a) -> idOf.put(a, id));

        JSONArray events = new JSONArray(), commands = new JSONArray(), context = new JSONArray();
        for (Sticky e : in.events()) events.put(new JSONObject().put("id", alias.get(e.id)).put("text", e.text));
        for (Sticky c : in.commands()) {
            JSONArray creates = new JSONArray();
            for (String ev : in.creates().getOrDefault(c.id, List.of())) if (alias.containsKey(ev)) creates.put(alias.get(ev));
            commands.put(new JSONObject().put("id", alias.get(c.id)).put("text", c.text).put("creates", creates));
        }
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
            context.put(item);
        }
        Map<String, String> values = ctx.base(session);
        values.put("aggregate", new JSONObject().put("name", in.name()).put("reason", in.reason() == null ? "" : in.reason()).toString());
        values.put("events", events.toString());
        values.put("commands", commands.toString());
        values.put("context", context.toString());
        values.put("others", ctx.lines(in.others()));
        Raw raw = call(session, "aggregate_canvas", values);
        if (raw == null) return null;

        JSONObject out = raw.json;
        List<String> notes = new ArrayList<>();
        AggregateCanvas c = new AggregateCanvas();
        c.name = in.name();
        c.description = oneLine(out.optString("description"));
        for (String st : strings(out.optJSONArray("states"))) {
            String name = oneLine(st);
            if (!c.states.contains(name) && c.states.size() < MAX_CANVAS_STATES) c.states.add(name);
        }
        JSONArray tr = out.optJSONArray("transitions");
        if (tr != null) for (int i = 0; i < tr.length(); i++) {
            JSONObject t = tr.optJSONObject(i);
            if (t == null) continue;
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
        List<CanvasRule> asks = new ArrayList<>();
        Set<String> hotspots = new HashSet<>();
        for (Sticky o : in.context()) if (o.type == StickyType.HOTSPOT) hotspots.add(o.id);
        for (CanvasRule r : rules(out.optJSONArray("invariants"), idOf, hotspots, notes, "invariant")) {
            if (r.ask) asks.add(r);
            else if (c.rules.size() < MAX_CANVAS_RULES) c.rules.add(r);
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
                if (c.openQuestions.size() < MAX_CANVAS_POLICIES) c.openQuestions.add(r.text);
                notes.add("question kept as an open question");
            } else if (c.rules.size() < MAX_CANVAS_RULES) c.rules.add(r);
        }
        for (CanvasRule r : rules(out.optJSONArray("policies"), idOf, Set.of(), notes, "policy"))
            if (!r.ask && c.policies.size() < MAX_CANVAS_POLICIES) c.policies.add(r);
        c.throughput = estimate(out.optJSONObject("throughput"), "rate", "clients", false);
        c.size = estimate(out.optJSONObject("size"), "events", "lifetime", true);
        boolean usable = c.states.size() >= 2 || !c.rules.isEmpty();
        raw.log(callLog, session, (usable ? "ok" : "unusable") + ": " + c.states.size() + " states, " + c.rules.size() + " rules ("
                + c.rules.stream().filter(r -> r.ask).count() + " asked), " + c.policies.size() + " policies"
                + (notes.isEmpty() ? "" : "; " + String.join("; ", new LinkedHashSet<>(notes))));
        return usable ? c : null;
    }

    /**
     * Rules with evidence; one without a sticky behind it, or with only open questions (Hot Spots) behind it,
     * is kept as a question (ask), never as a rule.
     */
    private static List<CanvasRule> rules(JSONArray arr, Map<String, String> idOf, Set<String> questionsOnly, List<String> notes, String what) {
        List<CanvasRule> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || oneLine(o.optString("text")).isEmpty()) continue;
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
    static boolean isQuestion(String text) {
        String t = text.trim();
        return t.endsWith("？") || t.endsWith("?") || t.endsWith("嗎") || t.contains("是否") || t.startsWith("誰") || t.contains("有沒有");
    }

    private static Estimate estimate(JSONObject o, String a, String b, boolean size) {
        Estimate e = new Estimate();
        if (o == null) o = new JSONObject();
        e.a = oneLine(o.optString(a));
        e.b = oneLine(o.optString(b));
        e.why = oneLine(o.optString("why"));
        String level = o.optString("level").trim().toUpperCase(Locale.ROOT);
        if (size) level = switch (level) {
            case "SMALL", "LOW" -> "SMALL";
            case "LARGE", "HIGH" -> "LARGE";
            default -> "MEDIUM";
        };
        else level = switch (level) {
            case "LOW", "SMALL" -> "LOW";
            case "HIGH", "LARGE" -> "HIGH";
            default -> "MEDIUM";
        };
        e.level = level;
        return e;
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

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    // ---------- plumbing ----------

    /**
     * Paths of the Process Modelling flow diagram between the wall's events (e1.. in columns): arrows,
     * diamonds, parallel bars and the paths the model is unsure of. check says what the caller will fix in it
     * (null: nothing usable) and goes into the call log. Null when the LLM gave nothing usable.
     */
    public JSONObject draftFlow(Session session, String columns, String notes, java.util.function.Function<JSONObject, String> check) {
        Map<String, String> values = ctx.base(session);
        values.put("columns", columns);
        values.put("notes", notes);
        Raw raw = call(session, "flow", values);
        if (raw == null) return null;
        String summary = check.apply(raw.json);
        raw.log(callLog, session, summary == null ? "unusable: no edges" : "ok: " + summary);
        return summary == null ? null : raw.json;
    }

    /**
     * Puts each step a person does in one role (a lane). names: the roles the facilitator wrote, the only ones
     * allowed; null: the facilitator only said how many (roles), and the LLM makes up that many.
     * check (FlowRoles.checkRoles) says what it fixed, or null when unusable. One more try when the answer
     * has too many or too few roles, or names a role the facilitator did not write.
     */
    public JSONObject draftFlowRoles(Session session, int roles, List<String> names, String columns, String assign,
                                     java.util.function.Function<JSONObject, String> check) {
        return draftFlowRoles(session, roles, names, columns, assign, false, check);
    }

    /**
     * unwrittenOnly: names are the people stickies on the board and assign holds only the steps nobody wrote one
     * of them for; the others keep the person written on the board.
     */
    public JSONObject draftFlowRoles(Session session, int roles, List<String> names, String columns, String assign,
                                     boolean unwrittenOnly, java.util.function.Function<JSONObject, String> check) {
        boolean named = names != null && !names.isEmpty();
        Map<String, String> values = ctx.base(session);
        values.put("roles", String.valueOf(roles));
        values.put("names", named ? String.join("、", names) : "");
        values.put("columns", columns);
        values.put("assign", assign);
        values.put("note", "");
        values.put("rule", unwrittenOnly
                ? "角色只能用 <names> 裡的名稱（白板上貼的人員），一字不差。<assign> 只有白板上還沒寫誰的步驟：每一步看 command 是誰下的指令、event 是誰讓它發生的，分給最可能的人；不用每個角色都分到。"
                : named ? "角色只能用 <names> 裡的名稱，一字不差。" : "角色要剛好 " + roles + " 個。");
        JSONObject fallback = null;   // usable but not quite what was asked: kept in case the second try is worse
        int fallbackScore = Integer.MIN_VALUE;
        for (int attempt = 1; ; attempt++) {
            Raw raw = call(session, "flow_roles", values);
            if (raw == null) return fallback;
            String summary = check.apply(raw.json);
            int filled = filledRoles(raw.json);
            List<String> off = named ? offList(raw.json, names) : List.of();
            boolean tooMany = !named && summary == null && filled > roles;
            boolean tooFew = !named && summary != null && filled < roles;
            boolean offNames = summary != null && !off.isEmpty();
            boolean again = attempt == 1 && (tooMany || tooFew || offNames);
            raw.log(callLog, session, (summary == null ? "unusable: " + (tooMany ? filled + " roles for " + roles : "no roles")
                    : (tooFew ? "short: " + filled + " of " + roles + " roles, "
                    : offNames ? "not given: " + String.join(", ", off) + ", " : "ok: ") + summary) + (again ? ", asking again" : ""));
            if (summary != null && !tooFew && !offNames) return raw.json;
            int score = named ? -off.size() : filled;
            if (summary != null && score > fallbackScore) {
                fallback = raw.json;
                fallbackScore = score;
            }
            if (!again) return fallback;
            // one more try; merging, splitting or renaming roles in code would put steps with the wrong people
            values.put("note", offNames
                    ? "（你上一次用了主持人沒寫的角色：" + String.join("、", off) + "。只能用 <names> 裡的角色，名稱一字不差。）"
                    : tooMany
                    ? "（你上一次分出了 " + filled + " 個角色，比 " + roles + " 個多。請把職責相近的合併。）"
                    : "（你上一次只分出 " + filled + " 個有事件的角色，比 " + roles + " 個少。請把事情最多的角色依工作拆開，每個角色至少一個事件。）");
        }
    }

    /**
     * 人員與外部系統: who makes each event happen and which outside system it touches, as a draft for people to
     * check. events: e1.. with their text, phase and what is already under them (JSON); current and suggestion
     * are empty the first time, then the draft shown and what someone asked to change. check reads the answer
     * for the call log (null: unusable). Null when the call failed.
     */
    public JSONObject draftPeople(Session session, String events, List<String> people, List<String> systems,
                                  String current, String suggestion, java.util.function.Function<JSONObject, String> check) {
        Map<String, String> values = ctx.base(session);
        values.put("events", events);
        values.put("people", String.join("、", people));
        values.put("systems", String.join("、", systems));
        values.put("current", current);
        values.put("suggestion", suggestion);
        Raw raw = call(session, "draft_people", values);
        if (raw == null) return null;
        String summary = check.apply(raw.json);
        raw.log(callLog, session, summary == null ? "unusable: no rows" : "ok: " + summary);
        return summary == null ? null : raw.json;
    }

    /**
     * Process Modelling's 框定範圍: where the process starts and ends and what is in and out, drafted from the
     * 主軸 (and the events already on the board, if any). current and suggestion as in {@link #draftPeople}.
     */
    public JSONObject draftScope(Session session, String focus, String events, String current, String suggestion,
                                 java.util.function.Function<JSONObject, String> check) {
        Map<String, String> values = ctx.base(session);
        values.put("focus", focus);
        values.put("events", events);
        values.put("current", current);
        values.put("suggestion", suggestion);
        Raw raw = call(session, "draft_scope", values);
        if (raw == null) return null;
        String summary = check.apply(raw.json);
        raw.log(callLog, session, summary == null ? "unusable" : "ok: " + summary);
        return summary == null ? null : raw.json;
    }

    /**
     * Software Design's [提出修改] under an Aggregate candidate: the AI redoes that one group from what someone
     * wrote. group: its name, events (e1..) and reason; events: every event on the board with the group it is in.
     */
    public JSONObject reviseGroup(Session session, String group, String events, List<String> rejected, String suggestion,
                                  java.util.function.Function<JSONObject, String> check) {
        Map<String, String> values = ctx.base(session);
        values.put("group", group);
        values.put("events", events);
        values.put("rejected", ctx.lines(rejected));
        values.put("suggestion", suggestion);
        Raw raw = call(session, "revise_group", values);
        if (raw == null) return null;
        String summary = check.apply(raw.json);
        raw.log(callLog, session, summary == null ? "unusable" : "ok: " + summary);
        return summary == null ? null : raw.json;
    }

    /**
     * 劃邊界: bounded contexts from the accepted Aggregates (a1.. with their events and commands) and the flows
     * between them on the board. current and suggestion as in {@link #draftPeople}.
     */
    public JSONObject draftContexts(Session session, String aggregates, String flows, String current, String suggestion,
                                    java.util.function.Function<JSONObject, String> check) {
        Map<String, String> values = ctx.base(session);
        values.put("aggregates", aggregates);
        values.put("flows", flows);
        values.put("current", current);
        values.put("suggestion", suggestion);
        Raw raw = call(session, "draft_contexts", values);
        if (raw == null) return null;
        String summary = check.apply(raw.json);
        raw.log(callLog, session, summary == null ? "unusable" : "ok: " + summary);
        return summary == null ? null : raw.json;
    }

    /** Role names in the answer that are not one of the names given (ignoring case and spaces). */
    private static List<String> offList(JSONObject out, List<String> names) {
        Set<String> given = new HashSet<>();
        names.forEach(n -> given.add(n.replaceAll("\\s+", "").toLowerCase()));
        List<String> off = new ArrayList<>();
        JSONArray rs = out == null ? null : out.optJSONArray("roles");
        if (rs != null) for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            String name = r == null ? "" : r.optString("name").trim();
            JSONArray steps = r == null ? null : r.optJSONArray("steps");
            if (!name.isEmpty() && steps != null && !steps.isEmpty() && !given.contains(name.replaceAll("\\s+", "").toLowerCase()))
                off.add(name);
        }
        return off;
    }

    /** Roles in the LLM's answer that got at least one step. */
    private static int filledRoles(JSONObject out) {
        JSONArray given = out == null ? null : out.optJSONArray("roles");
        int n = 0;
        if (given != null) for (int i = 0; i < given.length(); i++) {
            JSONObject r = given.optJSONObject(i);
            JSONArray steps = r == null ? null : r.optJSONArray("steps");
            if (steps != null && !steps.isEmpty()) n++;
        }
        return n;
    }

    private Raw call(Session session, String task, Map<String, String> values) {
        return runner.call(session.id, task, values);
    }

    private static Set<String> ids(Collection<Sticky> stickies) {
        Set<String> ids = new HashSet<>();
        for (Sticky s : stickies) ids.add(s.id);
        return ids;
    }

    private static List<String> strings(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }
}

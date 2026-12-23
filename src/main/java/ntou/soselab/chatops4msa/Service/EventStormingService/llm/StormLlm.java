package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.AggregateCanvas;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.LlmRunner.Raw;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Function;

/**
 * The Storming LLM toolkit. Each function returns proposals or questions only; it never posts to
 * Discord and never edits Miro. The caller (speech gate + a person's decision) decides what happens.
 * Every function works without Discord, so it can be run offline against the answer-key board.
 */
@Component
public class StormLlm {

    private final StormContextBuilder ctx;
    private final OutputValidator validator;
    private final double minConfidence;
    private final LlmRunner runner;
    private final TimelineLlm timeline;
    private final CanvasLlm canvas;
    private final FlowRolesLlm flowRoles;

    public StormLlm(StormLlmClient client, PromptRegistry prompts, StormContextBuilder ctx,
                    LlmCallLog callLog, OutputValidator validator, Environment env) {
        this.ctx = ctx;
        this.validator = validator;
        this.runner = new LlmRunner(client, prompts, callLog);
        this.timeline = new TimelineLlm(runner, ctx);
        this.canvas = new CanvasLlm(runner, ctx);
        this.flowRoles = new FlowRolesLlm(runner, ctx);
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

    // ---------- timeline, canvas, roles: each in a file of its own ----------

    /** A proposed timeline (see {@link TimelineLlm}); null when the LLM gave nothing usable. */
    public TimelinePlan planTimeline(Session session, List<Sticky> eventsByX, List<Sticky> others) {
        return planTimeline(session, session.focus, eventsByX, others);
    }

    /**
     * The same for a locked Big Picture version read at the start of a Process Modelling session: the 主軸 that
     * decides what is out of scope is the version's, not the new session's narrower one.
     */
    public TimelinePlan planTimeline(Session session, String focus, List<Sticky> eventsByX, List<Sticky> others) {
        return timeline.plan(session, focus, eventsByX, others);
    }

    /** Cuts phase k of a plan again; null when the LLM gave nothing usable. */
    public TimelinePlan splitPhase(Session session, String focus, TimelinePlan plan, int k, Function<String, String> textOf) {
        return timeline.split(session, focus, plan, k, textOf);
    }

    /** Draft of one Aggregate Design Canvas (see {@link CanvasLlm}); null when the LLM gave nothing usable. */
    public AggregateCanvas draftCanvas(Session session, CanvasLlm.Input in) {
        return canvas.draft(session, in);
    }

    /**
     * Puts each step a person does in one role (a lane). names: the only roles allowed; null: only how many (roles)
     * is known, and the LLM makes up that many. unwrittenOnly: names are the people stickies on the board and assign
     * holds only the steps nobody wrote one of them for; the others keep the person written on the board.
     * check (FlowRoles.checkRoles) says what it fixed, or null when unusable.
     */
    public JSONObject draftFlowRoles(Session session, int roles, List<String> names, String columns, String assign,
                                     boolean unwrittenOnly, Function<JSONObject, String> check) {
        return flowRoles.draft(session, roles, names, columns, assign, unwrittenOnly, check);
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
            Raw raw = runner.call(session.id, "classify_stickies", values);
            if (raw == null) continue;
            OutputValidator.Checked<JSONObject> checked = validator.labels(raw.json, ids(batch));
            raw.log(checked.summary());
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
        Raw raw = runner.call(session.id, "find_gaps", values);
        if (raw == null) return List.of();
        OutputValidator.Checked<JSONObject> checked = validator.questions(raw.json, "gaps", ids(eventsByX), 3);
        raw.log(checked.summary());
        return checked.items().stream()
                .map(g -> new GapQuestion(g.getString("question"), g.optString("afterStickyId", null), g.optString("reason", "")))
                .toList();
    }

    /** Events that may sit in the wrong place on the timeline, phrased as questions. */
    public List<OrderIssue> checkOrder(Session session, List<Sticky> eventsByX) {
        Map<String, String> values = ctx.base(session);
        values.put("events", ctx.stickies(eventsByX));
        Raw raw = runner.call(session.id, "check_order", values);
        if (raw == null) return List.of();
        OutputValidator.Checked<JSONObject> checked = validator.questions(raw.json, "issues", ids(eventsByX), 5);
        raw.log(checked.summary());
        return checked.items().stream().map(i -> new OrderIssue(i.optString("stickyId"), i.getString("question"))).toList();
    }

    /** Aggregate candidates with a reason each (P3). Rejected reasons from people are passed back in. */
    public List<GroupProposal> proposeGroups(Session session, List<Sticky> events, List<String> rejectedReasons) {
        Map<String, String> values = ctx.base(session);
        values.put("events", ctx.stickies(events));
        values.put("rejected", ctx.lines(rejectedReasons));
        Raw raw = runner.call(session.id, "propose_groups", values);
        if (raw == null) return List.of();
        OutputValidator.Checked<JSONObject> checked = validator.groups(raw.json, ids(events));
        raw.log(checked.summary());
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
        Raw raw = runner.call(session.id, "summarize_thread", values);
        if (raw == null) return new Summary("", List.of(), List.of());
        raw.log(raw.json.has("summary") ? "ok" : "no summary");
        return new Summary(raw.json.optString("summary", ""),
                Texts.strings(raw.json.optJSONArray("decisionCandidates")), Texts.strings(raw.json.optJSONArray("termCandidates")));
    }

    /**
     * User story and Given-When-Then drafts for commands (SD5). Every draft must be reviewed by people.
     * rulesByCommand holds, per command id, the rules people kept on the canvas of the Aggregate that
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
        Raw raw = runner.call(session.id, "draft_backlog", values);
        if (raw == null) return List.of();
        Set<String> known = ids(commands);
        List<Story> out = new ArrayList<>();
        for (JSONObject s : Texts.objects(raw.json.optJSONArray("stories"))) {
            if (!known.contains(s.optString("commandId")) || s.optString("story").isBlank()) continue;
            out.add(new Story(s.getString("commandId"), s.getString("story"), Texts.strings(s.optJSONArray("criteria"))));
        }
        raw.log(out.size() + " stories kept");
        return out;
    }

    /**
     * A draft the stage reads itself: the answer to prompt task {task}, filled with these values besides the
     * session's own (stage, 主軸, range, mode). check says what is in the answer, for the call log, or null when it
     * cannot be used; then, and when the call failed, this is null too.
     */
    public JSONObject draft(Session session, String task, Map<String, String> values, Function<JSONObject, String> check) {
        Map<String, String> all = ctx.base(session);
        all.putAll(values);
        Raw raw = runner.call(session.id, task, all);
        if (raw == null) return null;
        String summary = check.apply(raw.json);
        raw.log(summary == null ? "unusable" : "ok: " + summary);
        return summary == null ? null : raw.json;
    }

    private static Set<String> ids(Collection<Sticky> stickies) {
        Set<String> ids = new HashSet<>();
        for (Sticky s : stickies) ids.add(s.id);
        return ids;
    }
}

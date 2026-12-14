package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Storming LLM toolkit. Each function returns proposals or questions only; it never posts to
 * Discord and never edits Miro. The caller (speech gate + a person's decision) decides what happens.
 * Every function works without Discord, so it can be run offline against the answer-key board.
 */
@Component
public class StormLlm {

    private final StormLlmClient client;
    private final PromptRegistry prompts;
    private final StormContextBuilder ctx;
    private final LlmCallLog callLog;
    private final OutputValidator validator;
    private final double minConfidence;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public StormLlm(StormLlmClient client, PromptRegistry prompts, StormContextBuilder ctx,
                    LlmCallLog callLog, OutputValidator validator, Environment env) {
        this.client = client;
        this.prompts = prompts;
        this.ctx = ctx;
        this.callLog = callLog;
        this.validator = validator;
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
     * A proposed timeline for the "排時間軸" step, in two calls: (1) phases, and every sticky to a phase, off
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
        Map<String, String> values = ctx.base(session);
        values.put("commands", ctx.stickies(commands));
        values.put("context", ctx.stickies(context));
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

    // ---------- plumbing ----------

    private static final class Raw {
        PromptRegistry.Prompt prompt;
        String model;
        String inputHash;
        String content;
        JSONObject json;
        long millis;
        int tokens;
        boolean cached;

        void log(LlmCallLog log, Session session, String validation) {
            log.write(session.id, prompt, model, inputHash, content, millis, tokens, cached, validation);
        }
    }

    private Raw call(Session session, String task, Map<String, String> values) {
        PromptRegistry.Prompt prompt = prompts.get(task);
        String user = prompt.user(values);
        Raw raw = new Raw();
        raw.prompt = prompt;
        raw.model = client.model();
        raw.inputHash = PromptRegistry.sha256(prompt.hash() + "|" + raw.model + "|" + user).substring(0, 16);
        try {
            String cachedContent = cache.get(raw.inputHash);
            if (cachedContent != null) {
                raw.content = cachedContent;
                raw.cached = true;
            } else {
                StormLlmClient.Result r = client.chatJson(prompt.system(), user);
                raw.content = r.content();
                raw.millis = r.millis();
                raw.tokens = r.tokens();
            }
            raw.json = new JSONObject(raw.content);
            if (!raw.cached) cache.put(raw.inputHash, raw.content);
            return raw;
        } catch (Exception e) {
            raw.content = raw.content == null ? "" : raw.content;
            callLog.write(session.id, prompt, raw.model, raw.inputHash, raw.content, raw.millis, raw.tokens, raw.cached,
                    "error: " + e.getClass().getSimpleName());
            System.out.println("[Storm] LLM task " + task + " failed: " + e.getClass().getSimpleName());
            return null;
        }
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

package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.llm.LlmRunner.Raw;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;

import java.util.*;
import java.util.function.Function;

/**
 * The timeline of 整理並排時間軸, in two calls: (1) phases, and every sticky to a phase, off the timeline, or attached
 * to an event; (2) the order inside each phase. Asking for one 75-item order in one call made models leave out branch
 * events and push them to the end. Stickies go out under short aliases (e1, o1): 19-digit Miro ids made the model drop
 * or repeat ids. Nothing moves until a person applies it.
 */
final class TimelineLlm {

    /** A phase that is cut again becomes at most this many. */
    private static final int MAX_SPLIT = 3;

    private final LlmRunner runner;
    private final StormContextBuilder ctx;

    TimelineLlm(LlmRunner runner, StormContextBuilder ctx) {
        this.runner = runner;
        this.ctx = ctx;
    }

    /** Null when the first call gave nothing usable. */
    TimelinePlan plan(Session session, String focus, List<Sticky> eventsByX, List<Sticky> others) {
        TimelineDraft draft = new TimelineDraft(eventsByX, others);
        Map<String, String> values = values(session, focus);
        values.put("events", draft.eventLines());
        values.put("others", draft.otherLines());
        Raw phases = runner.call(session.id, "timeline_phases", values);
        if (phases == null) return null;
        boolean ok = draft.readPhases(phases.json);
        phases.log(!ok ? "rejected: no phases or fewer than half of the events answered" : problems(draft.problems()));
        if (!ok) return null;

        values = values(session, focus);
        values.put("phases", draft.phaseLines());
        Raw order = runner.call(session.id, "timeline_order", values);
        int before = draft.problems().size();
        draft.readOrder(order == null ? null : order.json);   // without an answer, each phase keeps board order
        if (order != null) order.log(problems(draft.problems().subList(before, draft.problems().size())));

        Map<String, String> texts = new HashMap<>();
        eventsByX.forEach(s -> texts.put(s.id, s.text));
        others.forEach(s -> texts.put(s.id, s.text));
        return splitBigPhases(session, focus, draft.finish(), id -> texts.getOrDefault(id, ""));
    }

    /** A phase too big to talk about in one go: the bot cuts it again itself (people can merge it back). */
    private TimelinePlan splitBigPhases(Session session, String focus, TimelinePlan plan, Function<String, String> textOf) {
        for (int k = plan.phases().size() - 1; k >= 0; k--) {
            TimelinePlan.Phase big = plan.phases().get(k);
            if (big.size() <= TimelinePlan.MAX_PHASE) continue;
            TimelinePlan split = split(session, focus, plan, k, textOf);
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
    TimelinePlan split(Session session, String focus, TimelinePlan plan, int k, Function<String, String> textOf) {
        if (k < 0 || k >= plan.phases().size()) return null;
        TimelinePlan.SplitInput input = plan.splitInput(k, textOf);
        Map<String, String> values = values(session, focus);
        values.put("segment", input.text());
        Raw raw = runner.call(session.id, "timeline_split", values);
        if (raw == null) return null;
        TimelinePlan split = plan.splitBy(k, raw.json, input.idOf(), textOf);
        int parts = split == null ? 0 : split.phases().size() - plan.phases().size() + 1;
        raw.log(split == null ? "rejected: parts missing, unknown or out of order"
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

    /** The 主軸 is given, not read from the session: a source version is cut by its own, not the new session's narrower one. */
    private Map<String, String> values(Session session, String focus) {
        Map<String, String> values = ctx.base(session);
        values.put("focus", focus == null || focus.isBlank() ? "（未提供）" : focus);
        return values;
    }

    private static String problems(List<String> problems) {
        return problems.isEmpty() ? "ok" : String.join("; ", problems);
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.PeopleDraft;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.StickyQuestions;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.TimelineStep;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Proposals;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;

import java.util.*;

/**
 * Moving through the steps: [下一步], and what the bot does on entering each step (the checks and questions of
 * Big Picture and Process Modelling; Software Design and the flow diagram are their own services). Also the
 * brainstorm polling that offers to end Brainstorming when new stickies slow down.
 */
public class StepRunner {

    public static final int HOTSPOT_VOTES = 3;
    private static final int WALL_PART = 8;

    private final StormKit kit;
    private final StormLlm llm;
    private final SessionSetup setup;
    private final StickyQuestions questions;
    private final TimelineStep timeline;
    private final PeopleDraft people;
    private final StormDesignService design;
    private final StormFlowService flow;

    StepRunner(StormKit kit, StormLlm llm, SessionSetup setup, StickyQuestions questions, TimelineStep timeline,
               PeopleDraft people, StormDesignService design, StormFlowService flow) {
        this.kit = kit;
        this.llm = llm;
        this.setup = setup;
        this.questions = questions;
        this.timeline = timeline;
        this.people = people;
        this.design = design;
        this.flow = flow;
    }

    void buttons(ButtonTable t) {
        t.on("next", (s, actor, name, b) -> onNextButton(s, actor, b), "進入下一步");
        t.on("end", this::onEndBrainstorm, (s, b) -> "yes".equals(b.arg(0)) ? "結束 Brainstorming" : "再等等");
        t.on("tlgo", (s, actor, name, b) -> onStartTimeline(s, actor), "開始排時間軸");
        t.on("p", (s, actor, name, b) -> {
            ButtonResult r = questions.answer(s, actor, name, b.arg(0), b.arg(1));
            afterCleanupAnswer(s);
            return r;
        }, StickyQuestions::answerLabel);
        t.on("vote", (s, actor, name, b) -> onVote(s, actor, b), "投票");
        t.on("recheck", (s, actor, name, b) -> recheck(s, name), "重新檢查");
        t.on("cf", this::onConfirm, (s, b) -> "確認第 " + b.arg(0) + " 段");
    }

    // ---------------- moving on ----------------

    private Answer next(Session s, String actor) {
        if (!s.isFacilitator(actor)) return Answer.no("只有主持人可以進入下一步。");
        if (s.step == Step.CLOSED) return Answer.no("這場已經結束。");
        if (!SessionSetup.modeDecided(s)) {
            String err = setup.finalizeMode(s, actor);
            if (err != null) return Answer.no(err);
        }
        Step next = s.step.next();
        if (next == null) return Answer.no("這是最後一步了，請用 /storming close 結束。");
        claimTimelineStart(s); // moving on without the timeline: nothing waits for it any more
        s.step = next;
        s.stepStartedAt = System.currentTimeMillis();
        kit.store.save(s);
        kit.store.log(s.id, actor, "storm_next", Map.of("step", next.name()));
        kit.msg.post(s, StepGuide.intro(next, StormTemplate.of(s).readsBoard));
        try {
            enter(s);
        } catch (Exception e) {
            kit.msg.post(s, "這一步的檢查沒跑完：" + e.getMessage());
            System.out.println("[Storm] enterStep failed: " + e);
        }
        postNextButton(s);
        return Answer.done("已進入「" + next.label + "」。");
    }

    /**
     * The facilitator's way forward, posted after each step's own messages: [下一步：…] carries the step it
     * leads to, so a button left on an older message does nothing once the session has moved on.
     */
    void postNextButton(Session s) {
        Step next = s.step.next();
        if (next == null) {
            kit.msg.post(s, "這是最後一步，做完主持人用 `/storming close` 結束並鎖定。");
            return;
        }
        List<Button> buttons = new ArrayList<>(List.of(Button.primary(StormIds.button(s, "next", next.name()), "下一步：" + next.label)));
        if (StormTemplate.of(s).readsBoard && s.step == Step.SD_AGGREGATES)
            buttons.add(Button.secondary(StormIds.button(s, "agg", "propose"), "重新分群"));
        else if (StormTemplate.of(s).readsBoard && s.step == Step.SD_CANVAS)
            buttons.add(Button.secondary(StormIds.button(s, "agg", "canvas"), "重新起草全部畫布"));
        kit.msg.post(s, "做完這一步，主持人按：", buttons);
    }

    /** st:{session}:next:{step it leads to}. */
    private ButtonResult onNextButton(Session s, String actor, Press b) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("只有主持人可以進入下一步。");
        Step expected = s.step.next();
        if (s.step == Step.CLOSED || expected == null || !expected.name().equals(stepName(b.arg(0))))
            return ButtonResult.expired("這個按鈕已經過期，現在在「" + s.step.label + "」。");
        return next(s, actor).press(ButtonResult.done("主持人進入「" + expected.label + "」"));
    }

    /** st:{session}:end:yes|wait, the offer to end Brainstorming. */
    private ButtonResult onEndBrainstorm(Session s, String actor, String actorName, Press b) {
        // an offer left on an older message must not move the session on once more
        if (!polled(s)) return ButtonResult.expired("這個按鈕已經過期，現在在「" + s.step.label + "」。");
        if ("wait".equals(b.arg(0))) {
            kit.store.log(s.id, actor, "brainstorm_wait", Map.of());
            return ButtonResult.done(actorName + "：再等等");
        }
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定是否結束。");
        kit.decide(s, "END_BRAINSTORM", List.of(), "結束", null, actor);
        return next(s, actor).press(ButtonResult.done("主持人結束了 Brainstorming"));
    }

    private void enter(Session s) {
        StormTemplate tpl = StormTemplate.of(s);
        if (!tpl.readsBoard) {
            kit.msg.post(s, "（「" + tpl.label + "」我只提供範例、不讀白板，這一步不提問。）");
            return;
        }
        switch (s.step) {
            case BP_BRAINSTORM -> markBaseline(s);
            case PM_EVENTS -> {
                markBaseline(s);
                if (s.scope != null && s.scope.confirmed())
                    kit.msg.post(s, "📌 只寫「" + s.scope.start + "」到「" + s.scope.end + "」之間的事件"
                            + (s.scope.excludes.isEmpty() ? "" : "（不談：" + String.join("、", s.scope.excludes) + "）") + "。");
            }
            case BP_GAPS, PM_EXCEPTIONS -> gaps(s);
            case BP_TIMELINE -> cleanupThenTimeline(s);
            case BP_PEOPLE -> people(s);
            case BP_HOTSPOTS -> hotspots(s);
            case BP_VOTING -> voting(s);
            case PM_TRIGGERS -> triggers(s);
            case PM_CONFIRM -> confirm(s);
            case PM_FLOW -> flow.propose(s);
            case SD_AGGREGATES -> design.proposeGroups(s);
            case SD_RULES -> design.checkRules(s, true);
            case SD_CANVAS -> design.canvas(s, null, null);
            case SD_CONTEXTS -> design.proposeContexts(s);
            case SD_EXPORT -> design.exportBacklog(s);
            default -> {
            }
        }
    }

    /** A [下一步] button's step name; an old 整理重複與雜訊 button counts as the step it became part of. */
    private static String stepName(String arg) {
        try {
            return Step.fromName(arg).name();
        } catch (IllegalArgumentException e) {
            return arg;
        }
    }

    // ---------------- 整理並排時間軸 ----------------

    /**
     * 整理 first: the bot asks about duplicates and noise. The timeline is cut once every asked question is
     * answered, or when the facilitator presses [開始排時間軸]; with nothing to ask it is cut right away.
     */
    private void cleanupThenTimeline(Session s) {
        questions.cleanup(s);
        if (!StickyQuestions.cleanupOpen(s)) {
            proposeTimeline(s);
            return;
        }
        kit.proposal(s, Proposals.TIMELINE_WAIT, null, List.of(), null, 0);
        kit.store.save(s);
        kit.msg.post(s, "問題都答完我就排時間軸；主持人也可以先按［開始排時間軸］，沒答的之後還能回。",
                List.of(Button.primary(StormIds.button(s, "tlgo"), "開始排時間軸")));
    }

    private void proposeTimeline(Session s) {
        kit.msg.post(s, "切段、排順序中（約半分鐘）…");
        Answer r = timeline.propose(s);
        if (!r.done()) kit.msg.post(s, r.text());
    }

    /** st:{session}:tlgo, [開始排時間軸]: the facilitator does not wait for the rest of the cleanup answers. */
    private ButtonResult onStartTimeline(Session s, String actor) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定什麼時候開始排。");
        if (s.step != Step.BP_TIMELINE) return ButtonResult.expired("這個按鈕已經過期，現在在「" + s.step.label + "」。");
        if (!claimTimelineStart(s)) return ButtonResult.expired("時間軸已經開始排了；要重排用 `/storming timeline arrange`。");
        proposeTimeline(s);
        return ButtonResult.done("主持人開始排時間軸");
    }

    /** After a cleanup answer: the last open question starts the timeline. */
    private void afterCleanupAnswer(Session s) {
        if (s.step != Step.BP_TIMELINE || StickyQuestions.cleanupOpen(s) || !claimTimelineStart(s)) return;
        proposeTimeline(s);
    }

    /**
     * Marks the waiting timeline as started (by the button, the last answer or /storming timeline arrange); false
     * when nothing was waiting, so it is cut only once.
     */
    boolean claimTimelineStart(Session s) {
        if (!Proposals.settle(s, Proposals.TIMELINE_WAIT)) return false;
        kit.store.save(s);
        return true;
    }

    // ---------------- Brainstorming ----------------

    /** Stickies already on the board when Brainstorming starts do not count as new. */
    private void markBaseline(Session s) {
        BoardSnapshot snap = kit.readQuiet(s);
        if (snap == null) return;
        for (Sticky st : snap.stickies()) s.stickyFirstSeen.putIfAbsent(st.id, 0L);
        kit.store.save(s);
    }

    /** True for a session whose board is polled while people brainstorm. */
    static boolean polled(Session s) {
        return (s.step == Step.BP_BRAINSTORM || s.step == Step.PM_EVENTS) && StormTemplate.of(s).readsBoard;
    }

    /** One poll: notes new stickies, and when they slow down asks the facilitator whether to end Brainstorming. */
    void poll(Session s) {
        BoardSnapshot snap = kit.readQuiet(s);
        if (snap == null) return;
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Sticky st : snap.stickies()) if (s.stickyFirstSeen.putIfAbsent(st.id, now) == null) changed = true;
        List<Long> seen = s.stickyFirstSeen.values().stream().filter(t -> t > 0).toList();
        if (StormRules.slowedDown(seen, s.stepStartedAt, now) && now - s.lastSlowdownProposalAt > 5 * 60_000L
                && SpeechGate.allow(s, SpeechGate.Kind.SLOWDOWN_PROPOSAL)) {
            s.lastSlowdownProposalAt = now;
            changed = true;
            long recent = seen.stream().filter(t -> t > now - 2 * 60_000L).count();
            kit.msg.post(s, "最近 2 分鐘只新增 " + recent + " 張，要結束發想嗎？（主持人決定）",
                    List.of(Button.primary(StormIds.button(s, "end", "yes"), "結束"), Button.secondary(StormIds.button(s, "end", "wait"), "再等等")));
            kit.store.log(s.id, "bot", "slowdown_proposal", Map.of("recent", recent, "total", seen.size()));
        }
        if (changed) kit.store.save(s);
    }

    // ---------------- Big Picture checks ----------------

    private void gaps(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.GAP_QUESTION)) return;
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        List<Sticky> events = StormRules.byX(snap.ofType(StickyType.EVENT));
        if (events.isEmpty()) {
            kit.msg.post(s, "白板上還沒有事件。");
            return;
        }
        List<StormLlm.GapQuestion> gaps = llm.findGaps(s, events);
        if (gaps.isEmpty()) kit.msg.post(s, "我沒有看到明顯的缺口。");
        for (StormLlm.GapQuestion g : gaps) {
            Proposal p = kit.proposal(s, Proposals.GAP, null, g.afterStickyId() == null ? List.of() : List.of(g.afterStickyId()), g.question(), 0);
            p.messageId = "posted";
            String why = s.mode == Mode.NOVICE && !g.reason().isBlank() ? "\n為什麼：" + g.reason() : "";
            kit.msg.post(s, g.question() + why, List.of(
                    StickyQuestions.answerButton(Button::primary, s, p, "filled", "補上了"),
                    StickyQuestions.answerButton(Button::secondary, s, p, "unknown", "沒人知道，列為待查")));
        }
        if (s.step == Step.PM_EXCEPTIONS) {
            List<OpenItem> open = s.openItems.stream().filter(o -> "OPEN".equals(o.status)).toList();
            if (!open.isEmpty()) {
                StringBuilder sb = new StringBuilder("目前未解決的 Hot Spot：");
                open.forEach(o -> sb.append("\n- ").append(o.text).append(o.ownerId == null ? "（還沒有負責人）" : "（<@" + o.ownerId + ">）"));
                kit.msg.post(s, sb.toString());
            }
        }
        kit.store.save(s);
    }

    /**
     * The AI drafts who does what and which outside systems are touched (PeopleDraft). The order is checked only
     * when the bot did not lay out the timeline itself; the people who wrote little are asked privately.
     */
    private void people(Session s) {
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        people.propose(s);
        if (s.timeline == null && SpeechGate.allow(s, SpeechGate.Kind.ORDER_QUESTION)) {
            for (StormLlm.OrderIssue issue : llm.checkOrder(s, StormRules.byX(snap.ofType(StickyType.EVENT)))) {
                Proposal p = kit.proposal(s, Proposals.ORDER, null, issue.stickyId().isBlank() ? List.of() : List.of(issue.stickyId()), issue.question(), 0);
                p.messageId = "posted";
                kit.msg.post(s, issue.question(), List.of(StickyQuestions.answerButton(Button::primary, s, p, "skip", "已調整"),
                        StickyQuestions.answerButton(Button::secondary, s, p, "keep", "不用改")));
            }
        }
        if (SpeechGate.allow(s, SpeechGate.Kind.PEOPLE_QUESTION)) {
            questions.releaseLater(s, "external_system", snap);
            // privately, so the thread is not filled with reminders
            boolean drafted = Proposals.anyOpen(s, Proposals.PEOPLE);
            String text = drafted ? "AI 猜的人員和外部系統，你熟悉的部分有沒有不對或漏掉的？可以在討論串按［提出修改］。"
                    : "有要補的人員或外部系統嗎？你熟悉的部分可能還沒人寫到。";
            for (String id : quietParticipants(s, snap)) kit.msg.dm(id, "（" + s.name + "）" + text);
        }
        kit.store.save(s);
    }

    /** Joined people who wrote less than half the median number of stickies. */
    private static List<String> quietParticipants(Session s, BoardSnapshot snap) {
        Map<String, Integer> counts = new HashMap<>();
        for (Sticky st : snap.stickies()) if (st.authorMiroId != null) counts.merge(st.authorMiroId, 1, Integer::sum);
        List<Participant> mapped = s.participants.values().stream().filter(p -> p.miroUserId != null && p.role != Role.OBSERVER).toList();
        if (mapped.size() < 2) return List.of();
        List<Integer> sorted = mapped.stream().map(p -> counts.getOrDefault(p.miroUserId, 0)).sorted().toList();
        int median = sorted.get(sorted.size() / 2);
        return mapped.stream().filter(p -> counts.getOrDefault(p.miroUserId, 0) < median / 2.0).map(p -> p.discordId).toList();
    }

    private void hotspots(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.HOTSPOT_QUESTION)) return;
        BoardSnapshot snap = kit.read(s);
        questions.releaseLater(s, "question", snap);
        List<String> pivotal = TimelineStep.pivotalTexts(s, snap);
        if (!pivotal.isEmpty())
            kit.msg.post(s, "關鍵事件（切時間軸時定的，分隔線前那張）：" + String.join("、", pivotal) + "。");
        else if (s.mode == Mode.NOVICE) kit.msg.post(s, "哪幾個事件改變了流程的走向？在那幾張旁標上「關鍵事件」。");
        kit.store.save(s);
    }

    private void voting(Session s) {
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        List<Sticky> hot = snap.ofType(StickyType.HOTSPOT);
        if (hot.isEmpty()) {
            kit.msg.post(s, "白板上沒有 Hot Spot，沒有東西可以投票。");
            return;
        }
        kit.msg.post(s, "投票：每人 " + HOTSPOT_VOTES + " 票，再按一次取消。");
        for (int i = 0; i < hot.size(); i += 25) {
            List<Button> buttons = new ArrayList<>();
            for (Sticky h : hot.subList(i, Math.min(hot.size(), i + 25)))
                buttons.add(Button.secondary(StormIds.button(s, "vote", h.id), StormKit.truncate(h.text, 78)));
            kit.msg.post(s, "Hot Spot（" + (i + 1) + "–" + Math.min(hot.size(), i + 25) + "）", buttons);
        }
    }

    /** st:{session}:vote:{sticky}: a toggle, at most HOTSPOT_VOTES each. */
    private ButtonResult onVote(Session s, String actor, Press b) {
        String sticky = b.arg(0);
        List<String> mine = s.hotspotVotes.computeIfAbsent(actor, k -> new ArrayList<>());
        if (mine.contains(sticky)) mine.remove(sticky);
        else if (mine.size() >= HOTSPOT_VOTES) return ButtonResult.reply("每人最多 " + HOTSPOT_VOTES + " 票，先取消一票再投。");
        else mine.add(sticky);
        kit.store.save(s);
        kit.store.log(s.id, actor, "vote", Map.of("votes", new ArrayList<>(mine)));
        return ButtonResult.reply("你目前投了 " + mine.size() + " 票。");
    }

    // ---------------- Process Modelling checks ----------------

    /** False when nothing was reported: another step by now, or the board could not be read. */
    private boolean triggers(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.TRIGGER_REPORT)) return false;
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return false;
        int events = snap.ofType(StickyType.EVENT).size();
        List<Sticky> noCommand = StormRules.eventsMissingCommand(snap.stickies());
        List<Sticky> noActor = StormRules.commandsMissingActor(snap.stickies());
        StringBuilder sb = new StringBuilder("已補齊 " + (events - noCommand.size()) + "／" + events + " 個事件的 Command。");
        if (!noCommand.isEmpty()) {
            sb.append("\n還沒有 Command 的事件：").append(String.join("、", noCommand.stream().map(x -> "「" + x.text + "」").toList()));
            if (s.mode == Mode.NOVICE) sb.append("\n（Command 貼在事件左邊）");
        }
        if (!noActor.isEmpty())
            sb.append("\n還沒有 Actor 的 Command：").append(String.join("、", noActor.stream().map(x -> "「" + x.text + "」").toList()));
        kit.msg.post(s, sb.toString(), List.of(Button.secondary(StormIds.button(s, "recheck"), "重新檢查")));
        return true;
    }

    /** [重新檢查] under the trigger report: the new report has a button of its own. */
    private ButtonResult recheck(Session s, String actorName) {
        return triggers(s) ? ButtonResult.done(actorName + " 重新檢查了，新的結果在下面")
                : ButtonResult.reply("沒有重新檢查：讀不到白板，或現在已經不在「" + Step.PM_TRIGGERS.label + "」這一步。");
    }

    private void confirm(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.CONFIRM_CHECKLIST)) return;
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        List<Sticky> events = StormRules.byX(snap.ofType(StickyType.EVENT));
        kit.msg.post(s, "請領域專家逐段確認：");
        for (int i = 0; i < events.size(); i += WALL_PART) {
            List<Sticky> part = events.subList(i, Math.min(events.size(), i + WALL_PART));
            String number = String.valueOf(i / WALL_PART + 1);
            kit.msg.post(s, number + ". " + String.join(" → ", part.stream().map(x -> x.text).toList()),
                    List.of(Button.success(StormIds.button(s, "cf", number), "確認這一段")));
        }
    }

    /** st:{session}:cf:{part}: a domain expert confirms one part of the wall. */
    private ButtonResult onConfirm(Session s, String actor, String actorName, Press b) {
        if (!StormKit.leads(s, actor)) return ButtonResult.reply("請由領域專家確認。");
        kit.decide(s, "CONFIRM", List.of(), "第 " + b.arg(0) + " 段", null, actor);
        return ButtonResult.done(actorName + " 已確認");
    }
}

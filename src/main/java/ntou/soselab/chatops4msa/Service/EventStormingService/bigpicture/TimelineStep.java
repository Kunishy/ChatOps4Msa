package ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Proposals;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;
import java.util.function.Function;

/**
 * 排時間軸 (/storming timeline arrange, and in 整理並排時間軸 once the cleanup questions are answered). The bot cuts
 * the timeline into phases, orders the events in each, and posts it; the facilitator merges or splits phases with the
 * menus, people answer the questions only they can, and nothing on the board moves until the facilitator presses [全部照這樣，套用到白板].
 */
public class TimelineStep {

    private final StormKit kit;
    private final StormLlm llm;
    private final MiroEditor editor;

    public TimelineStep(StormKit kit, StormLlm llm, MiroEditor editor) {
        this.kit = kit;
        this.llm = llm;
        this.editor = editor;
    }

    public void buttons(ButtonTable t) {
        t.on("tl", this::onButton, (s, b) -> "cancel".equals(b.arg(1)) ? "不套用時間軸"
                : "q".equals(b.arg(1)) ? "回答時間軸的問題" : "套用時間軸");
    }

    /** /storming timeline arrange. */
    public Answer arrange(Session s, String actor) {
        if (StormKit.demoOnly(s) != null) return Answer.no(StormKit.demoOnly(s));
        if (!StormKit.takesPart(s, actor)) return Answer.no("請先 /storming join 再排時間軸。");
        return propose(s);
    }

    /** Cuts, orders and posts a new proposal; an older open proposal is replaced. */
    public Answer propose(Session s) {
        if (s.stage == Stage.DESIGN) return Answer.no("Software Design 不需要排時間軸。");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        List<Sticky> events = StormRules.byX(snap.ofType(StickyType.EVENT));
        if (events.size() < 2) return Answer.no("白板上的事件不到兩張，不需要排。");
        Set<String> eventFrames = new HashSet<>();
        events.forEach(e -> eventFrames.add(String.valueOf(e.parentFrameId)));
        List<Sticky> others = StormRules.byX(snap.stickies().stream()
                .filter(x -> x.type != StickyType.EVENT && eventFrames.contains(String.valueOf(x.parentFrameId))).toList());
        TimelinePlan plan = llm.planTimeline(s, events, others);
        if (plan == null) return Answer.no("這次沒有切出時間軸（LLM 沒有回傳可用的結果），可以用 /storming timeline arrange 再試一次。");
        List<Sticky> seen = new ArrayList<>(events);
        seen.addAll(others);
        Proposals.settle(s, Proposals.TIMELINE);
        post(s, snap, TimelinePlan.withSeen(plan.toJson(), seen), null, plan.fixes());
        kit.store.save(s);
        return Answer.done("已提出時間軸，請主持人決定。");
    }

    /**
     * Posts a timeline proposal: the phases (with the merge and split menus and the apply button), then the
     * questions only people can answer, one row of buttons each.
     */
    private Proposal post(Session s, BoardSnapshot snap, String planJson, String header, List<String> fixes) {
        TimelinePlan stored = TimelinePlan.fromJson(planJson);
        // the bot's own fixes are shown once, with the plan they were made on; they are not stored
        TimelinePlan plan = new TimelinePlan(stored.phases(), stored.off(), stored.attach(), stored.unsure(),
                stored.wrongColor(), stored.problems(), stored.questions(), fixes);
        TimelineLayout.Result layout = TimelineLayout.compute(plan, snap.stickies(), snap.frames());
        Proposal p = kit.proposal(s, Proposals.TIMELINE, null, plan.eventIdsInOrder(), planJson, 0);
        p.messageId = "posted";
        String text = (header == null ? "" : header + "\n\n") + TimelineText.proposal(plan, snap.stickies(), layout, s.mode);
        List<ActionRow> rows = new ArrayList<>();
        int n = plan.phases().size();
        if (n > 1) {
            StringSelectMenu.Builder merge = StringSelectMenu.create(StormIds.menu(StormIds.TIMELINE_MENU, s, p.id, "merge"))
                    .setPlaceholder("拿掉某個切點（兩段合併）");
            for (int k = 0; k + 1 < n && k < 25; k++) {
                TimelinePlan.Phase a = plan.phases().get(k), b = plan.phases().get(k + 1);
                merge.addOption(StormKit.truncate("拿掉第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點", 100), String.valueOf(k),
                        StormKit.truncate("合併成「" + a.name() + "與" + b.name() + "」（" + (a.size() + b.size()) + " 張）", 100));
            }
            rows.add(ActionRow.of(merge.build()));
        }
        StringSelectMenu.Builder split = StringSelectMenu.create(StormIds.menu(StormIds.TIMELINE_MENU, s, p.id, "split")).setPlaceholder("某段再切");
        for (int k = 0; k < n && k < 25; k++) {
            TimelinePlan.Phase ph = plan.phases().get(k);
            if (ph.columns().size() < 2) continue;
            split.addOption(StormKit.truncate("第 " + (k + 1) + " 段「" + ph.name() + "」（" + ph.size() + " 張）", 100), String.valueOf(k),
                    ph.size() > TimelinePlan.MAX_PHASE ? "偏大，建議再切" : null);
        }
        if (!split.getOptions().isEmpty()) rows.add(ActionRow.of(split.build()));
        rows.add(ActionRow.of(
                Button.primary(StormIds.button(s, "tl", p.id, "apply"), "全部照這樣，套用到白板"),
                Button.secondary(StormIds.button(s, "tl", p.id, "cancel"), "不用")));
        kit.msg.postRows(s, text, rows);

        String questions = TimelineText.questions(plan, snap.stickies());
        if (questions != null) {
            List<ActionRow> qRows = new ArrayList<>();
            int shown = 1;
            for (int i = 0; i < plan.questions().size() && qRows.size() < 5; i++) {
                TimelinePlan.Question q = plan.questions().get(i);
                if (q.answered()) continue;
                List<Button> pair = new ArrayList<>();
                for (int phase : new int[]{Math.min(q.phase(), q.alt()), Math.max(q.phase(), q.alt())})
                    pair.add(Button.secondary(StormIds.button(s, "tl", p.id, "q", String.valueOf(i), String.valueOf(phase)),
                            StormKit.truncate(shown + ". 第 " + (phase + 1) + " 段「" + plan.phases().get(phase).name() + "」", 80)));
                qRows.add(ActionRow.of(pair));
                shown++;
            }
            kit.msg.postRows(s, questions, qRows);
        }
        return p;
    }

    /** Merge or split from the menus: a new proposal replaces the old one. Only the facilitator decides the cut. */
    public ButtonResult menu(Session s, String actor, String actorName, String proposalId, String what, int k) {
        Proposal p = Proposals.open(s, Proposals.TIMELINE, proposalId);
        if (p == null) return ButtonResult.reply("這個時間軸提案已經處理過了。");
        if (!s.isFacilitator(actor)) return ButtonResult.reply("怎麼切由主持人決定；有意見可以在討論串說。");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return ButtonResult.reply("讀不到白板。");
        TimelinePlan plan = TimelinePlan.fromJson(p.text);
        if (k < 0 || k >= plan.phases().size() || ("merge".equals(what) && k + 1 >= plan.phases().size())) return ButtonResult.reply("這個選項已經失效。");
        Function<String, String> textOf = textOf(snap);
        TimelinePlan next;
        String header;
        if ("merge".equals(what)) {
            next = plan.merge(k, textOf);
            header = "→ <@" + actor + "> 拿掉了第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點，合併成「" + next.phases().get(k).name() + "」。新的切法：";
        } else {
            next = llm.splitPhase(s, s.focus, plan, k, textOf);
            if (next == null) return ButtonResult.reply("這次沒有切出來（LLM 沒有回傳可用的結果），可以再選一次。");
            int parts = next.phases().size() - plan.phases().size() + 1;
            header = "→ <@" + actor + "> 請我把第 " + (k + 1) + " 段「" + plan.phases().get(k).name() + "」再切，我切成 " + parts + " 段。新的切法：";
        }
        p.resolved = true;
        kit.decide(s, "merge".equals(what) ? "TIMELINE_MERGE" : "TIMELINE_SPLIT", List.of(), header, null, actor);
        post(s, snap, keepSeen(p.text, next.toJson()), header, next.fixes());
        kit.store.save(s);
        return ButtonResult.done(actorName + " 改了切法，新的提案在下面");
    }

    /** st:{session}:tl:{proposal}:apply | cancel | q:{question}:{phase}. */
    private ButtonResult onButton(Session s, String actor, String actorName, Press b) {
        Proposal p = Proposals.open(s, Proposals.TIMELINE, b.arg(0));
        if (p == null) return ButtonResult.reply("這個時間軸提案已經處理過了。");
        if ("q".equals(b.arg(1)) && b.args().size() > 3)
            return answer(s, p, actor, actorName, b.intArg(2, -1), b.intArg(3, -1));
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定是否套用。");
        if ("cancel".equals(b.arg(1))) {
            p.resolved = true;
            kit.decide(s, "TIMELINE_CANCEL", List.of(), "不套用", null, actor);
            return ButtonResult.done("主持人選擇不套用");
        }
        return apply(s, p, actor);
    }

    /** Someone answered which of two phases an event belongs to. Anyone who joined may answer. */
    private ButtonResult answer(Session s, Proposal p, String actor, String actorName, int i, int phase) {
        if (!StormKit.takesPart(s, actor)) return ButtonResult.reply("請先 /storming join 再回答。");
        TimelinePlan plan = TimelinePlan.fromJson(p.text);
        if (i < 0 || i >= plan.questions().size() || phase < 0 || phase >= plan.phases().size()) return ButtonResult.reply("這題已經失效。");
        BoardSnapshot snap = kit.read(s);
        TimelinePlan next = plan.answer(i, phase, snap == null ? id -> "" : textOf(snap));
        p.text = keepSeen(p.text, next.toJson());
        kit.decide(s, "TIMELINE_ANSWER", List.of(plan.questions().get(i).id()), "第 " + (phase + 1) + " 段", null, actor);
        return ButtonResult.answered(actorName + "：第 " + (phase + 1) + " 段「" + plan.phases().get(phase).name() + "」");
    }

    /**
     * Moves the stickies to the proposed layout, computed again from the board as it is now (stickies that were
     * deleted are skipped, new ones go under the timeline), then puts the phase titles and the lines between
     * phases on the board (replacing the ones from an earlier arrange). Grows the frame first when needed;
     * all of it is undoable.
     */
    private ButtonResult apply(Session s, Proposal p, String actor) {
        BoardSnapshot snap = kit.read(s);
        String token = kit.token(s);
        if (snap == null || token == null) return ButtonResult.reply("讀不到白板，沒有套用。");
        TimelinePlan plan = TimelinePlan.fromJson(p.text);
        TimelineLayout.Result layout = TimelineLayout.compute(plan, snap.stickies(), snap.frames());
        if (layout.moves().isEmpty() && !s.timelineLabels.isEmpty()) {
            p.resolved = true;
            s.timeline = p.text;
            return ButtonResult.done("白板已經是這個排法了，沒有需要移動的便利貼。");
        }
        if (layout.growsFrame()) {
            BoardReader.Frame frame = snap.frames().get(layout.frameId());
            try {
                editor.resizeFrame(token, s.boardId, frame, layout.newWidth(), layout.newHeight());
            } catch (MiroClient.MiroApiException e) {
                return ButtonResult.reply("白板框沒辦法加大（" + e.toUserMessage() + "），所以沒有移動任何便利貼。可以先手動把白板框拉大，再按一次。");
            }
        }
        Map<String, Sticky> byId = StormKit.byId(snap);
        int moved = 0;
        List<String> failed = new ArrayList<>();
        for (TimelineLayout.Move m : layout.moves()) {
            try {
                editor.setPosition(token, s.boardId, m.id(), m.x(), m.y(), m.fromX(), m.fromY());
                moved++;
            } catch (MiroClient.MiroApiException e) {
                failed.add(byId.get(m.id()) == null ? m.id() : byId.get(m.id()).text);
            }
        }
        // titles and lines: the old ones go first, so the board never shows two sets
        for (String old : s.timelineLabels) MiroEditor.deleteIfThere(() -> editor.deleteLabel(token, s.boardId, old));
        s.timelineLabels = new ArrayList<>();
        int labelsFailed = 0;
        for (MiroEditor.Label label : layout.labels()) {
            String created = MiroEditor.tried(() -> editor.createLabel(token, s.boardId, layout.frameId(), label));
            if (created != null) s.timelineLabels.add(created);
            else labelsFailed++;
        }
        p.resolved = true;
        s.timeline = p.text;   // kept with the locked version: the segments a Process Modelling session picks from
        kit.decide(s, "TIMELINE_APPLY", p.stickyIds, "移動 " + moved + " 張", null, actor);
        List<String> pivotal = plan.pivotal().stream().map(id -> byId.get(id) == null ? null : byId.get(id).text)
                .filter(Objects::nonNull).toList();
        String note = "已排好時間軸：" + plan.phases().size() + " 段，移動了 " + moved + " 張"
                + (layout.growsFrame() ? "，白板框加大到 " + Math.round(layout.newWidth()) + "×" + Math.round(layout.newHeight()) : "")
                + (pivotal.isEmpty() ? "" : "\n關鍵事件（段和段之間的分隔線前那張）：" + String.join("、", pivotal))
                + (layout.sideRow().isEmpty() ? "" : "\n時間軸下方那一排是沒有排進時間軸的 " + layout.sideRow().size() + " 張")
                + (layout.notInFrame().isEmpty() ? "" : "\n有 " + layout.notInFrame().size() + " 張事件不在同一個白板框裡，沒有移動")
                + (layout.gone().isEmpty() ? "" : "\n有 " + layout.gone().size() + " 張提案裡的事件已經不在白板上")
                + (failed.isEmpty() ? "" : "\n有 " + failed.size() + " 張移動失敗：" + String.join("、", failed))
                + (labelsFailed == 0 ? "" : "\n有 " + labelsFailed + " 個段名或分隔線沒有放上去")
                + "\n可以 /storming undo 還原。";
        kit.msg.post(s, note);
        return ButtonResult.done("主持人套用了這個順序");
    }

    /** The pivotal events of the applied timeline that are still on the board. */
    public static List<String> pivotalTexts(Session s, BoardSnapshot snap) {
        if (s.timeline == null || snap == null) return List.of();
        Map<String, Sticky> byId = StormKit.byId(snap);
        try {
            return TimelinePlan.fromJson(s.timeline).pivotal().stream().map(byId::get).filter(Objects::nonNull).map(x -> x.text).filter(Objects::nonNull).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** "seen" (the stickies the plan was made from) is kept when the plan changes. */
    private static String keepSeen(String oldJson, String newJson) {
        JSONArray seen = new JSONObject(oldJson).optJSONArray("seen");
        return seen == null ? newJson : new JSONObject(newJson).put("seen", seen).toString();
    }

    private static Function<String, String> textOf(BoardSnapshot snap) {
        Map<String, Sticky> byId = StormKit.byId(snap);
        return id -> byId.containsKey(id) ? byId.get(id).text : "";
    }
}

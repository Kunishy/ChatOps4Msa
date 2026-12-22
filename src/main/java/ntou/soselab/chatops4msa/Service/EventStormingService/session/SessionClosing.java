package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.PeopleDraft;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.BoundedContexts;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;

import java.time.LocalDate;
import java.util.*;

/**
 * Closing a session and what has to be settled first: open items (Hot Spots with an owner and a due date, and
 * questions nobody could answer) must be claimed or accepted as a risk by name, and unanswered questions too.
 * Closing locks a version that the next session can continue from.
 */
public class SessionClosing {

    private final StormKit kit;
    private final StormLlm llm;
    private final MiroEditor editor;

    SessionClosing(StormKit kit, StormLlm llm, MiroEditor editor) {
        this.kit = kit;
        this.llm = llm;
        this.editor = editor;
    }

    // ---------------- open items ----------------

    /** /storming hotspot add: an open item, also put on the board as a pink sticky when Miro is connected. */
    String hotspotAdd(Session s, String actor, String text, String ownerId, String due) {
        if (!StormKit.takesPart(s, actor)) return "請先 /storming join 再新增 Hot Spot。";
        OpenItem o = new OpenItem();
        o.id = StormKit.shortId(6);
        o.kind = "HOTSPOT";
        o.text = text;
        o.ownerId = ownerId;
        o.due = due;
        String token = kit.token(s);
        if (token != null) {
            try {
                o.stickyId = editor.create(token, s.boardId, text, "pink");
            } catch (MiroClient.MiroApiException e) {
                System.out.println("[Storm] could not add hot spot sticky: " + e.getStatus());
            }
        }
        s.openItems.add(o);
        kit.store.save(s);
        kit.store.log(s.id, actor, "hotspot_add", Map.of("id", o.id, "owner", ownerId == null ? "" : ownerId));
        return "已記錄 Hot Spot #" + o.id + (ownerId == null ? "，還沒有負責人" : "，負責人 <@" + ownerId + ">")
                + (due == null ? "" : "，期限 " + due) + (o.stickyId == null ? "" : "，也貼到白板上了") + "。";
    }

    /** st:{session}:oi:{item}:claim|risk. */
    ButtonResult onOpenItem(Session s, String actor, String actorName, Press b) {
        OpenItem o = s.openItems.stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null);
        if (o == null) return ButtonResult.reply("找不到這一項。");
        if ("claim".equals(b.arg(1))) {
            o.ownerId = actor;
            if (o.due == null) o.due = LocalDate.now().plusDays(7).toString();
            kit.store.save(s);
            kit.store.log(s.id, actor, "claim", Map.of("item", o.id));
            return ButtonResult.done("→ " + actorName + " 認領，期限 " + o.due);
        }
        if (!StormKit.leads(s, actor)) return ButtonResult.reply("只有主持人或領域專家可以接受風險。");
        o.status = "RISK_ACCEPTED";
        o.acceptedBy = actor;
        kit.decide(s, "ACCEPT_RISK", List.of(o.id), o.text, null, actor);
        return ButtonResult.done("→ " + actorName + " 具名接受風險");
    }

    /** [全部具名接受風險]: every unanswered question is closed under one name. */
    ButtonResult acceptAllRisks(Session s, String actor, String actorName) {
        if (!StormKit.leads(s, actor)) return ButtonResult.reply("只有主持人或領域專家可以接受風險。");
        List<String> ids = new ArrayList<>();
        for (Proposal p : s.proposals)
            if (!p.resolved && !"MODE".equals(p.kind)) {
                p.resolved = true;
                ids.add(p.id);
            }
        kit.decide(s, "ACCEPT_RISK", ids, "未回答的提問 " + ids.size() + " 則", null, actor);
        return ButtonResult.done("→ " + actorName + " 具名接受 " + ids.size() + " 則未回答的提問");
    }

    /** Owners of open items due by tomorrow get a private reminder, at most once in 20 hours. */
    void remindOwners(Session s) {
        String tomorrow = LocalDate.now().plusDays(1).toString();
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (OpenItem o : s.openItems) {
            if (!"OPEN".equals(o.status) || o.ownerId == null || o.due == null) continue;
            if (o.due.compareTo(tomorrow) > 0 || now - o.lastRemindedAt < 20 * 3600_000L) continue;
            kit.msg.dm(o.ownerId, "提醒（" + s.name + "）：「" + o.text + "」期限 " + o.due + "。");
            o.lastRemindedAt = now;
            changed = true;
            kit.store.log(s.id, "bot", "remind", Map.of("item", o.id, "owner", o.ownerId));
        }
        if (changed) kit.store.save(s);
    }

    // ---------------- closing ----------------

    /** /storming close: locks a version, unless open items or questions are left (then asks for them). */
    String close(Session s, String actor) {
        if (!s.isFacilitator(actor)) return "只有主持人可以結束這場。";
        if (s.step == Step.CLOSED) return "這場已經結束。";
        List<OpenItem> unowned = s.openItems.stream().filter(o -> "OPEN".equals(o.status) && o.ownerId == null).toList();
        // drafts the bot offered (the timeline, the people) are not questions: nobody has to answer them to close
        long pending = s.proposals.stream().filter(p -> !p.resolved && !"MODE".equals(p.kind) && !"TIMELINE".equals(p.kind)
                && !StepRunner.TIMELINE_WAIT.equals(p.kind) && !PeopleDraft.KIND.equals(p.kind)
                && !BoundedContexts.KIND.equals(p.kind)).count();
        if (!unowned.isEmpty() || pending > 0) {
            for (OpenItem o : unowned)
                kit.msg.post(s, "未處理：" + o.text + "\n要有人認領，或由主持人／領域專家具名接受風險。",
                        List.of(Button.primary(StormIds.button(s, "oi", o.id, "claim"), "我認領"),
                                Button.secondary(StormIds.button(s, "oi", o.id, "risk"), "接受風險")));
            if (pending > 0)
                kit.msg.post(s, "還有 " + pending + " 則提問沒有回答。可以回去回答，或由主持人／領域專家一次具名接受風險。",
                        List.of(Button.secondary(StormIds.button(s, "riskall"), "全部具名接受風險")));
            kit.store.log(s.id, actor, "storm_close_blocked", Map.of("unowned", unowned.size(), "pending", pending));
            return "還有 " + (unowned.size() + pending) + " 項未處理，處理完再 /storming close。";
        }
        finish(s, actor);
        return "已結束並鎖定。";
    }

    /** /storming fix: a small correction after locking, kept as a decision. */
    String fix(Session s, String actor, String text) {
        if (!StormKit.leads(s, actor)) return "只有主持人或領域專家可以修正已鎖定的內容。";
        kit.decide(s, "FIX", List.of(), text, null, actor);
        return "已記錄修正：" + text;
    }

    private void finish(Session s, String actor) {
        BoardSnapshot snap = kit.readQuiet(s);
        Version v = new Version();
        v.sessionId = s.id;
        v.sessionName = s.name;
        v.stage = s.stage;
        v.number = kit.store.nextVersionNumber(s.name);
        v.id = s.name + " v" + v.number;
        v.focus = s.focus;
        v.lockedAt = System.currentTimeMillis();
        if (snap != null) {
            v.stickies = snap.stickies();
            v.links = snap.links();
        }
        v.decisions = s.decisions;
        v.openItems = s.openItems;
        v.groups = s.groups;
        v.contexts = s.contexts;
        v.canvases = s.canvases;
        v.flows = s.flows;
        v.deferredQuestions = s.deferredQuestions;
        v.timeline = s.timeline;
        Map<String, Integer> votes = StormKit.voteCounts(s);
        v.votes = new LinkedHashMap<>(votes);
        StormLlm.Summary summary = null;
        try {
            summary = llm.summarizeThread(s, kit.msg.recentMessages(s, 100));
            v.summary = summary.summary();
        } catch (Exception e) {
            System.out.println("[Storm] summary failed: " + e.getClass().getSimpleName());
        }
        kit.store.save(v);
        MiroEditor.versionCreated(v.id);
        s.versionIds.add(v.id);
        s.step = Step.CLOSED;
        kit.store.save(s);
        kit.store.log(s.id, actor, "storm_close", Map.of("version", v.id));

        String json;
        try {
            json = kit.store.mapper().writeValueAsString(v);
        } catch (Exception e) {
            json = "{}";
        }
        String base = s.stage == Stage.BIG_PICTURE ? "big-picture" : s.stage == Stage.PROCESS ? "process-level" : "software-design";
        String next = s.stage == Stage.PROCESS ? "要接著做 Software Design，可以用 `/storming start type:Software Design source:" + v.id + "`。" : "";
        kit.msg.postFiles(s, "已鎖定為「" + v.id + "」，之後不能再新增。" + next,
                List.of(StormMessenger.file(base + ".json", json), StormMessenger.file(base + ".md", StormExporter.markdown(v, votes))));
        if (summary != null && (!summary.decisionCandidates().isEmpty() || !summary.termCandidates().isEmpty())) {
            StringBuilder sb = new StringBuilder("以下是我從討論中看到、可能是決定或名詞定義的句子，請確認後再寫進文件：");
            summary.decisionCandidates().forEach(d -> sb.append("\n- 決定？").append(d));
            summary.termCandidates().forEach(t -> sb.append("\n- 名詞？").append(t));
            kit.msg.post(s, sb.toString());
        }
        kit.msg.lock(s);
        MiroEditor.threadLocked();
    }
}

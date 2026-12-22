package ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import org.json.JSONObject;

import java.util.*;

/**
 * 人員與外部系統: the AI drafts who makes each event happen and which outside systems are touched. People choose:
 * the facilitator has the bot put it on the board ([貼到白板]), anyone may tell the AI what to change ([提出修改]),
 * or they put the stickies up themselves ([我們自己貼]). The board changes only on [貼到白板], and can be undone.
 */
public class PeopleDraft {

    public static final String KIND = "PEOPLE";

    private final StormKit kit;
    private final StormLlm llm;
    private final MiroEditor editor;

    public PeopleDraft(StormKit kit, StormLlm llm, MiroEditor editor) {
        this.kit = kit;
        this.llm = llm;
        this.editor = editor;
    }

    /** Entering 人員與外部系統. */
    public void propose(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.PEOPLE_DRAFT)) return;
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        if (!snap.ofType(StickyType.EVENT).isEmpty()) kit.msg.post(s, "猜人員和外部系統中（約半分鐘）…");
        String r = draft(s, snap, null, null, null);
        if (r != null) kit.msg.post(s, r);
    }

    /** Posts a new draft (an older open one is replaced); null when posted, else what to say instead. */
    private String draft(Session s, BoardSnapshot snap, PeoplePlan.Draft current, String suggestion, String header) {
        PeoplePlan.Input in = PeoplePlan.input(snap.stickies(), s.timeline);
        if (in.events().isEmpty()) return "白板上還沒有事件。";
        JSONObject out = llm.draftPeople(s, in.eventsJson(), in.people(), in.systems(), current == null ? "" : PeoplePlan.llmCurrent(current, in),
                suggestion == null ? "" : suggestion, json -> PeoplePlan.check(json, in));
        PeoplePlan.Draft d = PeoplePlan.read(out, in);
        if (d == null) return "AI 這次沒有起草出來。可以自己在事件下方貼人員（黃）和外部系統（淺黃）。";
        s.proposals.stream().filter(x -> KIND.equals(x.kind) && !x.resolved).forEach(x -> x.resolved = true);
        String top = header == null ? "" : header + "\n";
        if (d.rows().isEmpty()) {
            kit.store.save(s);
            kit.msg.post(s, top + "AI 看過了，每個事件旁邊的人員和外部系統都有了，沒有要補的。");
            return null;
        }
        Proposal p = kit.proposal(s, KIND, null, d.eventIds(), d.toJson(), 0);
        p.messageId = "posted";
        kit.store.save(s);
        Map<String, Sticky> byId = StormKit.byId(snap);
        String text = top + "AI 先猜了誰做哪些事、碰到哪些外部系統（還沒貼到白板）："
                + PeoplePlan.text(d, in, id -> byId.containsKey(id) ? byId.get(id).text : "")
                + "\n對的話主持人按［貼到白板］；要改按［提出修改］告訴 AI。";
        kit.msg.post(s, StormKit.truncate(text, 1900), List.of(
                Button.primary(StormIds.button(s, "pp", p.id, "apply"), "貼到白板"),
                Button.secondary(StormIds.button(s, "pp", p.id, "edit"), "提出修改"),
                Button.secondary(StormIds.button(s, "pp", p.id, "skip"), "我們自己貼")));
        kit.store.log(s.id, "bot", "people_draft", Map.of("proposal", p.id, "rows", d.rows().size(),
                "people", d.people().size(), "systems", d.systems().size(), "suggested", suggestion != null));
        return null;
    }

    /** st:{session}:pp:{proposal}:apply | skip ([提出修改] opens a form first, see {@link #onSuggestion}). */
    public ButtonResult onButton(Session s, String actor, Press b) {
        Proposal p = open(s, b.arg(0));
        if (p == null) return ButtonResult.reply("這一版已經處理過了（或有更新的版本）。");
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要貼到白板；想改的話按［提出修改］。");
        if ("skip".equals(b.arg(1))) {
            p.resolved = true;
            kit.decide(s, "PEOPLE_SKIP", List.of(), "自己貼", null, actor);
            return ButtonResult.done("→ 主持人：我們自己貼");
        }
        String r = apply(s, p, actor);
        return p.resolved ? new ButtonResult(r, "→ 主持人貼到白板了", true) : ButtonResult.reply(r);
    }

    /** The [提出修改] form: the AI redoes the draft with what was written. Anyone who joined may suggest. */
    public String onSuggestion(Session s, String actor, String actorName, String proposalId, String text) {
        if (!StormKit.takesPart(s, actor)) return "請先 /storming join 再提出修改。";
        Proposal p = open(s, proposalId);
        if (p == null) return "這一版已經處理過了（或有更新的版本）。";
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return "沒有寫要改什麼。";
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return "讀不到白板。";
        kit.decide(s, "PEOPLE_SUGGEST", List.of(), StormKit.truncate(t, 200), null, actor);
        String r = draft(s, snap, PeoplePlan.Draft.fromJson(p.text), t,
                "→ " + actorName + " 建議：「" + StormKit.truncate(t, 100) + "」。AI 改好的版本：");
        return r == null ? "已照你的建議改好，新的版本在討論串。" : r;
    }

    /**
     * Puts the people and systems under their events, computed again from the board as it is now (a name the
     * column already has is skipped); grows a frame first when they would not fit. All of it is undoable.
     */
    private String apply(Session s, Proposal p, String actor) {
        BoardSnapshot snap = kit.read(s);
        String token = kit.token(s);
        if (snap == null || token == null) return "讀不到白板，沒有貼。";
        PeoplePlan.Placement place = PeoplePlan.place(PeoplePlan.Draft.fromJson(p.text), snap.stickies(), snap.frames());
        if (place.stickies().isEmpty()) {
            p.resolved = true;
            return "這一版的人員和外部系統白板上都已經有了，不用再貼。";
        }
        for (Map.Entry<String, Double> g : place.grow().entrySet()) {
            BoardReader.Frame f = snap.frames().get(g.getKey());
            try {
                editor.resizeFrame(token, s.boardId, f, f.width(), g.getValue());
            } catch (MiroClient.MiroApiException e) {
                return "白板框沒辦法加大（" + e.toUserMessage() + "），所以沒有貼。可以先手動把白板框往下拉大，再按一次。";
            }
        }
        int people = 0, systems = 0, failed = 0;
        for (PeoplePlan.New n : place.stickies()) {
            try {
                String id = editor.createInFrame(token, s.boardId, n.frameId(), n.text(), n.color(), n.x(), n.y(), n.width());
                if (id == null) failed++;
                else if (n.person()) people++;
                else systems++;
            } catch (MiroClient.MiroApiException e) {
                failed++;
            }
        }
        p.resolved = true;
        kit.decide(s, "PEOPLE_APPLY", p.stickyIds, "人員 " + people + " 張、外部系統 " + systems + " 張", null, actor);
        String note = "已在事件下方貼上人員 " + people + " 張、外部系統 " + systems + " 張"
                + (failed > 0 ? "，有 " + failed + " 張沒貼上去" : "")
                + (place.gone().isEmpty() ? "" : "，有 " + place.gone().size() + " 個事件已經不在白板上")
                + "。可以 /storming undo 還原。";
        kit.msg.post(s, note);
        return "已貼到白板。";
    }

    private static Proposal open(Session s, String proposalId) {
        return s.proposals.stream().filter(x -> x.id.equals(proposalId) && KIND.equals(x.kind) && !x.resolved).findFirst().orElse(null);
    }
}

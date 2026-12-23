package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Suggestion;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * Aggregate candidates (AI-Assisted Grouping): the AI groups the events, each group with its reason. The
 * facilitator accepts or rejects a group; anyone who joined may tell the AI what to change ([提出修改]), and the AI
 * redoes that group for the facilitator to decide again. A rejected group is grouped again from its reason.
 */
public class AggregateGroups {

    static final int MAX_GROUP_SIZE = 8;

    private static final String FACILITATOR_DECIDES = "分群由主持人決定；想改的話按［提出修改］。";

    private final StormKit kit;
    private final StormLlm llm;

    public AggregateGroups(StormKit kit, StormLlm llm) {
        this.kit = kit;
        this.llm = llm;
    }

    public void buttons(ButtonTable t) {
        t.on("grp", this::onButton, "接受分群")
                .form("modify", (s, actor, b) -> Suggestion.form(s, actor, "例如：「面試結果已通知」應該放到錄取；名稱改成「面試安排」。"),
                        this::onSuggestion, "給 AI 的分群修改建議")
                .form("reject", (s, actor, b) -> s.isFacilitator(actor)
                                ? Form.paragraph("拒絕這一群", "為什麼拒絕？", null) : Form.refused(FACILITATOR_DECIDES),
                        this::onReject, "拒絕分群");
    }

    /** Entering the Aggregate step, or [重新分群] (actor is who pressed it). actor == null means the bot started it. */
    public Answer propose(Session s, String actor) {
        if (actor == null && !SpeechGate.allow(s, SpeechGate.Kind.GROUP_PROPOSAL)) return Answer.no("");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        List<Sticky> events = snap.ofType(StickyType.EVENT);
        if (events.isEmpty()) return Answer.no("白板上沒有事件。");
        return postProposals(s, events, snap);
    }

    private Answer postProposals(Session s, List<Sticky> events, BoardSnapshot snap) {
        List<String> rejected = rejected(s);
        List<StormLlm.GroupProposal> proposals = llm.proposeGroups(s, events, rejected);
        if (proposals.isEmpty()) {
            kit.msg.post(s, "我這次沒有提出分群（LLM 沒有回傳可用的結果）。");
            return Answer.no("沒有提出分群。");
        }
        Map<String, String> textOf = textOf(snap);
        for (StormLlm.GroupProposal gp : proposals) {
            Group g = new Group();
            g.id = StormKit.shortId(6);
            g.name = gp.name();
            g.stickyIds = new ArrayList<>(gp.stickyIds());
            g.reason = gp.reason();
            s.groups.add(g);
            post(s, g, textOf, "");
            kit.store.log(s.id, "bot", "group_proposal", Map.of("group", g.id, "size", g.stickyIds.size()));
        }
        kit.store.save(s);
        return Answer.done("已提出 " + proposals.size() + " 個分群，請主持人逐群決定。");
    }

    private void post(Session s, Group g, Map<String, String> textOf, String top) {
        String members = String.join("、", g.stickyIds.stream().map(id -> textOf.getOrDefault(id, id)).toList());
        kit.msg.post(s, StormKit.truncate(top + "候選「" + g.name + "」：" + members + "\n理由：" + g.reason, 1900),
                List.of(Button.success(StormIds.button(s, "grp", g.id, "accept"), "接受"),
                        Button.primary(StormIds.button(s, "grp", g.id, "modify"), "提出修改"),
                        Button.danger(StormIds.button(s, "grp", g.id, "reject"), "拒絕")));
    }

    /** st:{session}:grp:{group}:accept. */
    private ButtonResult onButton(Session s, String actor, String actorName, Press b) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply(FACILITATOR_DECIDES);
        Group g = open(s, b.arg(0));
        if (g == null) return ButtonResult.reply(Suggestion.GONE);
        g.status = "ACCEPTED";
        List<String> moved = GroupRevision.moveOut(g, s.groups);
        kit.decide(s, "GROUP_ACCEPT", g.stickyIds, g.name, moved.isEmpty() ? null : String.join("；", moved), actor);
        if (!moved.isEmpty()) kit.msg.post(s, "「" + g.name + "」接受了，事件跟著移過來：" + String.join("；", moved) + "。");
        afterAllDecided(s);
        return ButtonResult.done(actorName + " 接受");
    }

    /** [拒絕]: the facilitator writes why, and the bot groups those events again from the reason. */
    private ButtonResult onReject(Session s, String actor, String actorName, Press b, String t) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply(FACILITATOR_DECIDES);
        Group g = open(s, b.arg(0));
        if (g == null) return ButtonResult.reply(Suggestion.GONE);
        g.status = "REJECTED";
        kit.decide(s, "GROUP_REJECT", g.stickyIds, g.name, t, actor);
        kit.msg.post(s, "「" + g.name + "」被拒絕（理由：" + StormKit.truncate(t, 100) + "），我依理由重新分一次這幾張。");
        BoardSnapshot snap = kit.read(s);
        if (snap != null) {
            List<Sticky> again = snap.stickies().stream().filter(x -> g.stickyIds.contains(x.id)).toList();
            if (!again.isEmpty()) postProposals(s, again, snap);
        }
        return ButtonResult.done(actorName + "：拒絕");
    }

    /** [提出修改]. */
    private ButtonResult onSuggestion(Session s, String actor, String actorName, Press b, String text) {
        Group g = open(s, b.arg(0));
        return Suggestion.take(s, actor, actorName, text, g != null, suggestion -> revise(s, g, actor, suggestion));
    }

    /** The AI redoes one group; the old version is replaced only when that works. */
    private Answer revise(Session s, Group g, String actor, Suggestion suggestion) {
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        GroupRevision.Input in = GroupRevision.input(snap.ofType(StickyType.EVENT), s.groups, g);
        JSONObject out = llm.draft(s, "revise_group", Map.of("group", in.groupJson(), "events", in.eventsJson(),
                "rejected", new JSONArray(rejected(s)).toString(), "suggestion", suggestion.text()), json -> GroupRevision.check(json, in));
        GroupRevision.Revised r = GroupRevision.read(out, in);
        if (r == null) return Answer.no("AI 這次沒有改出來，原本的版本還在：可以再按［提出修改］，或由主持人接受或拒絕。");
        kit.decide(s, "GROUP_SUGGEST", g.stickyIds, g.name, suggestion.kept(), actor);
        Map<String, String> textOf = textOf(snap);
        Group n = new Group();
        n.id = StormKit.shortId(6);
        n.name = r.name();
        n.stickyIds = new ArrayList<>(r.ids());
        n.reason = r.reason();
        n.revisedFrom = g.id;
        String changes = GroupRevision.changes(r, g, s.groups, textOf);
        g.status = "REVISED";
        s.groups.add(n);
        kit.store.save(s);
        post(s, n, textOf, suggestion.header("（" + (changes.isEmpty() ? "只改了理由" : changes) + "）") + "\n");
        kit.store.log(s.id, actor, "group_revised", Map.of("from", g.id, "group", n.id, "size", n.stickyIds.size()));
        return Answer.done("改好的版本在討論串。");
    }

    /** Fixed rules, checked by code once every group is decided. */
    private void afterAllDecided(Session s) {
        if (s.groups.stream().anyMatch(g -> "PROPOSED".equals(g.status))) return;
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        Set<String> assigned = new HashSet<>();
        List<String> tooBig = new ArrayList<>();
        for (Group g : s.groups) {
            if (!AggregateCanvases.accepted(g)) continue;
            assigned.addAll(g.stickyIds);
            if (g.stickyIds.size() > MAX_GROUP_SIZE) tooBig.add(g.name + "（" + g.stickyIds.size() + " 張）");
        }
        List<String> unassigned = snap.ofType(StickyType.EVENT).stream().filter(e -> !assigned.contains(e.id)).map(e -> "「" + e.text + "」").toList();
        StringBuilder sb = new StringBuilder("規則檢查：");
        if (unassigned.isEmpty() && tooBig.isEmpty()) sb.append("每張事件都有歸屬，沒有群組超過 ").append(MAX_GROUP_SIZE).append(" 張。");
        if (!unassigned.isEmpty()) sb.append("\n還沒有歸屬的事件：").append(String.join("、", unassigned));
        if (!tooBig.isEmpty()) sb.append("\n超過上限的群組：").append(String.join("、", tooBig));
        kit.msg.post(s, sb.toString());
    }

    private static List<String> rejected(Session s) {
        return s.decisions.stream().filter(d -> "GROUP_REJECT".equals(d.type)).map(d -> d.choice + "：" + d.reason).toList();
    }

    private static Group open(Session s, String id) {
        return s.groups.stream().filter(x -> x.id.equals(id) && "PROPOSED".equals(x.status)).findFirst().orElse(null);
    }

    private static Map<String, String> textOf(BoardSnapshot snap) {
        Map<String, String> out = new HashMap<>();
        snap.stickies().forEach(x -> out.put(x.id, x.text));
        return out;
    }
}

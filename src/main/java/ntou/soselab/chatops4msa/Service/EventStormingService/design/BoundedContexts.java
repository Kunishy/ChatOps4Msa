package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import org.json.JSONObject;

import java.util.*;

/**
 * 劃邊界: the AI drafts the bounded contexts from the accepted Aggregates and how they lead into each other on the
 * board. The facilitator takes the draft ([採用]); anyone who joined may tell the AI what to change ([提出修改]).
 * `/storming context add` still sets one context by hand. Once set, the bot says what each crossing needs and
 * posts the context map.
 */
public class BoundedContexts {

    public static final String KIND = "CONTEXTS";

    private final StormKit kit;
    private final StormLlm llm;

    public BoundedContexts(StormKit kit, StormLlm llm) {
        this.kit = kit;
        this.llm = llm;
    }

    /** Entering 劃邊界. */
    public void propose(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.CONTEXT_DRAFT)) return;
        List<Group> accepted = accepted(s);
        if (accepted.isEmpty()) {
            kit.msg.post(s, "還沒有接受的 Aggregate，回「Aggregate 候選」那一步接受後再劃邊界。");
            return;
        }
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return;
        String r = draft(s, snap, accepted, null, null, null);
        if (r != null) kit.msg.post(s, r);
    }

    /** Posts a new draft (an older open one is replaced); null when posted, else what to say instead. */
    private String draft(Session s, BoardSnapshot snap, List<Group> accepted, ContextPlan.Draft current, String suggestion, String header) {
        ContextPlan.Input in = ContextPlan.input(accepted, snap);
        JSONObject out = llm.draftContexts(s, in.aggregatesJson(), in.flowsJson(), current == null ? "" : ContextPlan.llmCurrent(current, in),
                suggestion == null ? "" : suggestion, json -> ContextPlan.check(json, in));
        ContextPlan.Draft d = ContextPlan.read(out, in);
        if (d == null) return "AI 這次沒有劃出來。可以用 `/storming context add name:<名稱> contains:<Aggregate,Aggregate>` 自己劃，可分的有："
                + String.join("、", in.names()) + "。";
        s.proposals.stream().filter(x -> KIND.equals(x.kind) && !x.resolved).forEach(x -> x.resolved = true);
        Proposal p = kit.proposal(s, KIND, null, List.of(), d.toJson(), 0);
        p.messageId = "posted";
        kit.store.save(s);
        String text = (header == null ? "" : header + "\n") + ContextPlan.text(d, in.flows())
                + "\n對的話主持人按［採用］；要改按［提出修改］告訴 AI。";
        kit.msg.post(s, StormKit.truncate(text, 1900), List.of(
                Button.primary(StormIds.button(s, "bc", p.id, "apply"), "採用"),
                Button.secondary(StormIds.button(s, "bc", p.id, "edit"), "提出修改")));
        kit.store.log(s.id, "bot", "context_draft", Map.of("proposal", p.id, "contexts", d.contexts().size(),
                "aggregates", in.names().size(), "flows", in.flows().size(), "suggested", suggestion != null));
        return null;
    }

    /** st:{session}:bc:{proposal}:apply ([提出修改] opens a form first, see {@link #onSuggestion}). */
    public ButtonResult onButton(Session s, String actor, Press b) {
        Proposal p = open(s, b.arg(0));
        if (p == null) return ButtonResult.reply("這一版已經處理過了（或有更新的版本）。");
        if (!s.isFacilitator(actor)) return ButtonResult.reply("邊界由主持人決定；想改的話按［提出修改］。");
        ContextPlan.Draft d = ContextPlan.Draft.fromJson(p.text);
        Set<String> live = new HashSet<>(accepted(s).stream().map(g -> g.name).toList());
        List<String> gone = d.contexts().stream().flatMap(c -> c.aggregates().stream()).filter(a -> !live.contains(a)).toList();
        if (!gone.isEmpty()) return ButtonResult.reply("這一版裡的「" + String.join("」「", gone) + "」已經不是接受的 Aggregate，請按［提出修改］讓 AI 重劃。");
        s.contexts.clear();
        for (ContextPlan.Context c : d.contexts()) {
            BoundedContext bc = new BoundedContext();
            bc.name = c.name();
            bc.groupNames = new ArrayList<>(c.aggregates());
            bc.why = c.why();
            s.contexts.add(bc);
            kit.decide(s, "CONTEXT", List.of(), c.name(), String.join("、", c.aggregates()), actor);
        }
        p.resolved = true;
        report(s, "已採用 " + d.contexts().size() + " 個 Bounded Context。");
        return new ButtonResult("已採用。", "→ 主持人採用了", true);
    }

    /** The [提出修改] form: the AI redoes the draft with what was written. Anyone who joined may suggest. */
    public String onSuggestion(Session s, String actor, String actorName, String proposalId, String text) {
        if (!StormKit.takesPart(s, actor)) return "請先 /storming join 再提出修改。";
        Proposal p = open(s, proposalId);
        if (p == null) return "這一版已經處理過了（或有更新的版本）。";
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return "沒有寫要改什麼。";
        List<Group> accepted = accepted(s);
        if (accepted.isEmpty()) return "還沒有接受的 Aggregate。";
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return "讀不到白板。";
        kit.decide(s, "CONTEXT_SUGGEST", List.of(), StormKit.truncate(t, 200), null, actor);
        String r = draft(s, snap, accepted, ContextPlan.Draft.fromJson(p.text), t,
                "→ " + actorName + " 建議：「" + StormKit.truncate(t, 100) + "」。AI 改好的版本：");
        return r == null ? "已照你的建議改好，新的版本在討論串（要再由主持人採用）。" : r;
    }

    /** /storming context add: one context made of accepted Aggregates, by hand. The same name again replaces it. */
    public String add(Session s, String actor, String name, String containsCsv) {
        if (!s.isFacilitator(actor)) return "邊界由主持人決定。";
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) return "要寫 Context 的名稱。";
        List<String> wanted = Arrays.stream((containsCsv == null ? "" : containsCsv).split("[,，、]")).map(String::trim).filter(x -> !x.isBlank()).toList();
        if (wanted.isEmpty()) return "contains 要寫至少一個 Aggregate。";
        Set<String> live = new LinkedHashSet<>(accepted(s).stream().map(g -> g.name).toList());
        List<String> missing = wanted.stream().filter(w -> !live.contains(w)).toList();
        if (!missing.isEmpty()) return "找不到這些 Aggregate：" + String.join("、", missing) + "。接受過的有：" + String.join("、", live) + "。";
        s.contexts.removeIf(c -> c.name.equals(n));
        // an Aggregate sits in one context: taken out of any other one
        for (BoundedContext c : s.contexts) c.groupNames.removeAll(wanted);
        s.contexts.removeIf(c -> c.groupNames.isEmpty());
        BoundedContext c = new BoundedContext();
        c.name = n;
        c.groupNames = new ArrayList<>(wanted);
        s.contexts.add(c);
        kit.decide(s, "CONTEXT", List.of(), n, String.join("、", wanted), actor);
        report(s, "已設定 Context「" + n + "」。");
        return "已設定 Context「" + n + "」。";
    }

    /** What each crossing needs and the context map, for every context set so far. */
    private void report(Session s, String header) {
        StringBuilder sb = new StringBuilder(header);
        List<String> outside = accepted(s).stream().map(g -> g.name)
                .filter(g -> s.contexts.stream().noneMatch(c -> c.groupNames.contains(g))).toList();
        if (!outside.isEmpty()) sb.append("\n還沒放進 Context 的 Aggregate：").append(String.join("、", outside)).append("。");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) {
            kit.msg.post(s, sb.append("\n讀不到白板，沒有檢查跨界。").toString());
            kit.store.save(s);
            return;
        }
        List<ContextPlan.Flow> flows = ContextPlan.flows(accepted(s), snap);
        Map<String, String> contextOf = new HashMap<>();
        for (BoundedContext c : s.contexts) c.groupNames.forEach(g -> contextOf.putIfAbsent(g, c.name));
        List<String> notes = ContextPlan.crossingNotes(flows, contextOf);
        if (notes.isEmpty()) sb.append("\n跨界：沒有（白板上 Context 之間沒有 Policy 或指令的連線）。");
        else {
            sb.append("\n跨界 ").append(notes.size()).append(" 處，要決定怎麼接：");
            notes.forEach(x -> sb.append("\n- ").append(x));
        }
        sb.append("\n\nContext 關係圖：\n").append(ContextPlan.mermaid(s.contexts, flows));
        kit.msg.post(s, StormKit.truncate(sb.toString(), 1900));
        kit.store.save(s);
    }

    private static List<Group> accepted(Session s) {
        return s.groups.stream().filter(AggregateCanvases::accepted).toList();
    }

    private static Proposal open(Session s, String proposalId) {
        return s.proposals.stream().filter(x -> x.id.equals(proposalId) && KIND.equals(x.kind) && !x.resolved).findFirst().orElse(null);
    }
}

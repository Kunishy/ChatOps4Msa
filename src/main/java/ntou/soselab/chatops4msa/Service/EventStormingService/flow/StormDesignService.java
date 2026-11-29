package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Software Design: Aggregate candidates (AI-Assisted Grouping), the two rules, bounded contexts
 * and the backlog draft. Grouping is a proposal; only the facilitator accepts, modifies or rejects it.
 */
@Service
public class StormDesignService {

    private static final int MAX_GROUP_SIZE = 8;

    private final StormStore store;
    private final BoardReader board;
    private final StormLlm llm;
    private final StormMessenger msg;

    public StormDesignService(StormStore store, BoardReader board, StormLlm llm, StormMessenger msg) {
        this.store = store;
        this.board = board;
        this.llm = llm;
        this.msg = msg;
    }

    /** /agg propose, or entering the Aggregate step. actor == null means the bot started it. */
    public String propose(Session s, String actor) {
        if (actor == null && !SpeechGate.allow(s, SpeechGate.Kind.GROUP_PROPOSAL)) return "";
        BoardSnapshot snap = read(s);
        if (snap == null) return "讀不到白板。";
        List<Sticky> events = snap.ofType(StickyType.EVENT);
        if (events.isEmpty()) return "白板上沒有事件。";
        return postProposals(s, events, snap);
    }

    private String postProposals(Session s, List<Sticky> events, BoardSnapshot snap) {
        List<String> rejected = s.decisions.stream().filter(d -> "GROUP_REJECT".equals(d.type))
                .map(d -> d.choice + "：" + d.reason).toList();
        List<StormLlm.GroupProposal> proposals = llm.proposeGroups(s, events, rejected);
        if (proposals.isEmpty()) {
            msg.post(s, "我這次沒有提出分群（LLM 沒有回傳可用的結果）。");
            return "沒有提出分群。";
        }
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        for (StormLlm.GroupProposal gp : proposals) {
            Group g = new Group();
            g.id = UUID.randomUUID().toString().substring(0, 6);
            g.name = gp.name();
            g.stickyIds = new ArrayList<>(gp.stickyIds());
            g.reason = gp.reason();
            s.groups.add(g);
            String members = String.join("、", g.stickyIds.stream().map(id -> byId.containsKey(id) ? byId.get(id).text : id).toList());
            msg.post(s, "候選「" + g.name + "」：" + members + "\n理由：" + g.reason,
                    List.of(Button.success(StormingService.id(s, "grp", g.id, "accept"), "接受"),
                            Button.primary(StormingService.id(s, "grp", g.id, "modify"), "修改"),
                            Button.danger(StormingService.id(s, "grp", g.id, "reject"), "拒絕")));
            store.log(s.id, "bot", "group_proposal", Map.of("group", g.id, "size", g.stickyIds.size()));
        }
        store.save(s);
        return "已提出 " + proposals.size() + " 個分群，請主持人逐群決定。";
    }

    public StormingService.ButtonResult onGroupButton(Session s, String actor, String actorName, String[] parts) {
        if (!s.isFacilitator(actor)) return StormingService.ButtonResult.reply("分群由主持人決定。");
        Group g = s.groups.stream().filter(x -> x.id.equals(parts[3])).findFirst().orElse(null);
        if (g == null || !"PROPOSED".equals(g.status)) return StormingService.ButtonResult.reply("這一群已經決定過了。");
        String choice = parts[4];
        if ("accept".equals(choice)) {
            g.status = "ACCEPTED";
            decide(s, "GROUP_ACCEPT", g.stickyIds, g.name, null, actor);
            afterAllDecided(s);
            return StormingService.ButtonResult.done("→ " + actorName + " 接受");
        }
        // modify and reject ask for a reason first
        return new StormingService.ButtonResult(null, null, false, "grp:" + g.id + ":" + choice);
    }

    public String onGroupModal(Session s, String actor, String actorName, String[] parts, String reason) {
        if (!s.isFacilitator(actor)) return "分群由主持人決定。";
        Group g = s.groups.stream().filter(x -> x.id.equals(parts[3])).findFirst().orElse(null);
        if (g == null || !"PROPOSED".equals(g.status)) return "這一群已經決定過了。";
        if ("modify".equals(parts[4])) {
            g.status = "MODIFIED";
            decide(s, "GROUP_MODIFY", g.stickyIds, g.name, reason, actor);
            msg.post(s, "已記錄：「" + g.name + "」由 " + actorName + " 修改（理由：" + reason + "）。請直接在白板上調整。");
            afterAllDecided(s);
            return "已記錄修改。";
        }
        g.status = "REJECTED";
        decide(s, "GROUP_REJECT", g.stickyIds, g.name, reason, actor);
        msg.post(s, "已記錄：「" + g.name + "」被拒絕（理由：" + reason + "），我依理由重新分一次這幾張。");
        BoardSnapshot snap = read(s);
        if (snap != null) {
            List<Sticky> again = snap.stickies().stream().filter(x -> g.stickyIds.contains(x.id)).toList();
            if (!again.isEmpty()) postProposals(s, again, snap);
        }
        return "已記錄拒絕並重新分群。";
    }

    /** Fixed rules, checked by code once every group is decided. */
    private void afterAllDecided(Session s) {
        if (s.groups.stream().anyMatch(g -> "PROPOSED".equals(g.status))) return;
        BoardSnapshot snap = read(s);
        if (snap == null) return;
        Set<String> assigned = new HashSet<>();
        List<String> tooBig = new ArrayList<>();
        for (Group g : s.groups) {
            if ("REJECTED".equals(g.status)) continue;
            assigned.addAll(g.stickyIds);
            if (g.stickyIds.size() > MAX_GROUP_SIZE) tooBig.add(g.name + "（" + g.stickyIds.size() + " 張）");
        }
        List<String> unassigned = snap.ofType(StickyType.EVENT).stream().filter(e -> !assigned.contains(e.id)).map(e -> "「" + e.text + "」").toList();
        StringBuilder sb = new StringBuilder("規則檢查：");
        if (unassigned.isEmpty() && tooBig.isEmpty()) sb.append("每張事件都有歸屬，沒有群組超過 ").append(MAX_GROUP_SIZE).append(" 張。");
        if (!unassigned.isEmpty()) sb.append("\n還沒有歸屬的事件：").append(String.join("、", unassigned));
        if (!tooBig.isEmpty()) sb.append("\n超過上限的群組：").append(String.join("、", tooBig));
        msg.post(s, sb.toString());
    }

    /** /check rules, or entering the rules step. */
    public String checkRules(Session s, boolean botInitiated) {
        if (botInitiated && !SpeechGate.allow(s, SpeechGate.Kind.RULE_REPORT)) return "";
        BoardSnapshot snap = read(s);
        if (snap == null) return "讀不到白板。";
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        List<StormRules.Violation> violations = StormRules.twoRules(byId, snap.links());
        store.log(s.id, botInitiated ? "bot" : "user", "check_rules", Map.of("violations", violations.size()));
        if (violations.isEmpty()) {
            msg.post(s, "兩條規則檢查：沒有違規（共 " + snap.links().size() + " 條連線）。");
            return "沒有違規。";
        }
        StringBuilder sb = new StringBuilder("兩條規則檢查：發現 " + violations.size() + " 處。");
        for (StormRules.Violation v : violations)
            sb.append("\n- ").append(v.rule()).append("：「").append(v.from().text).append("」→「").append(v.to().text)
                    .append("」。可能的修法：").append(v.suggestion());
        sb.append("\n修正後可以再跑一次 /check rules。");
        msg.post(s, sb.toString());
        return "發現 " + violations.size() + " 處違規。";
    }

    /** /context add: a bounded context made of named Aggregate groups. */
    public String contextAdd(Session s, String actor, String name, String containsCsv) {
        if (!s.isFacilitator(actor)) return "邊界由主持人決定。";
        List<String> wanted = Arrays.stream(containsCsv.split("[,，、]")).map(String::trim).filter(x -> !x.isBlank()).toList();
        List<String> missing = wanted.stream().filter(w -> s.groups.stream().noneMatch(g -> g.name.equals(w) && !"REJECTED".equals(g.status))).toList();
        if (!missing.isEmpty()) return "找不到這些 Aggregate：" + String.join("、", missing) + "。請用 /agg propose 產生的名稱。";
        s.contexts.removeIf(c -> c.name.equals(name));
        BoundedContext c = new BoundedContext();
        c.name = name;
        c.groupNames = new ArrayList<>(wanted);
        s.contexts.add(c);
        decide(s, "CONTEXT", List.of(), name, String.join("、", wanted), actor);

        BoardSnapshot snap = read(s);
        if (snap == null) return "已新增 Context「" + name + "」，但讀不到白板，無法檢查跨界。";
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        Map<String, String> contextOf = new HashMap<>();
        for (BoundedContext bc : s.contexts)
            for (Group g : s.groups)
                if (bc.groupNames.contains(g.name) && !"REJECTED".equals(g.status)) g.stickyIds.forEach(id -> contextOf.put(id, bc.name));
        List<StormRules.CrossLink> cross = StormRules.crossContextLinks(byId, snap.links(), contextOf);

        StringBuilder sb = new StringBuilder("已新增 Context「" + name + "」。");
        if (cross.isEmpty()) sb.append("\n目前沒有跨越 Context 的連線。");
        for (StormRules.CrossLink l : cross) {
            if (l.from() == null) continue;
            if (l.from().type == StickyType.EVENT)
                sb.append("\n- 跨界事件「").append(l.from().text).append("」（").append(l.fromContext()).append(" → ").append(l.toContext())
                        .append("）：訂閱方「").append(l.toContext()).append("」要補 Policy 與 Read Model 嗎？");
            else if (l.from().type == StickyType.COMMAND)
                sb.append("\n- 跨界 Command「").append(l.from().text).append("」：API 草稿 `POST /")
                        .append(l.from().text.replaceAll("\\s+", "-")).append("`（").append(l.fromContext()).append(" → ").append(l.toContext()).append("）");
        }
        sb.append("\n\nContext 關係圖：\n").append(StormExporter.mermaid(s.contexts, cross));
        msg.post(s, sb.toString());
        store.save(s);
        return "已新增 Context「" + name + "」。";
    }

    /** /export backlog, or entering the export step. All drafts are marked for human review. */
    public String exportBacklog(Session s) {
        BoardSnapshot snap = read(s);
        if (snap == null) return "讀不到白板。";
        List<Sticky> commands = snap.ofType(StickyType.COMMAND);
        if (commands.isEmpty()) {
            msg.post(s, "白板上沒有 Command，沒有東西可以匯出。");
            return "沒有 Command。";
        }
        List<Sticky> context = new ArrayList<>();
        context.addAll(snap.ofType(StickyType.EVENT));
        context.addAll(snap.ofType(StickyType.ACTOR));
        context.addAll(snap.ofType(StickyType.POLICY));
        List<StormLlm.Story> stories = llm.draftBacklog(s, commands, context);
        Map<String, Sticky> byId = new HashMap<>();
        commands.forEach(x -> byId.put(x.id, x));
        StringBuilder md = new StringBuilder("# Backlog 草稿（全部待人工審核）\n\n主軸：" + (s.focus == null ? "" : s.focus) + "\n");
        for (StormLlm.Story st : stories) {
            md.append("\n## ").append(byId.get(st.commandId()).text).append("\n\n- [ ] 待人工審核\n- Story：").append(st.story()).append("\n");
            for (String c : st.criteria()) md.append("- 驗收：").append(c).append("\n");
        }
        store.log(s.id, "bot", "export_backlog", Map.of("stories", stories.size(), "commands", commands.size()));
        msg.postFiles(s, "已產生 " + stories.size() + " 則 story 草稿（共 " + commands.size() + " 個 Command），全部標記「待人工審核」。",
                List.of(StormMessenger.file("backlog.md", md.toString())));
        return "已匯出 " + stories.size() + " 則草稿。";
    }

    private BoardSnapshot read(Session s) {
        try {
            return board.read(s);
        } catch (IllegalStateException e) {
            msg.post(s, e.getMessage());
        } catch (MiroClient.MiroApiException e) {
            msg.post(s, "讀不到 Miro 白板：" + e.toUserMessage());
        }
        return null;
    }

    private void decide(Session s, String type, List<String> subjects, String choice, String reason, String by) {
        Decision d = new Decision();
        d.id = UUID.randomUUID().toString().substring(0, 8);
        d.type = type;
        d.subjects = new ArrayList<>(subjects);
        d.choice = choice;
        d.reason = reason;
        d.byDiscordId = by;
        d.at = System.currentTimeMillis();
        s.decisions.add(d);
        store.save(s);
        store.log(s.id, by, "decision", Map.of("type", type, "choice", choice == null ? "" : choice));
    }
}

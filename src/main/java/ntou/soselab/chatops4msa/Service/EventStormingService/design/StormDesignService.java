package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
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
    private final MiroEditor editor;
    private final StormKit kit;

    public StormDesignService(StormStore store, BoardReader board, StormLlm llm, StormMessenger msg, MiroEditor editor) {
        this.store = store;
        this.board = board;
        this.llm = llm;
        this.msg = msg;
        this.editor = editor;
        this.kit = new StormKit(store, board, msg);
    }

    /** /storming agg propose, or entering the Aggregate step. actor == null means the bot started it. */
    public String propose(Session s, String actor) {
        if (actor == null && !SpeechGate.allow(s, SpeechGate.Kind.GROUP_PROPOSAL)) return "";
        BoardSnapshot snap = kit.read(s);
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
                    List.of(Button.success(StormIds.button(s, "grp", g.id, "accept"), "接受"),
                            Button.primary(StormIds.button(s, "grp", g.id, "modify"), "修改"),
                            Button.danger(StormIds.button(s, "grp", g.id, "reject"), "拒絕")));
            store.log(s.id, "bot", "group_proposal", Map.of("group", g.id, "size", g.stickyIds.size()));
        }
        store.save(s);
        return "已提出 " + proposals.size() + " 個分群，請主持人逐群決定。";
    }

    public ButtonResult onGroupButton(Session s, String actor, String actorName, Press b) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("分群由主持人決定。");
        Group g = s.groups.stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null);
        if (g == null || !"PROPOSED".equals(g.status)) return ButtonResult.reply("這一群已經決定過了。");
        String choice = b.arg(1);
        if ("accept".equals(choice)) {
            g.status = "ACCEPTED";
            kit.decide(s, "GROUP_ACCEPT", g.stickyIds, g.name, null, actor);
            afterAllDecided(s);
            return ButtonResult.done("→ " + actorName + " 接受");
        }
        // modify and reject open a form for the reason first (StormCommandListener), so this is not reached
        return ButtonResult.reply("修改或拒絕要先在表單寫理由。");
    }

    public String onGroupModal(Session s, String actor, String actorName, Press b, String reason) {
        if (!s.isFacilitator(actor)) return "分群由主持人決定。";
        Group g = s.groups.stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null);
        if (g == null || !"PROPOSED".equals(g.status)) return "這一群已經決定過了。";
        if ("modify".equals(b.arg(1))) {
            g.status = "MODIFIED";
            kit.decide(s, "GROUP_MODIFY", g.stickyIds, g.name, reason, actor);
            msg.post(s, "已記錄：「" + g.name + "」由 " + actorName + " 修改（理由：" + reason + "）。請直接在白板上調整。");
            afterAllDecided(s);
            return "已記錄修改。";
        }
        g.status = "REJECTED";
        kit.decide(s, "GROUP_REJECT", g.stickyIds, g.name, reason, actor);
        msg.post(s, "已記錄：「" + g.name + "」被拒絕（理由：" + reason + "），我依理由重新分一次這幾張。");
        BoardSnapshot snap = kit.read(s);
        if (snap != null) {
            List<Sticky> again = snap.stickies().stream().filter(x -> g.stickyIds.contains(x.id)).toList();
            if (!again.isEmpty()) postProposals(s, again, snap);
        }
        return "已記錄拒絕並重新分群。";
    }

    /** Fixed rules, checked by code once every group is decided. */
    private void afterAllDecided(Session s) {
        if (s.groups.stream().anyMatch(g -> "PROPOSED".equals(g.status))) return;
        BoardSnapshot snap = kit.read(s);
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

    // =====================================================================
    // Aggregate Design Canvas (adapted from DDD Crew, CC BY-SA 4.0)
    // =====================================================================

    /**
     * /storming agg canvas, or entering the canvas step (actor == null): the bot drafts one canvas per accepted Aggregate
     * (or only the one named) from the wall; people answer the rules and pick the levels; the facilitator draws it.
     */
    public String canvas(Session s, String actor, String name) {
        if (actor == null && !SpeechGate.allow(s, SpeechGate.Kind.CANVAS_PROPOSAL)) return "";
        if (actor != null && !StormKit.takesPart(s, actor)) return "請先 /storming join 再起草畫布。";
        boolean one = name != null && !name.isBlank();
        List<Group> targets = s.groups.stream().filter(AggregateCanvases::accepted)
                .filter(g -> !one || g.name.equals(name.trim())).toList();
        if (targets.isEmpty()) {
            String r = one ? "找不到接受過的 Aggregate「" + name.trim() + "」。" : "還沒有接受的 Aggregate：請先 /storming agg propose 分群，主持人接受後再起草畫布。";
            if (actor == null) msg.post(s, r);
            return r;
        }
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return "讀不到白板。";
        msg.post(s, "我先替 " + targets.size() + " 個 Aggregate 起草設計畫布（Aggregate Design Canvas），一個大約十幾秒。"
                + (s.mode == Mode.NOVICE ? "\n（每個 Aggregate 一張規格表。「一定要守的規則」是處理指令當下就要成立、不成立就拒絕的；"
                + "「事後補救的規則」是可以先不一致、事後再修的；流量和大小用來估會不會常衝突、會不會長太大。）" : ""));
        List<String> others = s.groups.stream().filter(AggregateCanvases::accepted).map(g -> g.name).toList();
        List<String> failed = new ArrayList<>();
        int n = 0;
        for (Group g : targets) {
            n++;
            AggregateCanvases.Wall w = AggregateCanvases.wall(g, snap, s.groups);
            if (w.events().isEmpty()) {
                failed.add(g.name + "（它的事件都不在白板上了）");
                continue;
            }
            AggregateCanvas c = llm.draftCanvas(s, w.input(g, others.stream().filter(o -> !o.equals(g.name)).toList()));
            if (c == null) {
                failed.add(g.name + "（LLM 沒有回傳可用的結果）");
                continue;
            }
            c.id = UUID.randomUUID().toString().substring(0, 6);
            AggregateCanvases.fromWall(c, g, w);
            AggregateCanvas earlier = s.canvases.stream().filter(x -> x.groupId.equals(g.id) && !"SKIPPED".equals(x.status))
                    .reduce((x, y) -> y).orElse(null);
            // what people answered on the earlier canvas stays answered (shown on the rules, no buttons again)
            int carried = AggregateCanvases.carryOver(earlier, c);
            for (AggregateCanvas old : s.canvases) if (old.groupId.equals(g.id) && "PROPOSED".equals(old.status)) old.status = "REPLACED";
            s.canvases.add(c);
            store.save(s);
            msg.postRows(s, AggregateCanvases.text(c, n, targets.size()), AggregateCanvases.rows(s, c));
            store.log(s.id, actor == null ? "bot" : actor, "canvas_proposal", Map.of("canvas", c.id, "group", g.id,
                    "rules", c.rules.size(), "asked", c.rules.stream().filter(r -> r.ask).count(), "policies", c.policies.size(),
                    "carried", carried));
        }
        int made = targets.size() - failed.size();
        if (!failed.isEmpty()) msg.post(s, "這幾個沒有起草：" + String.join("、", failed) + "。可以用 /storming agg canvas name:<名稱> 再試一次。");
        return made == 0 ? "沒有起草任何畫布。" : "已起草 " + made + " 張設計畫布：規則請參加的人按「是／不是」，主持人決定要不要畫到白板。";
    }

    public ButtonResult onCanvasButton(Session s, String actor, String actorName, Press b) {
        AggregateCanvas c = b.args().size() > 1 ? s.canvases.stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null) : null;
        if (c == null || !"PROPOSED".equals(c.status)) return ButtonResult.reply("這張畫布已經處理過了（或有更新的版本）。");
        switch (b.arg(1)) {
            case "r" -> {
                int i = b.args().size() > 3 ? b.intArg(2, -1) : -1;
                if (i < 0 || i >= c.rules.size()) return ButtonResult.reply("這個按鈕已失效。");
                boolean yes = "y".equals(b.arg(3));
                CanvasRule r = c.rules.get(i);
                r.answer = yes ? "YES" : "NO";
                r.answeredBy = actor;
                kit.decide(s, "CANVAS_RULE", r.evidenceIds, "「" + c.name + "」規則「" + r.text + "」：" + (yes ? "是" : "不是"), null, actor);
                return new ButtonResult("已記錄。", "→ " + actorName + "：規則 " + (i + 1) + (yes ? " 是" : " 不是"), false);
            }
            case "t", "z" -> {
                boolean t = "t".equals(b.arg(1));
                String level = b.arg(2);
                if (!(t ? List.of("LOW", "MEDIUM", "HIGH") : List.of("SMALL", "MEDIUM", "LARGE")).contains(level))
                    return ButtonResult.reply("這個按鈕已失效。");
                Estimate e = t ? c.throughput : c.size;
                e.chosen = level;
                e.chosenBy = actor;
                String what = (t ? "流量" : "大小") + "選「" + AggregateCanvases.level(level) + "」";
                kit.decide(s, "CANVAS_LEVEL", List.of(), "「" + c.name + "」" + what, null, actor);
                return new ButtonResult("已記錄。", "→ " + actorName + "：" + what, false);
            }
            case "apply" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要畫到白板。");
                String r = draw(s, c, actor);
                boolean ok = "DRAWN".equals(c.status);
                return new ButtonResult(r, ok ? "→ 主持人畫到白板了" : null, ok);
            }
            case "skip" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要畫到白板。");
                c.status = "SKIPPED";
                kit.decide(s, "CANVAS_SKIP", List.of(), c.name, null, actor);
                return ButtonResult.done("→ 主持人決定「" + c.name + "」先不畫");
            }
            default -> {
                return ButtonResult.reply("這個按鈕已失效。");
            }
        }
    }

    /**
     * Draws the canvas in a frame of its own: right of the last canvas frame, or below the board. A canvas drawn
     * again for the same Aggregate replaces the earlier one in its frame. Everything can be undone.
     */
    private String draw(Session s, AggregateCanvas c, String actor) {
        String token = board.token(s);
        if (token == null) return "主持人還沒有連線 Miro，請先跑 /miro_connect。";
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return "讀不到白板。";
        AggregateCanvases.Layout layout = AggregateCanvases.layout(c);
        AggregateCanvas previous = s.canvases.stream()
                .filter(x -> x != c && x.groupId.equals(c.groupId) && "DRAWN".equals(x.status)).reduce((a, b) -> b).orElse(null);
        String frameId;
        try {
            if (previous != null && previous.frameId != null && snap.frames().containsKey(previous.frameId)) {
                frameId = previous.frameId;
                for (String id : previous.noteIds) try {
                    editor.delete(token, s.boardId, id);
                } catch (MiroClient.MiroApiException e) {
                    // someone deleted it already
                }
                for (String id : previous.itemIds) try {
                    editor.deleteLabel(token, s.boardId, id);
                } catch (MiroClient.MiroApiException e) {
                    // someone deleted it already
                }
                editor.resizeFrame(token, s.boardId, snap.frames().get(frameId), layout.width(), layout.height());
            } else {
                double[] at = AggregateCanvases.placement(snap, s.canvases, layout);
                frameId = editor.createFrame(token, s.boardId, AggregateCanvases.FRAME_PREFIX + c.name, at[0], at[1], layout.width(), layout.height());
            }
        } catch (MiroClient.MiroApiException e) {
            return "白板框開不起來：" + e.toUserMessage();
        }
        if (previous != null) previous.status = "REPLACED";
        int failed = 0;
        c.noteIds.clear();
        c.itemIds.clear();
        for (AggregateCanvases.Item it : layout.items()) {
            try {
                String id = switch (it.kind()) {
                    case "box" -> editor.createBox(token, s.boardId, frameId, it.x(), it.y(), it.width(), it.height());
                    case "note" -> editor.createInFrame(token, s.boardId, frameId, it.text(), it.color(), it.x(), it.y(), it.width());
                    default -> editor.createText(token, s.boardId, frameId, it.text(), it.x(), it.y(), it.width(), it.fontSize(), !"credit".equals(it.kind()));
                };
                if (id != null) ("note".equals(it.kind()) ? c.noteIds : c.itemIds).add(id);
            } catch (MiroClient.MiroApiException e) {
                failed++;
            }
        }
        c.frameId = frameId;
        c.status = "DRAWN";
        long kept = c.rules.stream().filter(AggregateCanvases::kept).count();
        long dropped = c.rules.stream().filter(r -> "NO".equals(r.answer)).count();
        long pending = c.rules.stream().filter(AggregateCanvases::pending).count();
        kit.decide(s, "CANVAS_DRAW", List.of(), c.name, "規則保留 " + kept + "、拿掉 " + dropped + "、待確認 " + pending, actor);
        msg.post(s, "已把「" + c.name + "」的設計畫布畫到白板（框「" + AggregateCanvases.FRAME_PREFIX + c.name + "」）。"
                + "一定要守的規則：保留 " + kept + " 條" + (dropped > 0 ? "、拿掉 " + dropped + " 條" : "")
                + (pending > 0 ? "、待確認 " + pending + " 條（畫成「？」）" : "") + "；流量" + AggregateCanvases.level(c.throughput.levelNow())
                + "、大小" + AggregateCanvases.level(c.size.levelNow()) + "。"
                + (previous != null ? "這個 Aggregate 之前畫過，舊的內容已換掉。" : "")
                + (failed > 0 ? "\n有 " + failed + " 個項目沒畫上去（Miro 回錯誤），可以 /storming undo 後再試一次。" : "")
                + "\n要還原可以 /storming undo。");
        return "已畫到白板。";
    }

    /** /storming check rules, or entering the rules step. */
    public String checkRules(Session s, boolean botInitiated) {
        if (botInitiated && !SpeechGate.allow(s, SpeechGate.Kind.RULE_REPORT)) return "";
        BoardSnapshot snap = kit.read(s);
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
        sb.append("\n修正後可以再跑一次 /storming check rules。");
        msg.post(s, sb.toString());
        return "發現 " + violations.size() + " 處違規。";
    }

    /** /storming context add: a bounded context made of named Aggregate groups. */
    public String contextAdd(Session s, String actor, String name, String containsCsv) {
        if (!s.isFacilitator(actor)) return "邊界由主持人決定。";
        List<String> wanted = Arrays.stream(containsCsv.split("[,，、]")).map(String::trim).filter(x -> !x.isBlank()).toList();
        List<String> missing = wanted.stream().filter(w -> s.groups.stream().noneMatch(g -> g.name.equals(w) && !"REJECTED".equals(g.status))).toList();
        if (!missing.isEmpty()) return "找不到這些 Aggregate：" + String.join("、", missing) + "。請用 /storming agg propose 產生的名稱。";
        s.contexts.removeIf(c -> c.name.equals(name));
        BoundedContext c = new BoundedContext();
        c.name = name;
        c.groupNames = new ArrayList<>(wanted);
        s.contexts.add(c);
        kit.decide(s, "CONTEXT", List.of(), name, String.join("、", wanted), actor);

        BoardSnapshot snap = kit.read(s);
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
        sb.append("\n\nContext 關係圖：\n").append(contextMap(s.contexts, cross));
        msg.post(s, sb.toString());
        store.save(s);
        return "已新增 Context「" + name + "」。";
    }

    /** /storming export backlog, or entering the export step. All drafts are marked for human review. */
    public String exportBacklog(Session s) {
        BoardSnapshot snap = kit.read(s);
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
        List<StormLlm.Story> stories = llm.draftBacklog(s, commands, context, AggregateCanvases.rulesByCommand(s.canvases));
        Map<String, Sticky> byId = new HashMap<>();
        commands.forEach(x -> byId.put(x.id, x));
        StringBuilder md = new StringBuilder("# Backlog 草稿（全部待人工審核）\n\n主軸：" + (s.focus == null ? "" : s.focus) + "\n");
        for (StormLlm.Story st : stories) {
            md.append("\n## ").append(byId.get(st.commandId()).text).append("\n\n- [ ] 待人工審核\n- Story：").append(st.story()).append("\n");
            for (String c : st.criteria()) md.append("- 驗收：").append(c).append("\n");
        }
        store.log(s.id, "bot", "export_backlog", Map.of("stories", stories.size(), "commands", commands.size()));
        List<AggregateCanvas> canvases = AggregateCanvases.latest(s.canvases);
        List<FileUpload> files = new ArrayList<>(List.of(StormMessenger.file("backlog.md", md.toString())));
        if (!canvases.isEmpty()) files.add(StormMessenger.file("aggregate-canvases.md", AggregateCanvases.markdown(s.focus, canvases)));
        msg.postFiles(s, "已產生 " + stories.size() + " 則 story 草稿（共 " + commands.size() + " 個 Command），全部標記「待人工審核」。"
                + (canvases.isEmpty() ? "" : "\n另附 " + canvases.size() + " 張 Aggregate 設計畫布；畫布上確認過的規則已寫進驗收條件草稿。"), files);
        return "已匯出 " + stories.size() + " 則草稿。";
    }

    /** Mermaid flowchart: one node per context, one edge per cross-context link. */
    private static String contextMap(List<BoundedContext> contexts, List<StormRules.CrossLink> crossLinks) {
        StringBuilder sb = new StringBuilder("```mermaid\nflowchart LR\n");
        Map<String, String> ids = new LinkedHashMap<>();
        int n = 1;
        for (BoundedContext c : contexts) {
            String id = "C" + n++;
            ids.put(c.name, id);
            sb.append("  ").append(id).append("[\"").append(c.name.replace("\"", "'")).append("\"]\n");
        }
        Set<String> seen = new HashSet<>();
        for (StormRules.CrossLink l : crossLinks) {
            String label = l.from() == null ? "" : l.from().text.replace("\"", "'");
            String key = l.fromContext() + "|" + l.toContext() + "|" + label;
            if (!seen.add(key)) continue;
            sb.append("  ").append(ids.get(l.fromContext())).append(" -- \"").append(label).append("\" --> ")
                    .append(ids.get(l.toContext())).append("\n");
        }
        return sb.append("```\n").toString();
    }
}

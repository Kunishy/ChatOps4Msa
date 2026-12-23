package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Software Design: Aggregate candidates ({@link AggregateGroups}), the two rules, the design canvases, bounded
 * contexts ({@link BoundedContexts}) and the backlog draft. The AI drafts; people decide with buttons.
 */
@Service
public class StormDesignService {

    private final StormStore store;
    private final BoardReader board;
    private final StormLlm llm;
    private final StormMessenger msg;
    private final MiroEditor editor;
    private final StormKit kit;
    private final AggregateGroups groups;
    private final BoundedContexts contexts;

    public StormDesignService(StormStore store, BoardReader board, StormLlm llm, StormMessenger msg, MiroEditor editor) {
        this.store = store;
        this.board = board;
        this.llm = llm;
        this.msg = msg;
        this.editor = editor;
        this.kit = new StormKit(store, board, msg);
        this.groups = new AggregateGroups(kit, llm);
        this.contexts = new BoundedContexts(kit, llm);
    }

    public void buttons(ButtonTable t) {
        groups.buttons(t);
        contexts.buttons(t);
        t.on("cv", this::onCanvasButton, (s, b) -> switch (b.arg(1)) {
            case "r" -> "回答設計畫布的規則";
            case "t" -> "選設計畫布的流量";
            case "z" -> "選設計畫布的大小";
            case "apply" -> "把設計畫布畫到白板";
            default -> "設計畫布先不畫";
        });
        t.on("agg", this::onAgainButton, (s, b) -> "propose".equals(b.arg(0)) ? "重新分群"
                : b.arg(1).isEmpty() ? "重新起草全部畫布" : "重新起草設計畫布");
    }

    /** Why the Aggregate, Context and backlog work cannot be done in this session, or null. */
    private static String notHere(Session s) {
        if (s.stage != Stage.DESIGN) return "這是 Software Design 的指令。要用的話，先用 `/storming start type:Software Design` 開一場"
                + "（要接上一場 Process Modelling 就填 `source:`）。";
        return StormKit.demoOnly(s);
    }

    /** Entering the Aggregate step: the AI's candidates. */
    public void proposeGroups(Session s) {
        groups.propose(s, null);
    }

    /** Entering 劃邊界: the AI's draft of the contexts. */
    public void proposeContexts(Session s) {
        contexts.propose(s);
    }

    /** /storming context add. */
    public String contextAdd(Session s, String actor, String name, String containsCsv) {
        return notHere(s) != null ? notHere(s) : contexts.add(s, actor, name, containsCsv);
    }

    /**
     * [重新分群] (agg:propose) and [重新起草全部畫布] / [重新起草這個] (agg:canvas[:group id]): the Aggregate step and
     * the canvas step run these on their own; the buttons run them again, e.g. after the board changed.
     */
    private ButtonResult onAgainButton(Session s, String actor, String actorName, Press b) {
        if (notHere(s) != null) return ButtonResult.reply(notHere(s));
        if ("propose".equals(b.arg(0)))
            return groups.propose(s, actor).press(ButtonResult.answered(actorName + " 重新分群了，新的候選在下面"));
        if (b.arg(1).isEmpty())
            return canvas(s, actor, null).press(ButtonResult.answered(actorName + " 重新起草了全部畫布，新的在下面"));
        Group g = s.groups.stream().filter(x -> x.id.equals(b.arg(1))).findFirst().orElse(null);
        if (g == null) return ButtonResult.reply("找不到這個 Aggregate，可能已經重新分群了。");
        return canvas(s, actor, g.name).press(ButtonResult.answered(actorName + " 重新起草了「" + g.name + "」，新的在下面"));
    }

    // =====================================================================
    // Aggregate Design Canvas (adapted from DDD Crew, CC BY-SA 4.0)
    // =====================================================================

    /**
     * Entering the canvas step (actor == null), or [重新起草全部畫布] / [重新起草這個]: the bot drafts one canvas per accepted Aggregate
     * (or only the one named) from the wall; people answer the rules and pick the levels; the facilitator draws it.
     */
    public Answer canvas(Session s, String actor, String name) {
        if (actor == null && !SpeechGate.allow(s, SpeechGate.Kind.CANVAS_PROPOSAL)) return Answer.no("");
        if (actor != null && !StormKit.takesPart(s, actor)) return Answer.no("請先 /storming join 再起草畫布。");
        boolean one = name != null && !name.isBlank();
        List<Group> targets = s.groups.stream().filter(AggregateCanvases::accepted)
                .filter(g -> !one || g.name.equals(name.trim())).toList();
        if (targets.isEmpty()) {
            String r = one ? "找不到接受過的 Aggregate「" + name.trim() + "」。" : "還沒有接受的 Aggregate：要先在「Aggregate 候選」那一步分群、主持人接受後，才能起草畫布（白板改過可以按［重新分群］）。";
            if (actor == null) msg.post(s, r);
            return Answer.no(r);
        }
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        msg.post(s, "起草 " + targets.size() + " 張 Aggregate 設計畫布中（一張十幾秒）…規則的［是／不是］參加的人都可以按，沒人按就照我的判斷。"
                + (s.mode == Mode.NOVICE ? "\n（「一定要守的規則」＝處理指令當下就要成立；「事後補救的規則」＝可以先不一致、事後再修；流量和大小用來估會不會常衝突、長太大。）" : ""));
        List<String> others = s.groups.stream().filter(AggregateCanvases::accepted).map(g -> g.name).toList();
        List<String> failed = new ArrayList<>();
        List<Group> retry = new ArrayList<>();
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
                retry.add(g);
                continue;
            }
            c.id = StormKit.shortId(6);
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
        if (!failed.isEmpty()) {
            List<Button> again = retry.stream().limit(5)
                    .map(g -> Button.secondary(StormIds.button(s, "agg", "canvas", g.id), StormKit.truncate("重新起草「" + g.name + "」", 78))).toList();
            msg.post(s, "這幾個沒有起草：" + String.join("、", failed) + "。" + (again.isEmpty() ? "" : "可以按下面的按鈕再試一次。"), again);
        }
        return made == 0 ? Answer.no("沒有起草任何畫布。")
                : Answer.done("已起草 " + made + " 張設計畫布：規則請參加的人按「是／不是」，主持人決定要不要畫到白板。");
    }

    private ButtonResult onCanvasButton(Session s, String actor, String actorName, Press b) {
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
                return ButtonResult.answered(actorName + "：規則 " + (i + 1) + (yes ? " 是" : " 不是"));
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
                return ButtonResult.answered(actorName + "：" + what);
            }
            case "apply" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要畫到白板。");
                return draw(s, c, actor).press(ButtonResult.done("主持人畫到白板了"));
            }
            case "skip" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要畫到白板。");
                c.status = "SKIPPED";
                kit.decide(s, "CANVAS_SKIP", List.of(), c.name, null, actor);
                return ButtonResult.done("主持人決定「" + c.name + "」先不畫");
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
    private Answer draw(Session s, AggregateCanvas c, String actor) {
        String token = board.token(s);
        if (token == null) return Answer.no("主持人還沒有連線 Miro，請先跑 /miro_connect。");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        AggregateCanvases.Layout layout = AggregateCanvases.layout(c);
        AggregateCanvas previous = s.canvases.stream()
                .filter(x -> x != c && x.groupId.equals(c.groupId) && "DRAWN".equals(x.status)).reduce((a, b) -> b).orElse(null);
        String frameId;
        try {
            frameId = editor.frameFor(token, s.boardId, snap.frames(),
                    previous == null ? null : new MiroEditor.Drawn(previous.frameId, List.of(), previous.noteIds, previous.itemIds),
                    AggregateCanvases.FRAME_PREFIX + c.name, () -> AggregateCanvases.placement(snap, s.canvases, layout), layout.width(), layout.height());
        } catch (MiroClient.MiroApiException e) {
            return Answer.no("白板框開不起來：" + e.toUserMessage());
        }
        if (frameId == null) return Answer.no("白板框開不起來。");
        if (previous != null) previous.status = "REPLACED";
        int failed = 0;
        c.noteIds.clear();
        c.itemIds.clear();
        for (AggregateCanvases.Item it : layout.items()) {
            String id = MiroEditor.tried(() -> switch (it.kind()) {
                case "box" -> editor.createBox(token, s.boardId, frameId, it.x(), it.y(), it.width(), it.height());
                case "note" -> editor.createInFrame(token, s.boardId, frameId, it.text(), it.color(), it.x(), it.y(), it.width());
                default -> editor.createText(token, s.boardId, frameId, it.text(), it.x(), it.y(), it.width(), it.fontSize(), !"credit".equals(it.kind()));
            });
            if (id == null) failed++;
            else ("note".equals(it.kind()) ? c.noteIds : c.itemIds).add(id);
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
        return Answer.done("已畫到白板。");
    }

    /** /storming check rules, or entering the rules step. */
    public String checkRules(Session s, boolean botInitiated) {
        if (StormKit.demoOnly(s) != null) return StormKit.demoOnly(s);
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

    /** /storming export backlog, or entering the export step. All drafts are marked for human review. */
    public String exportBacklog(Session s) {
        if (notHere(s) != null) return notHere(s);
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
}

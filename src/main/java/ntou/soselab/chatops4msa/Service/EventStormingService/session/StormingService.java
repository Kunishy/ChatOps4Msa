package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.PeopleDraft;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.StickyQuestions;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.TimelineStep;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.chat.ChatReply;
import ntou.soselab.chatops4msa.Service.EventStormingService.chat.PrivateChat;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowRoles;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.ScopeCard;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.SegmentPicker;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PrivateChatLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;

/**
 * The one way into an EventStorming session, for the Discord listener: every command, button and form comes in
 * here, one at a time (this object is the lock), and every action that changes something gets an undo record.
 * The work itself is done by the parts:
 * <ul>
 *   <li>{@link SessionSetup}: opening, joining, roles, novice or familiar mode</li>
 *   <li>{@link StepRunner}: [下一步] and what the bot does on entering each step</li>
 *   <li>{@link StickyQuestions}: questions about single stickies (整理, gaps, order) and their answers</li>
 *   <li>{@link TimelineStep}: cutting and ordering the timeline; {@link PeopleDraft}: the AI's people and systems</li>
 *   <li>{@link ScopeCard}: the range of a Process Modelling session</li>
 *   <li>{@link SegmentPicker}: Process Modelling zooming into a Big Picture segment</li>
 *   <li>{@link StormFlowService}: the UML activity diagram; {@link StormDesignService}: Software Design</li>
 *   <li>{@link SessionClosing}: open items, closing and locking a version</li>
 *   <li>{@link SessionUndo}: undo and history</li>
 *   <li>{@link PrivateChat}: private messages to the bot (status, private answers, concerns raised without a name)</li>
 * </ul>
 * The bot records, checks, asks and proposes; people decide.
 */
@Service
public class StormingService {

    private final StormStore store;
    private final SessionUndo undo;
    private final SessionSetup setup;
    private final StickyQuestions questions;
    private final TimelineStep timeline;
    private final SegmentPicker segments;
    private final PeopleDraft people;
    private final ScopeCard scope;
    private final StepRunner steps;
    private final SessionClosing closing;
    private final StormDesignService design;
    private final StormFlowService flow;
    private final PrivateChat chat;

    public StormingService(StormStore store, BoardReader board, SimilarityService similarity, StormLlm llm,
                           StormMessenger msg, MiroClient miro, StormDesignService design, MiroEditor editor,
                           StormFlowService flow, PrivateChatLlm privateLlm) {
        StormKit kit = new StormKit(store, board, msg);
        this.store = store;
        this.design = design;
        this.flow = flow;
        this.undo = new SessionUndo(kit, editor);
        this.setup = new SessionSetup(kit, miro);
        this.questions = new StickyQuestions(kit, similarity, llm, editor);
        this.timeline = new TimelineStep(kit, llm, editor);
        this.segments = new SegmentPicker(kit, llm, editor, this);
        this.people = new PeopleDraft(kit, llm, editor);
        this.scope = new ScopeCard(kit, llm);
        this.steps = new StepRunner(kit, llm, setup, questions, timeline, people, design, flow);
        this.closing = new SessionClosing(kit, llm, editor);
        this.chat = new PrivateChat(kit, privateLlm, editor, this);
    }

    // =====================================================================
    // finding sessions
    // =====================================================================

    public Optional<Session> byThread(String threadId) {
        return store.byThread(threadId);
    }

    /** A session that is still open, for buttons in private messages (those are not in the thread). */
    public Optional<Session> activeById(String id) {
        return store.byId(id).filter(x -> x.step != Step.CLOSED);
    }

    // =====================================================================
    // opening and people
    // =====================================================================

    public Session start(String guildId, String channelId, String threadId, String userId, String userName,
                         String name, String boardId, String focus, Stage stage, StormTemplate template, String source) {
        Version from = store.version(source).orElse(null);
        Session s = setup.create(guildId, channelId, threadId, userId, userName, name, boardId, focus, stage, template, from);
        setup.postOpening(s, from);
        if (from != null && stage == Stage.PROCESS && from.stage == Stage.BIG_PICTURE) segments.offer(s, from);
        if (stage == Stage.PROCESS) scope.post(s);
        steps.postNextButton(s);
        return s;
    }

    /** /storming start's source: null when fine (or empty), else what to tell the facilitator. */
    public synchronized String sourceError(Stage stage, String source) {
        Version found = source == null || source.isBlank() ? null : store.version(source).orElse(null);
        return StormOpening.sourceError(stage, source, found, processVersions());
    }

    /** Locked Process Modelling versions: what a Software Design session can continue from. */
    public synchronized List<Version> processVersions() {
        return store.versions().stream().filter(v -> v.stage == Stage.PROCESS).toList();
    }

    /** Board members for the /storming join picker: [miroUserId, name]. */
    public List<String[]> boardMembers(Session s) {
        return setup.boardMembers(s);
    }

    /** Someone picked a board in the "看其他白板的例子" menu. Kept for the experiment log. */
    public void logDemoView(Session s, String actor, StormTemplate t) {
        setup.logDemoView(s, actor, t);
    }

    public synchronized String join(Session s, String userId, String userName, String miroUserId, String miroName) {
        return undo.undoable(s, userId, "加入（" + userName + "）", live -> setup.join(live, userId, userName, miroUserId, miroName));
    }

    /** The facilitator picked people from the Discord server; they are in right away. people: [discordId, name]. */
    public synchronized String addPeople(Session s, String actor, List<String[]> people) {
        String names = StormKit.truncate(String.join("、", people.stream().map(p -> p[1]).toList()), 40);
        return undo.undoable(s, actor, "加入（" + names + "）", live -> setup.addPeople(live, actor, people));
    }

    /** Optional: which board member someone is, so their stickies can be told apart. */
    public synchronized String linkMiro(Session s, String userId, String userName, String miroUserId, String miroName) {
        return undo.undoable(s, userId, "對應 Miro 帳號（" + userName + "）",
                live -> setup.linkMiro(live, userId, userName, miroUserId, miroName));
    }

    /** Shown to someone not in the session who tries to link a Miro account. */
    public static final String NOT_JOINED = SessionSetup.NOT_JOINED;

    /** ［對應我的 Miro 帳號（選填）］ */
    public static Button miroLinkButton(Session s) {
        return SessionSetup.miroLinkButton(s);
    }

    public synchronized String role(Session s, String actor, String targetId, String targetName, Role role) {
        return undo.undoable(s, actor, "把 " + targetName + " 設為" + StormKit.roleLabel(role),
                live -> setup.role(live, actor, targetId, targetName, role));
    }

    // =====================================================================
    // commands
    // =====================================================================

    public synchronized String next(Session s, String actor) {
        return undo.undoable(s, actor, "進入下一步", live -> steps.next(live, actor));
    }

    public synchronized String close(Session s, String actor) {
        return undo.undoable(s, actor, "結束並鎖定", live -> closing.close(live, actor));
    }

    public synchronized String hotspotAdd(Session s, String actor, String text, String ownerId, String due) {
        return undo.undoable(s, actor, "新增 Hot Spot「" + StormKit.truncate(text, 20) + "」",
                live -> closing.hotspotAdd(live, actor, text, ownerId, due));
    }

    public synchronized String fix(Session s, String actor, String text) {
        return undo.undoable(s, actor, "修正「" + StormKit.truncate(text, 20) + "」", live -> closing.fix(live, actor, text));
    }

    public synchronized String timelineArrange(Session s, String actor) {
        if (SessionSetup.demoOnly(s) != null) return SessionSetup.demoOnly(s);
        return undo.undoable(s, actor, "提出時間軸順序", live -> {
            String r = timeline.arrange(live, actor);
            if (r.startsWith("已提出")) steps.claimTimelineStart(live); // cut by hand: no second cut after the cleanup answers
            return r;
        });
    }

    /** The timeline proposal's menus: drop the cut after phase k (merge) or cut phase k again (split). */
    public synchronized String timelineMenu(Session s, String actor, String proposalId, String what, int k) {
        String label = "merge".equals(what) ? "拿掉第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點" : "第 " + (k + 1) + " 段再切";
        return undo.undoable(s, actor, label, live -> timeline.menu(live, actor, proposalId, what, k));
    }

    /** The Big Picture segment this Process Modelling session zooms into (the menu). */
    public synchronized String pickSegment(Session s, String actor, int number) {
        return undo.undoable(s, actor, "選第 " + number + " 段", live -> segments.pick(live, actor, number));
    }

    /** /storming uml: the wall as a UML activity diagram (Process Modelling). */
    public synchronized String flowDraft(Session s, String actor) {
        return flowDraft(s, actor, null);
    }

    /**
     * roles: who takes part, from /storming uml roles: or the [填參與角色] form — role names ("HR、候選人、面試官")
     * or how many; blank or 0: lanes as on the board; null: not given this time.
     */
    public synchronized String flowDraft(Session s, String actor, String roles) {
        if (SessionSetup.demoOnly(s) != null) return SessionSetup.demoOnly(s);
        if (s.stage != Stage.PROCESS) return "流程圖在 Process Modelling 畫；Big Picture 請用 /storming timeline arrange 排時間軸。";
        String label = roles == null ? "起草流程圖" : "填參與角色（" + StormKit.truncate(roles.isBlank() ? "照白板" : roles, 20) + "）並重畫流程圖";
        return undo.undoable(s, actor, label, live -> flow.draft(live, actor, roles));
    }

    /** What the [填參與角色] form shows at first, for the flow chart with this id. */
    public synchronized String flowRolesPrefill(Session s, String flowId) {
        Session live = store.byId(s.id).orElse(s);
        return FlowRoles.rolesPrefill(live, live.flows.stream().filter(c -> c.id.equals(flowId)).findFirst().orElse(null));
    }

    /** The Aggregate, Context and backlog work only makes sense in a Software Design session. */
    static final String DESIGN_ONLY = "這是 Software Design 的指令。要用的話，先用 `/storming start type:Software Design` 開一場"
            + "（要接上一場 Process Modelling 就填 `source:`）。";

    public synchronized String contextAdd(Session s, String actor, String name, String contains) {
        if (s.stage != Stage.DESIGN) return DESIGN_ONLY;
        if (SessionSetup.demoOnly(s) != null) return SessionSetup.demoOnly(s);
        return undo.undoable(s, actor, "新增 Context「" + name + "」", live -> design.contextAdd(live, actor, name, contains));
    }

    /** Read-only: nothing to undo. */
    public synchronized String checkRules(Session s) {
        if (SessionSetup.demoOnly(s) != null) return SessionSetup.demoOnly(s);
        return design.checkRules(store.byId(s.id).orElse(s), false);
    }

    /** Read-only (posts a file): nothing to undo. */
    public synchronized String exportBacklog(Session s) {
        if (s.stage != Stage.DESIGN) return DESIGN_ONLY;
        if (SessionSetup.demoOnly(s) != null) return SessionSetup.demoOnly(s);
        return design.exportBacklog(store.byId(s.id).orElse(s));
    }

    // =====================================================================
    // private messages to the bot
    // =====================================================================

    /** The newest open session this person joined or runs, if any. */
    public synchronized Optional<Session> privateSession(String discordId) {
        return PrivateChat.sessionsOf(store.active(), discordId).stream().findFirst();
    }

    /** Where this person's newest open session is and what waits for them; no LLM. */
    public synchronized String privateStatus(String discordId) {
        return chat.status(discordId);
    }

    /** A private answer about the method or this person's session. Calls the LLM without holding the lock. */
    public ChatReply privateAnswer(String discordId, String question) {
        return chat.answer(discordId, question);
    }

    /** A draft Hot Spot to raise without a name, with the buttons that post or drop it. Calls the LLM without the lock. */
    public ChatReply privateConcern(String discordId, String text) {
        return chat.concern(discordId, text);
    }

    // =====================================================================
    // undo
    // =====================================================================

    /** Reverts the newest action: the board first (newest change first), then the session. */
    public synchronized String undo(Session s, String actor) {
        return undo.undo(s, actor);
    }

    public synchronized String history(Session s) {
        return undo.history(s);
    }

    // =====================================================================
    // buttons and forms
    // =====================================================================

    /** A button in the thread or in a private message; parts is its id split at ':'. */
    public synchronized ButtonResult onButton(Session s, String actor, String actorName, String[] parts) {
        Press b = Press.of(parts);
        Session live = store.byId(s.id).orElse(s);
        // toggles are their own undo: pressing again takes the vote back
        if (b.isToggle()) return route(live, actor, actorName, b);
        // a Hot Spot raised without a name: its undo record does not say who (only the facilitator can undo it)
        String by = b.is("anon") ? null : actor;
        return undo.undoable(live, by, undoLabel(live, b), x -> route(x, actor, actorName, b));
    }

    /** A form opened by a button (stm:...); parts is its id split at ':'. */
    public synchronized String onModal(Session s, String actor, String actorName, String[] parts, String text) {
        Press b = Press.of(parts);
        if (b.is("fl")) return flowDraft(s, actor, text);   // the [填參與角色] form: a new draft, recorded there
        String label = (b.is("bf") ? "自己寫主軸" : b.is("pp") ? "給 AI 的人員修改建議" : b.is("sc") ? ("write".equals(b.arg(0)) ? "寫主軸" : "給 AI 的範圍修改建議")
                : b.is("bc") ? "給 AI 的邊界修改建議" : "modify".equals(b.arg(1)) ? "給 AI 的分群修改建議" : "拒絕分群") + "（" + StormKit.truncate(text, 20) + "）";
        return undo.undoable(s, actor, label, live -> switch (b.action()) {
            case "grp" -> design.onGroupModal(live, actor, actorName, b, text);
            case "bf" -> segments.writeFocus(live, actor, text);
            case "pp" -> people.onSuggestion(live, actor, actorName, b.arg(0), text);
            case "sc" -> scope.onForm(live, actor, actorName, b.arg(0), text);
            case "bc" -> design.onContextSuggestion(live, actor, actorName, b.arg(0), text);
            default -> "已收到。";
        });
    }

    private ButtonResult route(Session s, String actor, String actorName, Press b) {
        // grouping is the facilitator's call (checked there); everything else needs joining first
        if (!b.isToggle() && !b.is("grp") && !StormKit.takesPart(s, actor))
            return ButtonResult.reply("請先 /storming join 加入這一場。");
        return switch (b.action()) {
            case "mode" -> setup.onModeVote(s, actor, b);
            case "modeend" -> setup.onEndModeVote(s, actor);
            case "next" -> steps.onNextButton(s, actor, b);
            case "end" -> steps.onEndBrainstorm(s, actor, actorName, b);
            case "vote" -> steps.onVote(s, actor, b);
            case "recheck" -> steps.recheck(s, actorName);
            case "cf" -> steps.onConfirm(s, actor, actorName, b);
            case "p" -> {
                ButtonResult r = questions.answer(s, actor, actorName, b.arg(0), b.arg(1));
                steps.afterCleanupAnswer(s);
                yield r;
            }
            case "tlgo" -> steps.onStartTimeline(s, actor);
            case "pp" -> people.onButton(s, actor, b);
            case "sc" -> scope.onButton(s, actor);
            case "expand" -> questions.expand(s);
            case "tl" -> timeline.onButton(s, actor, actorName, b);
            case "bf" -> segments.onButton(s, actor, b);
            case "fl" -> flow.onButton(s, actor, actorName, b);
            case "grp" -> design.onGroupButton(s, actor, actorName, b);
            case "cv" -> design.onCanvasButton(s, actor, actorName, b);
            case "bc" -> design.onContextButton(s, actor, b);
            case "agg" -> aggButton(s, actor, actorName, b);
            case "oi" -> closing.onOpenItem(s, actor, actorName, b);
            case "riskall" -> closing.acceptAllRisks(s, actor, actorName);
            case "anon" -> chat.onAnon(s, actor, b);
            default -> ButtonResult.reply("這個按鈕已失效。");
        };
    }

    /**
     * [重新分群] (agg:propose) and [重新起草全部畫布] / [重新起草這個] (agg:canvas[:group id]): the Aggregate step and
     * the canvas step run these on their own; the buttons run them again, e.g. after the board changed.
     */
    private ButtonResult aggButton(Session s, String actor, String actorName, Press b) {
        if (s.stage != Stage.DESIGN) return ButtonResult.reply(DESIGN_ONLY);
        if (SessionSetup.demoOnly(s) != null) return ButtonResult.reply(SessionSetup.demoOnly(s));
        if ("propose".equals(b.arg(0))) {
            String r = design.propose(s, actor);
            return r.startsWith("已") ? ButtonResult.answered(actorName + " 重新分群了，新的候選在下面") : ButtonResult.reply(r);
        }
        String name = null;
        if (!b.arg(1).isEmpty()) {
            Group g = s.groups.stream().filter(x -> x.id.equals(b.arg(1))).findFirst().orElse(null);
            if (g == null) return ButtonResult.reply("找不到這個 Aggregate，可能已經重新分群了。");
            name = g.name;
        }
        String r = design.canvas(s, actor, name);
        return r.startsWith("已") ? ButtonResult.answered(actorName + " 重新起草了" + (name == null ? "全部畫布" : "「" + name + "」") + "，新的在下面")
                : ButtonResult.reply(r);
    }

    /** How a button press reads in /storming history (and in the undo notice). */
    private static String undoLabel(Session s, Press b) {
        String a0 = b.arg(0), a1 = b.arg(1);
        return switch (b.action()) {
            case "p" -> {
                Proposal p = s.proposals.stream().filter(x -> x.id.equals(a0)).findFirst().orElse(null);
                if (p != null && p.privateTo != null) yield "回覆私下的便利貼問題"; // undo is announced: keep it neutral
                yield StormKit.choiceLabel(a1) + (p == null || p.text == null ? "" : "「" + StormKit.truncate(p.text, 24) + "」");
            }
            case "end" -> "yes".equals(a0) ? "結束 Brainstorming" : "再等等";
            case "modeend" -> "結束模式投票";
            case "next" -> "進入下一步";
            case "expand" -> "展開提醒";
            case "tlgo" -> "開始排時間軸";
            case "pp" -> "skip".equals(a1) ? "人員我們自己貼" : "把人員和外部系統貼到白板";
            case "sc" -> "確認範圍";
            case "oi" -> "claim".equals(a1) ? "認領待辦" : "接受風險";
            case "riskall" -> "全部具名接受風險";
            case "cf" -> "確認第 " + a0 + " 段";
            case "grp" -> "接受分群";
            case "bc" -> "採用 Bounded Context 草稿";
            case "cv" -> switch (a1) {
                case "r" -> "回答設計畫布的規則";
                case "t", "z" -> "選設計畫布的" + ("t".equals(a1) ? "流量" : "大小");
                case "apply" -> "把設計畫布畫到白板";
                default -> "設計畫布先不畫";
            };
            case "tl" -> "cancel".equals(a1) ? "不套用時間軸" : "q".equals(a1) ? "回答時間軸的問題" : "套用時間軸";
            case "fl" -> "q".equals(a1) ? "回答流程圖的路徑" : "apply".equals(a1) ? "把流程圖畫到白板" : "流程圖先不畫";
            case "bf" -> "move".equals(a0) ? "把第 " + a1 + " 段搬到白板" : "skip".equals(a0) ? "先不搬" : "自己寫主軸";
            case "recheck" -> "重新檢查";
            case "agg" -> "propose".equals(a0) ? "重新分群" : a1.isEmpty() ? "重新起草全部畫布" : "重新起草設計畫布";
            case "anon" -> "post".equals(a1) ? "不具名的 Hot Spot" : "不貼不具名的 Hot Spot";
            default -> "按鈕 " + b.action();
        };
    }

    // =====================================================================
    // /storming reset
    // =====================================================================

    /** Before the confirm button: what would be cleared. */
    public synchronized String resetSummary() {
        StormStore.Contents c = store.contents();
        return "要清除所有 EventStorming 紀錄嗎？\n"
                + "- 場次 " + c.sessions() + " 場（還在進行的 " + c.active() + " 場）\n"
                + "- 鎖定的版本 " + c.versions() + " 個\n"
                + "- 動作紀錄 " + c.actionLines() + " 筆、LLM 呼叫紀錄 " + c.llmCallLines() + " 筆\n"
                + "不會直接刪掉：會整包移到 `" + store.dataDir().resolve("cleared").toAbsolutePath() + "` 底下一個以時間命名的資料夾，想找回可以從那裡搬回來，"
                + "確定不要了再自己刪那個資料夾。\n"
                + "Miro 白板、Miro 連線和 Discord 討論串都不會動；舊討論串裡的按鈕之後會顯示已失效。\n"
                + "⚠ 正式實驗開始後別用：實驗紀錄也會一起移走。";
    }

    /** After the confirm button: moves all EventStorming data aside and starts empty. */
    public synchronized String resetAll(String actor) {
        StormStore.Contents c = store.contents();
        Path moved;
        try {
            moved = store.clearAll();
        } catch (Exception e) {
            return "清除失敗：" + e.getMessage() + "。可能只搬了一部分，請看 `" + store.dataDir().toAbsolutePath() + "`。";
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("movedTo", moved.toString());
        detail.put("sessions", c.sessions());
        detail.put("versions", c.versions());
        store.log("-", actor, "reset", detail);
        return "已清除：" + c.sessions() + " 場、" + c.versions() + " 個版本和所有紀錄，移到 `" + moved.toAbsolutePath() + "`。\n"
                + "現在可以重新 /storming start。要找回的話，先停掉 bot，再把那個資料夾裡的東西搬回 `"
                + store.dataDir().toAbsolutePath() + "`。";
    }

    // =====================================================================
    // background: brainstorm polling and owner reminders
    // =====================================================================

    @Scheduled(fixedDelay = 20_000, initialDelay = 30_000)
    public void pollBrainstorming() {
        for (Session s : store.active()) {
            if (!StepRunner.polled(s)) continue;
            synchronized (this) {
                steps.poll(s);
            }
        }
    }

    @Scheduled(cron = "0 0 9 * * *")
    public void remindOwners() {
        for (Session s : store.all()) closing.remindOwners(s);
    }
}

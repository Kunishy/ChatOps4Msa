package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.PeopleDraft;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.StickyQuestions;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.TimelineStep;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.chat.ChatReply;
import ntou.soselab.chatops4msa.Service.EventStormingService.chat.PrivateChat;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SessionLocks;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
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
import java.util.function.Function;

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
 * The bot records, checks, asks and proposes; people decide. Everything that reads or changes a session runs under
 * that session's lock ({@link SessionLocks}).
 */
@Service
public class StormingService {

    private final StormStore store;
    private final SessionLocks locks = new SessionLocks();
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
    private final ButtonTable buttons = new ButtonTable();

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
        this.segments = new SegmentPicker(kit, llm, editor, locks);
        this.people = new PeopleDraft(kit, llm, editor);
        this.scope = new ScopeCard(kit, llm);
        this.steps = new StepRunner(kit, llm, setup, questions, timeline, people, design, flow);
        this.closing = new SessionClosing(kit, llm, editor);
        this.chat = new PrivateChat(kit, privateLlm, editor, locks);
        setup.buttons(buttons);
        steps.buttons(buttons);
        questions.buttons(buttons);
        timeline.buttons(buttons);
        people.buttons(buttons);
        scope.buttons(buttons);
        segments.buttons(buttons);
        flow.buttons(buttons);
        design.buttons(buttons);
        closing.buttons(buttons);
        chat.buttons(buttons);
    }

    /** One action on a session: it waits for the session's other actions, and can be undone. */
    private <T> T act(Session s, String actor, String label, Function<Session, T> action) {
        return locks.with(s.id, () -> undo.undoable(s, actor, label, action));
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
        return locks.with(s.id, () -> {
            setup.postOpening(s, from);
            if (from != null && stage == Stage.PROCESS && from.stage == Stage.BIG_PICTURE) segments.offer(s, from);
            if (stage == Stage.PROCESS) scope.post(s);
            steps.postNextButton(s);
            return s;
        });
    }

    /** /storming start's source: null when fine (or empty), else what to tell the facilitator. */
    public String sourceError(Stage stage, String source) {
        Version found = source == null || source.isBlank() ? null : store.version(source).orElse(null);
        return StormOpening.sourceError(stage, source, found, processVersions());
    }

    /** Locked Process Modelling versions: what a Software Design session can continue from. */
    public List<Version> processVersions() {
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

    public String join(Session s, String userId, String userName, String miroUserId, String miroName) {
        return act(s, userId, "加入（" + userName + "）", live -> setup.join(live, userId, userName, miroUserId, miroName));
    }

    /** The facilitator picked people from the Discord server; they are in right away. people: [discordId, name]. */
    public String addPeople(Session s, String actor, List<String[]> people) {
        String names = StormKit.truncate(String.join("、", people.stream().map(p -> p[1]).toList()), 40);
        return act(s, actor, "加入（" + names + "）", live -> setup.addPeople(live, actor, people));
    }

    /** Optional: which board member someone is, so their stickies can be told apart. */
    public String linkMiro(Session s, String userId, String userName, String miroUserId, String miroName) {
        return act(s, userId, "對應 Miro 帳號（" + userName + "）",
                live -> setup.linkMiro(live, userId, userName, miroUserId, miroName));
    }

    /** Shown to someone not in the session who tries to link a Miro account. */
    public static final String NOT_JOINED = SessionSetup.NOT_JOINED;

    /** ［對應我的 Miro 帳號（選填）］ */
    public static Button miroLinkButton(Session s) {
        return SessionSetup.miroLinkButton(s);
    }

    public String role(Session s, String actor, String targetId, String targetName, Role role) {
        return act(s, actor, "把 " + targetName + " 設為" + StormKit.roleLabel(role),
                live -> setup.role(live, actor, targetId, targetName, role));
    }

    // =====================================================================
    // commands
    // =====================================================================

    public String close(Session s, String actor) {
        return act(s, actor, "結束並鎖定", live -> closing.close(live, actor));
    }

    public String hotspotAdd(Session s, String actor, String text, String ownerId, String due) {
        return act(s, actor, "新增 Hot Spot「" + StormKit.truncate(text, 20) + "」",
                live -> closing.hotspotAdd(live, actor, text, ownerId, due));
    }

    public String fix(Session s, String actor, String text) {
        return act(s, actor, "修正「" + StormKit.truncate(text, 20) + "」", live -> closing.fix(live, actor, text));
    }

    public String timelineArrange(Session s, String actor) {
        return act(s, actor, "提出時間軸順序", live -> {
            Answer r = timeline.arrange(live, actor);
            if (r.done()) steps.claimTimelineStart(live); // cut by hand: no second cut after the cleanup answers
            return r.text();
        });
    }

    /** The timeline proposal's menus: drop the cut after phase k (merge) or cut phase k again (split). */
    public ButtonResult timelineMenu(Session s, String actor, String actorName, String proposalId, String what, int k) {
        String label = "merge".equals(what) ? "拿掉第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點" : "第 " + (k + 1) + " 段再切";
        return act(s, actor, label, live -> timeline.menu(live, actor, actorName, proposalId, what, k));
    }

    /** The Big Picture segment this Process Modelling session zooms into (the menu). */
    public ButtonResult pickSegment(Session s, String actor, int number) {
        return act(s, actor, "選第 " + number + " 段", live -> segments.pick(live, actor, number));
    }

    /**
     * /storming uml: the wall as a UML activity diagram (Process Modelling).
     * roles: who takes part — role names ("HR、候選人、面試官") or how many; blank or 0: lanes as on the board;
     * null: not given this time.
     */
    public String flowDraft(Session s, String actor, String roles) {
        return act(s, actor, StormFlowService.rolesLabel(roles), live -> flow.draft(live, actor, roles)).text();
    }

    public String contextAdd(Session s, String actor, String name, String contains) {
        return act(s, actor, "新增 Context「" + name + "」", live -> design.contextAdd(live, actor, name, contains));
    }

    /** Read-only: nothing to undo. */
    public String checkRules(Session s) {
        return locks.with(s.id, () -> design.checkRules(store.byId(s.id).orElse(s), false));
    }

    /** Read-only (posts a file): nothing to undo. */
    public String exportBacklog(Session s) {
        return locks.with(s.id, () -> design.exportBacklog(store.byId(s.id).orElse(s)));
    }

    // =====================================================================
    // private messages to the bot
    // =====================================================================

    /** The newest open session this person joined or runs, if any. */
    public Optional<Session> privateSession(String discordId) {
        return PrivateChat.sessionsOf(store.active(), discordId).stream().findFirst();
    }

    /** Where this person's newest open session is and what waits for them; no LLM. */
    public String privateStatus(String discordId) {
        return chat.status(discordId);
    }

    /** A private answer about the method or this person's session. Calls the LLM without holding the session. */
    public ChatReply privateAnswer(String discordId, String question) {
        return chat.answer(discordId, question);
    }

    /** A draft Hot Spot to raise without a name, with the buttons that post or drop it. Calls the LLM without holding the session. */
    public ChatReply privateConcern(String discordId, String text) {
        return chat.concern(discordId, text);
    }

    // =====================================================================
    // undo
    // =====================================================================

    /** Reverts the newest action: the board first (newest change first), then the session. */
    public String undo(Session s, String actor) {
        return locks.with(s.id, () -> undo.undo(s, actor));
    }

    public String history(Session s) {
        return locks.with(s.id, () -> undo.history(s));
    }

    // =====================================================================
    // buttons and forms
    // =====================================================================

    /** A button in the thread or in a private message. What each one does is in its stage's buttons(...) method. */
    public ButtonResult onButton(Session s, String actor, String actorName, Press b) {
        return locks.with(s.id, () -> {
            Session live = store.byId(s.id).orElse(s);
            // toggles are their own undo: pressing again takes the vote back
            if (b.isToggle()) return buttons.press(live, actor, actorName, b);
            if (!StormKit.takesPart(live, actor)) return ButtonResult.reply(StormKit.JOIN_FIRST);
            // a Hot Spot raised without a name: its undo record does not say who (only the facilitator can undo it)
            String by = b.is("anon") ? null : actor;
            return undo.undoable(live, by, buttons.label(live, b), x -> buttons.press(x, actor, actorName, b));
        });
    }

    /** The form this button opens, or null when pressing it acts at once. Does not wait for a busy session. */
    public Form form(Session s, String actor, Press b) {
        return buttons.form(store.byId(s.id).orElse(s), actor, b);
    }

    /** A form was filled in; b has the same parts as the button that opened it. */
    public ButtonResult onForm(Session s, String actor, String actorName, Press b, String text) {
        return act(s, actor, buttons.formLabel(b, text), live -> buttons.submit(live, actor, actorName, b, text));
    }

    // =====================================================================
    // /storming reset
    // =====================================================================

    /** Before the confirm button: what would be cleared. */
    public String resetSummary() {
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

    /** After the confirm button, once no session is doing anything: moves all EventStorming data aside and starts empty. */
    public String resetAll(String actor) {
        return locks.alone(() -> clearAll(actor));
    }

    private String clearAll(String actor) {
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
        // a session that is busy is looked at again next time
        for (Session s : store.active())
            if (StepRunner.polled(s)) locks.ifFree(s.id, () -> store.byId(s.id).filter(StepRunner::polled).ifPresent(steps::poll));
    }

    @Scheduled(cron = "0 0 9 * * *")
    public void remindOwners() {
        for (Session s : store.all()) locks.run(s.id, () -> store.byId(s.id).ifPresent(closing::remindOwners));
    }
}

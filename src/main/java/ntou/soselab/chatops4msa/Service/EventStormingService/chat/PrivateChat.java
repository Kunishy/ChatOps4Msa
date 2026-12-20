package ntou.soselab.chatops4msa.Service.EventStormingService.chat;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.SessionSetup;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StepGuide;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StepRunner;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormOpening;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PrivateChatLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Talking with the bot in a private message, about the open session the person is in:
 * <ul>
 *   <li>where the session is and what waits for them (from the store, no LLM)</li>
 *   <li>a private answer to a question about the method or this board (LLM, grounded in the board)</li>
 *   <li>a concern raised without their name: the bot drafts a Hot Spot, and only their [不具名貼出] posts it</li>
 * </ul>
 * Nothing here records who asked or who raised a concern: the action log gets no actor, and the undo record of
 * an anonymous Hot Spot has none either (so only the facilitator can undo it).
 */
public class PrivateChat {

    /** A drafted Hot Spot waiting for its writer's button; in memory only, so a restart forgets it. */
    private record Draft(String id, String sessionId, String text, String ownerId, long at) {
    }

    static final String NOT_IN_SESSION = "你目前沒有加入進行中的 EventStorming。要參加的話，請主持人用 /storming join 把你加進去，或到那一場的討論串自己打 /storming join。";
    static final long DRAFT_KEPT_MS = 24 * 60 * 60 * 1000L;
    static final int WALL_PER_TYPE = 150;   // a whole Big Picture wall: cutting it made the model miss stickies
    static final int WALL_TEXT_MAX = 60;

    private final StormKit kit;
    private final PrivateChatLlm llm;
    private final MiroEditor editor;
    private final Object lock;
    private final Map<String, Draft> drafts = new ConcurrentHashMap<>();

    /** lock: the StormingService, held while reading or changing a session; never held during LLM or Miro calls. */
    public PrivateChat(StormKit kit, PrivateChatLlm llm, MiroEditor editor, Object lock) {
        this.kit = kit;
        this.llm = llm;
        this.editor = editor;
        this.lock = lock;
    }

    /** Open sessions this person joined or runs, newest first. */
    public static List<Session> sessionsOf(Collection<Session> sessions, String discordId) {
        return sessions.stream()
                .filter(s -> s.step != Step.CLOSED)
                .filter(s -> s.participants.containsKey(discordId) || discordId.equals(s.facilitatorId))
                .sorted(Comparator.comparingLong((Session s) -> s.createdAt).reversed())
                .toList();
    }

    // ---------------- 會議導航 ----------------

    /** Where the person's newest open session is and what waits for them. Call with the lock held. */
    public String status(String discordId) {
        List<Session> mine = sessionsOf(kit.store.active(), discordId);
        if (mine.isEmpty()) return NOT_IN_SESSION;
        Session s = mine.get(0);
        kit.store.log(s.id, null, "dm_status", Map.of());
        List<Step> steps = Step.stepsOf(s.stage);
        StringBuilder sb = new StringBuilder("**").append(s.name).append("**（").append(StormOpening.stageLabel(s.stage)).append("）");
        if (s.threadId != null) sb.append(" <#").append(s.threadId).append(">");
        sb.append("\n現在：第 ").append(steps.indexOf(s.step) + 1).append("／").append(steps.size())
                .append(" 步「").append(s.step.label).append("」");
        sb.append("\n這一步要做的：").append(StepGuide.whatToDo(s.step));
        String bot = StepGuide.botDoes(s.step);
        if (bot != null && StormTemplate.of(s).readsBoard) sb.append("\nbot 會做的：").append(bot);
        List<String> commands = StepGuide.commands(s.step);
        if (!commands.isEmpty()) sb.append("\n這一步可能用到的指令：\n・").append(String.join("\n・", commands));
        Role role = s.roleOf(discordId);
        sb.append("\n你的角色：").append(role == null ? "還沒加入" : StormKit.roleLabel(role));
        List<String> waiting = waitingFor(s, discordId);
        if (waiting.isEmpty()) sb.append("\n目前沒有等你處理的事。");
        else sb.append("\n等你處理的：\n・").append(String.join("\n・", waiting));
        if (s.isFacilitator(discordId)) {
            Step next = s.step.next();
            sb.append("\n你是主持人：").append(next == null ? "這是最後一步，做完後用 /storming close 結束並鎖定。"
                    : "這一步做完後，按討論串裡的［下一步：" + next.label + "］。");
        }
        if (mine.size() > 1)
            sb.append("\n（你也在：").append(String.join("、", mine.subList(1, mine.size()).stream().map(x -> "「" + x.name + "」").toList()))
                    .append("。這裡說的是最新開的那一場。）");
        return sb.toString();
    }

    /** What this person still has to answer, vote on or handle in the session. */
    static List<String> waitingFor(Session s, String discordId) {
        List<String> out = new ArrayList<>();
        long asked = s.proposals.stream().filter(p -> !p.resolved && discordId.equals(p.privateTo)).count();
        if (asked > 0) out.add("我私訊問你的便利貼問題還有 " + asked + " 題沒回答（往上找我傳給你的訊息）");
        if (!SessionSetup.modeDecided(s) && !s.modeVotes.containsKey(discordId)) out.add("新手或熟悉模式還沒投票（討論串開頭的按鈕）");
        if (s.step == Step.BP_VOTING) {
            int left = StepRunner.HOTSPOT_VOTES - s.hotspotVotes.getOrDefault(discordId, List.of()).size();
            if (left > 0) out.add("Hot Spot 投票你還有 " + left + " 票（討論串裡的按鈕）");
        }
        for (OpenItem o : s.openItems) {
            if (!"OPEN".equals(o.status) || !discordId.equals(o.ownerId)) continue;
            out.add("你負責的 " + ("HOTSPOT".equals(o.kind) ? "Hot Spot" : "待辦") + " #" + o.id + "「" + StormKit.truncate(o.text, 30) + "」"
                    + (o.due == null ? "" : "，期限 " + o.due));
        }
        return out;
    }

    // ---------------- 私下問問題 ----------------

    /** A private answer, grounded in the person's newest open session and its board when there is one. */
    public ChatReply answer(String discordId, String question) {
        Session live;
        String session;
        synchronized (lock) {
            List<Session> mine = sessionsOf(kit.store.active(), discordId);
            live = mine.isEmpty() ? null : mine.get(0);
            session = live == null ? "" : sessionJson(live, discordId);
            if (live != null) kit.store.log(live.id, null, "dm_ask", Map.of());
        }
        String wall = "";
        if (live != null && StormTemplate.of(live).readsBoard) {
            BoardSnapshot snap = kit.readQuiet(live);
            if (snap != null) wall = wallJson(snap);
        }
        String answer = llm.answer(live == null ? PrivateChatLlm.NO_SESSION : live.id, session, wall, question);
        return ChatReply.of(answer == null ? "我現在沒辦法回答，請稍後再試一次。" : answer);
    }

    /** The session as the LLM sees it: step, what to do, focus, the person's role and the open Hot Spots. */
    static String sessionJson(Session s, String discordId) {
        List<Step> steps = Step.stepsOf(s.stage);
        Role role = s.roleOf(discordId);
        JSONArray hotspots = new JSONArray();
        for (OpenItem o : s.openItems)
            if ("HOTSPOT".equals(o.kind) && "OPEN".equals(o.status) && hotspots.length() < 15) hotspots.put(o.text);
        return new JSONObject()
                .put("name", s.name)
                .put("stage", StormOpening.stageLabel(s.stage))
                .put("step", s.step.label)
                .put("stepNumber", (steps.indexOf(s.step) + 1) + "/" + steps.size())
                .put("whatToDo", StepGuide.whatToDo(s.step))
                .put("botDoes", StepGuide.botDoes(s.step) == null ? "" : StepGuide.botDoes(s.step))
                .put("commands", new JSONArray(StepGuide.commands(s.step)))
                .put("focus", s.focus == null ? "" : s.focus)
                .put("mode", !SessionSetup.modeDecided(s) ? "還沒決定" : s.mode == Mode.NOVICE ? "新手" : "熟悉")
                .put("yourRole", role == null ? "還沒加入" : StormKit.roleLabel(role))
                .put("openHotspots", hotspots)
                .toString();
    }

    /** The board's sticky texts by kind, events in timeline order; at most WALL_PER_TYPE of each kind. */
    static String wallJson(BoardSnapshot snap) {
        Map<StickyType, String> keys = new LinkedHashMap<>();
        keys.put(StickyType.EVENT, "events");
        keys.put(StickyType.COMMAND, "commands");
        keys.put(StickyType.ACTOR, "actors");
        keys.put(StickyType.EXTERNAL, "externalSystems");
        keys.put(StickyType.POLICY, "policies");
        keys.put(StickyType.READ_MODEL, "readModels");
        keys.put(StickyType.HOTSPOT, "hotspots");
        keys.put(StickyType.OTHER, "other");
        JSONObject wall = new JSONObject();
        for (Map.Entry<StickyType, String> k : keys.entrySet()) {
            List<Sticky> list = k.getKey() == StickyType.EVENT ? StormRules.byX(snap.ofType(StickyType.EVENT)) : snap.ofType(k.getKey());
            JSONArray texts = new JSONArray();
            for (int i = 0; i < list.size() && i < WALL_PER_TYPE; i++) texts.put(StormKit.truncate(list.get(i).text, WALL_TEXT_MAX));
            if (list.size() > WALL_PER_TYPE) texts.put("…另外 " + (list.size() - WALL_PER_TYPE) + " 張");
            if (!texts.isEmpty()) wall.put(k.getValue(), texts);
        }
        return wall.toString();
    }

    // ---------------- 匿名提出疑問 ----------------

    /** A draft Hot Spot for the concern, with [不具名貼出] [不要貼]; nothing is posted until the person presses. */
    public ChatReply concern(String discordId, String text) {
        Session live;
        List<String> names;
        synchronized (lock) {
            List<Session> mine = sessionsOf(kit.store.active(), discordId);
            if (mine.isEmpty()) return ChatReply.of(NOT_IN_SESSION);
            live = mine.get(0);
            if (!StormKit.takesPart(live, discordId))
                return ChatReply.of("你在「" + live.name + "」是觀察者，不能提出 Hot Spot。");
            names = namesIn(live);
        }
        PrivateChatLlm.Concern c = llm.draftConcern(live.id, live.focus, text);
        if (c == null) return ChatReply.of("我現在沒辦法整理這段話，請稍後再試一次。");
        if (c.hotspot().isEmpty())
            return ChatReply.of(c.ask().isEmpty() ? "想提出什麼疑問？直接打給我，我幫你整理成不具名的 Hot Spot。" : c.ask());
        Draft d;
        synchronized (lock) {
            d = keep(live.id, c.hotspot(), discordId);
        }
        StringBuilder sb = new StringBuilder("我會這樣不具名貼到「").append(live.name).append("」的討論串")
                .append(kit.token(live) == null ? "" : "，也在白板貼一張粉紅色 Hot Spot").append("：\n> ").append(c.hotspot());
        List<String> leaked = names.stream().filter(n -> c.hotspot().contains(n)).toList();
        if (!leaked.isEmpty())
            sb.append("\n⚠ 草稿裡有「").append(String.join("、", leaked)).append("」，貼出後大家都看得到；介意的話換個說法再傳一次。");
        sb.append("\n討論串和 bot 的紀錄都不會寫是誰提的。想改寫就直接再傳一次，按［不具名貼出］才會貼。");
        return new ChatReply(sb.toString(), List.of(
                Button.primary(StormIds.button(live, "anon", d.id(), "post"), "不具名貼出"),
                Button.secondary(StormIds.button(live, "anon", d.id(), "drop"), "不要貼")));
    }

    /** st:{session}:anon:{draft}:post|drop, pressed in the private message. Runs with the lock held. */
    public ButtonResult onAnon(Session s, String actor, Press b) {
        Draft d = drafts.get(b.arg(0));
        if (d == null || !d.sessionId().equals(s.id) || !d.ownerId().equals(actor))
            return new ButtonResult("這份草稿已經失效（可能已經處理過，或 bot 重新啟動過），要提出的話請再傳一次。", null, true);
        drafts.remove(d.id());
        if (!"post".equals(b.arg(1))) return new ButtonResult("好，沒有貼出。", "→ 沒有貼出", true);

        OpenItem o = new OpenItem();
        o.id = StormKit.shortId(6);
        o.kind = "HOTSPOT";
        o.text = d.text();
        String token = kit.token(s);
        if (token != null) {
            try {
                o.stickyId = editor.create(token, s.boardId, d.text(), "pink");
            } catch (MiroClient.MiroApiException e) {
                System.out.println("[Storm] could not add hot spot sticky: " + e.getStatus());
            } catch (RuntimeException e) {
                // Miro unreachable: the Hot Spot is still recorded and posted in the thread
                System.out.println("[Storm] could not add hot spot sticky: " + e.getClass().getSimpleName());
            }
        }
        s.openItems.add(o);
        kit.store.save(s);
        kit.store.log(s.id, null, "hotspot_anonymous", Map.of("id", o.id));
        kit.msg.post(s, "有人私下提出一個 Hot Spot（不具名）：「" + d.text() + "」" + (o.stickyId == null ? "" : "，也貼到白板上了")
                + "。收尾時會請大家認領或接受風險。");
        return new ButtonResult("已不具名貼到「" + s.name + "」的討論串。", "→ 已不具名貼出", true);
    }

    private Draft keep(String sessionId, String text, String ownerId) {
        long now = System.currentTimeMillis();
        drafts.values().removeIf(x -> now - x.at() > DRAFT_KEPT_MS);
        Draft d = new Draft(StormKit.shortId(8), sessionId, text, ownerId, now);
        drafts.put(d.id(), d);
        return d;
    }

    /** Names people in the session go by (Discord and Miro), to warn when a draft still contains one. */
    static List<String> namesIn(Session s) {
        Set<String> names = new LinkedHashSet<>();
        for (Participant p : s.participants.values()) {
            if (p.name != null && p.name.trim().length() >= 2) names.add(p.name.trim());
            if (p.miroName != null && p.miroName.trim().length() >= 2) names.add(p.miroName.trim());
        }
        return new ArrayList<>(names);
    }
}

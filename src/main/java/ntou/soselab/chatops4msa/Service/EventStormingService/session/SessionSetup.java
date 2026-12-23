package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Opening a session and who is in it: the opening card and demo image, joining, roles, and the vote on
 * novice or familiar mode.
 */
public class SessionSetup {

    private final StormKit kit;
    private final MiroClient miro;

    SessionSetup(StormKit kit, MiroClient miro) {
        this.kit = kit;
        this.miro = miro;
    }

    /** The new session with the facilitator in it, continuing from the source version when there is one. */
    Session create(String guildId, String channelId, String threadId, String userId, String userName, String name,
                   String boardId, String focus, Stage stage, StormTemplate template, Version source) {
        Session s = new Session();
        s.id = StormKit.shortId(8);
        s.name = name;
        s.stage = stage;
        s.template = (template != null && template.stage == stage ? template : StormTemplate.main(stage)).id;
        s.step = Step.firstOf(stage);
        s.mode = Mode.NOVICE;
        s.guildId = guildId;
        s.channelId = channelId;
        s.threadId = threadId;
        s.boardId = boardId;
        s.focus = focus;
        s.facilitatorId = userId;
        s.createdAt = System.currentTimeMillis();
        s.stepStartedAt = s.createdAt;
        Participant p = new Participant();
        p.discordId = userId;
        p.name = userName;
        p.role = Role.FACILITATOR;
        p.consented = true;
        s.participants.put(userId, p);
        if (source != null) {
            s.sourceVersionId = source.id;
            if (s.focus == null || s.focus.isBlank()) s.focus = source.focus;
        }
        kit.store.save(s);
        kit.store.log(s.id, userId, "storm_start", Map.of("stage", stage.name(), "template", s.template,
                "source", s.sourceVersionId == null ? "" : s.sourceVersionId));
        return s;
    }

    void postOpening(Session s, Version source) {
        kit.msg.post(s, StormOpening.card(s));
        postDemo(s, StormTemplate.of(s));
        kit.msg.post(s, StepGuide.intro(s.step, StormTemplate.of(s).readsBoard));
        kit.msg.post(s, "選模式（多數決，主持人可按［結束投票］直接定案）：\n"
                        + "新手＝每類問題逐張問並附理由；熟悉＝只逐張問重複、超出範圍、意思不明。",
                List.of(Button.primary(StormIds.button(s, "mode", "NOVICE"), "新手模式"),
                        Button.secondary(StormIds.button(s, "mode", "FAMILIAR"), "熟悉模式"),
                        Button.success(StormIds.button(s, "modeend"), "結束投票")));
        if (source != null) {
            StringBuilder sb = new StringBuilder("上一場是「" + source.id + "」。");
            List<OpenItem> open = source.openItems.stream().filter(o -> !"DONE".equals(o.status)).toList();
            if (open.isEmpty() && source.deferredQuestions.isEmpty()) sb.append("沒有未完成的事項。");
            for (OpenItem o : open)
                sb.append("\n- ").append(o.text).append(o.ownerId == null ? "" : "（<@" + o.ownerId + ">）")
                        .append("RISK_ACCEPTED".equals(o.status) ? "（已接受風險）" : "");
            for (String q : source.deferredQuestions) sb.append("\n- 待查：").append(q);
            kit.msg.post(s, sb.toString());
        }
        if (kit.token(s) == null) kit.msg.post(s, "提醒：主持人還沒連 Miro，請先跑 `/miro_connect`，我才讀得到白板。");
    }

    /** Demo image of the session's board, with a menu of the stage's other boards. */
    private void postDemo(Session s, StormTemplate t) {
        List<StormTemplate> all = StormTemplate.of(s.stage);
        StringSelectMenu menu = null;
        if (all.size() > 1) {
            StringSelectMenu.Builder b = StringSelectMenu.create(StormIds.menu(StormIds.DEMO_MENU, s)).setPlaceholder("看其他白板的例子");
            for (StormTemplate x : all) b.addOption(x.label, x.id, StormKit.truncate(x.summary, 100));
            menu = b.build();
        }
        byte[] png = StormOpening.image(t);
        if (png == null) System.out.println("[Storm] demo image missing: " + t.image());
        kit.msg.postDemo(s, StormOpening.demoText(t, menu != null), t.id + ".png", png, menu);
    }

    /** Someone picked a board in the "看其他白板的例子" menu. Kept for the experiment log. */
    void logDemoView(Session s, String actor, StormTemplate t) {
        kit.store.log(s.id, actor, "demo_view", Map.of("template", t.id));
    }

    // ---------------- people ----------------

    /** Board members for the /storming join picker: [miroUserId, name]. */
    List<String[]> boardMembers(Session s) {
        String token = kit.token(s);
        List<String[]> out = new ArrayList<>();
        if (token == null) return out;
        JSONArray members = miro.listBoardMembers(token, s.boardId);
        if (members != null) for (int i = 0; i < members.length() && out.size() < 25; i++) {
            JSONObject m = members.getJSONObject(i);
            out.add(new String[]{m.optString("id"), m.optString("name", m.optString("id"))});
        }
        return out;
    }

    /** Someone joins by themselves. A Miro account already linked stays when none is given. */
    String join(Session s, String userId, String userName, String miroUserId, String miroName) {
        Participant p = s.participants.getOrDefault(userId, new Participant());
        // a role given before joining makes an entry too, but only joining (or being added) counts as agreeing
        if (miroUserId == null && (p.consented || s.isFacilitator(userId))) return "你已經在「" + s.name + "」裡了。";
        p.discordId = userId;
        p.name = userName;
        if (miroUserId != null) {
            p.miroUserId = miroUserId;
            p.miroName = miroName;
        }
        p.consented = true;
        s.participants.put(userId, p);
        kit.store.save(s);
        kit.store.log(s.id, userId, "storm_join", Map.of("miroUser", miroUserId == null ? "" : miroUserId));
        return "已加入「" + s.name + "」" + (miroName == null ? "" : "，Miro 帳號：" + miroName) + "。你在這場的發言與決定會被記錄。";
    }

    /**
     * The facilitator picked people from the Discord server: they are in right away, no button to press (the
     * facilitator's choice counts as their agreement). The thread is told who was added, which also pulls them in.
     * people: [discordId, name].
     */
    String addPeople(Session s, String actor, List<String[]> people) {
        if (!s.isFacilitator(actor)) return "只有主持人可以把別人加進來。要加入自己的話，打 /storming join。";
        List<String> added = new ArrayList<>();
        List<String> already = new ArrayList<>();
        for (String[] person : people) {
            Participant p = s.participants.getOrDefault(person[0], new Participant());
            if (p.consented || s.isFacilitator(person[0])) {
                already.add(person[1]);
                continue;
            }
            p.discordId = person[0];
            p.name = person[1];
            p.consented = true;
            s.participants.put(person[0], p);
            added.add(person[0]);
        }
        String skipped = already.isEmpty() ? "" : "（" + StormKit.truncate(String.join("、", already), 300) + " 已經在這一場）";
        if (added.isEmpty()) return "選的人都已經在這一場了" + skipped + "。";
        kit.store.save(s);
        kit.store.log(s.id, actor, "storm_add_people", Map.of("added", added));
        String mentions = added.stream().map(id -> "<@" + id + ">").collect(java.util.stream.Collectors.joining("、"));
        kit.msg.post(s, "<@" + actor + "> 把 " + mentions + " 加進「" + s.name + "」了，這場的發言與決定會被記錄。\n"
                + "想讓 bot 認出你寫的便利貼，可以對應 Miro 帳號（選填）。", List.of(miroLinkButton(s)));
        return "已把 " + added.size() + " 人加進這一場，討論串裡有通知他們" + skipped + "。";
    }

    /** Optional, any time after joining: which board member is this person, so the bot knows whose stickies are whose. */
    String linkMiro(Session s, String userId, String userName, String miroUserId, String miroName) {
        if (s.roleOf(userId) == null) return NOT_JOINED;
        for (Participant o : s.participants.values())
            if (miroUserId.equals(o.miroUserId) && !userId.equals(o.discordId))
                return "「" + miroName + "」已經對應到 <@" + o.discordId + ">。選錯的話請他重新選。";
        Participant p = s.participants.get(userId);
        if (p == null) {   // a facilitator who isn't in the list yet
            p = new Participant();
            p.discordId = userId;
            p.name = userName;
            p.role = Role.FACILITATOR;
            p.consented = true;
            s.participants.put(userId, p);
        }
        p.miroUserId = miroUserId;
        p.miroName = miroName;
        kit.store.save(s);
        kit.store.log(s.id, userId, "storm_link_miro", Map.of("miroUser", miroUserId));
        return "好，你在 Miro 上是「" + miroName + "」。bot 之後會用這個帳號認出你寫的便利貼。";
    }

    static final String NOT_JOINED = "你還不在這一場。請主持人用 /storming join 把你加進來，或自己打 /storming join。";

    /** ［對應我的 Miro 帳號］: on the join reply and on the "added" message in the thread. */
    static Button miroLinkButton(Session s) {
        return Button.secondary(StormIds.button(s, "miro"), "對應我的 Miro 帳號（選填）");
    }

    String role(Session s, String actor, String targetId, String targetName, Role role) {
        if (!s.isFacilitator(actor)) return "只有主持人可以指定角色。";
        Participant p = s.participants.getOrDefault(targetId, new Participant());
        p.discordId = targetId;
        p.name = targetName;
        p.role = role;
        s.participants.put(targetId, p);
        kit.store.save(s);
        kit.store.log(s.id, actor, "storm_role", Map.of("target", targetId, "role", role.name()));
        return "已把 " + targetName + " 設為 " + StormKit.roleLabel(role) + "。";
    }

    // ---------------- novice or familiar mode ----------------

    void buttons(ButtonTable t) {
        t.on("mode", (s, actor, name, b) -> onModeVote(s, actor, b), "投模式");
        t.on("modeend", (s, actor, name, b) -> onEndModeVote(s, actor), "結束模式投票");
    }

    /** [新手模式] / [熟悉模式]: one vote each, pressing the other one changes it. The message shows the count. */
    private ButtonResult onModeVote(Session s, String actor, Press b) {
        if (modeDecided(s)) return ButtonResult.reply("投票已經結束，這場用" + StormKit.modeLabel(s.mode) + "模式。");
        String mode = b.arg(0);
        if (!"NOVICE".equals(mode) && !"FAMILIAR".equals(mode)) return ButtonResult.reply("這個按鈕已失效。");
        // the count would not change, so the message would not show that this press was seen
        if (mode.equals(s.modeVotes.put(actor, mode)))
            return ButtonResult.reply("你已經投" + StormKit.modeLabel(Mode.valueOf(mode)) + "模式了；要改就按另一個。");
        kit.store.save(s);
        kit.store.log(s.id, actor, "mode_vote", Map.of("mode", mode));
        long novice = s.modeVotes.values().stream().filter("NOVICE"::equals).count();
        return ButtonResult.tally("目前票數：新手 " + novice + "・熟悉 " + (s.modeVotes.size() - novice));
    }

    /** [結束投票]: the facilitator settles the mode without waiting for everyone. */
    private ButtonResult onEndModeVote(Session s, String actor) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人結束投票。");
        if (modeDecided(s))
            return ButtonResult.reply("模式已經決定了（" + StormKit.modeLabel(s.mode) + "）。要改的話可以 /storming undo。");
        String err = finalizeMode(s, actor);
        if (err != null) return ButtonResult.reply(err);
        return ButtonResult.done("投票結束：這場用" + StormKit.modeLabel(s.mode) + "模式");
    }

    public static boolean modeDecided(Session s) {
        return s.decisions.stream().anyMatch(d -> "MODE".equals(d.type));
    }

    /** Majority, the facilitator's vote breaks a tie. Null when settled, else why not. */
    String finalizeMode(Session s, String actor) {
        long novice = s.modeVotes.values().stream().filter("NOVICE"::equals).count();
        long familiar = s.modeVotes.values().stream().filter("FAMILIAR"::equals).count();
        Mode mode;
        if (novice > familiar) mode = Mode.NOVICE;
        else if (familiar > novice) mode = Mode.FAMILIAR;
        else if (s.modeVotes.containsKey(s.facilitatorId)) mode = Mode.valueOf(s.modeVotes.get(s.facilitatorId));
        else return "模式還沒決定（平手或沒人投票），請主持人先按一下模式按鈕。";
        s.mode = mode;
        kit.decide(s, "MODE", List.of(), mode.name(), "新手 " + novice + " 票、熟悉 " + familiar + " 票", actor);
        // the color card is about the event walls; Example Mapping and the canvases use colors differently
        if (mode == Mode.NOVICE && StormTemplate.of(s).readsBoard)
            kit.msg.post(s, "這場用新手模式。規則卡：\n"
                    + "- 事件寫「已經發生的事」：「職缺已建立」，不是「建立職缺」。\n"
                    + "- 顏色：橙＝事件、藍＝Command、黃＝人員、淺黃＝外部系統、粉紅＝Hot Spot、紫＝Policy、綠＝Read Model。\n"
                    + "- 不確定就貼粉紅色 Hot Spot，不用急著解決。");
        else kit.msg.post(s, "這場用" + StormKit.modeLabel(mode) + "模式。");
        return null;
    }
}

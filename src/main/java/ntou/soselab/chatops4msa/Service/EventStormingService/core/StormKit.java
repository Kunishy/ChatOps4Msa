package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;

import java.util.*;

/**
 * What every part of a session uses, kept in one place so every part records the same way: decisions and the
 * bot's questions (both go to the action log for the study), reading the board, who may do what, and short labels.
 */
public class StormKit {

    /** Numbers for the questions in one message: one row of buttons each, and a message holds 5 rows. */
    public static final String MARKS = "①②③④⑤";

    public final StormStore store;
    final BoardReader board;
    public final StormMessenger msg;

    public StormKit(StormStore store, BoardReader board, StormMessenger msg) {
        this.store = store;
        this.board = board;
        this.msg = msg;
    }

    // ---------------- recording ----------------

    public Decision decide(Session s, String type, List<String> subjects, String choice, String reason, String by) {
        Decision d = new Decision();
        d.id = shortId(8);
        d.type = type;
        d.subjects = new ArrayList<>(subjects);
        d.choice = choice;
        d.reason = reason;
        d.byDiscordId = by;
        d.at = System.currentTimeMillis();
        s.decisions.add(d);
        store.save(s);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("type", type);
        detail.put("subjects", subjects);
        detail.put("choice", choice == null ? "" : choice);
        store.log(s.id, by, "decision", detail);
        return d;
    }

    /** A question the bot asks about stickies; batch says when it is shown (see StickyQuestions). */
    public Proposal proposal(Session s, String kind, String label, List<String> stickyIds, String text, int batch) {
        Proposal p = new Proposal();
        p.id = shortId(6);
        p.kind = kind;
        p.label = label;
        p.stickyIds = new ArrayList<>(stickyIds);
        p.text = text;
        p.batch = batch;
        s.proposals.add(p);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("proposal", p.id);
        detail.put("kind", kind);
        detail.put("label", label == null ? "" : label);
        detail.put("stickies", stickyIds);
        store.log(s.id, "bot", "proposal", detail);
        return p;
    }

    // ---------------- reading ----------------

    /** The newest stored copy of a session (an undo replaces the stored object). */
    public Session fresh(Session s) {
        return store.byId(s.id).orElse(s);
    }

    /** The board, or null after telling the thread why it could not be read. */
    public BoardSnapshot read(Session s) {
        try {
            return board.read(s);
        } catch (IllegalStateException e) {
            msg.post(s, e.getMessage());
        } catch (MiroClient.MiroApiException e) {
            msg.post(s, "讀不到 Miro 白板：" + e.toUserMessage());
        }
        return null;
    }

    /** The board, or null without a word: for background work and follow-ups. */
    public BoardSnapshot readQuiet(Session s) {
        try {
            return board.read(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** The facilitator's Miro token, or null when they have not connected Miro. */
    public String token(Session s) {
        return board.token(s);
    }

    public static Map<String, Sticky> byId(BoardSnapshot snap) {
        Map<String, Sticky> byId = new HashMap<>();
        if (snap != null) snap.stickies().forEach(x -> byId.put(x.id, x));
        return byId;
    }

    public static Map<String, Integer> voteCounts(Session s) {
        Map<String, Integer> votes = new HashMap<>();
        s.hotspotVotes.values().forEach(list -> list.forEach(id -> votes.merge(id, 1, Integer::sum)));
        return votes;
    }

    /** The Discord id of the participant whose Miro account wrote the sticky, if they joined with it. */
    public static String authorDiscordId(Session s, Sticky st) {
        if (st == null || st.authorMiroId == null) return null;
        return s.participants.values().stream().filter(p -> st.authorMiroId.equals(p.miroUserId)).map(p -> p.discordId).findFirst().orElse(null);
    }

    // ---------------- who may do what ----------------

    /** Told to someone who has not joined. */
    public static final String JOIN_FIRST = "請先 /storming join 加入這一場。";

    /** Null when the bot reads this session's board; otherwise the reply for what needs the board. */
    public static String demoOnly(Session s) {
        StormTemplate t = StormTemplate.of(s);
        return t.readsBoard ? null : "這場的白板是「" + t.label + "」，bot 目前只提供範例，不讀這種白板。";
    }

    /** Joined and not only watching: may answer questions and add things. */
    public static boolean takesPart(Session s, String discordId) {
        Role r = s.roleOf(discordId);
        return r != null && r != Role.OBSERVER;
    }

    /** The facilitator or a domain expert: may accept risks, confirm the wall and fix a locked version. */
    public static boolean leads(Session s, String discordId) {
        Role r = s.roleOf(discordId);
        return r == Role.FACILITATOR || r == Role.DOMAIN_EXPERT;
    }

    // ---------------- labels ----------------

    public static String shortId(int length) {
        return UUID.randomUUID().toString().substring(0, length);
    }

    public static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    public static String modeLabel(Mode mode) {
        return mode == Mode.NOVICE ? "新手" : "熟悉";
    }

    public static String roleLabel(Role role) {
        return switch (role) {
            case FACILITATOR -> "主持人";
            case DOMAIN_EXPERT -> "領域專家";
            case PARTICIPANT -> "參與者";
            case OBSERVER -> "觀察者";
        };
    }

    /** What a sticky question's answer button did, as said in the thread. */
    public static String choiceLabel(String choice) {
        return switch (choice) {
            case "merge" -> "合併";
            case "keep" -> "保留";
            case "skip" -> "跳過";
            case "delete" -> "刪除";
            case "park" -> "移到停車場";
            case "recolor" -> "改成橙色";
            case "hotspot" -> "改成 Hot Spot";
            case "external" -> "改成外部系統";
            case "fixed" -> "改好了";
            case "filled" -> "補上了";
            case "unknown" -> "列為待查";
            default -> choice;
        };
    }
}

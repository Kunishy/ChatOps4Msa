package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.*;

/**
 * Runs an EventStorming session: Big Picture and Process Modeling steps, the buttons people press,
 * board polling while people brainstorm, and reminders to owners. Software Design lives in
 * {@link StormDesignService}. The bot records, checks, asks and proposes; people decide.
 */
@Service
public class StormingService {

    private final StormStore store;
    private final BoardReader board;
    private final SimilarityService similarity;
    private final StormLlm llm;
    private final StormMessenger msg;
    private final MiroClient miro;
    private final StormDesignService design;

    public StormingService(StormStore store, BoardReader board, SimilarityService similarity, StormLlm llm,
                           StormMessenger msg, MiroClient miro, StormDesignService design) {
        this.store = store;
        this.board = board;
        this.similarity = similarity;
        this.llm = llm;
        this.msg = msg;
        this.miro = miro;
        this.design = design;
    }

    /** What the Discord listener should do after a button or modal. */
    public record ButtonResult(String ephemeral, String append, boolean clearButtons, String modalAction) {
        static ButtonResult reply(String text) {
            return new ButtonResult(text, null, false, null);
        }

        static ButtonResult done(String append) {
            return new ButtonResult(null, append, true, null);
        }
    }

    // =====================================================================
    // session commands
    // =====================================================================

    public Optional<Session> byThread(String threadId) {
        return store.byThread(threadId);
    }

    public Session start(String guildId, String channelId, String threadId, String userId, String userName,
                         String name, String boardId, String focus, Stage stage, String source) {
        Session s = new Session();
        s.id = UUID.randomUUID().toString().substring(0, 8);
        s.name = name;
        s.stage = stage;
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
        Optional<Version> src = store.version(source);
        src.ifPresent(v -> {
            s.sourceVersionId = v.id;
            if (s.focus == null || s.focus.isBlank()) s.focus = v.focus;
        });
        store.save(s);
        store.log(s.id, userId, "storm_start", Map.of("stage", stage.name(), "source", s.sourceVersionId == null ? "" : s.sourceVersionId));
        postOpening(s, src.orElse(null));
        return s;
    }

    private void postOpening(Session s, Version source) {
        String stageLabel = switch (s.stage) {
            case BIG_PICTURE -> "Big Picture";
            case PROCESS -> "Process Modeling";
            case DESIGN -> "Software Design";
        };
        msg.post(s, "**" + s.name + "**（" + stageLabel + "）\n"
                + "主軸：" + (s.focus == null || s.focus.isBlank() ? "（未提供，這場不檢查超出範圍）" : s.focus) + "\n"
                + "規則：大家在 Miro 上貼便利貼；各自發想時我只記錄、不說話；我只提問，不會自己改白板，所有修改都由你們決定。\n"
                + "請每個人先 `/storm join`。主持人用 `/storm next` 進入下一步，用 `/storm close` 結束。");
        msg.post(s, "這場要用新手模式還是熟悉模式？\n"
                        + "- 新手模式：每一類問題都逐張問，並附上為什麼。\n"
                        + "- 熟悉模式：只逐張問重複、超出範圍、意思不明，其他類型只提醒一句。\n"
                        + "多數決，平手由主持人決定。",
                List.of(btn(s, Button.primary(id(s, "mode", "NOVICE"), "新手模式")),
                        btn(s, Button.secondary(id(s, "mode", "FAMILIAR"), "熟悉模式"))));
        if (source != null) {
            StringBuilder sb = new StringBuilder("上一場是「" + source.id + "」。");
            List<OpenItem> open = source.openItems.stream().filter(o -> !"DONE".equals(o.status)).toList();
            if (open.isEmpty() && source.deferredQuestions.isEmpty()) sb.append("沒有未完成的事項。");
            for (OpenItem o : open)
                sb.append("\n- ").append(o.text).append(o.ownerId == null ? "" : "（<@" + o.ownerId + ">）")
                        .append("RISK_ACCEPTED".equals(o.status) ? "（已接受風險）" : "");
            for (String q : source.deferredQuestions) sb.append("\n- 待查：").append(q);
            msg.post(s, sb.toString());
        }
        if (board.token(s) == null) msg.post(s, "提醒：主持人還沒有連線 Miro，請先跑 `/miro_connect`，我才讀得到白板。");
    }

    /** Board members for the /storm join picker: [miroUserId, name]. */
    public List<String[]> boardMembers(Session s) {
        String token = board.token(s);
        List<String[]> out = new ArrayList<>();
        if (token == null) return out;
        JSONArray members = miro.listBoardMembers(token, s.boardId);
        if (members != null) for (int i = 0; i < members.length() && out.size() < 25; i++) {
            JSONObject m = members.getJSONObject(i);
            out.add(new String[]{m.optString("id"), m.optString("name", m.optString("id"))});
        }
        return out;
    }

    public synchronized String join(Session s, String userId, String userName, String miroUserId, String miroName) {
        Participant p = s.participants.getOrDefault(userId, new Participant());
        p.discordId = userId;
        p.name = userName;
        p.miroUserId = miroUserId;
        p.miroName = miroName;
        p.consented = true;
        s.participants.put(userId, p);
        store.save(s);
        store.log(s.id, userId, "storm_join", Map.of("miroUser", miroUserId == null ? "" : miroUserId));
        return "已加入「" + s.name + "」" + (miroName == null ? "" : "，Miro 帳號：" + miroName) + "。你在這場的發言與決定會被記錄。";
    }

    public synchronized String role(Session s, String actor, String targetId, String targetName, Role role) {
        if (!s.isFacilitator(actor)) return "只有主持人可以指定角色。";
        Participant p = s.participants.getOrDefault(targetId, new Participant());
        p.discordId = targetId;
        p.name = targetName;
        p.role = role;
        s.participants.put(targetId, p);
        store.save(s);
        store.log(s.id, actor, "storm_role", Map.of("target", targetId, "role", role.name()));
        return "已把 " + targetName + " 設為 " + roleLabel(role) + "。";
    }

    public synchronized String next(Session s, String actor) {
        if (!s.isFacilitator(actor)) return "只有主持人可以進入下一步。";
        if (s.step == Step.CLOSED) return "這場已經結束。";
        if (s.decisions.stream().noneMatch(d -> "MODE".equals(d.type))) {
            String err = finalizeMode(s, actor);
            if (err != null) return err;
        }
        Step next = s.step.next();
        if (next == null) return "這是最後一步了，請用 /storm close 結束。";
        s.step = next;
        s.stepStartedAt = System.currentTimeMillis();
        store.save(s);
        store.log(s.id, actor, "storm_next", Map.of("step", next.name()));
        int number = Step.stepsOf(s.stage).indexOf(next) + 1;
        msg.post(s, "▶ 第 " + number + " 步：" + next.label);
        try {
            enterStep(s);
        } catch (Exception e) {
            msg.post(s, "這一步的檢查沒跑完：" + e.getMessage());
            System.out.println("[Storm] enterStep failed: " + e);
        }
        return "已進入「" + next.label + "」。";
    }

    private String finalizeMode(Session s, String actor) {
        long novice = s.modeVotes.values().stream().filter("NOVICE"::equals).count();
        long familiar = s.modeVotes.values().stream().filter("FAMILIAR"::equals).count();
        Mode mode;
        if (novice > familiar) mode = Mode.NOVICE;
        else if (familiar > novice) mode = Mode.FAMILIAR;
        else if (s.modeVotes.containsKey(s.facilitatorId)) mode = Mode.valueOf(s.modeVotes.get(s.facilitatorId));
        else return "模式還沒決定（平手或沒人投票），請主持人先按一下模式按鈕。";
        s.mode = mode;
        decide(s, "MODE", List.of(), mode.name(), "新手 " + novice + " 票、熟悉 " + familiar + " 票", actor);
        msg.post(s, "這場用" + (mode == Mode.NOVICE ? "新手" : "熟悉") + "模式。");
        if (mode == Mode.NOVICE) {
            msg.post(s, "新手規則卡：\n"
                    + "- 事件寫成「已經發生的事」，例如「職缺已建立」，而不是「建立職缺」。\n"
                    + "- 顏色：橙＝事件、藍＝Command、黃＝Actor、淺黃大張＝外部系統、粉紅＝Hot Spot、紫＝Policy、綠＝Read Model。\n"
                    + "- 不確定的事就貼粉紅色 Hot Spot，不用急著解決。");
        }
        return null;
    }

    public synchronized String close(Session s, String actor) {
        if (!s.isFacilitator(actor)) return "只有主持人可以結束這場。";
        if (s.step == Step.CLOSED) return "這場已經結束。";
        List<OpenItem> unowned = s.openItems.stream().filter(o -> "OPEN".equals(o.status) && o.ownerId == null).toList();
        long pending = s.proposals.stream().filter(p -> !p.resolved && !"MODE".equals(p.kind)).count();
        if (!unowned.isEmpty() || pending > 0) {
            for (OpenItem o : unowned)
                msg.post(s, "未處理：" + o.text + "\n要有人認領，或由主持人／領域專家具名接受風險。",
                        List.of(Button.primary(id(s, "oi", o.id, "claim"), "我認領"),
                                Button.secondary(id(s, "oi", o.id, "risk"), "接受風險")));
            if (pending > 0)
                msg.post(s, "還有 " + pending + " 則提問沒有回答。可以回去回答，或由主持人／領域專家一次具名接受風險。",
                        List.of(Button.secondary(id(s, "riskall"), "全部具名接受風險")));
            store.log(s.id, actor, "storm_close_blocked", Map.of("unowned", unowned.size(), "pending", pending));
            return "還有 " + (unowned.size() + pending) + " 項未處理，處理完再 /storm close。";
        }
        finish(s, actor);
        return "已結束並鎖定。";
    }

    private void finish(Session s, String actor) {
        BoardSnapshot snap = snapQuiet(s);
        Version v = new Version();
        v.sessionId = s.id;
        v.sessionName = s.name;
        v.stage = s.stage;
        v.number = store.nextVersionNumber(s.name);
        v.id = s.name + " v" + v.number;
        v.focus = s.focus;
        v.lockedAt = System.currentTimeMillis();
        if (snap != null) {
            v.stickies = snap.stickies();
            v.links = snap.links();
        }
        v.decisions = s.decisions;
        v.openItems = s.openItems;
        v.groups = s.groups;
        v.contexts = s.contexts;
        v.deferredQuestions = s.deferredQuestions;
        StormLlm.Summary summary = null;
        try {
            summary = llm.summarizeThread(s, msg.recentMessages(s, 100));
            v.summary = summary.summary();
        } catch (Exception e) {
            System.out.println("[Storm] summary failed: " + e.getClass().getSimpleName());
        }
        store.save(v);
        s.versionIds.add(v.id);
        s.step = Step.CLOSED;
        store.save(s);
        store.log(s.id, actor, "storm_close", Map.of("version", v.id));

        Map<String, Integer> votes = voteCounts(s);
        String json;
        try {
            json = store.mapper().writeValueAsString(v);
        } catch (Exception e) {
            json = "{}";
        }
        String base = s.stage == Stage.BIG_PICTURE ? "big-picture" : s.stage == Stage.PROCESS ? "process-level" : "software-design";
        msg.postFiles(s, "已鎖定為「" + v.id + "」，之後不能再新增；下一場可以用 `來源:" + v.id + "` 接續。",
                List.of(StormMessenger.file(base + ".json", json), StormMessenger.file(base + ".md", StormExporter.markdown(v, votes))));
        if (summary != null && (!summary.decisionCandidates().isEmpty() || !summary.termCandidates().isEmpty())) {
            StringBuilder sb = new StringBuilder("以下是我從討論中看到、可能是決定或名詞定義的句子，請確認後再寫進文件：");
            summary.decisionCandidates().forEach(d -> sb.append("\n- 決定？").append(d));
            summary.termCandidates().forEach(t -> sb.append("\n- 名詞？").append(t));
            msg.post(s, sb.toString());
        }
        msg.lock(s);
    }

    public synchronized String hotspotAdd(Session s, String actor, String text, String ownerId, String due) {
        if (s.roleOf(actor) == null || s.roleOf(actor) == Role.OBSERVER) return "請先 /storm join 再新增 Hot Spot。";
        OpenItem o = new OpenItem();
        o.id = UUID.randomUUID().toString().substring(0, 6);
        o.kind = "HOTSPOT";
        o.text = text;
        o.ownerId = ownerId;
        o.due = due;
        String token = board.token(s);
        if (token != null) {
            try {
                o.stickyId = miro.createStickyNote(token, s.boardId, text, "square", "pink", null, null).optString("id", null);
            } catch (MiroClient.MiroApiException e) {
                System.out.println("[Storm] could not add hot spot sticky: " + e.getStatus());
            }
        }
        s.openItems.add(o);
        store.save(s);
        store.log(s.id, actor, "hotspot_add", Map.of("id", o.id, "owner", ownerId == null ? "" : ownerId));
        return "已記錄 Hot Spot #" + o.id + (ownerId == null ? "，還沒有負責人" : "，負責人 <@" + ownerId + ">")
                + (due == null ? "" : "，期限 " + due) + (o.stickyId == null ? "" : "，也貼到白板上了") + "。";
    }

    public synchronized String fix(Session s, String actor, String text) {
        Role r = s.roleOf(actor);
        if (r != Role.FACILITATOR && r != Role.DOMAIN_EXPERT) return "只有主持人或領域專家可以修正已鎖定的內容。";
        decide(s, "FIX", List.of(), text, null, actor);
        return "已記錄修正：" + text;
    }

    // =====================================================================
    // step entry: what the bot does when the facilitator moves on
    // =====================================================================

    private void enterStep(Session s) {
        switch (s.step) {
            case BP_BRAINSTORM, PM_EVENTS -> {
                markBaseline(s);
                msg.post(s, "開始各自發想。這段時間我只記錄、不說話；新增明顯變慢時我會問要不要結束。");
            }
            case BP_GAPS, PM_EXCEPTIONS -> gaps(s);
            case BP_CLEANUP -> cleanup(s);
            case BP_TIMELINE -> msg.post(s, "請大家把事件依時間排好。這一步我不說話，排好後主持人用 /storm next。");
            case BP_PEOPLE -> people(s);
            case BP_HOTSPOTS -> hotspots(s);
            case BP_VOTING -> voting(s);
            case PM_TRIGGERS -> triggers(s);
            case PM_CONFIRM -> confirm(s);
            case SD_AGGREGATES -> design.propose(s, null);
            case SD_RULES -> design.checkRules(s, true);
            case SD_CONTEXTS -> msg.post(s, "請用 `/context add name:<名稱> contains:<Aggregate 名稱，用逗號分隔>` 劃出 Bounded Context。");
            case SD_EXPORT -> design.exportBacklog(s);
            default -> {
            }
        }
    }

    private void markBaseline(Session s) {
        BoardSnapshot snap = snapQuiet(s);
        if (snap == null) return;
        for (Sticky st : snap.stickies()) s.stickyFirstSeen.putIfAbsent(st.id, 0L);
        store.save(s);
    }

    private void gaps(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.GAP_QUESTION)) return;
        BoardSnapshot snap = snap(s);
        if (snap == null) return;
        List<Sticky> events = StormRules.byX(snap.ofType(StickyType.EVENT));
        if (events.isEmpty()) {
            msg.post(s, "白板上還沒有事件。");
            return;
        }
        List<StormLlm.GapQuestion> gaps = llm.findGaps(s, events);
        if (gaps.isEmpty()) msg.post(s, "我沒有看到明顯的缺口。");
        for (StormLlm.GapQuestion g : gaps) {
            Proposal p = proposal(s, "GAP", null, g.afterStickyId() == null ? List.of() : List.of(g.afterStickyId()), g.question(), 0);
            p.messageId = "posted";
            String why = s.mode == Mode.NOVICE && !g.reason().isBlank() ? "\n為什麼：" + g.reason() : "";
            msg.post(s, g.question() + why, List.of(
                    Button.primary(id(s, "p", p.id, "filled"), "補上了"),
                    Button.secondary(id(s, "p", p.id, "unknown"), "沒人知道，列為待查")));
        }
        if (s.step == Step.PM_EXCEPTIONS) {
            List<OpenItem> open = s.openItems.stream().filter(o -> "OPEN".equals(o.status)).toList();
            if (!open.isEmpty()) {
                StringBuilder sb = new StringBuilder("目前未解決的 Hot Spot：");
                open.forEach(o -> sb.append("\n- ").append(o.text).append(o.ownerId == null ? "（還沒有負責人）" : "（<@" + o.ownerId + ">）"));
                msg.post(s, sb.toString());
            }
        }
        store.save(s);
    }

    /** Priority when one sticky has several labels; only the first is asked. */
    private static final List<String> LABEL_PRIORITY = List.of(
            "out_of_scope", "unsure_scope", "unclear", "not_event", "too_coarse", "too_technical", "color_mismatch");
    private static final Set<String> FAMILIAR_ITEMIZED = Set.of("out_of_scope", "unsure_scope", "unclear");

    private void cleanup(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.NOISE_QUESTION)) return;
        BoardSnapshot snap = snap(s);
        if (snap == null) return;
        List<Sticky> events = snap.ofType(StickyType.EVENT);
        Set<String> inMerge = new HashSet<>();
        int batch = 1, inBatch = 0;
        for (List<Sticky> group : similarity.duplicateGroups(events, keptApartPairs(s))) {
            if (inBatch == SpeechGate.BATCH_SIZE) {
                batch++;
                inBatch = 0;
            }
            List<String> ids = group.stream().map(x -> x.id).toList();
            inMerge.addAll(ids);
            String texts = String.join("／", group.stream().map(x -> "「" + x.text + "」").toList());
            proposal(s, "MERGE", null, ids, texts + " 是同一件事嗎？", batch);
            inBatch++;
        }

        List<Sticky> toClassify = snap.stickies().stream().filter(x -> x.type != StickyType.HOTSPOT).toList();
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        for (StormLlm.Label l : llm.classifyStickies(s, toClassify)) {
            Sticky st = byId.get(l.stickyId());
            if (st == null) continue;
            // questions and external systems wait for their own steps (7 and 6)
            if (l.labels().contains("question")) proposal(s, "LABEL_LATER", "question", List.of(st.id), l.evidence(), -1);
            if (l.labels().contains("external_system")) proposal(s, "LABEL_LATER", "external_system", List.of(st.id), l.evidence(), -1);
            if (inMerge.contains(st.id)) continue;
            String label = LABEL_PRIORITY.stream().filter(l.labels()::contains).findFirst().orElse(null);
            if (label == null) continue;
            boolean itemized = s.mode == Mode.NOVICE || FAMILIAR_ITEMIZED.contains(label);
            if (itemized) {
                if (inBatch == SpeechGate.BATCH_SIZE) {
                    batch++;
                    inBatch = 0;
                }
                proposal(s, "LABEL", label, List.of(st.id), l.evidence(), batch);
                inBatch++;
            } else {
                proposal(s, "LABEL", label, List.of(st.id), l.evidence(), 0); // 0 = shown only through [展開]
            }
        }
        store.save(s);
        if (s.proposals.stream().noneMatch(p -> !p.resolved && ("MERGE".equals(p.kind) || "LABEL".equals(p.kind)))) {
            msg.post(s, "沒有發現需要整理的便利貼。");
            return;
        }
        postNextBatch(s, snap);
    }

    /** Posts the next unposted batch (at most 3 questions in one message), plus the one-line reminder once. */
    private void postNextBatch(Session s, BoardSnapshot snap) {
        OptionalInt nextBatch = s.proposals.stream()
                .filter(p -> !p.resolved && p.messageId == null && p.batch > 0 && ("MERGE".equals(p.kind) || "LABEL".equals(p.kind)))
                .mapToInt(p -> p.batch).min();
        List<Proposal> reminders = s.proposals.stream().filter(p -> !p.resolved && "LABEL".equals(p.kind) && p.batch == 0 && p.messageId == null).toList();
        if (nextBatch.isEmpty()) {
            if (!reminders.isEmpty()) postReminder(s, reminders);
            return;
        }
        Map<String, Sticky> byId = new HashMap<>();
        if (snap != null) snap.stickies().forEach(x -> byId.put(x.id, x));
        List<Proposal> items = s.proposals.stream().filter(p -> p.batch == nextBatch.getAsInt() && !p.resolved && p.messageId == null).toList();
        StringBuilder sb = new StringBuilder("請大家看一下（第 " + nextBatch.getAsInt() + " 批）：");
        List<Button> buttons = new ArrayList<>();
        int n = 1;
        for (Proposal p : items) {
            String mark = "①②③④⑤".substring(n - 1, n);
            sb.append("\n").append(mark).append(" ").append(questionText(s, p, byId));
            buttons.addAll(buttonsFor(s, p, mark));
            p.messageId = "posted";
            n++;
        }
        store.save(s);
        msg.post(s, sb.toString(), buttons);
        if (!reminders.isEmpty()) postReminder(s, reminders);
    }

    private void postReminder(Session s, List<Proposal> reminders) {
        Map<String, Long> counts = new TreeMap<>();
        for (Proposal p : reminders) counts.merge(labelName(p.label), 1L, Long::sum);
        List<String> parts = new ArrayList<>();
        counts.forEach((k, v) -> parts.add(v + " 張" + k));
        reminders.forEach(p -> p.messageId = "reminded");
        store.save(s);
        msg.post(s, "另有" + String.join("、", parts) + "，要看的話按［展開］。",
                List.of(Button.secondary(id(s, "expand"), "展開")));
    }

    private String questionText(Session s, Proposal p, Map<String, Sticky> byId) {
        Sticky st = p.stickyIds.isEmpty() ? null : byId.get(p.stickyIds.get(0));
        String t = st == null ? "這張便利貼" : "「" + st.text + "」";
        String why = s.mode == Mode.NOVICE ? "\n　為什麼：" : "\n　依據：";
        if ("MERGE".equals(p.kind))
            return p.text + (s.mode == Mode.NOVICE ? "\n　為什麼：同一件事寫成多張，時間軸會重複，投票也會分散。" : "");
        String evidence = p.text == null || p.text.isBlank() ? "" : why + p.text;
        return switch (p.label) {
            case "out_of_scope", "unsure_scope" -> t + " 和這場的主軸有關嗎？" + evidence;
            case "unclear" -> {
                String author = authorDiscordId(s, st);
                yield author != null
                        ? "<@" + author + "> " + t + " 指的是什麼？"
                        : t + " 的作者不在場。我看不懂是因為：" + p.text;
            }
            case "not_event" -> t + " 看起來是意見或需求，不是事件。要移到停車場嗎？" + evidence;
            case "too_technical" -> t + " 是業務上發生的事，還是系統的做法？" + evidence;
            case "too_coarse" -> t + " 指的是哪一個時間點？" + evidence;
            case "color_mismatch" -> t + " 看起來是事件，要改成橙色嗎？" + evidence;
            case "question" -> t + " 是一個問題，要改成 Hot Spot 嗎？";
            case "external_system" -> t + " 是外部系統嗎？要改成淺黃色大張嗎？";
            default -> t;
        };
    }

    private List<Button> buttonsFor(Session s, Proposal p, String mark) {
        if ("MERGE".equals(p.kind))
            return List.of(Button.primary(id(s, "p", p.id, "merge"), mark + "合併"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留"));
        return switch (p.label) {
            case "out_of_scope", "unsure_scope", "not_event" -> List.of(
                    Button.primary(id(s, "p", p.id, "park"), mark + "移到停車場"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留"));
            case "unclear" -> List.of(Button.danger(id(s, "p", p.id, "delete"), mark + "刪除"), Button.secondary(id(s, "p", p.id, "skip"), mark + "跳過"));
            case "too_technical", "too_coarse" -> List.of(
                    Button.danger(id(s, "p", p.id, "delete"), mark + "刪除"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留"));
            case "color_mismatch" -> List.of(
                    Button.primary(id(s, "p", p.id, "recolor"), mark + "改成橙色"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留"));
            case "question" -> List.of(
                    Button.primary(id(s, "p", p.id, "hotspot"), mark + "改成 Hot Spot"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留"));
            case "external_system" -> List.of(
                    Button.primary(id(s, "p", p.id, "external"), mark + "改成外部系統"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留"));
            default -> List.of(Button.secondary(id(s, "p", p.id, "skip"), mark + "跳過"));
        };
    }

    private void people(Session s) {
        BoardSnapshot snap = snap(s);
        if (snap == null) return;
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        if (SpeechGate.allow(s, SpeechGate.Kind.ORDER_QUESTION)) {
            for (StormLlm.OrderIssue issue : llm.checkOrder(s, StormRules.byX(snap.ofType(StickyType.EVENT)))) {
                Proposal p = proposal(s, "ORDER", null, issue.stickyId().isBlank() ? List.of() : List.of(issue.stickyId()), issue.question(), 0);
                p.messageId = "posted";
                msg.post(s, issue.question(), List.of(Button.primary(id(s, "p", p.id, "skip"), "已調整"),
                        Button.secondary(id(s, "p", p.id, "keep"), "不用改")));
            }
        }
        if (SpeechGate.allow(s, SpeechGate.Kind.PEOPLE_QUESTION)) {
            releaseLater(s, "external_system", snap);
            List<String> quiet = quietParticipants(s, snap);
            if (!quiet.isEmpty()) {
                String text = "有要補的角色或外部系統嗎？你們熟悉的部分可能還有人沒寫到。";
                if (s.mode == Mode.NOVICE) quiet.forEach(id -> msg.dm(id, "（" + s.name + "）" + text));
                else msg.post(s, String.join("、", quiet.stream().map(id -> "<@" + id + ">").toList()) + "，" + text);
            }
        }
        store.save(s);
    }

    private void hotspots(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.HOTSPOT_QUESTION)) return;
        BoardSnapshot snap = snap(s);
        releaseLater(s, "question", snap);
        if (s.mode == Mode.NOVICE) msg.post(s, "哪幾個事件改變了流程的走向？請在那幾張事件旁標上「關鍵事件」。");
        store.save(s);
    }

    /** Posts the LABEL_LATER items of one label as itemized questions in batches. */
    private void releaseLater(Session s, String label, BoardSnapshot snap) {
        int batch = s.proposals.stream().mapToInt(p -> p.batch).max().orElse(0) + 1;
        int inBatch = 0;
        for (Proposal p : s.proposals) {
            if (!"LABEL_LATER".equals(p.kind) || !label.equals(p.label) || p.resolved) continue;
            if (inBatch == SpeechGate.BATCH_SIZE) {
                batch++;
                inBatch = 0;
            }
            p.kind = "LABEL";
            p.batch = batch;
            inBatch++;
        }
        postNextBatch(s, snap);
    }

    private void voting(Session s) {
        BoardSnapshot snap = snap(s);
        if (snap == null) return;
        List<Sticky> hot = snap.ofType(StickyType.HOTSPOT);
        if (hot.isEmpty()) {
            msg.post(s, "白板上沒有 Hot Spot，沒有東西可以投票。");
            return;
        }
        msg.post(s, "開始投票：每人 3 票，再按一次可以取消。投票期間我不提出新的問題。");
        for (int i = 0; i < hot.size(); i += 25) {
            List<Button> buttons = new ArrayList<>();
            for (Sticky h : hot.subList(i, Math.min(hot.size(), i + 25)))
                buttons.add(Button.secondary(id(s, "vote", h.id), truncate(h.text, 78)));
            msg.post(s, "Hot Spot（" + (i + 1) + "–" + Math.min(hot.size(), i + 25) + "）", buttons);
        }
    }

    private void triggers(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.TRIGGER_REPORT)) return;
        BoardSnapshot snap = snap(s);
        if (snap == null) return;
        int events = snap.ofType(StickyType.EVENT).size();
        List<Sticky> noCommand = StormRules.eventsMissingCommand(snap.stickies());
        List<Sticky> noActor = StormRules.commandsMissingActor(snap.stickies());
        StringBuilder sb = new StringBuilder("已補齊 " + (events - noCommand.size()) + "／" + events + " 個事件的 Command。");
        if (!noCommand.isEmpty()) {
            sb.append("\n還沒有 Command 的事件：").append(String.join("、", noCommand.stream().map(x -> "「" + x.text + "」").toList()));
            if (s.mode == Mode.NOVICE) sb.append("\n為什麼：每個事件都要知道是什麼動作造成的，Command 請貼在事件左邊。");
        }
        if (!noActor.isEmpty())
            sb.append("\n還沒有 Actor 的 Command：").append(String.join("、", noActor.stream().map(x -> "「" + x.text + "」").toList()));
        msg.post(s, sb.toString(), List.of(Button.secondary(id(s, "recheck"), "重新檢查")));
    }

    private void confirm(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.CONFIRM_CHECKLIST)) return;
        BoardSnapshot snap = snap(s);
        if (snap == null) return;
        List<Sticky> events = StormRules.byX(snap.ofType(StickyType.EVENT));
        msg.post(s, "請領域專家逐段確認事件牆：");
        for (int i = 0; i < events.size(); i += 8) {
            List<Sticky> part = events.subList(i, Math.min(events.size(), i + 8));
            msg.post(s, (i / 8 + 1) + ". " + String.join(" → ", part.stream().map(x -> x.text).toList()),
                    List.of(Button.success(id(s, "cf", String.valueOf(i / 8 + 1)), "確認這一段")));
        }
    }

    // =====================================================================
    // buttons and modals
    // =====================================================================

    public synchronized ButtonResult onButton(Session s, String actor, String actorName, String[] parts) {
        String action = parts.length > 2 ? parts[2] : "";
        Role role = s.roleOf(actor);
        if (!"mode".equals(action) && !"vote".equals(action) && (role == null || role == Role.OBSERVER)
                && !"grp".equals(action))
            return ButtonResult.reply("請先 /storm join 加入這一場。");
        switch (action) {
            case "mode" -> {
                s.modeVotes.put(actor, parts[3]);
                store.save(s);
                store.log(s.id, actor, "mode_vote", Map.of("mode", parts[3]));
                long novice = s.modeVotes.values().stream().filter("NOVICE"::equals).count();
                return ButtonResult.reply("已記下（目前新手 " + novice + " 票、熟悉 " + (s.modeVotes.size() - novice) + " 票）。");
            }
            case "end" -> {
                if ("wait".equals(parts[3])) {
                    store.log(s.id, actor, "brainstorm_wait", Map.of());
                    return ButtonResult.done("→ " + actorName + "：再等等");
                }
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定是否結束。");
                decide(s, "END_BRAINSTORM", List.of(), "結束", null, actor);
                return new ButtonResult(next(s, actor), "→ 主持人結束了 Brainstorming", true, null);
            }
            case "p" -> {
                return onProposal(s, actor, actorName, parts[3], parts[4]);
            }
            case "expand" -> {
                List<Proposal> reminders = s.proposals.stream().filter(p -> !p.resolved && "LABEL".equals(p.kind) && p.batch == 0).toList();
                int batch = s.proposals.stream().mapToInt(p -> p.batch).max().orElse(0) + 1, inBatch = 0;
                for (Proposal p : reminders) {
                    if (inBatch == SpeechGate.BATCH_SIZE) {
                        batch++;
                        inBatch = 0;
                    }
                    p.batch = batch;
                    p.messageId = null;
                    inBatch++;
                }
                postNextBatch(s, snapQuiet(s));
                return ButtonResult.done("→ 已展開");
            }
            case "vote" -> {
                List<String> mine = s.hotspotVotes.computeIfAbsent(actor, k -> new ArrayList<>());
                if (mine.contains(parts[3])) mine.remove(parts[3]);
                else if (mine.size() >= 3) return ButtonResult.reply("每人最多 3 票，先取消一票再投。");
                else mine.add(parts[3]);
                store.save(s);
                store.log(s.id, actor, "vote", Map.of("votes", new ArrayList<>(mine)));
                return ButtonResult.reply("你目前投了 " + mine.size() + " 票。");
            }
            case "oi" -> {
                OpenItem o = s.openItems.stream().filter(x -> x.id.equals(parts[3])).findFirst().orElse(null);
                if (o == null) return ButtonResult.reply("找不到這一項。");
                if ("claim".equals(parts[4])) {
                    o.ownerId = actor;
                    if (o.due == null) o.due = LocalDate.now().plusDays(7).toString();
                    store.save(s);
                    store.log(s.id, actor, "claim", Map.of("item", o.id));
                    return ButtonResult.done("→ " + actorName + " 認領，期限 " + o.due);
                }
                if (role != Role.FACILITATOR && role != Role.DOMAIN_EXPERT) return ButtonResult.reply("只有主持人或領域專家可以接受風險。");
                o.status = "RISK_ACCEPTED";
                o.acceptedBy = actor;
                decide(s, "ACCEPT_RISK", List.of(o.id), o.text, null, actor);
                return ButtonResult.done("→ " + actorName + " 具名接受風險");
            }
            case "riskall" -> {
                if (role != Role.FACILITATOR && role != Role.DOMAIN_EXPERT) return ButtonResult.reply("只有主持人或領域專家可以接受風險。");
                List<String> ids = new ArrayList<>();
                for (Proposal p : s.proposals) if (!p.resolved && !"MODE".equals(p.kind)) {
                    p.resolved = true;
                    ids.add(p.id);
                }
                decide(s, "ACCEPT_RISK", ids, "未回答的提問 " + ids.size() + " 則", null, actor);
                return ButtonResult.done("→ " + actorName + " 具名接受 " + ids.size() + " 則未回答的提問");
            }
            case "cf" -> {
                if (role != Role.FACILITATOR && role != Role.DOMAIN_EXPERT) return ButtonResult.reply("請由領域專家確認。");
                decide(s, "CONFIRM", List.of(), "第 " + parts[3] + " 段", null, actor);
                return ButtonResult.done("→ " + actorName + " 已確認");
            }
            case "recheck" -> {
                triggers(s);
                return ButtonResult.reply("已重新檢查。");
            }
            case "grp" -> {
                return design.onGroupButton(s, actor, actorName, parts);
            }
            default -> {
                return ButtonResult.reply("這個按鈕已失效。");
            }
        }
    }

    public synchronized String onModal(Session s, String actor, String actorName, String[] parts, String text) {
        if (parts.length > 2 && "grp".equals(parts[2])) return design.onGroupModal(s, actor, actorName, parts, text);
        return "已收到。";
    }

    private ButtonResult onProposal(Session s, String actor, String actorName, String proposalId, String choice) {
        Proposal p = s.proposals.stream().filter(x -> x.id.equals(proposalId)).findFirst().orElse(null);
        if (p == null || p.resolved) return ButtonResult.reply("這一題已經處理過了。");
        String token = board.token(s);
        String miroNote = "";
        try {
            switch (choice) {
                case "merge" -> {
                    for (String id : p.stickyIds.subList(1, p.stickyIds.size())) if (token != null) miro.deleteItem(token, s.boardId, id);
                    decide(s, "MERGE", p.stickyIds, "保留第一張", null, actor);
                }
                case "keep" -> decide(s, "KEEP", p.stickyIds, "保留", null, actor);
                case "skip" -> decide(s, "SKIP", p.stickyIds, "跳過", null, actor);
                case "delete" -> {
                    if (token != null) miro.deleteItem(token, s.boardId, p.stickyIds.get(0));
                    decide(s, "DELETE", p.stickyIds, "刪除", p.text, actor);
                }
                case "park" -> {
                    BoardSnapshot snap = snapQuiet(s);
                    String frame = snap == null ? null : snap.parkingFrameId();
                    if (frame != null && token != null) miro.moveStickyToFrame(token, s.boardId, p.stickyIds.get(0), frame);
                    else miroNote = "（白板上沒有標題含「停車場」的 frame，請手動移過去）";
                    decide(s, "PARK", p.stickyIds, "移到停車場", null, actor);
                }
                case "recolor" -> {
                    if (token != null) miro.updateSticky(token, s.boardId, p.stickyIds.get(0), null, "orange");
                    decide(s, "RECOLOR", p.stickyIds, "orange", null, actor);
                }
                case "hotspot" -> {
                    if (token != null) miro.updateSticky(token, s.boardId, p.stickyIds.get(0), null, "pink");
                    decide(s, "TO_HOTSPOT", p.stickyIds, "pink", null, actor);
                }
                case "external" -> {
                    if (token != null) miro.updateSticky(token, s.boardId, p.stickyIds.get(0), null, "light_yellow");
                    decide(s, "RECOLOR", p.stickyIds, "light_yellow", null, actor);
                }
                case "filled" -> decide(s, "GAP_FILLED", p.stickyIds, p.text, null, actor);
                case "unknown" -> {
                    OpenItem o = new OpenItem();
                    o.id = UUID.randomUUID().toString().substring(0, 6);
                    o.kind = "QUESTION";
                    o.text = p.text;
                    s.openItems.add(o);
                    decide(s, "GAP_UNKNOWN", p.stickyIds, "列為待查 #" + o.id, null, actor);
                }
                default -> {
                    return ButtonResult.reply("不認得的選項。");
                }
            }
        } catch (MiroClient.MiroApiException e) {
            miroNote = "（Miro 沒有改成功：" + e.toUserMessage() + "，請手動處理）";
            decide(s, "MIRO_FAILED", p.stickyIds, choice, null, actor);
        }
        p.resolved = true;
        store.save(s);
        boolean batchDone = s.proposals.stream().noneMatch(x -> x.batch == p.batch && x.batch > 0 && !x.resolved && "posted".equals(x.messageId));
        if (batchDone && ("MERGE".equals(p.kind) || "LABEL".equals(p.kind))) postNextBatch(s, snapQuiet(s));
        return new ButtonResult(null, "→ " + actorName + "：" + choiceLabel(choice) + miroNote, false, null);
    }

    // =====================================================================
    // background: brainstorm polling and owner reminders
    // =====================================================================

    @Scheduled(fixedDelay = 20_000, initialDelay = 30_000)
    public void pollBrainstorming() {
        for (Session s : store.active()) {
            if (s.step != Step.BP_BRAINSTORM && s.step != Step.PM_EVENTS) continue;
            synchronized (this) {
                BoardSnapshot snap = snapQuiet(s);
                if (snap == null) continue;
                long now = System.currentTimeMillis();
                boolean changed = false;
                for (Sticky st : snap.stickies()) if (s.stickyFirstSeen.putIfAbsent(st.id, now) == null) changed = true;
                List<Long> seen = s.stickyFirstSeen.values().stream().filter(t -> t > 0).toList();
                if (StormRules.slowedDown(seen, s.stepStartedAt, now) && now - s.lastSlowdownProposalAt > 5 * 60_000L
                        && SpeechGate.allow(s, SpeechGate.Kind.SLOWDOWN_PROPOSAL)) {
                    s.lastSlowdownProposalAt = now;
                    changed = true;
                    long recent = seen.stream().filter(t -> t > now - 2 * 60_000L).count();
                    msg.post(s, "最近 2 分鐘只新增 " + recent + " 張，要結束 Brainstorming 嗎？（由主持人決定）",
                            List.of(Button.primary(id(s, "end", "yes"), "結束"), Button.secondary(id(s, "end", "wait"), "再等等")));
                    store.log(s.id, "bot", "slowdown_proposal", Map.of("recent", recent, "total", seen.size()));
                }
                if (changed) store.save(s);
            }
        }
    }

    @Scheduled(cron = "0 0 9 * * *")
    public void remindOwners() {
        String tomorrow = LocalDate.now().plusDays(1).toString();
        long now = System.currentTimeMillis();
        for (Session s : store.all()) {
            boolean changed = false;
            for (OpenItem o : s.openItems) {
                if (!"OPEN".equals(o.status) || o.ownerId == null || o.due == null) continue;
                if (o.due.compareTo(tomorrow) > 0 || now - o.lastRemindedAt < 20 * 3600_000L) continue;
                msg.dm(o.ownerId, "提醒（" + s.name + "）：「" + o.text + "」期限 " + o.due + "。");
                o.lastRemindedAt = now;
                changed = true;
                store.log(s.id, "bot", "remind", Map.of("item", o.id, "owner", o.ownerId));
            }
            if (changed) store.save(s);
        }
    }

    // =====================================================================
    // helpers
    // =====================================================================

    Decision decide(Session s, String type, List<String> subjects, String choice, String reason, String by) {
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
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("type", type);
        detail.put("subjects", subjects);
        detail.put("choice", choice == null ? "" : choice);
        store.log(s.id, by, "decision", detail);
        return d;
    }

    private Proposal proposal(Session s, String kind, String label, List<String> stickyIds, String text, int batch) {
        Proposal p = new Proposal();
        p.id = UUID.randomUUID().toString().substring(0, 6);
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

    private Set<String> keptApartPairs(Session s) {
        Set<String> pairs = new HashSet<>();
        for (Decision d : s.decisions) {
            if (!"KEEP".equals(d.type)) continue;
            for (int i = 0; i < d.subjects.size(); i++)
                for (int j = i + 1; j < d.subjects.size(); j++) pairs.add(StormRules.pairKey(d.subjects.get(i), d.subjects.get(j)));
        }
        return pairs;
    }

    private List<String> quietParticipants(Session s, BoardSnapshot snap) {
        Map<String, Integer> counts = new HashMap<>();
        for (Sticky st : snap.stickies()) if (st.authorMiroId != null) counts.merge(st.authorMiroId, 1, Integer::sum);
        List<Participant> mapped = s.participants.values().stream().filter(p -> p.miroUserId != null && p.role != Role.OBSERVER).toList();
        if (mapped.size() < 2) return List.of();
        List<Integer> sorted = mapped.stream().map(p -> counts.getOrDefault(p.miroUserId, 0)).sorted().toList();
        int median = sorted.get(sorted.size() / 2);
        return mapped.stream().filter(p -> counts.getOrDefault(p.miroUserId, 0) < median / 2.0).map(p -> p.discordId).toList();
    }

    private String authorDiscordId(Session s, Sticky st) {
        if (st == null || st.authorMiroId == null) return null;
        return s.participants.values().stream().filter(p -> st.authorMiroId.equals(p.miroUserId)).map(p -> p.discordId).findFirst().orElse(null);
    }

    Map<String, Integer> voteCounts(Session s) {
        Map<String, Integer> votes = new HashMap<>();
        s.hotspotVotes.values().forEach(list -> list.forEach(id -> votes.merge(id, 1, Integer::sum)));
        return votes;
    }

    BoardSnapshot snap(Session s) {
        try {
            return board.read(s);
        } catch (IllegalStateException e) {
            msg.post(s, e.getMessage());
        } catch (MiroClient.MiroApiException e) {
            msg.post(s, "讀不到 Miro 白板：" + e.toUserMessage());
        }
        return null;
    }

    private BoardSnapshot snapQuiet(Session s) {
        try {
            return board.read(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** Button id: st:{session}:{action}:{args...} (Discord allows 100 characters). */
    static String id(Session s, String... parts) {
        return "st:" + s.id + ":" + String.join(":", parts);
    }

    private static Button btn(Session s, Button b) {
        return b;
    }

    static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    private static String labelName(String label) {
        return switch (label) {
            case "not_event" -> "可能不是事件";
            case "too_technical" -> "可能太技術";
            case "too_coarse" -> "可能太籠統";
            case "color_mismatch" -> "顏色可能貼錯";
            default -> label;
        };
    }

    private static String choiceLabel(String choice) {
        return switch (choice) {
            case "merge" -> "合併";
            case "keep" -> "保留";
            case "skip" -> "跳過";
            case "delete" -> "刪除";
            case "park" -> "移到停車場";
            case "recolor" -> "改成橙色";
            case "hotspot" -> "改成 Hot Spot";
            case "external" -> "改成外部系統";
            case "filled" -> "補上了";
            case "unknown" -> "列為待查";
            default -> choice;
        };
    }

    static String roleLabel(Role role) {
        return switch (role) {
            case FACILITATOR -> "主持人";
            case DOMAIN_EXPERT -> "領域專家";
            case PARTICIPANT -> "參與者";
            case OBSERVER -> "觀察者";
        };
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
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
    private final MiroEditor editor;
    private final StormFlowService flow;

    public StormingService(StormStore store, BoardReader board, SimilarityService similarity, StormLlm llm,
                           StormMessenger msg, MiroClient miro, StormDesignService design, MiroEditor editor,
                           StormFlowService flow) {
        this.flow = flow;
        this.store = store;
        this.board = board;
        this.similarity = similarity;
        this.llm = llm;
        this.msg = msg;
        this.miro = miro;
        this.design = design;
        this.editor = editor;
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

    /** A session that is still open, for buttons in private messages (those are not in the thread). */
    public Optional<Session> activeById(String id) {
        return store.byId(id).filter(x -> x.step != Step.CLOSED);
    }

    // =====================================================================
    // public entry points: every action that changes something can be undone
    // =====================================================================

    public synchronized String join(Session s, String userId, String userName, String miroUserId, String miroName) {
        return undoable(s, userId, "加入（" + userName + "）", live -> doJoin(live, userId, userName, miroUserId, miroName));
    }

    public synchronized String role(Session s, String actor, String targetId, String targetName, Role role) {
        return undoable(s, actor, "把 " + targetName + " 設為" + roleLabel(role), live -> doRole(live, actor, targetId, targetName, role));
    }

    public synchronized String next(Session s, String actor) {
        return undoable(s, actor, "進入下一步", live -> doNext(live, actor));
    }

    public synchronized String close(Session s, String actor) {
        return undoable(s, actor, "結束並鎖定", live -> doClose(live, actor));
    }

    public synchronized String hotspotAdd(Session s, String actor, String text, String ownerId, String due) {
        return undoable(s, actor, "新增 Hot Spot「" + truncate(text, 20) + "」", live -> doHotspotAdd(live, actor, text, ownerId, due));
    }

    public synchronized String fix(Session s, String actor, String text) {
        return undoable(s, actor, "修正「" + truncate(text, 20) + "」", live -> doFix(live, actor, text));
    }

    public synchronized String aggPropose(Session s, String actor) {
        if (demoOnly(s) != null) return demoOnly(s);
        return undoable(s, actor, "提出 Aggregate 候選", live -> design.propose(live, actor));
    }

    public synchronized String aggCanvas(Session s, String actor, String name) {
        if (demoOnly(s) != null) return demoOnly(s);
        return undoable(s, actor, "起草 Aggregate 設計畫布" + (name == null || name.isBlank() ? "" : "「" + name.trim() + "」"),
                live -> design.canvas(live, actor, name));
    }

    public synchronized String contextAdd(Session s, String actor, String name, String contains) {
        if (demoOnly(s) != null) return demoOnly(s);
        return undoable(s, actor, "新增 Context「" + name + "」", live -> design.contextAdd(live, actor, name, contains));
    }

    /** Read-only: nothing to undo. */
    public synchronized String checkRules(Session s) {
        if (demoOnly(s) != null) return demoOnly(s);
        return design.checkRules(fresh(s), false);
    }

    /** Read-only (posts a file): nothing to undo. */
    public synchronized String exportBacklog(Session s) {
        if (demoOnly(s) != null) return demoOnly(s);
        return design.exportBacklog(fresh(s));
    }

    /** /storming uml: the wall as a UML activity diagram (Process Modelling). */
    public synchronized String flowDraft(Session s, String actor) {
        if (demoOnly(s) != null) return demoOnly(s);
        if (s.stage != Stage.PROCESS) return "流程圖在 Process Modelling 畫；Big Picture 請用 /storming timeline arrange 排時間軸。";
        return undoable(s, actor, "起草流程圖", live -> flow.draft(live, actor));
    }

    public synchronized String timelineArrange(Session s, String actor) {
        if (demoOnly(s) != null) return demoOnly(s);
        return undoable(s, actor, "提出時間軸順序", live -> doTimelinePropose(live, actor));
    }

    /** The timeline proposal's menus: drop the cut after phase k (merge) or cut phase k again (split). */
    public synchronized String timelineMenu(Session s, String actor, String proposalId, String what, int k) {
        String label = "merge".equals(what) ? "拿掉第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點" : "第 " + (k + 1) + " 段再切";
        return undoable(s, actor, label, live -> doTimelineMenu(live, actor, proposalId, what, k));
    }

    public synchronized ButtonResult onButton(Session s, String actor, String actorName, String[] parts) {
        String action = parts.length > 2 ? parts[2] : "";
        // mode votes and Hot Spot votes are toggles: pressing again is their undo
        if ("mode".equals(action) || "vote".equals(action)) return doButton(fresh(s), actor, actorName, parts);
        return undoable(s, actor, buttonLabel(fresh(s), parts), live -> doButton(live, actor, actorName, parts));
    }

    public synchronized String onModal(Session s, String actor, String actorName, String[] parts, String text) {
        String label = (parts.length > 2 && "bf".equals(parts[2]) ? "自己寫主軸"
                : parts.length > 4 && "modify".equals(parts[4]) ? "修改分群" : "拒絕分群") + "（" + truncate(text, 20) + "）";
        return undoable(s, actor, label, live -> doModal(live, actor, actorName, parts, text));
    }

    // =====================================================================
    // undo
    // =====================================================================

    /** Reverts the newest action: the board first (newest change first), then the session. */
    public synchronized String undo(Session s, String actor) {
        Session live = fresh(s);
        if (live.undo.isEmpty()) return "沒有可以還原的動作。（開場本身不能還原，不要的場次直接 /storming close。）";
        UndoRecord r = live.undo.get(live.undo.size() - 1);
        if (!live.isFacilitator(actor) && !actor.equals(r.by)) return "只有主持人或做這個動作的人可以還原「" + r.label + "」。";

        List<String> problems = new ArrayList<>();
        Map<String, String> remap = new LinkedHashMap<>();
        if (!r.miroOps.isEmpty()) {
            String token = board.token(live);
            if (token == null) problems.add("主持人沒有連線 Miro，白板上的變更沒有還原");
            else remap = editor.revert(token, live.boardId, r.miroOps, problems);
        }
        r.versionsCreated.forEach(store::deleteVersion);
        if (r.threadLocked) msg.unlock(live);

        List<UndoRecord> remaining = new ArrayList<>(live.undo.subList(0, live.undo.size() - 1));
        for (UndoRecord older : remaining) remapRecord(older, remap);
        Step stepBefore = live.step;
        Session restored;
        try {
            restored = restore(live, remapText(r.sessionBefore, remap), remaining);
        } catch (Exception e) {
            return "還原失敗：" + e.getMessage();
        }
        store.save(restored);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("record", r.id);
        detail.put("label", r.label);
        detail.put("problems", problems);
        store.log(restored.id, actor, "undo", detail);

        StringBuilder sb = new StringBuilder("↩ 已還原：" + r.label + "（<@" + actor + ">）");
        if (restored.step != stepBefore) sb.append("\n現在回到「").append(restored.step.label).append("」。");
        if (!remap.isEmpty()) sb.append("\n被刪掉的便利貼已經重新建立（Miro 會給新的 id）。");
        if (!problems.isEmpty()) sb.append("\n白板有部分沒有還原成功，請手動處理：").append(String.join("；", problems));
        msg.post(restored, sb.toString());
        return "已還原「" + r.label + "」。";
    }

    public synchronized String history(Session s) {
        Session live = fresh(s);
        if (live.undo.isEmpty()) return "目前沒有可以還原的動作。";
        StringBuilder sb = new StringBuilder("可以還原的動作（最新的在最上面；/storming undo 每次還原最上面那一個）：");
        java.text.SimpleDateFormat time = new java.text.SimpleDateFormat("HH:mm");
        int n = 1;
        for (int i = live.undo.size() - 1; i >= 0 && n <= 15; i--, n++) {
            UndoRecord r = live.undo.get(i);
            sb.append("\n").append(n).append(". ").append(r.label).append(" — <@").append(r.by).append("> ")
                    .append(time.format(new Date(r.at)));
        }
        return sb.toString();
    }

    /**
     * Runs one action and, when it changed the session, the board, a version or the thread lock,
     * pushes an undo record holding the state from before it.
     */
    private <T> T undoable(Session s, String actor, String label, java.util.function.Function<Session, T> action) {
        Session live = fresh(s);
        if (MiroEditor.active()) return action.apply(live);
        String before = stateJson(live);
        MiroEditor.Tracker tracker = MiroEditor.begin();
        try {
            T result = action.apply(live);
            boolean changed = !before.equals(stateJson(live));
            if (changed || !tracker.ops.isEmpty() || !tracker.versions.isEmpty() || tracker.threadLocked) {
                UndoRecord r = new UndoRecord();
                r.id = UUID.randomUUID().toString().substring(0, 8);
                r.label = label;
                r.by = actor;
                r.at = System.currentTimeMillis();
                r.sessionBefore = before;
                r.miroOps = new ArrayList<>(tracker.ops);
                r.versionsCreated = new ArrayList<>(tracker.versions);
                r.threadLocked = tracker.threadLocked;
                live.undo.add(r);
                while (live.undo.size() > 50) live.undo.remove(0);
                store.save(live);
            }
            return result;
        } finally {
            MiroEditor.end();
        }
    }

    /** The newest stored copy of a session (an undo replaces the stored object). */
    private Session fresh(Session s) {
        return store.byId(s.id).orElse(s);
    }

    /**
     * Session state without the undo stack, the polling counters and the segments offered at the start (made in
     * the background, maybe after an action that is undone later), which undo keeps as they are.
     */
    private String stateJson(Session s) {
        com.fasterxml.jackson.databind.node.ObjectNode node = store.mapper().valueToTree(s);
        node.remove("undo");
        node.remove("stickyFirstSeen");
        node.remove("lastSlowdownProposalAt");
        node.remove("sourcePlan");
        return node.toString();
    }

    private Session restore(Session current, String beforeJson, List<UndoRecord> remaining) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper m = store.mapper();
        com.fasterxml.jackson.databind.node.ObjectNode node = (com.fasterxml.jackson.databind.node.ObjectNode) m.readTree(beforeJson);
        com.fasterxml.jackson.databind.node.ObjectNode now = m.valueToTree(current);
        node.set("undo", m.valueToTree(remaining));
        node.set("stickyFirstSeen", now.get("stickyFirstSeen"));
        node.set("lastSlowdownProposalAt", now.get("lastSlowdownProposalAt"));
        node.set("sourcePlan", now.get("sourcePlan"));
        return m.treeToValue(node, Session.class);
    }

    private static String remapText(String text, Map<String, String> remap) {
        if (text == null || remap.isEmpty()) return text;
        String out = text;
        for (Map.Entry<String, String> e : remap.entrySet()) out = out.replace("\"" + e.getKey() + "\"", "\"" + e.getValue() + "\"");
        return out;
    }

    private static void remapRecord(UndoRecord r, Map<String, String> remap) {
        if (remap.isEmpty()) return;
        r.sessionBefore = remapText(r.sessionBefore, remap);
        for (MiroUndoOp o : r.miroOps) {
            if (remap.containsKey(o.stickyId)) o.stickyId = remap.get(o.stickyId);
            o.snapshot = remapText(o.snapshot, remap);
        }
    }

    private String buttonLabel(Session s, String[] parts) {
        String action = parts.length > 2 ? parts[2] : "";
        String a3 = parts.length > 3 ? parts[3] : "";
        String a4 = parts.length > 4 ? parts[4] : "";
        return switch (action) {
            case "p" -> {
                Proposal p = s.proposals.stream().filter(x -> x.id.equals(a3)).findFirst().orElse(null);
                if (p != null && p.privateTo != null) yield "回覆私下的便利貼問題"; // undo is announced: keep it neutral
                yield choiceLabel(a4) + (p == null || p.text == null ? "" : "「" + truncate(p.text, 24) + "」");
            }
            case "end" -> "yes".equals(a3) ? "結束 Brainstorming" : "再等等";
            case "modeend" -> "結束模式投票";
            case "next" -> "進入下一步";
            case "expand" -> "展開提醒";
            case "oi" -> "claim".equals(a4) ? "認領待辦" : "接受風險";
            case "riskall" -> "全部具名接受風險";
            case "cf" -> "確認第 " + a3 + " 段";
            case "grp" -> "接受分群";
            case "cv" -> switch (a4) {
                case "r" -> "回答設計畫布的規則";
                case "t", "z" -> "選設計畫布的" + ("t".equals(a4) ? "流量" : "大小");
                case "apply" -> "把設計畫布畫到白板";
                default -> "設計畫布先不畫";
            };
            case "tl" -> "cancel".equals(a4) ? "不套用時間軸" : "q".equals(a4) ? "回答時間軸的問題" : "套用時間軸";
            case "fl" -> "q".equals(a4) ? "回答流程圖的路徑" : "apply".equals(a4) ? "把流程圖畫到白板" : "流程圖先不畫";
            case "bf" -> "move".equals(a3) ? "把第 " + a4 + " 段搬到白板" : "skip".equals(a3) ? "先不搬" : "自己寫主軸";
            case "recheck" -> "重新檢查";
            default -> "按鈕 " + action;
        };
    }

    // =====================================================================
    // timeline (/storming timeline arrange, and on entering 排時間軸)
    // =====================================================================

    private String doTimelinePropose(Session s, String actor) {
        Role role = s.roleOf(actor);
        if (role == null || role == Role.OBSERVER) return "請先 /storming join 再排時間軸。";
        return proposeTimeline(s);
    }

    /**
     * The bot cuts the timeline into phases (each with start, end, people, outcome and why it is cut there),
     * fixes what it can itself, orders the events inside each phase and posts it for the facilitator to
     * decide. Nothing on the board moves until the facilitator presses [全部照這樣，套用到白板].
     */
    private String proposeTimeline(Session s) {
        if (s.stage == Stage.DESIGN) return "Software Design 不需要排時間軸。";
        BoardSnapshot snap = snap(s);
        if (snap == null) return "讀不到白板。";
        List<Sticky> events = StormRules.byX(snap.ofType(StickyType.EVENT));
        if (events.size() < 2) return "白板上的事件不到兩張，不需要排。";
        Set<String> eventFrames = new HashSet<>();
        events.forEach(e -> eventFrames.add(String.valueOf(e.parentFrameId)));
        List<Sticky> others = StormRules.byX(snap.stickies().stream()
                .filter(x -> x.type != StickyType.EVENT && eventFrames.contains(String.valueOf(x.parentFrameId))).toList());
        TimelinePlan plan = llm.planTimeline(s, events, others);
        if (plan == null) return "這次沒有切出時間軸（LLM 沒有回傳可用的結果），可以用 /storming timeline arrange 再試一次。";
        List<Sticky> seen = new ArrayList<>(events);
        seen.addAll(others);
        s.proposals.stream().filter(x -> "TIMELINE".equals(x.kind) && !x.resolved).forEach(x -> x.resolved = true);
        postTimeline(s, snap, StormBridge.withSeen(plan.toJson(), seen), null, plan.fixes());
        store.save(s);
        return "已提出時間軸，請主持人決定。";
    }

    /**
     * Posts a timeline proposal: the phases (with the merge and split menus and the apply button), then the
     * questions only people can answer, one row of buttons each.
     */
    private Proposal postTimeline(Session s, BoardSnapshot snap, String planJson, String header, List<String> fixes) {
        TimelinePlan stored = TimelinePlan.fromJson(planJson);
        // the bot's own fixes are shown once, with the plan they were made on; they are not stored
        TimelinePlan plan = new TimelinePlan(stored.phases(), stored.off(), stored.attach(), stored.unsure(),
                stored.wrongColor(), stored.problems(), stored.questions(), fixes);
        TimelineLayout.Result layout = TimelineLayout.compute(plan, snap.stickies(), snap.frames());
        Proposal p = proposal(s, "TIMELINE", null, plan.eventIdsInOrder(), planJson, 0);
        p.messageId = "posted";
        String text = (header == null ? "" : header + "\n\n") + TimelineLayout.proposalText(plan, snap.stickies(), layout, s.mode)
                + "\n套用後可以用 /storming undo 還原。";
        List<net.dv8tion.jda.api.interactions.components.ActionRow> rows = new ArrayList<>();
        int n = plan.phases().size();
        if (n > 1) {
            StringSelectMenu.Builder merge = StringSelectMenu.create("stt:" + s.id + ":" + p.id + ":merge").setPlaceholder("拿掉某個切點（兩段合併）");
            for (int k = 0; k + 1 < n && k < 25; k++) {
                TimelinePlan.Phase a = plan.phases().get(k), b = plan.phases().get(k + 1);
                merge.addOption(truncate("拿掉第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點", 100), String.valueOf(k),
                        truncate("合併成「" + a.name() + "與" + b.name() + "」（" + (a.size() + b.size()) + " 張）", 100));
            }
            rows.add(net.dv8tion.jda.api.interactions.components.ActionRow.of(merge.build()));
        }
        StringSelectMenu.Builder split = StringSelectMenu.create("stt:" + s.id + ":" + p.id + ":split").setPlaceholder("某段再切");
        for (int k = 0; k < n && k < 25; k++) {
            TimelinePlan.Phase ph = plan.phases().get(k);
            if (ph.columns().size() < 2) continue;
            split.addOption(truncate("第 " + (k + 1) + " 段「" + ph.name() + "」（" + ph.size() + " 張）", 100), String.valueOf(k),
                    ph.size() > TimelinePlan.MAX_PHASE ? "偏大，建議再切" : null);
        }
        if (!split.getOptions().isEmpty()) rows.add(net.dv8tion.jda.api.interactions.components.ActionRow.of(split.build()));
        rows.add(net.dv8tion.jda.api.interactions.components.ActionRow.of(
                Button.primary(id(s, "tl", p.id, "apply"), "全部照這樣，套用到白板"),
                Button.secondary(id(s, "tl", p.id, "cancel"), "不用")));
        msg.postRows(s, text, rows);

        String questions = TimelineLayout.questionsText(plan, snap.stickies());
        if (questions != null) {
            List<net.dv8tion.jda.api.interactions.components.ActionRow> qRows = new ArrayList<>();
            int shown = 1;
            for (int i = 0; i < plan.questions().size() && qRows.size() < 5; i++) {
                TimelinePlan.Question q = plan.questions().get(i);
                if (q.answered()) continue;
                List<Button> pair = new ArrayList<>();
                for (int phase : new int[]{Math.min(q.phase(), q.alt()), Math.max(q.phase(), q.alt())})
                    pair.add(Button.secondary(id(s, "tl", p.id, "q", String.valueOf(i), String.valueOf(phase)),
                            truncate(shown + ". 第 " + (phase + 1) + " 段「" + plan.phases().get(phase).name() + "」", 80)));
                qRows.add(net.dv8tion.jda.api.interactions.components.ActionRow.of(pair));
                shown++;
            }
            msg.postRows(s, questions, qRows);
        }
        return p;
    }

    /** Merge or split: a new proposal replaces the old one. Only the facilitator decides how the timeline is cut. */
    private String doTimelineMenu(Session s, String actor, String proposalId, String what, int k) {
        Proposal p = s.proposals.stream().filter(x -> x.id.equals(proposalId) && "TIMELINE".equals(x.kind)).findFirst().orElse(null);
        if (p == null || p.resolved) return "這個時間軸提案已經處理過了。";
        if (!s.isFacilitator(actor)) return "怎麼切由主持人決定；有意見可以在討論串說。";
        BoardSnapshot snap = snap(s);
        if (snap == null) return "讀不到白板。";
        TimelinePlan plan = TimelinePlan.fromJson(p.text);
        if (k < 0 || k >= plan.phases().size() || ("merge".equals(what) && k + 1 >= plan.phases().size())) return "這個選項已經失效。";
        java.util.function.Function<String, String> textOf = textOf(snap);
        TimelinePlan next;
        String header;
        if ("merge".equals(what)) {
            next = plan.merge(k, textOf);
            header = "→ <@" + actor + "> 拿掉了第 " + (k + 1) + "、" + (k + 2) + " 段之間的切點，合併成「" + next.phases().get(k).name() + "」。新的切法：";
        } else {
            next = llm.splitPhase(s, s.focus, plan, k, textOf);
            if (next == null) return "這次沒有切出來（LLM 沒有回傳可用的結果），可以再選一次。";
            int parts = next.phases().size() - plan.phases().size() + 1;
            header = "→ <@" + actor + "> 請我把第 " + (k + 1) + " 段「" + plan.phases().get(k).name() + "」再切，我切成 " + parts + " 段。新的切法：";
        }
        p.resolved = true;
        decide(s, "merge".equals(what) ? "TIMELINE_MERGE" : "TIMELINE_SPLIT", List.of(), header, null, actor);
        postTimeline(s, snap, keepSeen(p.text, next.toJson()), header, next.fixes());
        store.save(s);
        return "已更新切法。";
    }

    /** "seen" (the stickies the plan was made from) is kept when the plan changes. */
    private static String keepSeen(String oldJson, String newJson) {
        JSONArray seen = new JSONObject(oldJson).optJSONArray("seen");
        return seen == null ? newJson : new JSONObject(newJson).put("seen", seen).toString();
    }

    private static java.util.function.Function<String, String> textOf(BoardSnapshot snap) {
        Map<String, String> texts = new HashMap<>();
        snap.stickies().forEach(x -> texts.put(x.id, x.text));
        return id -> texts.getOrDefault(id, "");
    }

    /** Someone answered a question: which of two phases an event belongs to. Anyone who joined may answer. */
    private ButtonResult answerTimelineQuestion(Session s, Proposal p, String actor, String actorName, int i, int phase) {
        Role role = s.roleOf(actor);
        if (role == null || role == Role.OBSERVER) return ButtonResult.reply("請先 /storming join 再回答。");
        TimelinePlan plan = TimelinePlan.fromJson(p.text);
        if (i < 0 || i >= plan.questions().size() || phase < 0 || phase >= plan.phases().size()) return ButtonResult.reply("這題已經失效。");
        BoardSnapshot snap = snap(s);
        TimelinePlan next = plan.answer(i, phase, snap == null ? id -> "" : textOf(snap));
        p.text = keepSeen(p.text, next.toJson());
        decide(s, "TIMELINE_ANSWER", List.of(plan.questions().get(i).id()), "第 " + (phase + 1) + " 段", null, actor);
        return new ButtonResult("已記錄：放第 " + (phase + 1) + " 段。", "→ " + actorName + "：第 " + (phase + 1) + " 段「"
                + plan.phases().get(phase).name() + "」", false, null);
    }

    /**
     * Moves the stickies to the proposed layout, computed again from the board as it is now (stickies that were
     * deleted are skipped, new ones go under the timeline), then puts the phase titles and the lines between
     * phases on the board (replacing the ones from an earlier /storming timeline arrange). Grows the frame first when needed;
     * all of it is undoable.
     */
    private String applyTimeline(Session s, Proposal p, String actor) {
        BoardSnapshot snap = snap(s);
        String token = board.token(s);
        if (snap == null || token == null) return "讀不到白板，沒有套用。";
        TimelinePlan plan = TimelinePlan.fromJson(p.text);
        TimelineLayout.Result layout = TimelineLayout.compute(plan, snap.stickies(), snap.frames());
        if (layout.moves().isEmpty() && !s.timelineLabels.isEmpty()) {
            p.resolved = true;
            s.timeline = p.text;
            return "白板已經是這個排法了，沒有需要移動的便利貼。";
        }
        if (layout.growsFrame()) {
            BoardReader.Frame frame = snap.frames().get(layout.frameId());
            try {
                editor.resizeFrame(token, s.boardId, frame, layout.newWidth(), layout.newHeight());
            } catch (MiroClient.MiroApiException e) {
                return "白板框沒辦法加大（" + e.toUserMessage() + "），所以沒有移動任何便利貼。可以先手動把白板框拉大，再按一次。";
            }
        }
        Map<String, Sticky> byId = new HashMap<>();
        snap.stickies().forEach(x -> byId.put(x.id, x));
        int moved = 0;
        List<String> failed = new ArrayList<>();
        for (TimelineLayout.Move m : layout.moves()) {
            try {
                editor.setPosition(token, s.boardId, m.id(), m.x(), m.y(), m.fromX(), m.fromY());
                moved++;
            } catch (MiroClient.MiroApiException e) {
                failed.add(byId.get(m.id()) == null ? m.id() : byId.get(m.id()).text);
            }
        }
        // titles and lines: the old ones go first, so the board never shows two sets
        for (String old : s.timelineLabels) {
            try {
                editor.deleteLabel(token, s.boardId, old);
            } catch (MiroClient.MiroApiException e) {
                // already deleted by hand: nothing to replace
            }
        }
        s.timelineLabels = new ArrayList<>();
        int labelsFailed = 0;
        for (TimelineLayout.Label label : layout.labels()) {
            try {
                String created = editor.createLabel(token, s.boardId, layout.frameId(), label);
                if (created != null) s.timelineLabels.add(created);
            } catch (MiroClient.MiroApiException e) {
                labelsFailed++;
            }
        }
        p.resolved = true;
        s.timeline = p.text;   // kept with the locked version: the segments a Process Modelling session picks from
        decide(s, "TIMELINE_APPLY", p.stickyIds, "移動 " + moved + " 張", null, actor);
        List<String> pivotal = plan.pivotal().stream().map(id -> byId.get(id) == null ? null : byId.get(id).text)
                .filter(Objects::nonNull).toList();
        String note = "已排好時間軸：" + plan.phases().size() + " 段，移動了 " + moved + " 張"
                + (layout.growsFrame() ? "，白板框加大到 " + Math.round(layout.newWidth()) + "×" + Math.round(layout.newHeight()) : "")
                + (pivotal.isEmpty() ? "" : "\n關鍵事件（段和段之間的分隔線前那張）：" + String.join("、", pivotal))
                + (layout.sideRow().isEmpty() ? "" : "\n時間軸下方那一排是沒有排進時間軸的 " + layout.sideRow().size() + " 張")
                + (layout.notInFrame().isEmpty() ? "" : "\n有 " + layout.notInFrame().size() + " 張事件不在同一個白板框裡，沒有移動")
                + (layout.gone().isEmpty() ? "" : "\n有 " + layout.gone().size() + " 張提案裡的事件已經不在白板上")
                + (failed.isEmpty() ? "" : "\n有 " + failed.size() + " 張移動失敗：" + String.join("、", failed))
                + (labelsFailed == 0 ? "" : "\n有 " + labelsFailed + " 個段名或分隔線沒有放上去")
                + "\n要還原可以用 /storming undo。";
        msg.post(s, note);
        return note;
    }

    public Session start(String guildId, String channelId, String threadId, String userId, String userName,
                         String name, String boardId, String focus, Stage stage, StormTemplate template, String source) {
        Session s = new Session();
        s.id = UUID.randomUUID().toString().substring(0, 8);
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
        Optional<Version> src = store.version(source);
        src.ifPresent(v -> {
            s.sourceVersionId = v.id;
            if (s.focus == null || s.focus.isBlank()) s.focus = v.focus;
        });
        store.save(s);
        store.log(s.id, userId, "storm_start", Map.of("stage", stage.name(), "template", s.template,
                "source", s.sourceVersionId == null ? "" : s.sourceVersionId));
        postOpening(s, src.orElse(null));
        src.filter(v -> stage == Stage.PROCESS && v.stage == Stage.BIG_PICTURE).ifPresent(v -> offerSegments(s, v));
        postNextButton(s);
        return s;
    }

    // =====================================================================
    // Big Picture to Process Modelling: pick a segment, bring its stickies over
    // =====================================================================

    /** Offers the segments of the Big Picture version; without its own timeline, the LLM splits it first. */
    private void offerSegments(Session s, Version v) {
        if (StormBridge.llmEvents(v).isEmpty()) {
            msg.post(s, "上一場「" + v.id + "」沒有事件，沒有可以拉近的段落。");
            return;
        }
        if (v.timeline != null) {
            storeSegments(s.id, v, v.timeline, true);
            return;
        }
        msg.post(s, "上一場沒有套用 /storming timeline arrange，我先把它分段，大約需要半分鐘。");
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            String json = null;
            try {
                List<Sticky> events = StormBridge.llmEvents(v), others = StormBridge.llmOthers(v);
                TimelinePlan plan = llm.planTimeline(s, v.focus, events, others);
                List<Sticky> seen = new ArrayList<>(events);
                seen.addAll(others);
                if (plan != null) json = StormBridge.withSeen(plan.toJson(), seen);
            } catch (Exception e) {
                System.out.println("[Storm] segmenting " + v.id + " failed: " + e.getClass().getSimpleName());
            }
            storeSegments(s.id, v, json, false);
        });
    }

    private synchronized void storeSegments(String sessionId, Version v, String planJson, boolean fromStoredTimeline) {
        Session s = store.byId(sessionId).orElse(null);
        if (s == null) return;
        List<StormBridge.Segment> segs = planJson == null ? List.of() : StormBridge.segments(v, planJson, votesOf(v));
        if (segs.isEmpty()) {
            msg.post(s, "這次沒有分出段落（LLM 沒有回傳可用的結果），主軸可以直接自己寫。",
                    List.of(Button.secondary(id(s, "bf", "write"), "自己寫主軸")));
            return;
        }
        s.sourcePlan = planJson;
        store.save(s);
        boolean hasVotes = !votesOf(v).isEmpty();
        StormTemplate t = StormTemplate.of(s);
        String kept = focusReplaceable(s, v, segs) ? null : s.focus, demoBoard = t.readsBoard ? null : t.label;
        String text = StormBridge.pickerText(v.id, segs, fromStoredTimeline, hasVotes, kept, demoBoard);
        if (!StormBridge.pickable(kept, demoBoard)) {
            msg.post(s, text);
            return;
        }
        StringSelectMenu.Builder b = StringSelectMenu.create("sts:" + s.id).setPlaceholder("選一段");
        for (StormBridge.Segment g : segs.subList(0, Math.min(25, segs.size())))
            b.addOption(truncate(g.number() + ". " + g.name(), 100), String.valueOf(g.number()),
                    truncate(StormBridge.counts(g, hasVotes), 100));
        msg.postMenu(s, text, b.build(), List.of(Button.secondary(id(s, "bf", "write"), "自己寫主軸")));
    }

    /** The 主軸 is not the facilitator's own: empty, copied from the version, or set by picking a segment. */
    private static boolean focusReplaceable(Session s, Version v, List<StormBridge.Segment> segs) {
        if (s.focus == null || s.focus.isBlank() || s.focus.equals(v.focus)) return true;
        return segs.stream().anyMatch(g -> g.focusLine().equals(s.focus));
    }

    /** Votes kept with the version; for versions locked before that, the votes still in the old session. */
    private Map<String, Integer> votesOf(Version v) {
        if (v.votes != null && !v.votes.isEmpty()) return v.votes;
        if (v.sessionId == null) return Map.of();
        return store.byId(v.sessionId).map(this::voteCounts).orElse(Map.of());
    }

    private Optional<StormBridge.Segment> segment(Session s, int number) {
        Version v = store.version(s.sourceVersionId).orElse(null);
        if (v == null || s.sourcePlan == null) return Optional.empty();
        return StormBridge.segments(v, s.sourcePlan, votesOf(v)).stream().filter(g -> g.number() == number).findFirst();
    }

    /** The facilitator picked a segment in the menu: set the 主軸 and show what would be brought over. */
    public synchronized String pickSegment(Session s, String actor, int number) {
        Session live = fresh(s);
        if (!live.isFacilitator(actor)) return "由主持人選這場要拉近哪一段。";
        if (live.workFrameId != null) return "已經搬過一段了；要換一段的話，先用 /storming undo 收回。";
        return undoable(live, actor, "選第 " + number + " 段", x -> doPick(x, actor, number));
    }

    private String doPick(Session s, String actor, int number) {
        Version v = store.version(s.sourceVersionId).orElse(null);
        StormBridge.Segment g = segment(s, number).orElse(null);
        if (v == null || g == null) return "找不到上一場的這一段。";
        String focusNote;
        if (focusReplaceable(s, v, StormBridge.segments(v, s.sourcePlan, votesOf(v)))) {
            s.focus = g.focusLine();
            focusNote = "主軸改成：" + s.focus;
        } else focusNote = "主軸維持你寫的：" + s.focus;
        s.pickedSegment = number;
        decide(s, "PICK_SEGMENT", List.of(), g.number() + ". " + g.name(), null, actor);
        boolean demoOnly = !StormTemplate.of(s).readsBoard;
        String text = StormBridge.previewText(g, focusNote, demoOnly);
        if (demoOnly) msg.post(s, text);
        else msg.post(s, text, List.of(
                Button.primary(id(s, "bf", "move", String.valueOf(number)), "搬到白板"),
                Button.secondary(id(s, "bf", "skip", String.valueOf(number)), "先不搬")));
        store.save(s);
        return "已選第 " + number + " 段「" + g.name() + "」。";
    }

    /** Makes the frame and copies the segment's stickies into it; all of it is one undoable action. */
    private ButtonResult moveSegment(Session s, String actor, int number) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要搬。");
        if (s.workFrameId != null) return ButtonResult.reply("已經搬過一段了；要換一段的話，先用 /storming undo 收回。");
        if (s.pickedSegment != number) return ButtonResult.reply("這不是目前選的那一段，請從選單重新選。");
        StormBridge.Segment g = segment(s, number).orElse(null);
        if (g == null) return ButtonResult.reply("找不到上一場的這一段。");
        String token = board.token(s);
        if (token == null) return ButtonResult.reply("主持人還沒有連線 Miro，請先跑 /miro_connect。");
        BoardSnapshot snap = snap(s);
        if (snap == null) return ButtonResult.reply("讀不到白板，沒有搬。");

        StormBridge.Layout layout = StormBridge.layout(g);
        double[] center = StormBridge.frameCenter(layout, snap.frames().values(), snap.stickies());
        String frameId;
        try {
            frameId = editor.createFrame(token, s.boardId, layout.title(), center[0], center[1], layout.width(), layout.height());
        } catch (MiroClient.MiroApiException e) {
            return ButtonResult.reply("白板框建不起來（" + e.toUserMessage() + "），沒有搬任何便利貼。");
        }
        if (frameId == null) return ButtonResult.reply("白板框建不起來，沒有搬任何便利貼。");
        List<String> made = new ArrayList<>(), failed = new ArrayList<>();
        for (StormBridge.Placement pl : layout.placements()) {
            Sticky src = pl.source();
            try {
                String id = editor.createInFrame(token, s.boardId, frameId, src.text, src.color, pl.x(), pl.y(),
                        src.width > 0 ? src.width : StormBridge.DEFAULT_SIZE);
                if (id == null) failed.add(src.text);
                else made.add(id);
            } catch (MiroClient.MiroApiException e) {
                failed.add(src.text);
            }
        }
        s.workFrameId = frameId;
        decide(s, "BRING_SEGMENT", made, g.number() + ". " + g.name() + "：" + made.size() + " 張", null, actor);
        msg.post(s, "已搬好：白板框「" + layout.title() + "」，" + made.size() + " 張"
                + (failed.isEmpty() ? "" : "；有 " + failed.size() + " 張沒建成功：" + String.join("、", failed))
                + "。\n這場之後我只讀這個白板框裡的便利貼。要收回可以用 /storming undo。"
                + "\n補上指令、人員和 Policy 之後，到「流程圖」那一步我會把這面牆整理成流程圖；想先看骨架可以隨時用 /storming uml。");
        store.save(s);
        return new ButtonResult("已搬好。", "→ 主持人搬到白板了", true, null);
    }

    private void postOpening(Session s, Version source) {
        msg.post(s, StormOpening.card(s));
        postDemo(s, StormTemplate.of(s));
        msg.post(s, "這場要用新手模式還是熟悉模式？\n"
                        + "- 新手模式：每一類問題都逐張問，並附上為什麼。\n"
                        + "- 熟悉模式：只逐張問重複、超出範圍、意思不明，其他類型只提醒一句。\n"
                        + "多數決，平手由主持人決定。主持人可以按［結束投票］直接定案，不用等所有人投完。",
                List.of(btn(s, Button.primary(id(s, "mode", "NOVICE"), "新手模式")),
                        btn(s, Button.secondary(id(s, "mode", "FAMILIAR"), "熟悉模式")),
                        btn(s, Button.success(id(s, "modeend"), "結束投票"))));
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

    /** Demo image of the session's board, with a menu of the stage's other boards. */
    private void postDemo(Session s, StormTemplate t) {
        List<StormTemplate> all = StormTemplate.of(s.stage);
        StringSelectMenu menu = null;
        if (all.size() > 1) {
            StringSelectMenu.Builder b = StringSelectMenu.create("std:" + s.id).setPlaceholder("看其他白板的例子");
            for (StormTemplate x : all) b.addOption(x.label, x.id, truncate(x.summary, 100));
            menu = b.build();
        }
        byte[] png = StormOpening.image(t);
        if (png == null) System.out.println("[Storm] demo image missing: " + t.image());
        msg.postDemo(s, StormOpening.demoText(t, menu != null), t.id + ".png", png, menu);
    }

    /** Someone picked a board in the "看其他白板的例子" menu. Kept for the experiment log. */
    public void logDemoView(Session s, String actor, StormTemplate t) {
        store.log(s.id, actor, "demo_view", Map.of("template", t.id));
    }

    /** Null when the bot reads this session's board; otherwise the reply for commands that need the board. */
    static String demoOnly(Session s) {
        StormTemplate t = StormTemplate.of(s);
        return t.readsBoard ? null : "這場的白板是「" + t.label + "」，bot 目前只提供範例，不讀這種白板。";
    }

    /** Board members for the /storming join picker: [miroUserId, name]. */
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

    private String doJoin(Session s, String userId, String userName, String miroUserId, String miroName) {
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

    private String doRole(Session s, String actor, String targetId, String targetName, Role role) {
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

    private String doNext(Session s, String actor) {
        if (!s.isFacilitator(actor)) return "只有主持人可以進入下一步。";
        if (s.step == Step.CLOSED) return "這場已經結束。";
        if (s.decisions.stream().noneMatch(d -> "MODE".equals(d.type))) {
            String err = finalizeMode(s, actor);
            if (err != null) return err;
        }
        Step next = s.step.next();
        if (next == null) return "這是最後一步了，請用 /storming close 結束。";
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
        postNextButton(s);
        return "已進入「" + next.label + "」。";
    }

    /**
     * The facilitator's way forward, posted after each step's own messages: [下一步：…] carries the step it
     * leads to, so a button left on an older message does nothing once the session has moved on.
     */
    private void postNextButton(Session s) {
        Step next = s.step.next();
        if (next == null) {
            msg.post(s, "這是最後一步。做完後主持人用 /storming close 結束並鎖定。");
            return;
        }
        msg.post(s, "這一步做完後，主持人按下面的按鈕往下走。",
                List.of(Button.primary(id(s, "next", next.name()), "下一步：" + next.label)));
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
        // the color card is about the event walls; Example Mapping and the canvases use colors differently
        if (mode == Mode.NOVICE && StormTemplate.of(s).readsBoard) {
            msg.post(s, "新手規則卡：\n"
                    + "- 事件寫成「已經發生的事」，例如「職缺已建立」，而不是「建立職缺」。\n"
                    + "- 顏色：橙＝事件、藍＝Command、黃＝Actor、淺黃大張＝外部系統、粉紅＝Hot Spot、紫＝Policy、綠＝Read Model。\n"
                    + "- 不確定的事就貼粉紅色 Hot Spot，不用急著解決。");
        }
        return null;
    }

    private String doClose(Session s, String actor) {
        if (!s.isFacilitator(actor)) return "只有主持人可以結束這場。";
        if (s.step == Step.CLOSED) return "這場已經結束。";
        List<OpenItem> unowned = s.openItems.stream().filter(o -> "OPEN".equals(o.status) && o.ownerId == null).toList();
        long pending = s.proposals.stream().filter(p -> !p.resolved && !"MODE".equals(p.kind) && !"TIMELINE".equals(p.kind)).count();
        if (!unowned.isEmpty() || pending > 0) {
            for (OpenItem o : unowned)
                msg.post(s, "未處理：" + o.text + "\n要有人認領，或由主持人／領域專家具名接受風險。",
                        List.of(Button.primary(id(s, "oi", o.id, "claim"), "我認領"),
                                Button.secondary(id(s, "oi", o.id, "risk"), "接受風險")));
            if (pending > 0)
                msg.post(s, "還有 " + pending + " 則提問沒有回答。可以回去回答，或由主持人／領域專家一次具名接受風險。",
                        List.of(Button.secondary(id(s, "riskall"), "全部具名接受風險")));
            store.log(s.id, actor, "storm_close_blocked", Map.of("unowned", unowned.size(), "pending", pending));
            return "還有 " + (unowned.size() + pending) + " 項未處理，處理完再 /storming close。";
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
        v.canvases = s.canvases;
        v.flows = s.flows;
        v.deferredQuestions = s.deferredQuestions;
        v.timeline = s.timeline;
        v.votes = new LinkedHashMap<>(voteCounts(s));
        StormLlm.Summary summary = null;
        try {
            summary = llm.summarizeThread(s, msg.recentMessages(s, 100));
            v.summary = summary.summary();
        } catch (Exception e) {
            System.out.println("[Storm] summary failed: " + e.getClass().getSimpleName());
        }
        store.save(v);
        MiroEditor.versionCreated(v.id);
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
        MiroEditor.threadLocked();
    }

    private String doHotspotAdd(Session s, String actor, String text, String ownerId, String due) {
        if (s.roleOf(actor) == null || s.roleOf(actor) == Role.OBSERVER) return "請先 /storming join 再新增 Hot Spot。";
        OpenItem o = new OpenItem();
        o.id = UUID.randomUUID().toString().substring(0, 6);
        o.kind = "HOTSPOT";
        o.text = text;
        o.ownerId = ownerId;
        o.due = due;
        String token = board.token(s);
        if (token != null) {
            try {
                o.stickyId = editor.create(token, s.boardId, text, "pink");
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

    private String doFix(Session s, String actor, String text) {
        Role r = s.roleOf(actor);
        if (r != Role.FACILITATOR && r != Role.DOMAIN_EXPERT) return "只有主持人或領域專家可以修正已鎖定的內容。";
        decide(s, "FIX", List.of(), text, null, actor);
        return "已記錄修正：" + text;
    }

    // =====================================================================
    // step entry: what the bot does when the facilitator moves on
    // =====================================================================

    private void enterStep(Session s) {
        StormTemplate tpl = StormTemplate.of(s);
        if (!tpl.readsBoard) {
            msg.post(s, "（這場的白板是「" + tpl.label + "」，bot 只提供範例、不讀白板，所以這一步我不提問。）");
            return;
        }
        switch (s.step) {
            case BP_BRAINSTORM, PM_EVENTS -> {
                markBaseline(s);
                msg.post(s, "開始各自發想。這段時間我只記錄、不說話；新增明顯變慢時我會問要不要結束。");
            }
            case BP_GAPS, PM_EXCEPTIONS -> gaps(s);
            case BP_CLEANUP -> cleanup(s);
            case BP_TIMELINE -> {
                msg.post(s, "我先把事件切段、排好順序，大約需要半分鐘。切好後由主持人決定怎麼切、要不要套用。");
                String r = proposeTimeline(s);
                if (!r.startsWith("已提出")) msg.post(s, r);
            }
            case BP_PEOPLE -> people(s);
            case BP_HOTSPOTS -> hotspots(s);
            case BP_VOTING -> voting(s);
            case PM_TRIGGERS -> triggers(s);
            case PM_CONFIRM -> confirm(s);
            case SD_AGGREGATES -> design.propose(s, null);
            case SD_RULES -> design.checkRules(s, true);
            case SD_CANVAS -> design.canvas(s, null, null);
            case PM_FLOW -> flow.draft(s, null);
            case SD_CONTEXTS -> msg.post(s, "請用 `/storming context add name:<名稱> contains:<Aggregate 名稱，用逗號分隔>` 劃出 Bounded Context。");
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
    /**
     * Questions about how one person wrote their own sticky go to that person in a private message, so nobody
     * is called out in front of the group. Scope and duplicates stay in the thread: those are the group's call.
     */
    private static final Set<String> PRIVATE_LABELS = Set.of("unclear", "not_event", "too_technical", "too_coarse", "color_mismatch");
    /** Proposal.batch of a question asked privately (never posted in the thread). */
    private static final int PRIVATE_BATCH = -2;
    /** Questions per private message: one row of buttons each, and a message holds 5 rows. */
    private static final int DM_MAX = 5;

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
            String author = itemized ? privateAuthor(s, st, label) : null;
            if (author != null) {
                proposal(s, "LABEL", label, List.of(st.id), l.evidence(), PRIVATE_BATCH).privateTo = author;
            } else if (itemized) {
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
        int[] sent = sendPrivate(s, snap);
        postNextBatch(s, snap);
        if (sent[0] > 0) msg.post(s, privateNotice(s, sent));
    }

    /** The Discord id to ask privately about this sticky, or null when the question belongs in the thread. */
    private String privateAuthor(Session s, Sticky st, String label) {
        if (label == null || !PRIVATE_LABELS.contains(label)) return null;
        String author = authorDiscordId(s, st);
        if (author == null) return null;
        Role role = s.roleOf(author);
        return role == null || role == Role.OBSERVER ? null : author;
    }

    /**
     * Sends every unsent private question to its author, at most DM_MAX in one message. A question whose
     * message cannot be delivered (DMs closed, Discord down) goes back to the thread as a new batch, as before.
     * Returns {questions sent, people asked}.
     */
    private int[] sendPrivate(Session s, BoardSnapshot snap) {
        Map<String, Sticky> byId = new HashMap<>();
        if (snap != null) snap.stickies().forEach(x -> byId.put(x.id, x));
        Map<String, List<Proposal>> byAuthor = new LinkedHashMap<>();
        for (Proposal p : s.proposals)
            if (!p.resolved && p.privateTo != null && p.messageId == null)
                byAuthor.computeIfAbsent(p.privateTo, k -> new ArrayList<>()).add(p);
        int questions = 0, people = 0;
        List<Proposal> failed = new ArrayList<>();
        for (Map.Entry<String, List<Proposal>> e : byAuthor.entrySet()) {
            List<Proposal> mine = e.getValue();
            boolean reached = false;
            for (int i = 0; i < mine.size(); i += DM_MAX) {
                List<Proposal> part = mine.subList(i, Math.min(mine.size(), i + DM_MAX));
                StringBuilder sb = new StringBuilder("（" + s.name + "）整理便利貼：下面是你寫的便利貼。這則訊息只有你看得到，怎麼處理由你決定。");
                List<ActionRow> rows = new ArrayList<>();
                int n = 1;
                for (Proposal p : part) {
                    String mark = "①②③④⑤".substring(n - 1, n);
                    sb.append("\n").append(mark).append(" ").append(privateQuestionText(s, p, byId));
                    rows.add(ActionRow.of(privateButtons(s, p, mark)));
                    n++;
                }
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("to", e.getKey());
                detail.put("proposals", part.stream().map(p -> p.id).toList());
                detail.put("labels", part.stream().map(p -> p.label).toList());
                if (msg.dmNow(e.getKey(), sb.toString(), rows)) {
                    part.forEach(p -> p.messageId = "dm");
                    questions += part.size();
                    reached = true;
                    store.log(s.id, "bot", "private_question", detail);
                } else {
                    failed.addAll(part);
                    store.log(s.id, "bot", "private_question_failed", detail);
                }
            }
            if (reached) people++;
        }
        int batch = s.proposals.stream().mapToInt(p -> p.batch).max().orElse(0), inBatch = SpeechGate.BATCH_SIZE;
        for (Proposal p : failed) {
            if (inBatch == SpeechGate.BATCH_SIZE) {
                batch++;
                inBatch = 0;
            }
            p.privateTo = null;
            p.batch = batch;
            p.messageId = null;
            inBatch++;
        }
        store.save(s);
        return new int[]{questions, people};
    }

    private static String privateNotice(Session s, int[] sent) {
        return "另外有 " + sent[0] + " 張便利貼的問題，我私訊問了寫的人（" + sent[1] + " 位），由他們自己決定怎麼處理。"
                + (s.mode == Mode.NOVICE ? "\n為什麼：自己寫的便利貼本人最清楚意思，私下問也不會在大家面前被點名。" : "");
    }

    /** The question as said to the sticky's author. */
    private String privateQuestionText(Session s, Proposal p, Map<String, Sticky> byId) {
        Sticky st = p.stickyIds.isEmpty() ? null : byId.get(p.stickyIds.get(0));
        String t = st == null ? "這張便利貼" : "「" + st.text + "」";
        String evidence = p.text == null || p.text.isBlank() ? "" : (s.mode == Mode.NOVICE ? "\n　為什麼：" : "\n　依據：") + p.text;
        return switch (p.label) {
            case "unclear" -> t + " 我看不太懂，可以在白板上改寫得更清楚嗎？" + evidence;
            case "not_event" -> t + " 看起來是意見或需求，不是已經發生的事。要移到停車場嗎？" + evidence;
            case "too_technical" -> t + " 比較像系統的做法。可以改寫成業務上發生的事嗎？" + evidence;
            case "too_coarse" -> t + " 涵蓋的範圍有點大。可以改寫成某一個時間點發生的事嗎？" + evidence;
            case "color_mismatch" -> t + " 看起來是事件，要改成橙色嗎？" + evidence;
            default -> t + evidence;
        };
    }

    private List<Button> privateButtons(Session s, Proposal p, String mark) {
        return switch (p.label) {
            case "unclear", "too_technical", "too_coarse" -> List.of(
                    Button.primary(id(s, "p", p.id, "fixed"), mark + "我改好了"),
                    Button.danger(id(s, "p", p.id, "delete"), mark + "刪掉這張"),
                    Button.secondary(id(s, "p", p.id, "keep"), mark + "保留原樣"));
            case "not_event" -> List.of(
                    Button.primary(id(s, "p", p.id, "park"), mark + "移到停車場"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留原樣"));
            case "color_mismatch" -> List.of(
                    Button.primary(id(s, "p", p.id, "recolor"), mark + "改成橙色"), Button.secondary(id(s, "p", p.id, "keep"), mark + "保留原樣"));
            default -> buttonsFor(s, p, mark);
        };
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
        List<String> pivotal = pivotalTexts(s, snap);
        if (!pivotal.isEmpty())
            msg.post(s, "關鍵事件在切時間軸時已經決定了：" + String.join("、", pivotal) + "（白板上分隔線前的那張）。要改切法可以 /storming timeline arrange 重排。");
        else if (s.mode == Mode.NOVICE) msg.post(s, "哪幾個事件改變了流程的走向？請在那幾張事件旁標上「關鍵事件」。");
        store.save(s);
    }

    /** The pivotal events of the applied timeline that are still on the board. */
    private static List<String> pivotalTexts(Session s, BoardSnapshot snap) {
        if (s.timeline == null || snap == null) return List.of();
        Map<String, String> texts = new HashMap<>();
        snap.stickies().forEach(x -> texts.put(x.id, x.text));
        try {
            return TimelinePlan.fromJson(s.timeline).pivotal().stream().map(texts::get).filter(Objects::nonNull).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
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

    private ButtonResult doButton(Session s, String actor, String actorName, String[] parts) {
        String action = parts.length > 2 ? parts[2] : "";
        Role role = s.roleOf(actor);
        if (!"mode".equals(action) && !"vote".equals(action) && (role == null || role == Role.OBSERVER)
                && !"grp".equals(action))
            return ButtonResult.reply("請先 /storming join 加入這一場。");
        switch (action) {
            case "next" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("只有主持人可以進入下一步。");
                Step expected = s.step.next();
                if (s.step == Step.CLOSED || expected == null || parts.length < 4 || !expected.name().equals(parts[3]))
                    return new ButtonResult("這個按鈕已經過期，現在在「" + s.step.label + "」。", null, true, null);
                String r = doNext(s, actor);
                return r.startsWith("已進入") ? ButtonResult.done("→ 主持人進入「" + expected.label + "」") : ButtonResult.reply(r);
            }
            case "modeend" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人結束投票。");
                if (s.decisions.stream().anyMatch(d -> "MODE".equals(d.type)))
                    return ButtonResult.reply("模式已經決定了（" + (s.mode == Mode.NOVICE ? "新手" : "熟悉") + "）。要改的話可以 /storming undo。");
                String err = finalizeMode(s, actor);
                if (err != null) return ButtonResult.reply(err);
                return ButtonResult.done("→ 投票結束：這場用" + (s.mode == Mode.NOVICE ? "新手" : "熟悉") + "模式");
            }
            case "mode" -> {
                if (s.decisions.stream().anyMatch(d -> "MODE".equals(d.type)))
                    return ButtonResult.reply("投票已經結束，這場用" + (s.mode == Mode.NOVICE ? "新手" : "熟悉") + "模式。");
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
                return new ButtonResult(doNext(s, actor), "→ 主持人結束了 Brainstorming", true, null);
            }
            case "p" -> {
                return onProposal(s, actor, actorName, parts[3], parts[4]);
            }
            case "expand" -> {
                List<Proposal> reminders = s.proposals.stream().filter(p -> !p.resolved && "LABEL".equals(p.kind) && p.batch == 0).toList();
                int batch = s.proposals.stream().mapToInt(p -> p.batch).max().orElse(0) + 1, inBatch = 0;
                BoardSnapshot snap = snapQuiet(s);
                Map<String, Sticky> stickies = new HashMap<>();
                if (snap != null) snap.stickies().forEach(x -> stickies.put(x.id, x));
                for (Proposal p : reminders) {
                    String author = p.stickyIds.isEmpty() ? null : privateAuthor(s, stickies.get(p.stickyIds.get(0)), p.label);
                    if (author != null) {
                        p.privateTo = author;
                        p.batch = PRIVATE_BATCH;
                        p.messageId = null;
                        continue;
                    }
                    if (inBatch == SpeechGate.BATCH_SIZE) {
                        batch++;
                        inBatch = 0;
                    }
                    p.batch = batch;
                    p.messageId = null;
                    inBatch++;
                }
                int[] sent = sendPrivate(s, snap);
                postNextBatch(s, snap);
                if (sent[0] > 0) msg.post(s, privateNotice(s, sent));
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
            case "cv" -> {
                return design.onCanvasButton(s, actor, actorName, parts);
            }
            case "fl" -> {
                return flow.onButton(s, actor, actorName, parts);
            }
            case "tl" -> {
                Proposal p = s.proposals.stream().filter(x -> x.id.equals(parts[3]) && "TIMELINE".equals(x.kind)).findFirst().orElse(null);
                if (p == null || p.resolved) return ButtonResult.reply("這個時間軸提案已經處理過了。");
                if ("q".equals(parts[4]) && parts.length > 6)
                    return answerTimelineQuestion(s, p, actor, actorName, Integer.parseInt(parts[5]), Integer.parseInt(parts[6]));
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定是否套用。");
                if ("cancel".equals(parts[4])) {
                    p.resolved = true;
                    decide(s, "TIMELINE_CANCEL", List.of(), "不套用", null, actor);
                    return ButtonResult.done("→ 主持人選擇不套用");
                }
                return new ButtonResult(applyTimeline(s, p, actor), "→ 主持人套用了這個順序", true, null);
            }
            case "bf" -> {
                String what = parts.length > 3 ? parts[3] : "";
                int number = parts.length > 4 ? Integer.parseInt(parts[4]) : 0;
                if ("move".equals(what)) return moveSegment(s, actor, number);
                if ("skip".equals(what)) {
                    if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要搬。");
                    return ButtonResult.done("→ 主持人決定先不搬（之後還可以從上面的選單重選）");
                }
                return ButtonResult.reply("這個按鈕已失效。");
            }
            default -> {
                return ButtonResult.reply("這個按鈕已失效。");
            }
        }
    }

    private String doModal(Session s, String actor, String actorName, String[] parts, String text) {
        if (parts.length > 2 && "grp".equals(parts[2])) return design.onGroupModal(s, actor, actorName, parts, text);
        if (parts.length > 2 && "bf".equals(parts[2])) {
            if (!s.isFacilitator(actor)) return "主軸由主持人寫。";
            String focus = text == null ? "" : text.replaceAll("\\s+", " ").trim();
            if (focus.isEmpty()) return "主軸是空的，沒有改。";
            s.focus = focus;
            decide(s, "FOCUS", List.of(), focus, null, actor);
            msg.post(s, "主軸改成：" + focus + "（<@" + actor + "> 寫的）");
            store.save(s);
            return "已改主軸。";
        }
        return "已收到。";
    }

    private ButtonResult onProposal(Session s, String actor, String actorName, String proposalId, String choice) {
        Proposal p = s.proposals.stream().filter(x -> x.id.equals(proposalId)).findFirst().orElse(null);
        if (p == null || p.resolved) return ButtonResult.reply("這一題已經處理過了。");
        if (p.privateTo != null && !p.privateTo.equals(actor)) return ButtonResult.reply("這一題是私下問作者的，由作者決定。");
        String token = board.token(s);
        String miroNote = "";
        int decisionsBefore = s.decisions.size();
        try {
            switch (choice) {
                case "merge" -> {
                    for (String id : p.stickyIds.subList(1, p.stickyIds.size())) if (token != null) editor.delete(token, s.boardId, id);
                    decide(s, "MERGE", p.stickyIds, "保留第一張", null, actor);
                }
                case "keep" -> decide(s, "KEEP", p.stickyIds, "保留", null, actor);
                case "skip" -> decide(s, "SKIP", p.stickyIds, "跳過", null, actor);
                case "delete" -> {
                    if (token != null) editor.delete(token, s.boardId, p.stickyIds.get(0));
                    decide(s, "DELETE", p.stickyIds, "刪除", p.text, actor);
                }
                case "park" -> {
                    BoardSnapshot snap = snapQuiet(s);
                    String frame = snap == null ? null : snap.parkingFrameId();
                    if (frame != null && token != null) editor.moveToFrame(token, s.boardId, p.stickyIds.get(0), frame);
                    else miroNote = "（白板上沒有標題含「停車場」的 frame，請手動移過去）";
                    decide(s, "PARK", p.stickyIds, "移到停車場", null, actor);
                }
                case "recolor" -> {
                    if (token != null) editor.recolor(token, s.boardId, p.stickyIds.get(0), "orange");
                    decide(s, "RECOLOR", p.stickyIds, "orange", null, actor);
                }
                case "hotspot" -> {
                    if (token != null) editor.recolor(token, s.boardId, p.stickyIds.get(0), "pink");
                    decide(s, "TO_HOTSPOT", p.stickyIds, "pink", null, actor);
                }
                case "external" -> {
                    if (token != null) editor.recolor(token, s.boardId, p.stickyIds.get(0), "light_yellow");
                    decide(s, "RECOLOR", p.stickyIds, "light_yellow", null, actor);
                }
                case "fixed" -> decide(s, "REWORDED", p.stickyIds, "作者改寫", null, actor);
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
        if (p.privateTo != null) {
            // kept in the log for the study, but the export does not say who or why
            for (Decision d : s.decisions.subList(decisionsBefore, s.decisions.size())) {
                d.privately = true;
                d.reason = null;
            }
            store.log(s.id, actor, "private_answer", Map.of("proposal", p.id, "label", p.label, "choice", choice));
        }
        store.save(s);
        boolean batchDone = s.proposals.stream().noneMatch(x -> x.batch == p.batch && x.batch > 0 && !x.resolved && "posted".equals(x.messageId));
        if (p.batch > 0 && batchDone && ("MERGE".equals(p.kind) || "LABEL".equals(p.kind))) postNextBatch(s, snapQuiet(s));
        return new ButtonResult(null, "→ " + actorName + "：" + choiceLabel(choice) + miroNote, false, null);
    }

    // =====================================================================
    // background: brainstorm polling and owner reminders
    // =====================================================================

    @Scheduled(fixedDelay = 20_000, initialDelay = 30_000)
    public void pollBrainstorming() {
        for (Session s : store.active()) {
            if (s.step != Step.BP_BRAINSTORM && s.step != Step.PM_EVENTS) continue;
            if (!StormTemplate.of(s).readsBoard) continue;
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
            case "fixed" -> "改好了";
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

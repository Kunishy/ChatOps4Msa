package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.function.Function;

/**
 * Undo for every action. Before an action runs, the session is copied; when the action changed the session, the
 * board, a version or the thread lock, an undo record keeps the copy and the board changes (newest last, at most 50).
 */
public class SessionUndo {

    private static final int KEPT = 50;

    private final StormKit kit;
    private final MiroEditor editor;

    SessionUndo(StormKit kit, MiroEditor editor) {
        this.kit = kit;
        this.editor = editor;
    }

    /** Runs one action on the newest copy of the session and records how to undo it. */
    <T> T undoable(Session s, String actor, String label, Function<Session, T> action) {
        Session live = kit.fresh(s);
        if (MiroEditor.active()) return action.apply(live);
        String before = stateJson(live);
        MiroEditor.Tracker tracker = MiroEditor.begin();
        try {
            T result = action.apply(live);
            boolean changed = !before.equals(stateJson(live));
            if (changed || !tracker.ops.isEmpty() || !tracker.versions.isEmpty() || tracker.threadLocked) {
                UndoRecord r = new UndoRecord();
                r.id = StormKit.shortId(8);
                r.label = label;
                r.by = actor;
                r.at = System.currentTimeMillis();
                r.sessionBefore = before;
                r.miroOps = new ArrayList<>(tracker.ops);
                r.versionsCreated = new ArrayList<>(tracker.versions);
                r.threadLocked = tracker.threadLocked;
                live.undo.add(r);
                while (live.undo.size() > KEPT) live.undo.remove(0);
                kit.store.save(live);
            }
            return result;
        } finally {
            MiroEditor.end();
        }
    }

    /** Reverts the newest action: the board first (newest change first), then the session. */
    String undo(Session s, String actor) {
        Session live = kit.fresh(s);
        if (live.undo.isEmpty()) return "沒有可以還原的動作。（開場本身不能還原，不要的場次直接 /storming close。）";
        UndoRecord r = live.undo.get(live.undo.size() - 1);
        if (!live.isFacilitator(actor) && !actor.equals(r.by)) return "只有主持人或做這個動作的人可以還原「" + r.label + "」。";

        List<String> problems = new ArrayList<>();
        Map<String, String> remap = new LinkedHashMap<>();
        if (!r.miroOps.isEmpty()) {
            String token = kit.token(live);
            if (token == null) problems.add("主持人沒有連線 Miro，白板上的變更沒有還原");
            else remap = editor.revert(token, live.boardId, r.miroOps, problems);
        }
        r.versionsCreated.forEach(kit.store::deleteVersion);
        if (r.threadLocked) kit.msg.unlock(live);

        List<UndoRecord> remaining = new ArrayList<>(live.undo.subList(0, live.undo.size() - 1));
        for (UndoRecord older : remaining) remapRecord(older, remap);
        Step stepBefore = live.step;
        Session restored;
        try {
            restored = restore(live, remapText(r.sessionBefore, remap), remaining);
        } catch (Exception e) {
            return "還原失敗：" + e.getMessage();
        }
        kit.store.save(restored);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("record", r.id);
        detail.put("label", r.label);
        detail.put("problems", problems);
        kit.store.log(restored.id, actor, "undo", detail);

        StringBuilder sb = new StringBuilder("↩ 已還原：" + r.label + "（<@" + actor + ">）");
        if (restored.step != stepBefore) sb.append("\n現在回到「").append(restored.step.label).append("」。");
        if (!remap.isEmpty()) sb.append("\n被刪掉的便利貼已經重新建立（Miro 會給新的 id）。");
        if (!problems.isEmpty()) sb.append("\n白板有部分沒有還原成功，請手動處理：").append(String.join("；", problems));
        kit.msg.post(restored, sb.toString());
        return "已還原「" + r.label + "」。";
    }

    String history(Session s) {
        Session live = kit.fresh(s);
        if (live.undo.isEmpty()) return "目前沒有可以還原的動作。";
        StringBuilder sb = new StringBuilder("可以還原的動作（最新的在最上面；/storming undo 每次還原最上面那一個）：");
        SimpleDateFormat time = new SimpleDateFormat("HH:mm");
        int n = 1;
        for (int i = live.undo.size() - 1; i >= 0 && n <= 15; i--, n++) {
            UndoRecord r = live.undo.get(i);
            sb.append("\n").append(n).append(". ").append(r.label).append(" — ").append(r.by == null ? "不具名" : "<@" + r.by + ">").append(" ")
                    .append(time.format(new Date(r.at)));
        }
        return sb.toString();
    }

    /**
     * Session state without the undo stack, the polling counters and the segments offered at the start (made in
     * the background, maybe after an action that is undone later), which undo keeps as they are.
     */
    private String stateJson(Session s) {
        ObjectNode node = kit.store.mapper().valueToTree(s);
        node.remove("undo");
        node.remove("stickyFirstSeen");
        node.remove("lastSlowdownProposalAt");
        node.remove("sourcePlan");
        return node.toString();
    }

    private Session restore(Session current, String beforeJson, List<UndoRecord> remaining) throws Exception {
        ObjectMapper m = kit.store.mapper();
        ObjectNode node = (ObjectNode) m.readTree(beforeJson);
        ObjectNode now = m.valueToTree(current);
        node.set("undo", m.valueToTree(remaining));
        node.set("stickyFirstSeen", now.get("stickyFirstSeen"));
        node.set("lastSlowdownProposalAt", now.get("lastSlowdownProposalAt"));
        node.set("sourcePlan", now.get("sourcePlan"));
        return m.treeToValue(node, Session.class);
    }

    /** Stickies deleted and made again by an undo get new Miro ids: older records must use them. */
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
}

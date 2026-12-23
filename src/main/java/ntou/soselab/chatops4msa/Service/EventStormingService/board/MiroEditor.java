package ntou.soselab.chatops4msa.Service.EventStormingService.board;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.MiroUndoOp;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Supplier;

/**
 * Every change the bot makes to the Miro board goes through here. Each change records how to reverse it
 * into the undo record of the action that is running (a per-thread tracker), and {@link #revert} applies
 * those reversals newest first.
 */
@Component
public class MiroEditor {

    private static final ThreadLocal<Tracker> CURRENT = new ThreadLocal<>();

    /** What the running action changed outside the session object. */
    public static class Tracker {
        public final List<MiroUndoOp> ops = new ArrayList<>();
        public final List<String> versions = new ArrayList<>();
        public boolean threadLocked;
    }

    public static boolean active() {
        return CURRENT.get() != null;
    }

    public static Tracker begin() {
        Tracker t = new Tracker();
        CURRENT.set(t);
        return t;
    }

    public static void end() {
        CURRENT.remove();
    }

    public static void versionCreated(String versionId) {
        Tracker t = CURRENT.get();
        if (t != null) t.versions.add(versionId);
    }

    public static void threadLocked() {
        Tracker t = CURRENT.get();
        if (t != null) t.threadLocked = true;
    }

    private final MiroClient miro;

    public MiroEditor(MiroClient miro) {
        this.miro = miro;
    }

    /** One of many changes: the new item's id, or null when Miro refused it and the others should still go on. */
    public static String tried(Supplier<String> change) {
        try {
            return change.get();
        } catch (MiroClient.MiroApiException e) {
            return null;
        }
    }

    /** What the bot drew earlier, to be replaced: its frame and everything in it. */
    public record Drawn(String frameId, List<String> connectors, List<String> notes, List<String> items) {
    }

    /**
     * The frame to draw in. Drawn before and its frame is still there: that one, emptied (arrows before the shapes
     * they join, so undo can put them back) and resized. Otherwise a new one. Null when Miro made none.
     *
     * @param earlier null when this was never drawn
     * @param at      where a new frame goes: its center
     */
    public String frameFor(String token, String boardId, Map<String, BoardReader.Frame> frames, Drawn earlier, String title,
                           Supplier<double[]> at, double width, double height) {
        if (earlier == null || earlier.frameId() == null || !frames.containsKey(earlier.frameId())) {
            double[] center = at.get();
            return createFrame(token, boardId, title, center[0], center[1], width, height);
        }
        earlier.connectors().forEach(id -> deleteIfThere(() -> deleteConnector(token, boardId, id)));
        earlier.notes().forEach(id -> deleteIfThere(() -> delete(token, boardId, id)));
        earlier.items().forEach(id -> deleteIfThere(() -> deleteLabel(token, boardId, id)));
        resizeFrame(token, boardId, frames.get(earlier.frameId()), width, height);
        return earlier.frameId();
    }

    /** Someone may have deleted it by hand already. */
    public static void deleteIfThere(Runnable delete) {
        tried(() -> {
            delete.run();
            return null;
        });
    }

    public void delete(String token, String boardId, String stickyId) {
        JSONObject snapshot = miro.getSticky(token, boardId, stickyId);
        miro.deleteItem(token, boardId, stickyId);
        record("RESTORE", stickyId, snapshot.toString(), null, null, null);
    }

    public void recolor(String token, String boardId, String stickyId, String color) {
        JSONObject snapshot = miro.getSticky(token, boardId, stickyId);
        JSONObject style = snapshot.optJSONObject("style");
        String previous = style == null ? null : style.optString("fillColor", null);
        miro.updateSticky(token, boardId, stickyId, null, color);
        record("SET_COLOR", stickyId, null, previous, null, null);
    }

    public void moveToFrame(String token, String boardId, String stickyId, String frameId) {
        JSONObject snapshot = miro.getSticky(token, boardId, stickyId);
        miro.moveStickyToFrame(token, boardId, stickyId, frameId);
        record("REPLACE", stickyId, snapshot.toString(), null, null, null);
    }

    public String create(String token, String boardId, String content, String color) {
        String id = miro.createStickyNote(token, boardId, content, "square", color, null, null).optString("id", null);
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** A new frame; undo deletes it (after the stickies made in it, which are newer). */
    public String createFrame(String token, String boardId, String title, double x, double y, double width, double height) {
        String id = miro.createFrame(token, boardId, title, x, y, width, height);
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** A copy of a sticky's text and color inside a frame; x and y relative to the frame's top-left corner. */
    public String createInFrame(String token, String boardId, String frameId, String text, String color,
                                double x, double y, double width) {
        String content = text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String id = miro.createStickyInFrame(token, boardId, frameId, content, color, x, y, width);
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** A title ("title": text, first line bold) or a thin line ("divider"); x and y are its center. */
    public record Label(String kind, String text, double x, double y, double width, double height) {
    }

    /**
     * A phase title (text: first line bold) or the line between two phases (a thin dark rectangle), in the
     * frame when frameId is given; undo deletes it.
     */
    public String createLabel(String token, String boardId, String frameId, Label label) {
        String id;
        if ("divider".equals(label.kind())) {
            id = miro.createRectangle(token, boardId, frameId, "#1a1a1a", label.x(), label.y(), label.width(), label.height());
        } else {
            StringBuilder content = new StringBuilder();
            String[] lines = label.text().split("\n");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                content.append("<p>").append(i == 0 ? "<strong>" + line + "</strong>" : line).append("</p>");
            }
            id = miro.createText(token, boardId, frameId, content.toString(), label.x(), label.y(), label.width(), 36);
        }
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** A text (first line bold) in a frame, x and y relative to its top-left corner; undo deletes it. */
    public String createText(String token, String boardId, String frameId, String text, double x, double y, double width,
                             int fontSize, boolean boldFirstLine) {
        StringBuilder content = new StringBuilder();
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            content.append("<p>").append(i == 0 && boldFirstLine ? "<strong>" + line + "</strong>" : line).append("</p>");
        }
        String id = miro.createText(token, boardId, frameId, content.toString(), x, y, width, fontSize);
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** A white box with a grey border (a canvas cell) in a frame; undo deletes it. */
    public String createBox(String token, String boardId, String frameId, double x, double y, double width, double height) {
        String id = miro.createShape(token, boardId, frameId, "round_rectangle", "#ffffff", "#9e9e9e", x, y, width, height);
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** A shape with text in it (a flow diagram node), lines given as plain text; undo deletes it. */
    public String createNode(String token, String boardId, String frameId, String shape, String text, boolean boldFirstLine,
                             String fill, String border, int fontSize, double x, double y, double width, double height) {
        StringBuilder content = new StringBuilder();
        String[] lines = text == null ? new String[0] : text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
            content.append("<p>").append(i == 0 && boldFirstLine ? "<strong>" + line + "</strong>" : line).append("</p>");
        }
        String id = content.length() == 0
                ? miro.createShape(token, boardId, frameId, shape, fill, border, x, y, width, height)
                : miro.createShapeWithText(token, boardId, frameId, shape, content.toString(), fill, border, fontSize, x, y, width, height);
        if (id != null) record("DELETE", id, null, null, null, null);
        return id;
    }

    /** An arrow between two items; undo deletes it. */
    public String createConnector(String token, String boardId, String fromId, String toId, String fromSide, String toSide, String caption,
                                  int captionAt) {
        String id = miro.createConnector(token, boardId, fromId, toId, fromSide, toSide, caption, captionAt);
        if (id != null) record("DELETE_CONNECTOR", id, null, null, null, null);
        return id;
    }

    /**
     * Deletes an arrow the bot made earlier; undo draws it again (with a new id) between the same items, or
     * between their re-created copies. Delete arrows before the items they join.
     */
    public void deleteConnector(String token, String boardId, String connectorId) {
        JSONObject snapshot = miro.getConnector(token, boardId, connectorId);
        miro.deleteConnector(token, boardId, connectorId);
        record("RESTORE_CONNECTOR", connectorId, snapshot.toString(), null, null, null);
    }

    /** Deletes a text or shape the bot made earlier; undo puts it back (with a new id). */
    public void deleteLabel(String token, String boardId, String itemId) {
        JSONObject snapshot = miro.getItem(token, boardId, itemId);
        miro.deleteItem(token, boardId, itemId);
        record("RESTORE_ITEM", itemId, snapshot.toString(), null, null, null);
    }

    public void setPosition(String token, String boardId, String stickyId, double x, double y, double previousX, double previousY) {
        miro.updateStickyPosition(token, boardId, stickyId, x, y);
        record("SET_POSITION", stickyId, null, null, previousX, previousY);
    }

    /**
     * Grows or shrinks a frame while its top-left corner stays put, so the stickies in it do not move
     * (their positions are relative to that corner).
     */
    public void resizeFrame(String token, String boardId, BoardReader.Frame frame, double width, double height) {
        double left = frame.x() - frame.width() / 2, topY = frame.y() - frame.height() / 2;
        miro.updateFrame(token, boardId, frame.id(), left + width / 2, topY + height / 2, width, height);
        JSONObject before = new JSONObject().put("x", frame.x()).put("y", frame.y())
                .put("width", frame.width()).put("height", frame.height());
        record("SET_FRAME", frame.id(), before.toString(), null, null, null);
    }

    /**
     * Reverses ops newest first. Re-created stickies get new ids from Miro; the returned map (old id to
     * new id) is used to fix references in the session. Failures are collected, not thrown.
     */
    public Map<String, String> revert(String token, String boardId, List<MiroUndoOp> ops, List<String> problems) {
        Map<String, String> remap = new LinkedHashMap<>();
        for (int i = ops.size() - 1; i >= 0; i--) {
            MiroUndoOp o = ops.get(i);
            String id = remap.getOrDefault(o.stickyId, o.stickyId);
            try {
                switch (o.type) {
                    case "RESTORE" -> {
                        String created = miro.createStickyFromSnapshot(token, boardId, new JSONObject(o.snapshot));
                        if (created != null) remap.put(o.stickyId, created);
                    }
                    case "RESTORE_ITEM" -> {
                        String created = miro.createItemFromSnapshot(token, boardId, new JSONObject(o.snapshot));
                        if (created != null) remap.put(o.stickyId, created);
                    }
                    case "REPLACE" -> {
                        miro.deleteItem(token, boardId, id);
                        String created = miro.createStickyFromSnapshot(token, boardId, new JSONObject(o.snapshot));
                        if (created != null) remap.put(o.stickyId, created);
                    }
                    case "SET_COLOR" -> {
                        if (o.color != null) miro.updateSticky(token, boardId, id, null, o.color);
                    }
                    case "SET_POSITION" -> miro.updateStickyPosition(token, boardId, id, o.x, o.y);
                    case "SET_FRAME" -> {
                        JSONObject f = new JSONObject(o.snapshot);
                        miro.updateFrame(token, boardId, id, f.getDouble("x"), f.getDouble("y"), f.getDouble("width"), f.getDouble("height"));
                    }
                    case "DELETE" -> miro.deleteItem(token, boardId, id);
                    case "DELETE_CONNECTOR" -> miro.deleteConnector(token, boardId, id);
                    case "RESTORE_CONNECTOR" -> {
                        String created = miro.createConnectorFromSnapshot(token, boardId, new JSONObject(o.snapshot), remap);
                        if (created != null) remap.put(o.stickyId, created);
                    }
                    default -> problems.add("unknown undo op " + o.type);
                }
            } catch (MiroClient.MiroApiException e) {
                if (!(("DELETE".equals(o.type) || "DELETE_CONNECTOR".equals(o.type)) && e.getStatus() == 404)) problems.add(o.type + " " + o.stickyId + "：" + e.toUserMessage());
            }
        }
        return remap;
    }

    private static void record(String type, String stickyId, String snapshot, String color, Double x, Double y) {
        Tracker t = CURRENT.get();
        if (t == null) return;
        MiroUndoOp o = new MiroUndoOp();
        o.type = type;
        o.stickyId = stickyId;
        o.snapshot = snapshot;
        o.color = color;
        o.x = x;
        o.y = y;
        t.ops.add(o);
    }
}

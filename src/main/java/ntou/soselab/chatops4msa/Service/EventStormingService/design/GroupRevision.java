package ntou.soselab.chatops4msa.Service.EventStormingService.design;

import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Group;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * An Aggregate candidate redone by the AI after someone wrote what to change: what the AI is shown (every event
 * on the board as e1.., with the group it sits in) and what it answered, checked. No Discord, no Miro.
 */
public final class GroupRevision {

    static final int MAX_NAME = 12, MAX_REASON = 80, MAX_EVENTS = 8;

    private GroupRevision() {
    }

    /** aliasOf: sticky id → e1..; idOf the other way. */
    public record Input(Map<String, String> aliasOf, Map<String, String> idOf, String eventsJson, String groupJson) {
    }

    /** The new version: name, event ids (sticky ids), reason; fixes are what the check changed. */
    public record Revised(String name, List<String> ids, String reason, List<String> fixes) {
    }

    /** Groups still in play: waiting for a decision or accepted (not rejected, not replaced by a newer version). */
    public static boolean live(Group g) {
        return "PROPOSED".equals(g.status) || AggregateCanvases.accepted(g);
    }

    public static Input input(List<Sticky> events, List<Group> groups, Group g) {
        List<Sticky> sorted = StormRules.byX(events);
        Map<String, String> aliasOf = new LinkedHashMap<>(), idOf = new LinkedHashMap<>();
        for (int i = 0; i < sorted.size(); i++) {
            aliasOf.put(sorted.get(i).id, "e" + (i + 1));
            idOf.put("e" + (i + 1), sorted.get(i).id);
        }
        Map<String, String> groupOf = new HashMap<>();
        for (Group o : groups) if (live(o)) o.stickyIds.forEach(id -> groupOf.putIfAbsent(id, o.name));
        g.stickyIds.forEach(id -> groupOf.put(id, g.name));
        JSONArray arr = new JSONArray();
        for (Sticky e : sorted) {
            JSONObject o = new JSONObject().put("id", aliasOf.get(e.id)).put("text", oneLine(e.text));
            if (groupOf.containsKey(e.id)) o.put("group", groupOf.get(e.id));
            arr.put(o);
        }
        JSONArray mine = new JSONArray();
        g.stickyIds.stream().filter(aliasOf::containsKey).forEach(id -> mine.put(aliasOf.get(id)));
        JSONObject group = new JSONObject().put("name", g.name).put("events", mine).put("reason", g.reason == null ? "" : g.reason);
        return new Input(aliasOf, idOf, arr.toString(), group.toString());
    }

    /** The AI's answer, checked: events it knows, each once, at least one; a name and a reason. Null when unusable. */
    public static Revised read(JSONObject out, Input in) {
        if (out == null) return null;
        List<String> fixes = new ArrayList<>();
        String name = oneLine(out.optString("name"));
        if (name.isEmpty()) return null;
        if (name.length() > MAX_NAME) {
            fixes.add("name cut to " + MAX_NAME);
            name = name.substring(0, MAX_NAME);
        }
        String reason = oneLine(out.optString("reason"));
        if (reason.isEmpty()) return null;
        if (reason.length() > MAX_REASON) reason = reason.substring(0, MAX_REASON) + "…";
        JSONArray arr = out.optJSONArray("events");
        if (arr == null) return null;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String alias = arr.optString(i).trim();
            String id = in.idOf().get(alias);
            if (id == null) fixes.add(alias + ": not an event");
            else if (ids.contains(id)) fixes.add(alias + ": twice");
            else ids.add(id);
        }
        if (ids.isEmpty()) return null;
        if (ids.size() > MAX_EVENTS) fixes.add(ids.size() + " events, more than " + MAX_EVENTS);
        return new Revised(name, ids, reason, fixes);
    }

    /** For the call log: what came back, or null when unusable. */
    public static String check(JSONObject out, Input in) {
        Revised r = read(out, in);
        return r == null ? null : "「" + r.name() + "」 " + r.ids().size() + " events" + (r.fixes().isEmpty() ? "" : ", fixed: " + String.join("; ", r.fixes()));
    }

    /**
     * What changed, for people to see before deciding: events added (and the group they come from) and taken out.
     * Empty when only the name or the reason changed.
     */
    public static String changes(Revised r, Group g, List<Group> groups, Map<String, String> textOf) {
        Map<String, String> groupOf = new HashMap<>();
        for (Group o : groups) if (o != g && live(o)) o.stickyIds.forEach(id -> groupOf.putIfAbsent(id, o.name));
        List<String> added = new ArrayList<>(), removed = new ArrayList<>();
        for (String id : r.ids())
            if (!g.stickyIds.contains(id))
                added.add("「" + textOf.getOrDefault(id, id) + "」" + (groupOf.containsKey(id) ? "（從「" + groupOf.get(id) + "」移過來）" : ""));
        for (String id : g.stickyIds) if (!r.ids().contains(id)) removed.add("「" + textOf.getOrDefault(id, id) + "」");
        List<String> parts = new ArrayList<>();
        if (!r.name().equals(g.name)) parts.add("改名：「" + g.name + "」→「" + r.name() + "」");
        if (!added.isEmpty()) parts.add("加入：" + String.join("、", added));
        if (!removed.isEmpty()) parts.add("拿出：" + String.join("、", removed));
        return String.join("；", parts);
    }

    /**
     * Accepting a version that took events from other groups moves them: they leave those groups. A group left
     * with no events is dropped (REVISED). Returns what was moved, for the message.
     */
    public static List<String> moveOut(Group accepted, List<Group> groups) {
        List<String> notes = new ArrayList<>();
        for (Group o : groups) {
            if (o == accepted || !live(o)) continue;
            List<String> taken = o.stickyIds.stream().filter(accepted.stickyIds::contains).toList();
            if (taken.isEmpty()) continue;
            o.stickyIds.removeAll(taken);
            if (o.stickyIds.isEmpty()) {
                o.status = "REVISED";
                notes.add("「" + o.name + "」的事件都移過來了，這一群拿掉");
            } else notes.add("「" + o.name + "」移出 " + taken.size() + " 張");
        }
        return notes;
    }

    static String oneLine(String s) {
        return s == null ? "" : s.replace("\n", " ").trim();
    }
}

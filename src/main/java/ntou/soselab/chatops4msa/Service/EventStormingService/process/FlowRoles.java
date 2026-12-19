package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import java.util.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Who does each step: the lanes. The facilitator writes the roles ([填參與角色] or /storming uml roles:) or only
 * how many there are; the LLM puts every step a person does in one role and this checks it: only the roles
 * written, each step in one role, a step left out goes with the step before it.
 */
public final class FlowRoles {

    private FlowRoles() {
    }

    /**
     * The steps a person does (written on the board or not yet): these are put in the roles the LLM makes up.
     * Steps a policy runs or an external system does keep their own lanes.
     */
    static List<String> assignable(FlowWall.Wall w) {
        List<String> ids = new ArrayList<>();
        int n = 0;
        for (FlowWall.Step st : w.steps()) {
            n++;
            String kind = FlowWall.laneKind(st);
            if ("ACTOR".equals(kind) || "NONE".equals(kind)) ids.add("e" + n);
        }
        return ids;
    }

    /** The ids of {@link #assignable} for the LLM. */
    public static String llmAssign(FlowWall.Wall w) {
        return new JSONArray(assignable(w)).toString();
    }

    /**
     * Roles (lanes) the LLM put the steps in: step id → role name. asked: the number of roles; names: the roles
     * that got at least one step, in the facilitator's order when the facilitator named them, else the LLM's.
     */
    public record Roles(int asked, Map<String, String> roleOf, List<String> names, List<String> fixes) {
    }

    /** Most roles the facilitator may give, by number or by name (lanes have to fit on the board). */
    static final int MAX_ROLES = 10;

    /**
     * What the facilitator wrote for who takes part (/storming uml roles:, or the [填參與角色] form): role names, or
     * only how many there are. count and names both null: back to the lanes written on the board.
     */
    public record RoleInput(Integer count, List<String> names, String error) {
    }

    /** "HR、候選人、面試官" (commas, 頓號 or new lines), "3", or blank / "0" for the board's own lanes. */
    public static RoleInput parseRoles(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty() || t.equals("0")) return new RoleInput(null, null, null);
        if (t.matches("\\d+")) {
            int n = t.length() > 3 ? Integer.MAX_VALUE : Integer.parseInt(t);
            return n <= MAX_ROLES ? new RoleInput(n, null, null)
                    : new RoleInput(null, null, "人數要在 1 到 " + MAX_ROLES + " 之間（0 改回照白板寫的）。");
        }
        List<String> names = new ArrayList<>();
        for (String part : t.split("[,，、;；/／\\r\\n]+")) {
            String name = part.trim().replaceFirst("^([-*•・]|\\d+[.、)）])\\s*", "").trim();
            if (name.isEmpty()) continue;
            if (name.length() > 12) return new RoleInput(null, null, "角色名稱要在 12 個字以內：「" + StormKit.truncate(name, 20) + "」。");
            if (names.stream().noneMatch(x -> sameName(x, name))) names.add(name);
        }
        if (names.isEmpty()) return new RoleInput(null, null, null);
        if (names.size() > MAX_ROLES) return new RoleInput(null, null, "最多 " + MAX_ROLES + " 個角色，你寫了 " + names.size() + " 個。");
        return new RoleInput(null, names, null);
    }

    /** Ignoring case and spaces: 「HR 專員」 and 「hr專員」 are one name. */
    static boolean sameName(String a, String b) {
        return a.replaceAll("\\s+", "").equalsIgnoreCase(b.replaceAll("\\s+", ""));
    }

    /** The facilitator's role a name the LLM wrote stands for: the same name, else the only one inside it or around it. */
    static String givenRole(List<String> given, String name) {
        for (String g : given) if (sameName(g, name)) return g;
        String bare = name.replaceAll("\\s+", "");
        List<String> near = given.stream().filter(g -> {
            String x = g.replaceAll("\\s+", "");
            return bare.contains(x) || x.contains(bare);
        }).toList();
        return near.size() == 1 ? near.get(0) : null;
    }

    /** What goes in the [填參與角色] form at first: what the facilitator gave before, else the people on the board. */
    public static String rolesPrefill(Session s, FlowChart c) {
        if (s.flowRoleNames != null && !s.flowRoleNames.isEmpty()) return String.join("、", s.flowRoleNames);
        if (s.flowRoles != null) return String.valueOf(s.flowRoles);
        if (c == null) return "";
        return String.join("、", c.lanes.stream().filter(l -> "ACTOR".equals(l.kind)).map(l -> l.name).toList());
    }

    /**
     * Checks the LLM's roles: named, each step in one role only. A step it left out goes with the step before it
     * (most likely the same person carries on). Null when nothing usable came back, or when it made more than n
     * roles: putting a role's steps into another one would give them to the wrong people.
     */
    public static Roles roles(FlowWall.Wall w, JSONObject out, int n) {
        return roles(w, out, n, null);
    }

    /**
     * given: the role names the facilitator wrote. Then only those are lanes: a role the LLM named otherwise is
     * dropped (its steps go with the step before them), and a given role may end up with no steps.
     */
    public static Roles roles(FlowWall.Wall w, JSONObject out, int n, List<String> given) {
        JSONArray rs = out == null ? null : out.optJSONArray("roles");
        if (rs == null || rs.isEmpty()) return null;
        List<String> assignable = assignable(w);
        Set<String> wanted = new HashSet<>(assignable);
        Map<String, String> roleOf = new LinkedHashMap<>();
        List<String> names = new ArrayList<>();
        List<String> fixes = new ArrayList<>();
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            String written = r == null ? "" : FlowWall.oneLine(r.optString("name"), 12);
            String name = given == null || written.isBlank() ? written : givenRole(given, written);
            if (name == null) {
                fixes.add(written + ": not one of the given roles");
                continue;
            }
            if (name.isBlank() || given == null && (name.equals(FlowWall.SYSTEM_LANE) || name.equals(FlowWall.NO_LANE))) {
                fixes.add("role " + (i + 1) + ": no usable name");
                continue;
            }
            List<String> mine = new ArrayList<>();
            JSONArray steps = r.optJSONArray("steps");
            if (steps != null) for (int k = 0; k < steps.length(); k++) {
                String id = steps.optString(k).trim();
                if (!wanted.contains(id)) fixes.add(name + ": " + id + " is not a step to assign");
                else if (roleOf.containsKey(id) || mine.contains(id)) fixes.add(id + ": in two roles, kept " + roleOf.getOrDefault(id, name));
                else mine.add(id);
            }
            if (mine.isEmpty()) {
                fixes.add(name + ": no steps, left out");
                continue;
            }
            String role = names.stream().filter(x -> x.equalsIgnoreCase(name)).findFirst().orElse(null);
            if (role == null) {
                if (names.size() >= n) return null;
                names.add(name);
                role = name;
            }
            for (String id : mine) roleOf.put(id, role);
        }
        if (roleOf.isEmpty()) return null;
        String first = assignable.stream().filter(roleOf::containsKey).map(roleOf::get).findFirst().orElseThrow();
        String last = null;
        for (String id : assignable) {
            if (roleOf.containsKey(id)) {
                last = roleOf.get(id);
                continue;
            }
            String to = last != null ? last : first;
            fixes.add(id + ": left out, put with " + to);
            roleOf.put(id, to);
        }
        names.removeIf(name -> !roleOf.containsValue(name));
        if (given != null) return new Roles(n, roleOf, given.stream().filter(roleOf::containsValue).toList(), fixes);
        return new Roles(n, roleOf, names, fixes);
    }

    /** For the call log: what was fixed in the roles, or null when there is nothing usable in them. */
    public static String checkRoles(FlowWall.Wall w, JSONObject out, int n) {
        return checkRoles(w, out, n, null);
    }

    public static String checkRoles(FlowWall.Wall w, JSONObject out, int n, List<String> given) {
        Roles r = roles(w, out, n, given);
        return r == null ? null : r.names().size() + " roles for " + r.roleOf().size() + " steps"
                + (r.fixes().isEmpty() ? "" : ", fixed: " + String.join("; ", r.fixes()));
    }
}

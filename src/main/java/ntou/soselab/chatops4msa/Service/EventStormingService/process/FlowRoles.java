package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import java.util.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Who does each step: the lanes. The facilitator writes the roles ([填參與角色] or /storming uml roles:) or only
 * how many there are; without either, the people stickies on the board are the roles. The LLM puts every step a
 * person does in one role and this checks it: only the roles given, each step in one role, a step left out goes
 * with the step before it.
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
        for (FlowWall.Step st : w.steps())
            if (List.of("ACTOR", "NONE").contains(FlowWall.laneKind(st))) ids.add(st.id());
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

    /**
     * Nobody wrote who takes part: the people stickies (yellow) on the board are the roles, and the LLM gives them
     * the steps nobody wrote a person for. People in the wall's frame first, else every person on the board (as
     * put up in 人員與外部系統); the most used first, at most {@link #MAX_ROLES}. Null when there are none, or when
     * every step a person does already has someone (then the board's lanes are drawn as they are).
     */
    public static List<String> boardRoles(List<Sticky> board, FlowWall.Wall w) {
        if (w.steps().stream().noneMatch(st -> "NONE".equals(FlowWall.laneKind(st)))) return null;
        List<Sticky> people = w.people().isEmpty() ? FlowWall.people(board) : w.people();
        Map<String, Integer> count = new LinkedHashMap<>();
        for (Sticky p : people) {
            String name = Texts.oneLine(p.text);
            String same = count.keySet().stream().filter(x -> sameName(x, name)).findFirst().orElse(name);
            count.merge(same, 1, Integer::sum);
        }
        if (count.isEmpty()) return null;
        List<String> names = new ArrayList<>(count.keySet());
        names.sort((a, b) -> count.get(b) - count.get(a));   // stable: ties keep board order
        return new ArrayList<>(names.subList(0, Math.min(MAX_ROLES, names.size())));
    }

    /** Steps whose person is written on the board and is one of the roles: step id → that role. */
    static Map<String, String> written(FlowWall.Wall w, List<String> given) {
        Map<String, String> out = new LinkedHashMap<>();
        for (FlowWall.Step st : w.steps()) {
            if (!"ACTOR".equals(FlowWall.laneKind(st))) continue;
            String role = givenRole(given, Texts.oneLine(st.actor().text));
            if (role != null) out.put(st.id(), role);
        }
        return out;
    }

    /** With roles from the board, the LLM only gives out the steps nobody wrote one of those people for. */
    public static String llmAssignUnwritten(FlowWall.Wall w, List<String> given) {
        return new JSONArray(unwritten(w, given)).toString();
    }

    static List<String> unwritten(FlowWall.Wall w, List<String> given) {
        Map<String, String> board = written(w, given);
        return assignable(w).stream().filter(id -> !board.containsKey(id)).toList();
    }

    /**
     * Steps nobody wrote a person for whose words say who it is: the event starts with the person (「面試官填完 Excel」),
     * or someone started what is now finished (「背景調查已啟動」, 「背景調查已完成」).
     */
    private static Map<String, String> saidByWords(FlowWall.Wall w, Map<String, String> board, List<String> given) {
        Map<String, String> whoStarted = new HashMap<>(), out = new HashMap<>();
        for (FlowWall.Step st : w.steps()) if (board.containsKey(st.id())) whoStarted.putIfAbsent(about(st), board.get(st.id()));
        for (FlowWall.Step st : w.steps()) {
            if (board.containsKey(st.id())) continue;
            String text = Texts.oneLine(st.event().text).replace(" ", "");
            Optional<String> named = given.stream().filter(x -> text.startsWith(x.replace(" ", "")) && !text.startsWith(x.replace(" ", "") + "系統")).findFirst();
            String role = named.orElse(whoStarted.get(about(st)));
            if (role != null) out.put(st.id(), role);
        }
        return out;
    }

    private static String about(FlowWall.Step st) {
        return Texts.oneLine(st.event().text).replaceAll("已?(啟動|開始|完成|結束)了?$", "");
    }

    /**
     * Roles from the people on the board: a step keeps the person written for it, the LLM's answer gives out the
     * others, and one it left out goes with the step before it. Null when nothing usable came back.
     */
    public static Roles fromBoard(FlowWall.Wall w, JSONObject out, List<String> given) {
        JSONArray rs = out == null ? null : out.optJSONArray("roles");
        if (rs == null || rs.isEmpty()) return null;
        Map<String, String> board = written(w, given);
        Set<String> wanted = new HashSet<>(unwritten(w, given));
        Map<String, String> drafted = new HashMap<>();
        List<String> fixes = new ArrayList<>();
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            String written = r == null ? "" : Texts.oneLine(r.optString("name"), 12);
            String name = written.isBlank() ? null : givenRole(given, written);
            if (name == null) {
                fixes.add((written.isBlank() ? "role " + (i + 1) : written) + ": not one of the people on the board");
                continue;
            }
            JSONArray steps = r.optJSONArray("steps");
            if (steps != null) for (int k = 0; k < steps.length(); k++) {
                String id = steps.optString(k).trim();
                if (board.containsKey(id)) fixes.add(id + ": kept " + board.get(id) + " as written on the board");
                else if (!wanted.contains(id)) fixes.add(name + ": " + id + " is not a step to assign");
                else if (drafted.containsKey(id)) fixes.add(id + ": in two roles, kept " + drafted.get(id));
                else drafted.put(id, name);
            }
        }
        if (drafted.isEmpty()) return null;
        Map<String, String> roleOf = new LinkedHashMap<>();
        List<String> assignable = assignable(w);
        String first = assignable.stream().map(id -> board.getOrDefault(id, drafted.get(id))).filter(Objects::nonNull).findFirst().orElseThrow();
        Map<String, String> clear = saidByWords(w, board, given);
        String last = null;
        for (String id : assignable) {
            String role = board.containsKey(id) ? board.get(id) : clear.getOrDefault(id, drafted.get(id));
            if (role == null) {
                role = last != null ? last : first;
                fixes.add(id + ": left out, put with " + role);
            }
            roleOf.put(id, role);
            last = role;
        }
        return new Roles(given.size(), roleOf, given.stream().filter(roleOf::containsValue).toList(), fixes);
    }

    /** For the call log, with roles from the board. */
    public static String checkBoard(FlowWall.Wall w, JSONObject out, List<String> given) {
        Roles r = fromBoard(w, out, given);
        return r == null ? null : unwritten(w, given).size() + " steps given out, " + r.names().size() + " roles"
                + (r.fixes().isEmpty() ? "" : ", fixed: " + String.join("; ", r.fixes()));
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
            String written = r == null ? "" : Texts.oneLine(r.optString("name"), 12);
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

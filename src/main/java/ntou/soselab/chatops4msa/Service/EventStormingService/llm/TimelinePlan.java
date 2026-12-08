package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * A proposed Big Picture timeline: phases left to right, each a list of columns (stickies in one column
 * happen at the same point: same meaning or parallel), orange stickies that are not events (off), other
 * stickies attached to the event they talk about, events whose place is unsure, and non-orange stickies
 * put on the timeline because they read like events (wrongColor).
 * Built by {@link Draft} in two LLM steps: every sticky to a phase, then the order inside each phase.
 */
public record TimelinePlan(List<Phase> phases, List<Note> off, Map<String, String> attach, List<Note> unsure,
                           List<String> wrongColor, List<String> problems) {

    /** scope: the model's one line on where the phase starts and ends (「從…到…」); empty in plans stored without it. */
    public record Phase(String name, List<List<String>> columns, String scope) {
        public Phase(String name, List<List<String>> columns) {
            this(name, columns, "");
        }
    }

    public record Note(String id, String reason) {
    }

    public List<String> eventIdsInOrder() {
        List<String> ids = new ArrayList<>();
        for (Phase p : phases) for (List<String> c : p.columns) ids.addAll(c);
        return ids;
    }

    public int eventCount() {
        return eventIdsInOrder().size();
    }

    /**
     * The plan while it is being built. Stickies go to the LLM under short aliases (e1 for orange, o1 for the
     * rest); unknown or repeated aliases are dropped and recorded as problems, so every event ends up once.
     */
    public static final class Draft {
        private final Map<String, Sticky> byAlias = new LinkedHashMap<>();
        private final Map<String, String> aliasOf = new HashMap<>();
        private final List<Sticky> events;
        private final List<String> phaseNames = new ArrayList<>();
        private final List<String> phaseScopes = new ArrayList<>();
        private final Map<String, Integer> phaseOf = new LinkedHashMap<>();
        private final List<Note> off = new ArrayList<>();
        private final Map<String, String> attach = new LinkedHashMap<>();
        private final List<String> wrongColor = new ArrayList<>();
        private final List<Note> unsure = new ArrayList<>();
        private final List<String> problems = new ArrayList<>();
        private final List<List<List<String>>> columns = new ArrayList<>();
        private int assignedByLlm;

        /** events: orange stickies in board order (e1, e2, ...); others: the rest (o1, o2, ...). */
        public Draft(List<Sticky> events, List<Sticky> others) {
            this.events = events;
            for (Sticky e : events) alias("e" + (byAlias.size() + 1), e);
            int n = 1;
            for (Sticky o : others) alias("o" + n++, o);
        }

        private void alias(String alias, Sticky s) {
            byAlias.put(alias, s);
            aliasOf.put(s.id, alias);
        }

        /** "e1 文字" lines for the events, then for the others with their color. */
        public String eventLines() {
            StringBuilder sb = new StringBuilder();
            byAlias.forEach((a, s) -> {
                if (a.startsWith("e")) sb.append(a).append(' ').append(oneLine(s.text)).append('\n');
            });
            return sb.toString().trim();
        }

        public String otherLines() {
            StringBuilder sb = new StringBuilder();
            byAlias.forEach((a, s) -> {
                if (a.startsWith("o")) sb.append(a).append(" (").append(s.color).append(") ").append(oneLine(s.text)).append('\n');
            });
            return sb.length() == 0 ? "（沒有）" : sb.toString().trim();
        }

        /**
         * Step 1: phases, and for every sticky its phase, off, or the event it talks about. Events the LLM did
         * not answer go to the phase of the nearest answered event on the board and are listed as unsure.
         * Returns false when there are no phases or fewer than half of the events were answered.
         */
        public boolean readPhases(JSONObject out) {
            JSONArray ps = out == null ? null : out.optJSONArray("phases");
            if (ps == null || ps.isEmpty()) return false;
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.optJSONObject(i);
                String name = p == null ? ps.optString(i, "") : p.optString("name", "");
                phaseNames.add(name.isBlank() ? "第 " + (i + 1) + " 段" : name.trim());
                phaseScopes.add(p == null ? "" : p.optString("scope", "").trim());
            }
            JSONArray es = out.optJSONArray("events");
            if (es != null) for (int i = 0; i < es.length(); i++) {
                JSONObject e = es.optJSONObject(i);
                if (e == null) continue;
                String alias = e.optString("id").trim();
                Sticky s = byAlias.get(alias);
                if (s == null || !alias.startsWith("e") || decided(s.id)) {
                    problems.add("event answer dropped " + alias);
                    continue;
                }
                String reason = e.optString("off", "").trim();
                if (!reason.isEmpty() && happened(s.text) && !aboutScope(reason)) {
                    // "…已…" is an event by the prompt's own rule; most often the model slipped one alias
                    problems.add("off refused for past-tense " + alias);
                    continue;
                }
                if (!reason.isEmpty()) off.add(new Note(s.id, reason));
                else if (validPhase(e.optInt("phase", 0))) phaseOf.put(s.id, e.optInt("phase") - 1);
                else problems.add("no phase " + alias);
            }
            JSONArray os = out.optJSONArray("others");
            if (os != null) for (int i = 0; i < os.length(); i++) {
                JSONObject o = os.optJSONObject(i);
                if (o == null) continue;
                String alias = o.optString("id").trim();
                Sticky s = byAlias.get(alias);
                if (s == null || !alias.startsWith("o") || decided(s.id)) continue;
                boolean hotspot = s.type == StickyType.HOTSPOT;
                if (!hotspot && validPhase(o.optInt("phase", 0))) {
                    phaseOf.put(s.id, o.optInt("phase") - 1);
                    wrongColor.add(s.id);
                    continue;
                }
                String to = o.optString("to", "").trim();
                Sticky target = byAlias.get(to);
                if (target != null && to.startsWith("e")) attach.put(s.id, target.id);
            }
            assignedByLlm = (int) events.stream().filter(e -> decided(e.id)).count();
            if (assignedByLlm * 2 < events.size()) return false;

            for (Sticky e : events) {
                if (decided(e.id)) continue;
                problems.add("missing " + aliasOf.get(e.id));
                Sticky nearest = null;
                for (Sticky other : events) {
                    if (!phaseOf.containsKey(other.id)) continue;
                    if (nearest == null || Math.hypot(other.x - e.x, other.y - e.y) < Math.hypot(nearest.x - e.x, nearest.y - e.y))
                        nearest = other;
                }
                if (nearest == null) continue;
                phaseOf.put(e.id, phaseOf.get(nearest.id));
                unsure.add(new Note(e.id, problems.contains("off refused for past-tense " + aliasOf.get(e.id))
                        ? "被判為不是事件，但寫法是已發生的事，所以還是排進時間軸，放在白板上離它最近的事件那一段"
                        : "分段時沒有回答到這張，先放進白板上離它最近的事件那一段"));
            }
            // an attached sticky must hang on an event that is on the timeline
            attach.entrySet().removeIf(a -> !phaseOf.containsKey(a.getValue()));
            return true;
        }

        /** "第 1 段 名稱（範圍）：" followed by "e6 文字" lines, events in board order; the input of step 2. */
        public String phaseLines() {
            StringBuilder sb = new StringBuilder();
            for (int p = 0; p < phaseNames.size(); p++) {
                List<String> lines = new ArrayList<>();
                for (Sticky s : stickiesIn(p)) lines.add(aliasOf.get(s.id) + " " + oneLine(s.text));
                if (lines.isEmpty()) continue;
                sb.append("第 ").append(p + 1).append(" 段 ").append(phaseNames.get(p))
                        .append(phaseScopes.get(p).isEmpty() ? "" : "（" + phaseScopes.get(p) + "）").append("：\n")
                        .append(String.join("\n", lines)).append("\n\n");
            }
            return sb.toString().trim();
        }

        /**
         * Step 2: columns inside each phase. Ids from another phase are ignored; stickies the answer left out
         * stay in their phase, after the ordered ones, in board order (or all of them, when out is null).
         */
        public void readOrder(JSONObject out) {
            columns.clear();
            for (int p = 0; p < phaseNames.size(); p++) columns.add(new ArrayList<>());
            Set<String> placed = new HashSet<>();
            JSONArray ps = out == null ? null : out.optJSONArray("phases");
            if (ps != null) for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.optJSONObject(i);
                if (p == null || !validPhase(p.optInt("phase", 0))) continue;
                int index = p.optInt("phase") - 1;
                JSONArray cs = p.optJSONArray("columns");
                if (cs != null) for (int k = 0; k < cs.length(); k++) {
                    JSONArray c = cs.optJSONArray(k);
                    if (c == null && !cs.optString(k, "").isBlank()) c = new JSONArray().put(cs.optString(k));
                    List<String> column = new ArrayList<>();
                    if (c != null) for (int j = 0; j < c.length(); j++) {
                        Sticky s = byAlias.get(c.optString(j).trim());
                        if (s != null && Objects.equals(phaseOf.get(s.id), index) && placed.add(s.id)) column.add(s.id);
                        else problems.add("order dropped " + c.optString(j) + " in phase " + (index + 1));
                    }
                    columns.get(index).addAll(splitIfCrowded(column));
                }
            }
            for (int p = 0; p < phaseNames.size(); p++) {
                List<List<String>> phaseColumns = columns.get(p);
                for (Sticky s : stickiesIn(p)) {
                    if (placed.contains(s.id)) continue;
                    // left out of the order: right after the event of this phase that is nearest on the board
                    // (people roughly wrote left to right), not at the end where branch events do not belong
                    int after = -1;
                    double best = Double.MAX_VALUE;
                    for (int c = 0; c < phaseColumns.size(); c++) for (String id : phaseColumns.get(c)) {
                        Sticky other = byAlias.get(aliasOf.get(id));
                        double d = other == null ? Double.MAX_VALUE : Math.hypot(other.x - s.x, other.y - s.y);
                        if (d < best) {
                            best = d;
                            after = c;
                        }
                    }
                    List<String> own = new ArrayList<>(List.of(s.id));
                    if (out == null || after < 0) phaseColumns.add(own);
                    else phaseColumns.add(after + 1, own);
                    placed.add(s.id);
                    if (out != null) {
                        problems.add("order missing " + aliasOf.get(s.id));
                        if (unsure.stream().noneMatch(n -> n.id().equals(s.id)))
                            unsure.add(new Note(s.id, "排順序時沒有排到這張，先放在這一段裡、白板上離它最近的事件後面"));
                    }
                }
            }
            JSONArray us = out == null ? null : out.optJSONArray("unsure");
            if (us != null) for (int i = 0; i < us.length() && unsure.size() < 12; i++) {
                JSONObject u = us.optJSONObject(i);
                Sticky s = u == null ? null : byAlias.get(u.optString("id").trim());
                if (s == null || !phaseOf.containsKey(s.id) || unsure.stream().anyMatch(n -> n.id().equals(s.id))) continue;
                unsure.add(new Note(s.id, u.optString("reason", "").trim()));
            }
        }

        /**
         * A column is one point in time; more than three stickies there means the model stacked steps that
         * follow each other. Keep look-alike stickies together and give the rest their own column, in order.
         */
        private List<List<String>> splitIfCrowded(List<String> column) {
            if (column.size() <= MAX_COLUMN) return column.isEmpty() ? List.of() : List.of(column);
            List<List<String>> out = new ArrayList<>();
            for (String id : column) {
                List<String> home = null;
                for (List<String> c : out) {
                    if (c.size() < MAX_COLUMN && StormRules.bigramJaccard(text(c.get(0)), text(id)) >= LOOK_ALIKE) {
                        home = c;
                        break;
                    }
                }
                if (home == null) out.add(home = new ArrayList<>());
                home.add(id);
            }
            problems.add("split crowded column of " + column.size());
            return out;
        }

        private String text(String id) {
            Sticky s = byAlias.get(aliasOf.get(id));
            return s == null ? "" : s.text;
        }

        public TimelinePlan finish() {
            if (columns.isEmpty()) readOrder(null);
            List<Phase> phases = new ArrayList<>();
            for (int p = 0; p < phaseNames.size(); p++)
                if (!columns.get(p).isEmpty()) phases.add(new Phase(phaseNames.get(p), columns.get(p), phaseScopes.get(p)));
            return new TimelinePlan(phases, off, attach, unsure, wrongColor, problems);
        }

        public List<String> problems() {
            return problems;
        }

        private static final int MAX_COLUMN = 3;
        private static final double LOOK_ALIKE = 0.3;

        /** Written as something that already happened: 「…已…」 or ending in 「了」. */
        static boolean happened(String text) {
            String t = text == null ? "" : text.trim();
            return t.contains("已") || t.endsWith("了");
        }

        private static boolean aboutScope(String reason) {
            return reason.contains("範圍") || reason.contains("主軸");
        }

        private boolean decided(String id) {
            return phaseOf.containsKey(id) || off.stream().anyMatch(n -> n.id().equals(id)) || attach.containsKey(id);
        }

        private boolean validPhase(int oneBased) {
            return oneBased >= 1 && oneBased <= phaseNames.size();
        }

        private List<Sticky> stickiesIn(int phase) {
            List<Sticky> out = new ArrayList<>();
            for (Sticky s : byAlias.values()) if (Objects.equals(phaseOf.get(s.id), phase)) out.add(s);
            out.sort(Comparator.comparingDouble(s -> s.x));
            return out;
        }

        private static String oneLine(String text) {
            return text == null ? "" : text.replaceAll("\\s+", " ").trim();
        }
    }

    // ---------- stored with the proposal, so applying uses exactly what people saw ----------

    public String toJson() {
        JSONArray ps = new JSONArray();
        for (Phase p : phases) {
            JSONArray cs = new JSONArray();
            for (List<String> c : p.columns) cs.put(new JSONArray(c));
            ps.put(new JSONObject().put("name", p.name).put("scope", p.scope == null ? "" : p.scope).put("columns", cs));
        }
        return new JSONObject()
                .put("phases", ps)
                .put("off", notes(off))
                .put("attach", new JSONObject(attach))
                .put("unsure", notes(unsure))
                .put("wrongColor", new JSONArray(wrongColor))
                .toString();
    }

    public static TimelinePlan fromJson(String json) {
        JSONObject o = new JSONObject(json);
        List<Phase> phases = new ArrayList<>();
        JSONArray ps = o.getJSONArray("phases");
        for (int i = 0; i < ps.length(); i++) {
            JSONObject p = ps.getJSONObject(i);
            List<List<String>> columns = new ArrayList<>();
            JSONArray cs = p.getJSONArray("columns");
            for (int k = 0; k < cs.length(); k++) {
                List<String> c = new ArrayList<>();
                JSONArray arr = cs.getJSONArray(k);
                for (int j = 0; j < arr.length(); j++) c.add(arr.getString(j));
                columns.add(c);
            }
            phases.add(new Phase(p.getString("name"), columns, p.optString("scope", "")));
        }
        Map<String, String> attach = new LinkedHashMap<>();
        JSONObject a = o.optJSONObject("attach");
        if (a != null) for (String k : a.keySet()) attach.put(k, a.getString(k));
        List<String> wrongColor = new ArrayList<>();
        JSONArray wc = o.optJSONArray("wrongColor");
        if (wc != null) for (int i = 0; i < wc.length(); i++) wrongColor.add(wc.getString(i));
        return new TimelinePlan(phases, notes(o.optJSONArray("off")), attach, notes(o.optJSONArray("unsure")), wrongColor, List.of());
    }

    private static JSONArray notes(List<Note> notes) {
        JSONArray arr = new JSONArray();
        for (Note n : notes) arr.put(new JSONObject().put("id", n.id).put("reason", n.reason));
        return arr;
    }

    private static List<Note> notes(JSONArray arr) {
        List<Note> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject n = arr.getJSONObject(i);
            out.add(new Note(n.getString("id"), n.optString("reason", "")));
        }
        return out;
    }
}

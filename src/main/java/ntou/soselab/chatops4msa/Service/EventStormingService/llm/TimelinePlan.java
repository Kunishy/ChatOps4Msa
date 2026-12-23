package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;
import java.util.function.Function;

/**
 * A proposed Big Picture timeline: phases left to right, each a list of columns (stickies in one column
 * happen at the same point: same meaning or parallel), orange stickies that are not events (off), other
 * stickies attached to the event they talk about, events whose place is unsure, and non-orange stickies
 * put on the timeline because they read like events (wrongColor).
 * <p>
 * Each phase also says where it starts and ends (two main-line events; the end is the pivotal event the
 * timeline is cut after), who mainly does it, what it produces and why it is cut there. Events the model
 * could not place between two phases become questions for people (at most 5).
 * Built by {@link TimelineDraft} in two LLM steps: every sticky to a phase, then the order inside each phase.
 * People then only decide: answer the questions, drop a cut (merge two phases) or cut a phase again.
 */
public record TimelinePlan(List<Phase> phases, List<Note> off, Map<String, String> attach, List<Note> unsure,
                           List<String> wrongColor, List<String> problems, List<Question> questions,
                           List<String> fixes) {

    public TimelinePlan(List<Phase> phases, List<Note> off, Map<String, String> attach, List<Note> unsure,
                        List<String> wrongColor, List<String> problems) {
        this(phases, off, attach, unsure, wrongColor, problems, List.of(), List.of());
    }

    /** Fewer events than this: the phase may be merged with a neighbour; more than MAX: it may be cut again. */
    public static final int MIN_PHASE = 5, MAX_PHASE = 20, MAX_QUESTIONS = 5;

    /**
     * from/to: sticky ids of the first and the last main-line event (empty in plans stored without them);
     * scope: 「從「…」到「…」」 made from them (or the model's own line in older plans); owners: who mainly does
     * it; outcome: what it produces; cut: why the timeline is cut after this phase (empty for the last one).
     */
    public record Phase(String name, List<List<String>> columns, String scope, String from, String to,
                        String owners, String outcome, String cut) {
        public Phase(String name, List<List<String>> columns, String scope) {
            this(name, columns, scope, "", "", "", "", "");
        }

        public Phase(String name, List<List<String>> columns) {
            this(name, columns, "");
        }

        public int size() {
            int n = 0;
            for (List<String> c : columns) n += c.size();
            return n;
        }

        public boolean has(String id) {
            for (List<String> c : columns) if (c.contains(id)) return true;
            return false;
        }

        Phase withColumns(List<List<String>> columns) {
            return new Phase(name, columns, scope, from, to, owners, outcome, cut);
        }

        int columnOf(String id) {
            for (int i = 0; i < columns.size(); i++) if (columns.get(i).contains(id)) return i;
            return -1;
        }
    }

    public record Note(String id, String reason) {
    }

    /**
     * An event the model placed in phase (0-based) but that may belong to alt instead; answer is the phase
     * people picked, -1 until someone answers.
     */
    public record Question(String id, int phase, int alt, String why, int answer) {
        public boolean answered() {
            return answer >= 0;
        }
    }

    public List<String> eventIdsInOrder() {
        List<String> ids = new ArrayList<>();
        for (Phase p : phases) for (List<String> c : p.columns) ids.addAll(c);
        return ids;
    }

    public int eventCount() {
        return eventIdsInOrder().size();
    }

    /** The events the timeline is cut after: the end of every phase but the last. */
    public List<String> pivotal() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i + 1 < phases.size(); i++) if (!phases.get(i).to.isEmpty()) out.add(phases.get(i).to);
        return out;
    }

    public List<Question> openQuestions() {
        return questions.stream().filter(q -> !q.answered()).toList();
    }

    // ---------- what people decide ----------

    /**
     * Drops the cut after phase k (0-based): phases k and k+1 become one, from the start of k to the end of
     * k+1. Questions between the two are dropped; the rest follow their phases.
     */
    public TimelinePlan merge(int k, Function<String, String> textOf) {
        if (k < 0 || k + 1 >= phases.size()) return this;
        Phase a = phases.get(k), b = phases.get(k + 1);
        List<List<String>> columns = new ArrayList<>(a.columns);
        columns.addAll(b.columns);
        Phase merged = new Phase(a.name + "與" + b.name, columns, PhaseChecks.scope(a.from, b.to, textOf, ""), a.from, b.to,
                joinOwners(a.owners, b.owners), b.outcome, b.cut);
        List<Phase> out = new ArrayList<>(phases);
        out.set(k, merged);
        out.remove(k + 1);
        List<Question> qs = new ArrayList<>();
        for (Question q : questions) {
            int phase = q.phase > k ? q.phase - 1 : q.phase, alt = q.alt > k ? q.alt - 1 : q.alt;
            int answer = q.answer > k ? q.answer - 1 : q.answer;
            if (phase != alt) qs.add(new Question(q.id, phase, alt, q.why, answer));
        }
        return copy(out, qs, List.of());
    }

    /**
     * People's answer to question i: the event goes to phase chosen (0-based). It sat near the boundary, so the
     * boundary moves by this one event: moved to a later phase it becomes that phase's first column (and its
     * start), moved to an earlier one it becomes that phase's last column (and its end, so the cut follows it).
     * Branches and questions move but never become a start or an end. Start and end of both phases are
     * checked again.
     */
    public TimelinePlan answer(int i, int chosen, Function<String, String> textOf) {
        if (i < 0 || i >= questions.size() || chosen < 0 || chosen >= phases.size()) return this;
        Question q = questions.get(i);
        int current = -1;
        for (int p = 0; p < phases.size(); p++) if (phases.get(p).has(q.id)) current = p;
        List<Question> qs = new ArrayList<>(questions);
        qs.set(i, new Question(q.id, q.phase, q.alt, q.why, chosen));
        if (current < 0 || current == chosen) return copy(phases, qs, List.of());

        List<Phase> out = new ArrayList<>(phases);
        Phase from = out.get(current);
        List<List<String>> left = new ArrayList<>();
        for (List<String> c : from.columns) {
            List<String> rest = new ArrayList<>(c);
            rest.remove(q.id);
            if (!rest.isEmpty()) left.add(rest);
        }
        out.set(current, from.withColumns(left));
        Phase to = out.get(chosen);
        List<List<String>> columns = new ArrayList<>(to.columns);
        boolean later = chosen > current, edge = PhaseChecks.mainLine(textOf.apply(q.id));
        columns.add(later ? 0 : columns.size(), new ArrayList<>(List.of(q.id)));
        out.set(chosen, new Phase(to.name, columns, to.scope, later && edge ? q.id : to.from, !later && edge ? q.id : to.to,
                to.owners, to.outcome, to.cut));
        out.removeIf(p -> p.columns.isEmpty());
        List<String> fixes = new ArrayList<>();
        out = PhaseChecks.fix(out, textOf, fixes);
        return copy(out, qs, fixes);
    }

    /**
     * The input for cutting phase k again: its events in order, one line per column, numbered e1, e2, ...;
     * idOf maps those numbers back to sticky ids.
     */
    public record SplitInput(String text, Map<String, String> idOf) {
    }

    public SplitInput splitInput(int k, Function<String, String> textOf) {
        Phase p = phases.get(k);
        Map<String, String> idOf = new LinkedHashMap<>();
        Map<String, String> aliasOf = new HashMap<>();
        StringBuilder sb = new StringBuilder("段名：").append(p.name);
        if (!p.scope.isEmpty()) sb.append("（").append(p.scope).append("）");
        sb.append('\n');
        for (List<String> c : p.columns) {
            List<String> parts = new ArrayList<>();
            for (String id : c) {
                String alias = "e" + (idOf.size() + 1);
                idOf.put(alias, id);
                aliasOf.put(id, alias);
                parts.add(alias + " " + Texts.oneLine(textOf.apply(id)));
            }
            sb.append(String.join("／", parts)).append('\n');
        }
        return new SplitInput(sb.toString().trim(), idOf);
    }

    /**
     * Cuts phase k where the model's parts say: each later part starts at its from, which must come after
     * the previous part's from, so the order of the columns never changes. Null when the answer cannot be
     * used (fewer than two parts, unknown ids, starts out of order). Questions about phase k are dropped.
     */
    public TimelinePlan splitBy(int k, JSONObject out, Map<String, String> idOf, Function<String, String> textOf) {
        if (k < 0 || k >= phases.size() || out == null) return null;
        JSONArray ps = out.optJSONArray("parts");
        if (ps == null || ps.length() < 2) return null;
        Phase whole = phases.get(k);
        List<Integer> starts = new ArrayList<>();
        List<JSONObject> parts = new ArrayList<>();
        for (int i = 0; i < ps.length(); i++) {
            JSONObject part = ps.optJSONObject(i);
            if (part == null) return null;
            int start = i == 0 ? 0 : whole.columnOf(idOf.getOrDefault(part.optString("from").trim(), ""));
            if (i > 0 && (start <= starts.get(i - 1))) return null;
            starts.add(start);
            parts.add(part);
        }
        List<Phase> pieces = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            JSONObject part = parts.get(i);
            int end = i + 1 < starts.size() ? starts.get(i + 1) : whole.columns.size();
            List<List<String>> columns = new ArrayList<>(whole.columns.subList(starts.get(i), end));
            String name = part.optString("name", "").trim();
            pieces.add(new Phase(name.isEmpty() ? whole.name + "（" + (i + 1) + "）" : name, columns, "",
                    idOf.getOrDefault(part.optString("from").trim(), ""), idOf.getOrDefault(part.optString("to").trim(), ""),
                    part.optString("owners", "").trim(), part.optString("outcome", "").trim(),
                    i + 1 < parts.size() ? part.optString("cut", "").trim() : whole.cut));
        }
        List<Phase> all = new ArrayList<>(phases.subList(0, k));
        all.addAll(pieces);
        all.addAll(phases.subList(k + 1, phases.size()));
        List<String> fixes = new ArrayList<>();
        all = PhaseChecks.fix(all, textOf, fixes);
        int shift = pieces.size() - 1;
        List<Question> qs = new ArrayList<>();
        for (Question q : questions) {
            if (q.phase == k || q.alt == k || q.answer == k) continue;
            qs.add(new Question(q.id, q.phase > k ? q.phase + shift : q.phase, q.alt > k ? q.alt + shift : q.alt,
                    q.why, q.answer > k ? q.answer + shift : q.answer));
        }
        return copy(all, qs, fixes);
    }

    // ---------- helpers ----------

    private static String joinOwners(String a, String b) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        for (String s : (a + "、" + b).split("[、,，/／]")) if (!s.isBlank()) all.add(s.trim());
        return String.join("、", all);
    }

    /** A plan's JSON with the ids it was made from, so later stickies can be told apart from ones it left out. */
    public static String withSeen(String planJson, Collection<Sticky> seen) {
        JSONObject o = new JSONObject(planJson);
        JSONArray ids = new JSONArray();
        seen.forEach(s -> ids.put(s.id));
        return o.put("seen", ids).toString();
    }

    /** Ids the plan was made from; for plans stored without them, every id the plan mentions. */
    public static Set<String> seen(String planJson, TimelinePlan plan) {
        Set<String> out = new HashSet<>();
        JSONArray ids = new JSONObject(planJson).optJSONArray("seen");
        if (ids != null) for (int i = 0; i < ids.length(); i++) out.add(ids.getString(i));
        else {
            out.addAll(plan.eventIdsInOrder());
            out.addAll(plan.attach().keySet());
            plan.off().forEach(n -> out.add(n.id()));
        }
        return out;
    }

    /** The same plan with these fixes described (the bot's own changes, shown once with the proposal). */
    public TimelinePlan withFixes(List<String> fixes) {
        return copy(phases, questions, fixes);
    }

    private TimelinePlan copy(List<Phase> phases, List<Question> questions, List<String> fixes) {
        return new TimelinePlan(phases, off, attach, unsure, wrongColor, problems, questions, fixes);
    }

    // ---------- stored with the proposal, so applying uses exactly what people saw ----------

    public String toJson() {
        JSONArray ps = new JSONArray();
        for (Phase p : phases) {
            JSONArray cs = new JSONArray();
            for (List<String> c : p.columns) cs.put(new JSONArray(c));
            ps.put(new JSONObject().put("name", p.name).put("scope", p.scope == null ? "" : p.scope).put("columns", cs)
                    .put("from", p.from).put("to", p.to).put("owners", p.owners).put("outcome", p.outcome).put("cut", p.cut));
        }
        JSONArray qs = new JSONArray();
        for (Question q : questions)
            qs.put(new JSONObject().put("id", q.id).put("phase", q.phase).put("alt", q.alt).put("why", q.why).put("answer", q.answer));
        return new JSONObject()
                .put("phases", ps)
                .put("off", notes(off))
                .put("attach", new JSONObject(attach))
                .put("unsure", notes(unsure))
                .put("wrongColor", new JSONArray(wrongColor))
                .put("questions", qs)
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
            phases.add(new Phase(p.getString("name"), columns, p.optString("scope", ""), p.optString("from", ""),
                    p.optString("to", ""), p.optString("owners", ""), p.optString("outcome", ""), p.optString("cut", "")));
        }
        Map<String, String> attach = new LinkedHashMap<>();
        JSONObject a = o.optJSONObject("attach");
        if (a != null) for (String k : a.keySet()) attach.put(k, a.getString(k));
        List<String> wrongColor = new ArrayList<>();
        JSONArray wc = o.optJSONArray("wrongColor");
        if (wc != null) for (int i = 0; i < wc.length(); i++) wrongColor.add(wc.getString(i));
        List<Question> questions = new ArrayList<>();
        JSONArray qs = o.optJSONArray("questions");
        if (qs != null) for (int i = 0; i < qs.length(); i++) {
            JSONObject q = qs.getJSONObject(i);
            questions.add(new Question(q.getString("id"), q.optInt("phase"), q.optInt("alt"), q.optString("why", ""), q.optInt("answer", -1)));
        }
        return new TimelinePlan(phases, notes(o.optJSONArray("off")), attach, notes(o.optJSONArray("unsure")), wrongColor,
                List.of(), questions, List.of());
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

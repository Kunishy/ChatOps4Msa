package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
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
 * Built by {@link Draft} in two LLM steps: every sticky to a phase, then the order inside each phase.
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

    /** Written as a branch off the main line: rejected, withdrawn, cancelled, did not show up, ... */
    public static boolean branch(String text) {
        String t = text == null ? "" : text;
        for (String w : BRANCH_WORDS) if (t.contains(w)) return true;
        return false;
    }

    private static final List<String> BRANCH_WORDS = List.of("退件", "退回", "駁回", "未錄取", "不錄取", "撤回", "取消",
            "未出席", "缺席", "改期", "延期", "婉拒", "拒絕", "失敗", "沒過", "未通過", "不通過", "放棄", "逾期", "作廢");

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
        Phase merged = new Phase(a.name + "與" + b.name, columns, scope(a.from, b.to, textOf, ""), a.from, b.to,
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
        out.set(current, withColumns(from, left));
        Phase to = out.get(chosen);
        List<List<String>> columns = new ArrayList<>(to.columns);
        boolean later = chosen > current, edge = mainLine(textOf.apply(q.id));
        columns.add(later ? 0 : columns.size(), new ArrayList<>(List.of(q.id)));
        out.set(chosen, new Phase(to.name, columns, to.scope, later && edge ? q.id : to.from, !later && edge ? q.id : to.to,
                to.owners, to.outcome, to.cut));
        out.removeIf(p -> p.columns.isEmpty());
        List<String> fixes = new ArrayList<>();
        out = normalize(out, textOf, fixes, false);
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
                parts.add(alias + " " + oneLine(textOf.apply(id)));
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
        all = normalize(all, textOf, fixes, false);
        int shift = pieces.size() - 1;
        List<Question> qs = new ArrayList<>();
        for (Question q : questions) {
            if (q.phase == k || q.alt == k || q.answer == k) continue;
            qs.add(new Question(q.id, q.phase > k ? q.phase + shift : q.phase, q.alt > k ? q.alt + shift : q.alt,
                    q.why, q.answer > k ? q.answer + shift : q.answer));
        }
        return copy(all, qs, fixes);
    }

    // ---------- checks the bot does itself ----------

    /**
     * What the bot fixes before anyone sees the plan (each fix is described in fixes): a phase that starts with
     * a branch gives that branch back to the phase before it; the start is the first main-line event in the
     * phase's order; the end (the turning point the timeline is cut after) is the model's choice when it is a
     * main-line event of the phase, otherwise the last main-line event; scope is written from start and end.
     */
    static List<Phase> normalize(List<Phase> in, Function<String, String> textOf, List<String> fixes, boolean moveBranches) {
        List<Phase> phases = new ArrayList<>(in);
        if (moveBranches) for (int k = 1; k < phases.size(); k++) {
            Phase p = phases.get(k);
            List<List<String>> columns = new ArrayList<>(p.columns);
            List<List<String>> moved = new ArrayList<>();
            while (columns.size() > 1 && columns.get(0).stream().allMatch(id -> branch(textOf.apply(id)))) moved.add(columns.remove(0));
            if (moved.isEmpty()) continue;
            Phase before = phases.get(k - 1);
            List<List<String>> grown = new ArrayList<>(before.columns);
            grown.addAll(moved);
            phases.set(k - 1, withColumns(before, grown));
            phases.set(k, withColumns(p, columns));
            List<String> texts = new ArrayList<>();
            for (List<String> c : moved) for (String id : c) texts.add("「" + oneLine(textOf.apply(id)) + "」");
            fixes.add("「" + p.name + "」開頭的分支" + String.join("、", texts) + "移回前一段「" + before.name + "」，接在它分岔的那一段裡");
        }
        for (int k = 0; k < phases.size(); k++) {
            Phase p = phases.get(k);
            // the start is where the phase begins on the timeline; the end is the turning point the model chose
            // (other events may still follow it in the phase), unless it is not a main-line event of this phase
            String from = firstMainLine(p, textOf), to = p.to;
            if (!p.from.isEmpty() && p.has(p.from) && !mainLine(textOf.apply(p.from)) && !from.equals(p.from))
                fixes.add("「" + p.name + "」的起點「" + oneLine(textOf.apply(p.from)) + "」" + notMainLine(textOf.apply(p.from)) + "，改成「" + oneLine(textOf.apply(from)) + "」");
            if (to.isEmpty() || !p.has(to) || !mainLine(textOf.apply(to)) || p.columnOf(to) < p.columnOf(from)) {
                String fixed = lastMainLine(p, textOf);
                if (!to.isEmpty() && p.has(to) && !mainLine(textOf.apply(to)))
                    fixes.add("「" + p.name + "」的終點「" + oneLine(textOf.apply(to)) + "」" + notMainLine(textOf.apply(to)) + "，改成主線的「" + oneLine(textOf.apply(fixed)) + "」");
                to = fixed;
            }
            String scope = from.isEmpty() || to.isEmpty() ? p.scope : scope(from, to, textOf, p.scope);
            phases.set(k, new Phase(p.name, p.columns, scope, from, to, p.owners, p.outcome, k + 1 == phases.size() ? "" : p.cut));
        }
        return phases;
    }

    /** Can start or end a phase: not a branch, and not a question written on an orange sticky. */
    static boolean mainLine(String text) {
        String t = text == null ? "" : text.trim();
        return !branch(t) && !t.endsWith("？") && !t.endsWith("?");
    }

    private static String firstMainLine(Phase p, Function<String, String> textOf) {
        for (List<String> c : p.columns) for (String id : c) if (mainLine(textOf.apply(id))) return id;
        return p.columns.isEmpty() ? "" : p.columns.get(0).get(0);
    }

    private static String lastMainLine(Phase p, Function<String, String> textOf) {
        for (int i = p.columns.size() - 1; i >= 0; i--) for (String id : p.columns.get(i)) if (mainLine(textOf.apply(id))) return id;
        return p.columns.isEmpty() ? "" : p.columns.get(p.columns.size() - 1).get(0);
    }

    private static String notMainLine(String text) {
        return branch(text) ? "是分支" : "是問句，不是事件";
    }

    static String scope(String from, String to, Function<String, String> textOf, String fallback) {
        if (from == null || to == null || from.isEmpty() || to.isEmpty()) return fallback;
        if (from.equals(to)) return "「" + shortText(textOf.apply(from)) + "」";
        return "從「" + shortText(textOf.apply(from)) + "」到「" + shortText(textOf.apply(to)) + "」";
    }

    private static String shortText(String text) {
        String t = oneLine(text);
        return t.length() <= 24 ? t : t.substring(0, 23) + "…";
    }

    private static String joinOwners(String a, String b) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        for (String s : (a + "、" + b).split("[、,，/／]")) if (!s.isBlank()) all.add(s.trim());
        return String.join("、", all);
    }

    private static Phase withColumns(Phase p, List<List<String>> columns) {
        return new Phase(p.name, columns, p.scope, p.from, p.to, p.owners, p.outcome, p.cut);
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

    static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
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
        private final List<String> phaseFrom = new ArrayList<>();
        private final List<String> phaseTo = new ArrayList<>();
        private final List<String> phaseOwners = new ArrayList<>();
        private final List<String> phaseOutcomes = new ArrayList<>();
        private final List<String> phaseCuts = new ArrayList<>();
        private final Map<String, Integer> phaseOf = new LinkedHashMap<>();
        private final List<Note> off = new ArrayList<>();
        private final Map<String, String> attach = new LinkedHashMap<>();
        private final List<String> wrongColor = new ArrayList<>();
        private final List<Note> unsure = new ArrayList<>();
        private final List<Question> questions = new ArrayList<>();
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
         * Step 1: phases (with start, end, people, outcome and why they are cut there), and for every sticky
         * its phase, off, or the event it talks about. Events the LLM did not answer go to the phase of the
         * nearest answered event on the board and are listed as unsure. An event that may belong to another
         * phase becomes a question for people. Returns false when there are no phases or fewer than half of
         * the events were answered.
         */
        public boolean readPhases(JSONObject out) {
            JSONArray ps = out == null ? null : out.optJSONArray("phases");
            if (ps == null || ps.isEmpty()) return false;
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.optJSONObject(i);
                String name = p == null ? ps.optString(i, "") : p.optString("name", "");
                phaseNames.add(name.isBlank() ? "第 " + (i + 1) + " 段" : name.trim());
                phaseScopes.add(p == null ? "" : p.optString("scope", "").trim());
                phaseFrom.add(idOf(p == null ? "" : p.optString("from", "")));
                phaseTo.add(idOf(p == null ? "" : p.optString("to", "")));
                phaseOwners.add(p == null ? "" : p.optString("owners", "").trim());
                phaseOutcomes.add(p == null ? "" : p.optString("outcome", "").trim());
                phaseCuts.add(p == null ? "" : p.optString("cut", "").trim());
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
                else if (validPhase(e.optInt("phase", 0))) {
                    int phase = e.optInt("phase") - 1, alt = e.optInt("alt", 0) - 1;
                    phaseOf.put(s.id, phase);
                    if (alt >= 0 && alt != phase && validPhase(alt + 1) && questions.size() < MAX_QUESTIONS)
                        questions.add(new Question(s.id, phase, alt, e.optString("why", "").trim(), -1));
                } else problems.add("no phase " + alias);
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

        private String idOf(String alias) {
            Sticky s = byAlias.get(alias == null ? "" : alias.trim());
            return s == null ? "" : s.id;
        }

        /**
         * "第 1 段 名稱（從 e3 到 e9）：" (or the model's own scope line in older prompts) followed by "e6 文字"
         * lines, events in board order; the input of step 2.
         */
        public String phaseLines() {
            StringBuilder sb = new StringBuilder();
            for (int p = 0; p < phaseNames.size(); p++) {
                List<String> lines = new ArrayList<>();
                for (Sticky s : stickiesIn(p)) lines.add(aliasOf.get(s.id) + " " + oneLine(s.text));
                if (lines.isEmpty()) continue;
                String from = inPhase(phaseFrom.get(p), p), to = inPhase(phaseTo.get(p), p);
                String range = from != null && to != null ? "從 " + aliasOf.get(from) + " 到 " + aliasOf.get(to)
                        : phaseScopes.get(p);
                sb.append("第 ").append(p + 1).append(" 段 ").append(phaseNames.get(p))
                        .append(range.isEmpty() ? "" : "（" + range + "）").append("：\n")
                        .append(String.join("\n", lines)).append("\n\n");
            }
            return sb.toString().trim();
        }

        private String inPhase(String id, int phase) {
            return id != null && !id.isEmpty() && Objects.equals(phaseOf.get(id), phase) ? id : null;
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

        /**
         * The finished plan: empty phases dropped (questions follow), then the bot's own checks: branches at
         * the start of a phase go back to the phase before, start and end must be main-line events.
         */
        public TimelinePlan finish() {
            if (columns.isEmpty()) readOrder(null);
            List<Phase> phases = new ArrayList<>();
            Map<Integer, Integer> newIndex = new HashMap<>();
            for (int p = 0; p < phaseNames.size(); p++) {
                if (columns.get(p).isEmpty()) continue;
                newIndex.put(p, phases.size());
                phases.add(new Phase(phaseNames.get(p), columns.get(p), phaseScopes.get(p), phaseFrom.get(p), phaseTo.get(p),
                        phaseOwners.get(p), phaseOutcomes.get(p), phaseCuts.get(p)));
            }
            List<String> fixes = new ArrayList<>();
            phases = normalize(phases, this::text, fixes, true);
            List<Question> qs = new ArrayList<>();
            for (Question q : questions) {
                Integer phase = null, alt = newIndex.get(q.alt);
                for (int p = 0; p < phases.size(); p++) if (phases.get(p).has(q.id)) phase = p;
                if (phase != null && alt != null && !phase.equals(alt)) qs.add(new Question(q.id, phase, alt, q.why, -1));
            }
            return new TimelinePlan(phases, off, attach, unsure, wrongColor, problems, qs, fixes);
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

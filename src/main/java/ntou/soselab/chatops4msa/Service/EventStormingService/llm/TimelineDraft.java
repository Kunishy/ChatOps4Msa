package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan.Note;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan.Phase;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan.Question;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.objects;
import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.oneLine;

/**
 * A {@link TimelinePlan} while it is being built from the LLM's two answers. Stickies go to the LLM under short
 * aliases (e1 for orange, o1 for the rest); unknown or repeated aliases are dropped and recorded as problems, so
 * every event ends up once.
 */
final class TimelineDraft {

    /** More stickies than this at one point in time: the model stacked steps that follow each other. */
    private static final int MAX_COLUMN = 3;
    private static final double LOOK_ALIKE = 0.3;
    private static final int MAX_UNSURE = 12;

    private final Map<String, Sticky> byAlias = new LinkedHashMap<>();
    private final Map<String, String> aliasOf = new HashMap<>();
    private final List<Sticky> events;

    /** As the model described them, without their columns: those are read in step 2, into columns. */
    private final List<Phase> phases = new ArrayList<>();
    private final List<List<List<String>>> columns = new ArrayList<>();
    private final Map<String, Integer> phaseOf = new LinkedHashMap<>();
    private final List<Note> off = new ArrayList<>();
    private final Map<String, String> attach = new LinkedHashMap<>();
    private final List<String> wrongColor = new ArrayList<>();
    private final List<Note> unsure = new ArrayList<>();
    private final List<Question> questions = new ArrayList<>();
    private final List<String> problems = new ArrayList<>();
    /** Events the model called "not an event" although they are written as something that happened. */
    private final Set<String> offRefused = new HashSet<>();

    /** events: orange stickies in board order (e1, e2, ...); others: the rest (o1, o2, ...). */
    TimelineDraft(List<Sticky> events, List<Sticky> others) {
        this.events = events;
        int e = 1, o = 1;
        for (Sticky s : events) alias("e" + e++, s);
        for (Sticky s : others) alias("o" + o++, s);
    }

    private void alias(String alias, Sticky s) {
        byAlias.put(alias, s);
        aliasOf.put(s.id, alias);
    }

    List<String> problems() {
        return problems;
    }

    // ---------------- step 1: phases, and a phase for every sticky ----------------

    /** "e1 文字" lines for the events. */
    String eventLines() {
        StringBuilder sb = new StringBuilder();
        byAlias.forEach((a, s) -> {
            if (a.startsWith("e")) sb.append(a).append(' ').append(oneLine(s.text)).append('\n');
        });
        return sb.toString().trim();
    }

    /** The same for the others, with their color. */
    String otherLines() {
        StringBuilder sb = new StringBuilder();
        byAlias.forEach((a, s) -> {
            if (a.startsWith("o")) sb.append(a).append(" (").append(s.color).append(") ").append(oneLine(s.text)).append('\n');
        });
        return sb.length() == 0 ? "（沒有）" : sb.toString().trim();
    }

    /**
     * Phases (with start, end, people, outcome and why they are cut there), and for every sticky its phase, off, or
     * the event it talks about. False when there are no phases or fewer than half of the events were answered.
     */
    boolean readPhases(JSONObject out) {
        JSONArray ps = out == null ? null : out.optJSONArray("phases");
        if (ps == null || ps.isEmpty()) return false;
        for (int i = 0; i < ps.length(); i++) phases.add(phase(ps, i));
        objects(out.optJSONArray("events")).forEach(this::readEvent);
        objects(out.optJSONArray("others")).forEach(this::readOther);
        List<Sticky> unanswered = events.stream().filter(e -> !decided(e.id)).toList();
        if ((events.size() - unanswered.size()) * 2 < events.size()) return false;
        unanswered.forEach(this::placeByBoard);
        // an attached sticky must hang on an event that is on the timeline
        attach.values().removeIf(event -> !phaseOf.containsKey(event));
        return true;
    }

    private Phase phase(JSONArray ps, int i) {
        JSONObject p = ps.optJSONObject(i);
        String name = p == null ? ps.optString(i, "") : p.optString("name", "");
        if (p == null) p = new JSONObject();
        return new Phase(name.isBlank() ? "第 " + (i + 1) + " 段" : name.trim(), List.of(), p.optString("scope", "").trim(),
                idOf(p.optString("from", "")), idOf(p.optString("to", "")), p.optString("owners", "").trim(),
                p.optString("outcome", "").trim(), p.optString("cut", "").trim());
    }

    /** One event: off the timeline, or its phase; one that may belong to another phase becomes a question for people. */
    private void readEvent(JSONObject e) {
        String alias = e.optString("id").trim();
        Sticky s = byAlias.get(alias);
        if (s == null || !alias.startsWith("e") || decided(s.id)) {
            problems.add("event answer dropped " + alias);
            return;
        }
        String reason = e.optString("off", "").trim();
        if (!reason.isEmpty() && happened(s.text) && !aboutScope(reason)) {
            // "…已…" is an event by the prompt's own rule; most often the model slipped one alias
            problems.add("off refused for past-tense " + alias);
            offRefused.add(s.id);
        } else if (!reason.isEmpty()) off.add(new Note(s.id, reason));
        else if (validPhase(e.optInt("phase", 0))) {
            int phase = e.optInt("phase") - 1, alt = e.optInt("alt", 0) - 1;
            phaseOf.put(s.id, phase);
            if (alt >= 0 && alt != phase && validPhase(alt + 1) && questions.size() < TimelinePlan.MAX_QUESTIONS)
                questions.add(new Question(s.id, phase, alt, e.optString("why", "").trim(), -1));
        } else problems.add("no phase " + alias);
    }

    /** One sticky of another color: it reads like an event and gets a phase, or it goes with the event it talks about. */
    private void readOther(JSONObject o) {
        String alias = o.optString("id").trim();
        Sticky s = byAlias.get(alias);
        if (s == null || !alias.startsWith("o") || decided(s.id)) return;
        if (s.type != StickyType.HOTSPOT && validPhase(o.optInt("phase", 0))) {
            phaseOf.put(s.id, o.optInt("phase") - 1);
            wrongColor.add(s.id);
            return;
        }
        String to = o.optString("to", "").trim();
        Sticky target = byAlias.get(to);
        if (target != null && to.startsWith("e")) attach.put(s.id, target.id);
    }

    /** An event the LLM did not answer goes to the phase of the nearest placed event on the board, listed as unsure. */
    private void placeByBoard(Sticky e) {
        problems.add("missing " + aliasOf.get(e.id));
        Sticky nearest = events.stream().filter(x -> phaseOf.containsKey(x.id))
                .min(Comparator.comparingDouble(x -> distance(x, e))).orElse(null);
        if (nearest == null) return;
        phaseOf.put(e.id, phaseOf.get(nearest.id));
        unsure.add(new Note(e.id, offRefused.contains(e.id)
                ? "被判為不是事件，但寫法是已發生的事，所以還是排進時間軸，放在白板上離它最近的事件那一段"
                : "分段時沒有回答到這張，先放進白板上離它最近的事件那一段"));
    }

    // ---------------- step 2: the order inside each phase ----------------

    /**
     * "第 1 段 名稱（從 e3 到 e9）：" (or the model's own scope line in older prompts) followed by "e6 文字"
     * lines, events in board order; the input of step 2.
     */
    String phaseLines() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < phases.size(); i++) {
            Phase p = phases.get(i);
            List<String> lines = stickiesIn(i).stream().map(s -> aliasOf.get(s.id) + " " + oneLine(s.text)).toList();
            if (lines.isEmpty()) continue;
            String range = inPhase(p.from(), i) && inPhase(p.to(), i)
                    ? "從 " + aliasOf.get(p.from()) + " 到 " + aliasOf.get(p.to()) : p.scope();
            sb.append("第 ").append(i + 1).append(" 段 ").append(p.name())
                    .append(range.isEmpty() ? "" : "（" + range + "）").append("：\n")
                    .append(String.join("\n", lines)).append("\n\n");
        }
        return sb.toString().trim();
    }

    /**
     * Columns inside each phase. Ids from another phase are ignored; stickies the answer left out stay in their
     * phase, next to the event they are nearest to on the board. out null: every phase keeps board order.
     */
    void readOrder(JSONObject out) {
        columns.clear();
        phases.forEach(p -> columns.add(new ArrayList<>()));
        if (out == null) {
            for (int p = 0; p < phases.size(); p++)
                for (Sticky s : stickiesIn(p)) columns.get(p).add(new ArrayList<>(List.of(s.id)));
            return;
        }
        Set<String> placed = new HashSet<>();
        for (JSONObject p : objects(out.optJSONArray("phases")))
            if (validPhase(p.optInt("phase", 0))) readColumns(p.optJSONArray("columns"), p.optInt("phase") - 1, placed);
        for (int p = 0; p < phases.size(); p++)
            for (Sticky s : stickiesIn(p)) if (!placed.contains(s.id)) placeLeftOut(s, columns.get(p));
        for (JSONObject u : objects(out.optJSONArray("unsure"))) {
            if (unsure.size() >= MAX_UNSURE) break;
            Sticky s = byAlias.get(u.optString("id").trim());
            if (s != null && phaseOf.containsKey(s.id) && !isUnsure(s.id)) unsure.add(new Note(s.id, u.optString("reason", "").trim()));
        }
    }

    private void readColumns(JSONArray cs, int phase, Set<String> placed) {
        if (cs != null) for (int k = 0; k < cs.length(); k++) {
            JSONArray c = cs.optJSONArray(k);
            if (c == null && !cs.optString(k, "").isBlank()) c = new JSONArray().put(cs.optString(k));
            List<String> column = new ArrayList<>();
            if (c != null) for (int j = 0; j < c.length(); j++) {
                Sticky s = byAlias.get(c.optString(j).trim());
                if (s != null && Objects.equals(phaseOf.get(s.id), phase) && placed.add(s.id)) column.add(s.id);
                else problems.add("order dropped " + c.optString(j) + " in phase " + (phase + 1));
            }
            columns.get(phase).addAll(splitIfCrowded(column));
        }
    }

    /**
     * Left out of the order: right after the event of this phase that is nearest on the board (people roughly wrote
     * left to right), not at the end where branch events do not belong.
     */
    private void placeLeftOut(Sticky s, List<List<String>> phaseColumns) {
        int after = phaseColumns.size() - 1;
        double best = Double.MAX_VALUE;
        for (int c = 0; c < phaseColumns.size(); c++) for (String id : phaseColumns.get(c)) {
            double d = distance(byAlias.get(aliasOf.get(id)), s);
            if (d < best) {
                best = d;
                after = c;
            }
        }
        phaseColumns.add(after + 1, new ArrayList<>(List.of(s.id)));
        problems.add("order missing " + aliasOf.get(s.id));
        if (!isUnsure(s.id)) unsure.add(new Note(s.id, "排順序時沒有排到這張，先放在這一段裡、白板上離它最近的事件後面"));
    }

    /** Keeps look-alike stickies of a crowded column together and gives the rest their own column, in order. */
    private List<List<String>> splitIfCrowded(List<String> column) {
        if (column.size() <= MAX_COLUMN) return column.isEmpty() ? List.of() : List.of(column);
        List<List<String>> out = new ArrayList<>();
        for (String id : column) {
            List<String> home = out.stream()
                    .filter(c -> c.size() < MAX_COLUMN && StormRules.bigramJaccard(text(c.get(0)), text(id)) >= LOOK_ALIKE)
                    .findFirst().orElse(null);
            if (home == null) out.add(home = new ArrayList<>());
            home.add(id);
        }
        problems.add("split crowded column of " + column.size());
        return out;
    }

    // ---------------- the finished plan ----------------

    /**
     * Empty phases dropped (questions follow), then the bot's own checks: branches at the start of a phase go back to
     * the phase before, start and end must be main-line events.
     */
    TimelinePlan finish() {
        if (columns.isEmpty()) readOrder(null);
        List<Phase> kept = new ArrayList<>();
        Map<Integer, Integer> newIndex = new HashMap<>();
        for (int p = 0; p < phases.size(); p++) {
            if (columns.get(p).isEmpty()) continue;
            newIndex.put(p, kept.size());
            kept.add(phases.get(p).withColumns(columns.get(p)));
        }
        List<String> fixes = new ArrayList<>();
        List<Phase> checked = PhaseChecks.fix(PhaseChecks.branchesBack(kept, this::text, fixes), this::text, fixes);
        List<Question> qs = new ArrayList<>();
        for (Question q : questions) {
            Integer phase = null, alt = newIndex.get(q.alt());
            for (int p = 0; p < checked.size(); p++) if (checked.get(p).has(q.id())) phase = p;
            if (phase != null && alt != null && !phase.equals(alt)) qs.add(new Question(q.id(), phase, alt, q.why(), -1));
        }
        return new TimelinePlan(checked, off, attach, unsure, wrongColor, problems, qs, fixes);
    }

    // ---------------- helpers ----------------

    /** Written as something that already happened: 「…已…」 or ending in 「了」. */
    private static boolean happened(String text) {
        String t = text == null ? "" : text.trim();
        return t.contains("已") || t.endsWith("了");
    }

    private static boolean aboutScope(String reason) {
        return reason.contains("範圍") || reason.contains("主軸");
    }

    private static double distance(Sticky a, Sticky b) {
        return Math.hypot(a.x - b.x, a.y - b.y);
    }

    private boolean decided(String id) {
        return phaseOf.containsKey(id) || off.stream().anyMatch(n -> n.id().equals(id)) || attach.containsKey(id);
    }

    private boolean isUnsure(String id) {
        return unsure.stream().anyMatch(n -> n.id().equals(id));
    }

    private boolean validPhase(int oneBased) {
        return oneBased >= 1 && oneBased <= phases.size();
    }

    private boolean inPhase(String id, int phase) {
        return !id.isEmpty() && Objects.equals(phaseOf.get(id), phase);
    }

    private String idOf(String alias) {
        Sticky s = byAlias.get(alias.trim());
        return s == null ? "" : s.id;
    }

    private String text(String id) {
        Sticky s = byAlias.get(aliasOf.get(id));
        return s == null ? "" : s.text;
    }

    private List<Sticky> stickiesIn(int phase) {
        return StormRules.byX(byAlias.values().stream().filter(s -> Objects.equals(phaseOf.get(s.id), phase)).toList());
    }
}

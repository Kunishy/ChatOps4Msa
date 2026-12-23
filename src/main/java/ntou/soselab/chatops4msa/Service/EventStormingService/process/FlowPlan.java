package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PhaseChecks;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowWall.Step;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowWall.Wall;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * What the diagram shows, before it is nodes and arrows: one main line in the order people put the events on the
 * timeline, and the ways that leave it when something goes wrong. The LLM only says which events are off the main
 * line, which are the same thing written twice and which are no events at all; everything it says is checked here,
 * and without a usable answer the branch words ({@link PhaseChecks#branch}) decide.
 */
public final class FlowPlan {

    /** One step of the main line: one event, or several that happen at the same time. */
    record Unit(List<String> ids, int column) {
        String last() {
            return ids.get(ids.size() - 1);
        }
    }

    /** One way off the main line. then: "end", "next" (the next step of the main line) or an event's id. */
    static final class Way {
        final String when;
        final List<String> steps;
        String then;
        /** Where it leads was not said, so people are asked. */
        boolean guessed;

        Way(String when, List<String> steps, String then) {
            this.when = when;
            this.steps = steps;
            this.then = then;
        }

        String last() {
            return steps.get(steps.size() - 1);
        }
    }

    /** Where ways leave the main line: after unit number {@code after} (-1: right at the start). */
    static final class Fork {
        final int after;
        String question = "", goOn = "";
        final List<Way> ways = new ArrayList<>();

        Fork(int after) {
            this.after = after;
        }
    }

    /** A way the LLM was not sure where it leads. */
    record Doubt(Way way, String question, List<String> options) {
    }

    /** Branches that end the flow by their nature; not asked about when they already end it. */
    static final List<String> ENDING = List.of("未錄取", "不錄取", "婉拒", "拒絕", "放棄", "撤回", "取消", "作廢");

    /** Exceptions after which the flow usually goes on. */
    private static final List<String> AGAIN = List.of("臨時", "重新", "改期", "延期");

    /** The question and the condition of the main line where nobody wrote them. */
    static final String ANY = "有沒有例外？", GO_ON = "都沒有";

    final List<Unit> main = new ArrayList<>();
    final TreeMap<Integer, Fork> forks = new TreeMap<>();
    final List<Doubt> doubts = new ArrayList<>();
    /** What people should know about what is not on the diagram. */
    final List<String> notes = new ArrayList<>();
    /** What was wrong in the LLM's answer, for the call log. */
    final List<String> fixes = new ArrayList<>();
    final boolean byLlm;

    /** The events on the diagram, by id, in the order of the wall; one that others were merged into has their notes. */
    private final Map<String, Step> steps = new LinkedHashMap<>();
    private final Map<String, Integer> colOf = new HashMap<>();
    /** An event that is drawn as another one → that one. */
    private final Map<String, String> sameAs = new HashMap<>();
    private final JSONObject out;

    /** scoped: people confirmed a range, so events outside it are left out. */
    static FlowPlan of(Wall w, JSONObject out, boolean scoped) {
        return new FlowPlan(w, out, scoped);
    }

    /** Only happens when something goes wrong: a branch word, or something nobody planned. */
    static boolean exception(String text) {
        return PhaseChecks.branch(text) || AGAIN.stream().anyMatch(text::contains);
    }

    static boolean usable(JSONObject out) {
        return out != null && List.of("branches", "groups", "not_events", "range").stream().anyMatch(out::has);
    }

    private FlowPlan(Wall w, JSONObject answer, boolean scoped) {
        byLlm = usable(answer);
        out = byLlm ? answer : new JSONObject();
        for (int c = 0; c < w.columns().size(); c++)
            for (Step st : w.columns().get(c)) {
                steps.put(st.id(), st);
                colOf.put(st.id(), c);
            }
        leaveOutNoEvents();
        if (scoped) leaveOutOfRange();
        merge();
        List<Drafted> drafted = ways();
        mainLine(drafted);
        drafted.forEach(this::attach);
        targets();
        doubts();
        oddOrder();
    }

    Step step(String id) {
        return steps.get(id);
    }

    int column(String id) {
        return colOf.get(id);
    }

    /** The events on the diagram, in the order of the wall. */
    Collection<Step> steps() {
        return steps.values();
    }

    /** Main-line and side events in one wall again, for who does each of them. */
    Wall wall(Wall from) {
        List<List<Step>> columns = from.columns().stream()
                .map(c -> c.stream().map(st -> steps.get(st.id())).filter(Objects::nonNull).toList()).filter(c -> !c.isEmpty()).toList();
        return new Wall(columns, from.warnings(), List.of(), from.people());
    }

    // ---------- what is not drawn ----------

    /** Written as something that happened: the LLM may not call it no event. */
    private static boolean happened(String text) {
        String t = Texts.oneLine(text);
        return !t.endsWith("？") && !t.endsWith("?") && (t.contains("已") || t.endsWith("了") || t.contains("完成"));
    }

    private void leaveOutNoEvents() {
        List<String> off = new ArrayList<>();
        for (String id : known(out.optJSONArray("not_events"), "not_events")) {
            if (steps.get(id).command() != null || happened(text(id))) fixes.add(id + ": is an event, kept");
            else off.add(id);
        }
        leaveOut(off, "看起來不是事件，沒有畫進來");
    }

    /** Events outside the confirmed range; one the LLM put on a way off an event inside it stays. */
    private void leaveOutOfRange() {
        JSONObject range = out.optJSONObject("range");
        String first = range == null ? "" : range.optString("first").trim(), last = range == null ? "" : range.optString("last").trim();
        if (!steps.containsKey(first) || !steps.containsKey(last) || colOf.get(first) > colOf.get(last)) {
            if (byLlm) fixes.add("no usable range (" + first + " to " + last + "), drew everything");
            return;
        }
        int from = colOf.get(first), to = colOf.get(last);
        Set<String> onWays = new HashSet<>();
        for (JSONObject b : Texts.objects(out.optJSONArray("branches"))) {
            String after = b.optString("after").trim();
            if (steps.containsKey(after) && colOf.get(after) >= from && colOf.get(after) <= to)
                for (JSONObject way : waysOf(b)) onWays.addAll(Texts.strings(way.optJSONArray("steps")));
        }
        leaveOut(steps.keySet().stream().filter(id -> (colOf.get(id) < from || colOf.get(id) > to) && !onWays.contains(id)).toList(),
                "在範圍外，沒有畫進來");
    }

    private void leaveOut(List<String> ids, String why) {
        if (ids.isEmpty()) return;
        if (steps.size() - ids.size() < 2) {
            fixes.add("hardly anything left without " + ids + ", kept them");
            return;
        }
        notes.add(why + "（" + ids.size() + " 張）：" + FlowWall.quoted(ids.stream().map(this::text).toList(), 5) + "。");
        ids.forEach(steps::remove);
    }

    // ---------- the same thing written twice ----------

    /** One box for events that say the same: the one with a command, else the one written as an event (已…). */
    private void merge() {
        List<String> told = new ArrayList<>();
        Map<String, JSONObject> home = homes();
        for (JSONObject g : Texts.objects(out.optJSONArray("groups"))) {
            if (!"same".equals(g.optString("kind"))) continue;
            List<String> ids = known(g.optJSONArray("events"), "same");
            if (ids.size() < 2) continue;
            int first = ids.stream().mapToInt(colOf::get).min().orElseThrow(), last = ids.stream().mapToInt(colOf::get).max().orElseThrow();
            long commands = ids.stream().map(id -> steps.get(id).command()).filter(Objects::nonNull).map(x -> x.id).distinct().count();
            // on two ways, or only one of them an exception: then they are two things
            boolean twoWays = ids.stream().map(home::get).filter(Objects::nonNull).distinct().count() > 1;
            if (last - first > 2 || commands > 1 || twoWays || ids.stream().map(id -> exception(text(id))).distinct().count() > 1) {
                fixes.add(ids + ": not the same thing, kept apart");
                continue;
            }
            String keep = ids.stream().filter(id -> steps.get(id).command() != null).findFirst()
                    .or(() -> ids.stream().filter(id -> text(id).contains("已")).findFirst()).orElse(ids.get(0));
            ids.removeIf(id -> {
                boolean other = !id.equals(keep) && !alike(text(id), text(keep));
                if (other) fixes.add(id + ": not the same thing as " + keep + ", kept apart");
                return other;
            });
            if (ids.size() < 2) continue;
            List<Step> all = ids.stream().map(steps::get).toList();
            steps.put(keep, steps.get(keep).with(all));
            colOf.put(keep, first);
            List<String> others = ids.stream().filter(id -> !id.equals(keep)).toList();
            told.add("「" + text(keep) + "」＝" + FlowWall.quoted(others.stream().map(this::text).toList(), 4));
            others.forEach(id -> {
                sameAs.put(id, keep);
                steps.remove(id);
            });
        }
        if (!told.isEmpty()) notes.add("意思相同的合成一格：" + String.join("；", told) + "。");
    }

    /**
     * May say the same: they have words in common, and not only the verb. 「面試邀請已發送」 and 「面試提醒已發送」 are
     * two things that were sent; whether 「安排」 and 「約好」 mean the same is up to the LLM.
     */
    public static boolean alike(String a, String b) {
        String x = core(a), y = core(b);
        Set<String> common = Texts.bigrams(x);
        common.retainAll(Texts.bigrams(y));
        if (common.isEmpty()) return false;
        int end = 0;
        while (end < Math.min(x.length(), y.length()) && x.charAt(x.length() - 1 - end) == y.charAt(y.length() - 1 - end)) end++;
        if (end < 2) return true;
        String what = x.substring(0, x.length() - end), other = y.substring(0, y.length() - end);
        return what.chars().allMatch(c -> other.indexOf(c) >= 0) || other.chars().allMatch(c -> what.indexOf(c) >= 0);
    }

    private static String core(String text) {
        return Texts.oneLine(text).toLowerCase().replaceAll("[已了\\s！!。]", "");
    }

    // ---------- ways off the main line ----------

    /** A way with the event it leaves after (null: not said). */
    private record Drafted(String after, String question, String goOn, Way way) {
    }

    private List<Drafted> ways() {
        List<Drafted> drafted = new ArrayList<>();
        Set<String> used = new HashSet<>();
        Map<String, JSONObject> home = homes();
        for (JSONObject b : Texts.objects(out.optJSONArray("branches"))) {
            String after = resolve(b.optString("after"));
            for (JSONObject o : waysOf(b)) {
                List<String> ids = known(o.optJSONArray("steps"), "way");
                ids.removeIf(id -> home.get(id) != o || !used.add(id));
                if (ids.isEmpty()) {
                    fixes.add("a way with no event (" + o.optString("when") + "), left out");
                    continue;
                }
                ids.sort(Comparator.comparingInt(this::order));
                drafted.add(new Drafted(after, Texts.oneLine(b.optString("question"), 24), Texts.oneLine(b.optString("go_on"), 10),
                        new Way(Texts.oneLine(o.optString("when"), 10), ids, o.optString("then").trim())));
            }
        }
        // a branch nobody put on a way does not belong on the main line either
        List<String> left = steps.keySet().stream().filter(id -> !used.contains(id)).toList();
        List<String> branches = left.stream().filter(id -> exception(text(id))).toList();
        if (branches.size() == left.size()) return drafted;
        for (String id : branches) {
            if (byLlm) fixes.add(id + ": a branch left on the main line, made it a way");
            Way way = new Way("", new ArrayList<>(List.of(id)), usual(id));
            way.guessed = true;
            drafted.add(new Drafted(null, "", "", way));
        }
        return drafted;
    }

    /** The ways written at a branch; the one with the condition of the main line is the main line itself. */
    private static List<JSONObject> waysOf(JSONObject branch) {
        String goOn = Texts.oneLine(branch.optString("go_on"));
        return Texts.objects(branch.optJSONArray("ways")).stream().filter(x -> goOn.isEmpty() || !goOn.equals(Texts.oneLine(x.optString("when")))).toList();
    }

    /** Which way each event is on. One the LLM put on several goes where the other events are most like it. */
    private Map<String, JSONObject> homes() {
        Map<String, JSONObject> home = new HashMap<>();
        Map<String, Integer> best = new HashMap<>();
        for (JSONObject b : Texts.objects(out.optJSONArray("branches")))
            for (JSONObject o : waysOf(b)) {
                List<String> ids = known(o.optJSONArray("steps"), "way");
                for (String id : ids) {
                    Set<String> with = Texts.bigrams(o.optString("when") + ids.stream().filter(x -> !x.equals(id)).map(this::text).reduce("", (x, y) -> x + " " + y));
                    with.retainAll(Texts.bigrams(text(id)));
                    if (home.containsKey(id)) fixes.add(id + ": on two ways");
                    if (with.size() > best.getOrDefault(id, -1)) {
                        best.put(id, with.size());
                        home.put(id, o);
                    }
                }
            }
        return home;
    }

    /** What is left, column by column; events in one column happen together unless the LLM gave them an order. */
    private void mainLine(List<Drafted> drafted) {
        Set<String> off = new HashSet<>();
        drafted.forEach(d -> off.addAll(d.way().steps));
        TreeMap<Integer, List<String>> columns = new TreeMap<>();
        for (String id : steps.keySet()) if (!off.contains(id)) columns.computeIfAbsent(colOf.get(id), k -> new ArrayList<>()).add(id);
        if (columns.isEmpty()) {
            // every event is on some way: then the first of them is the main line
            Drafted d = drafted.remove(0);
            d.way().steps.forEach(id -> columns.computeIfAbsent(colOf.get(id), k -> new ArrayList<>()).add(id));
            fixes.add("no main line, used the first way");
        }
        Map<String, Integer> place = new HashMap<>();
        for (JSONObject g : Texts.objects(out.optJSONArray("groups")))
            if ("sequence".equals(g.optString("kind")))
                for (String id : known(g.optJSONArray("events"), "sequence")) place.putIfAbsent(id, place.size());
        columns.forEach((column, ids) -> {
            if (ids.size() > 1 && ids.stream().allMatch(place::containsKey)) {
                ids.sort(Comparator.comparing(place::get));
                for (String id : ids) main.add(new Unit(List.of(id), column));
            } else main.add(new Unit(ids, column));
        });
    }

    /** Puts a way where it leaves the main line: after the event given, else after the last one before its first step. */
    private void attach(Drafted d) {
        int first = colOf.get(d.way().steps.get(0)), at = unitOf(d.after());
        if (at < 0 && d.after() != null) {
            // it leaves from a step of another way: then where that one leaves the main line
            for (Fork f : forks.values()) if (f.ways.stream().anyMatch(x -> x.steps.contains(d.after()))) at = f.after;
        }
        if (at < 0 || main.get(at).column() >= first) {
            if (d.after() != null) fixes.add(d.way().steps + ": cannot leave after " + d.after());
            at = -1;
            for (int i = 0; i < main.size(); i++) if (main.get(i).column() < first) at = i;
        }
        if (at == main.size() - 1 && at > 0 && !"next".equals(d.way().then) && unitOf(resolve(d.way().then)) < 0) at = decided(d.way(), at);
        Fork fork = forks.computeIfAbsent(at, Fork::new);
        // two questions at one place: neither covers all the ways
        boolean other = !fork.ways.isEmpty() && !fork.question.equals(d.question());
        fork.question = other ? ANY : d.question();
        fork.goOn = other ? GO_ON : d.goOn();
        fork.ways.add(d.way());
    }

    /**
     * Once the last step is done nothing is left to decide: 「未錄取」 leaves after the first step about 錄取. at when
     * there is no such step, or the event is no such "not".
     */
    private int decided(Way way, int at) {
        String t = core(text(way.steps.get(0)));
        if (!t.matches("[未不]..+")) return at;
        for (int i = 0; i < at; i++) {
            if (!main.get(i).ids().stream().allMatch(id -> core(text(id)).contains(t.substring(1, 3)))) continue;
            fixes.add(way.steps + ": cannot leave after the last step, moved to after " + main.get(i).last());
            return i;
        }
        return at;
    }

    private void targets() {
        for (Fork f : forks.values()) {
            Set<String> conditions = new HashSet<>();
            for (int i = 0; i < f.ways.size(); i++) {
                Way way = f.ways.get(i);
                if (way.when.isEmpty() || !conditions.add(way.when)) f.ways.set(i, way = named(way, conditions));
                String to = way.then;
                if ("end".equals(to) || "next".equals(to)) continue;
                String id = resolve(to);
                if (id != null && unitOf(id) >= 0) {
                    way.then = unitOf(id) == f.after + 1 ? "next" : id;
                    continue;
                }
                if (!to.isEmpty()) fixes.add(way.last() + ": cannot lead to " + to);
                way.then = usual(way.last());
                way.guessed = true;
            }
            if (f.question.isEmpty()) f.question = ANY;
            if (f.goOn.isEmpty() || !conditions.add(f.goOn)) f.goOn = GO_ON;
        }
    }

    /** Where a way leads when nobody said it. */
    private String usual(String last) {
        return PhaseChecks.branch(text(last)) && AGAIN.stream().noneMatch(text(last)::contains) ? "end" : "next";
    }

    /** A way whose condition is missing or the same as another one's: its first event says it. */
    private Way named(Way way, Set<String> conditions) {
        Way out = new Way(Texts.oneLine(text(way.steps.get(0)).replace("已", ""), 10), way.steps, way.then);
        out.guessed = way.guessed;
        conditions.add(out.when);
        return out;
    }

    private void doubts() {
        for (JSONObject u : Texts.objects(out.optJSONArray("unsure"))) {
            String about = resolve(u.optString("about"));
            Way way = about == null ? null : forks.values().stream().flatMap(f -> f.ways.stream()).filter(x -> x.steps.contains(about)).findFirst().orElse(null);
            if (way == null) fixes.add("unsure about " + u.optString("about") + ", not on a way");
            else doubts.add(new Doubt(way, u.optString("question"), Texts.strings(u.optJSONArray("options"))));
        }
    }

    /** 「背景調查已完成」 before 「背景調查已啟動」: the order is people's, so it is only pointed out. */
    private void oddOrder() {
        List<String> ids = main.stream().flatMap(u -> u.ids().stream()).toList();
        for (int i = 0; i < ids.size(); i++) {
            String done = text(ids.get(i)), what = done.replaceAll("已?(完成|結束)了?$", "");
            if (what.equals(done) || what.length() < 2) continue;
            for (String id : ids.subList(i + 1, ids.size()))
                if (text(id).matches(java.util.regex.Pattern.quote(what) + "已?(啟動|開始)了?"))
                    notes.add("「" + text(id) + "」排在「" + done + "」後面，順序可能反了；要改就用 `/storming timeline arrange` 重排。");
        }
    }

    // ---------- small helpers ----------

    /** The main-line step an event is in, or -1 (also for null). */
    int unitOf(String id) {
        for (int i = 0; id != null && i < main.size(); i++) if (main.get(i).ids().contains(id)) return i;
        return -1;
    }

    /** The drawn event an id from the LLM stands for, or null. */
    String resolve(String id) {
        String t = id == null ? "" : id.trim();
        String to = sameAs.getOrDefault(t, t);
        return steps.containsKey(to) ? to : null;
    }

    private List<String> known(JSONArray ids, String where) {
        List<String> found = new ArrayList<>();
        for (String x : Texts.strings(ids)) {
            String id = resolve(x);
            if (id == null) fixes.add(where + ": " + x.trim() + " is not on the diagram");
            else if (!found.contains(id)) found.add(id);
        }
        return found;
    }

    private int order(String id) {
        return new ArrayList<>(steps.keySet()).indexOf(id);
    }

    private String text(String id) {
        return Texts.oneLine(steps.get(id).event().text);
    }
}

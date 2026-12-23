package ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.Frame;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;
import java.util.function.Function;

/**
 * 人員與外部系統, as pure functions: what the AI is told about the wall (events e1.. left to right, with the people
 * and systems already under each), checking its draft of who makes each event happen and which outside system it
 * touches, the text posted, and where the new stickies go. No Discord, no Miro.
 */
public final class PeoplePlan {

    private PeoplePlan() {
    }

    /** Different people in one draft: more is merged away, the ones doing least go first. */
    static final int MAX_PEOPLE = 6;
    static final int MAX_NAME = 10, MAX_SYSTEM = 16;
    /** Events listed after one person or system in the thread; the rest is counted. */
    static final int SHOWN = 6;
    static final double GAP = 20, MARGIN = 100;
    /** A Miro sticky is a little taller than wide. */
    static final double TALL = 1.15;

    /** One line of a draft: an event (sticky id), who makes it happen and the outside system it touches ("" for none). */
    public record Row(String event, String who, String system) {
    }

    /** The AI's draft, rows in wall order; fixes: what was changed in its answer (for the call log). */
    public record Draft(List<Row> rows, List<String> fixes) {

        public List<String> people() {
            return distinct(rows.stream().map(Row::who).toList());
        }

        public List<String> systems() {
            return distinct(rows.stream().map(Row::system).toList());
        }

        public List<String> eventIds() {
            return rows.stream().map(Row::event).toList();
        }

        public String toJson() {
            JSONArray arr = new JSONArray();
            for (Row r : rows) arr.put(new JSONObject().put("event", r.event).put("who", r.who).put("system", r.system));
            return new JSONObject().put("rows", arr).toString();
        }

        public static Draft fromJson(String json) {
            List<Row> rows = new ArrayList<>();
            JSONArray arr = json == null ? null : new JSONObject(json).optJSONArray("rows");
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                rows.add(new Row(o.optString("event"), o.optString("who"), o.optString("system")));
            }
            return new Draft(rows, List.of());
        }
    }

    /**
     * What the AI gets. events: left to right; aliasOf / idOf: sticky id ⇄ e1..; beside: the people and systems
     * already under each event; people / systems: every name already on the board.
     */
    public record Input(List<Sticky> events, Map<String, String> aliasOf, Map<String, String> idOf,
                        Map<String, List<Sticky>> beside, List<String> people, List<String> systems, String eventsJson) {
    }

    public static Input input(List<Sticky> board, String timelineJson) {
        Map<String, TimelinePlan.Phase> phaseOf = new HashMap<>();
        Set<String> seen = Set.of();
        if (timelineJson != null) try {
            TimelinePlan plan = TimelinePlan.fromJson(timelineJson);
            for (TimelinePlan.Phase ph : plan.phases())
                for (List<String> col : ph.columns()) for (String id : col) phaseOf.put(id, ph);
            seen = TimelinePlan.seen(timelineJson, plan);
        } catch (RuntimeException e) {
            // an old plan that cannot be read: the events go without their phase
        }
        // the timeline left some stickies out (noise, outside the 主軸): nobody does those; later stickies stay
        Set<String> leftOut = seen;
        List<Sticky> events = StormRules.byX(board.stream()
                .filter(s -> s.type == StickyType.EVENT && (phaseOf.containsKey(s.id) || !leftOut.contains(s.id))).toList());
        Map<String, String> aliasOf = new LinkedHashMap<>(), idOf = new LinkedHashMap<>();
        for (int i = 0; i < events.size(); i++) {
            aliasOf.put(events.get(i).id, "e" + (i + 1));
            idOf.put("e" + (i + 1), events.get(i).id);
        }
        List<Sticky> named = board.stream().filter(s -> s.type == StickyType.ACTOR || s.type == StickyType.EXTERNAL).toList();
        Map<String, List<Sticky>> beside = new HashMap<>();
        for (Sticky e : events) beside.put(e.id, named.stream().filter(n -> under(e, n)).toList());
        JSONArray arr = new JSONArray();
        for (Sticky e : events) {
            JSONObject o = new JSONObject().put("id", aliasOf.get(e.id)).put("text", Texts.oneLine(e.text));
            TimelinePlan.Phase ph = phaseOf.get(e.id);
            if (ph != null) {
                o.put("phase", ph.name());
                if (ph.owners() != null && !ph.owners().isBlank()) o.put("owners", ph.owners());
            }
            List<String> has = beside.get(e.id).stream().map(n -> Texts.oneLine(n.text)).filter(t -> !t.isEmpty()).toList();
            if (!has.isEmpty()) o.put("has", new JSONArray(has));
            arr.put(o);
        }
        List<String> people = distinct(named.stream().filter(n -> n.type == StickyType.ACTOR).map(n -> Texts.oneLine(n.text)).toList());
        List<String> systems = distinct(named.stream().filter(n -> n.type == StickyType.EXTERNAL).map(n -> Texts.oneLine(n.text)).toList());
        return new Input(events, aliasOf, idOf, beside, people, systems, arr.toString());
    }

    /** The draft as the AI is shown it again with a suggestion (aliases, not sticky ids). */
    public static String llmCurrent(Draft d, Input in) {
        JSONArray arr = new JSONArray();
        for (Row r : d.rows()) {
            String alias = in.aliasOf().get(r.event());
            if (alias != null) arr.put(new JSONObject().put("id", alias).put("who", r.who()).put("system", r.system()));
        }
        return new JSONObject().put("rows", arr).toString();
    }

    /**
     * Checks the AI's answer: events it knows, names short enough and spelled as on the board, nothing the event
     * already has, at most {@link #MAX_PEOPLE} people. Null when there is nothing to read (no rows at all).
     */
    public static Draft read(JSONObject out, Input in) {
        JSONArray rows = out == null ? null : out.optJSONArray("rows");
        if (rows == null) return null;
        List<String> fixes = new ArrayList<>();
        Map<String, Row> byEvent = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            String alias = r.optString("id").trim();
            String id = in.idOf().get(alias);
            if (id == null) {
                fixes.add(alias + ": not an event");
                continue;
            }
            if (byEvent.containsKey(id)) {
                fixes.add(alias + ": twice, kept the first");
                continue;
            }
            String who = name(r.optString("who"), MAX_NAME, in.people(), alias, fixes);
            String system = name(r.optString("system"), MAX_SYSTEM, in.systems(), alias, fixes);
            if (!who.isEmpty() && has(in, id, who)) {
                fixes.add(alias + ": already has " + who);
                who = "";
            }
            if (!system.isEmpty() && has(in, id, system)) {
                fixes.add(alias + ": already has " + system);
                system = "";
            }
            if (who.isEmpty() && system.isEmpty()) continue;
            byEvent.put(id, new Row(id, who, system));
        }
        // more people than a wall can talk about: those with the fewest events go
        Map<String, Integer> count = new LinkedHashMap<>();
        for (Row r : byEvent.values()) if (!r.who().isEmpty()) count.merge(r.who(), 1, Integer::sum);
        Set<String> kept = new HashSet<>();
        count.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(MAX_PEOPLE).forEach(e -> kept.add(e.getKey()));
        List<Row> ordered = new ArrayList<>();
        for (Sticky e : in.events()) {
            Row r = byEvent.get(e.id);
            if (r == null) continue;
            if (!r.who().isEmpty() && !kept.contains(r.who())) {
                fixes.add(in.aliasOf().get(e.id) + ": " + r.who() + " dropped, more than " + MAX_PEOPLE + " people");
                r = new Row(r.event(), "", r.system());
                if (r.system().isEmpty()) continue;
            }
            ordered.add(r);
        }
        return new Draft(ordered, fixes);
    }

    /** For the call log: what was fixed, or null when the answer cannot be read. */
    public static String check(JSONObject out, Input in) {
        Draft d = read(out, in);
        if (d == null) return null;
        return d.rows().size() + " rows, " + d.people().size() + " people, " + d.systems().size() + " systems"
                + (d.fixes().isEmpty() ? "" : ", fixed: " + String.join("; ", d.fixes()));
    }

    /** Events nobody is written for, on the board or in the draft: the AI was not sure who does them. */
    static int unsure(Draft d, Input in) {
        Set<String> drafted = new HashSet<>();
        d.rows().forEach(r -> {
            if (!r.who().isEmpty()) drafted.add(r.event());
        });
        int n = 0;
        for (Sticky e : in.events())
            if (!drafted.contains(e.id) && in.beside().get(e.id).stream().noneMatch(x -> x.type == StickyType.ACTOR)) n++;
        return n;
    }

    /** The draft as the thread reads it: each person and system with the events it goes under. */
    public static String text(Draft d, Input in, Function<String, String> textOf) {
        StringBuilder sb = new StringBuilder();
        for (String who : d.people())
            sb.append("\n👤 **").append(who).append("**：").append(events(d, r -> r.who().equals(who), textOf));
        for (String system : d.systems())
            sb.append("\n🖥️ **").append(system).append("**：").append(events(d, r -> r.system().equals(system), textOf));
        int unsure = unsure(d, in);
        if (unsure > 0) sb.append("\n另外 ").append(unsure).append(" 件 AI 不確定是誰做的，沒有猜。");
        return sb.toString();
    }

    private static String events(Draft d, java.util.function.Predicate<Row> which, Function<String, String> textOf) {
        List<String> texts = d.rows().stream().filter(which).map(r -> Texts.oneLine(textOf.apply(r.event()))).toList();
        String shown = String.join("、", texts.subList(0, Math.min(SHOWN, texts.size())));
        return texts.size() > SHOWN ? shown + " 等 " + texts.size() + " 件" : shown;
    }

    // =====================================================================
    // where the new stickies go
    // =====================================================================

    /** A sticky to make: x and y its center, relative to its frame's top-left corner (or on the board when frameId is null). */
    public record New(String event, String text, String color, String frameId, double x, double y, double width) {
        public boolean person() {
            return "yellow".equals(color);
        }
    }

    /** grow: frame id → the height it needs to hold the new stickies; gone: events of the draft no longer on the board. */
    public record Placement(List<New> stickies, Map<String, Double> grow, List<String> gone) {
    }

    /**
     * Under each event's column, below the lowest sticky in it: the person (yellow) on the left, the system (light
     * yellow) on the right, each half as wide as the event. Something else in the way (the row of stickies left
     * out of the timeline) pushes them further down. A name the column already has is not made again.
     */
    public static Placement place(Draft d, List<Sticky> board, Map<String, Frame> frames) {
        Map<String, Sticky> byId = new HashMap<>();
        board.forEach(s -> byId.put(s.id, s));
        List<double[]> taken = new ArrayList<>();          // x0, y0, x1, y1, frame index
        List<String> frameKeys = new ArrayList<>();
        for (Sticky s : board) taken.add(box(s.x, s.y, width(s), height(s), key(s.parentFrameId, frameKeys)));
        List<New> out = new ArrayList<>();
        List<String> gone = new ArrayList<>();
        Map<String, Double> lowest = new HashMap<>();
        for (Row r : d.rows()) {
            Sticky e = byId.get(r.event());
            if (e == null) {
                gone.add(r.event());
                continue;
            }
            int frame = key(e.parentFrameId, frameKeys);
            List<Sticky> column = board.stream().filter(s -> Objects.equals(s.parentFrameId, e.parentFrameId) && under(e, s)).toList();
            List<String[]> make = new ArrayList<>();
            if (!r.who().isEmpty() && column.stream().noneMatch(s -> s.type == StickyType.ACTOR && same(s.text, r.who())))
                make.add(new String[]{r.who(), "yellow"});
            if (!r.system().isEmpty() && column.stream().noneMatch(s -> s.type == StickyType.EXTERNAL && same(s.text, r.system())))
                make.add(new String[]{r.system(), "light_yellow"});
            if (make.isEmpty()) continue;
            double w = width(e) / 2 - GAP / 2, h = w * TALL;
            double bottom = e.y + height(e) / 2;
            for (Sticky s : column) bottom = Math.max(bottom, s.y + height(s) / 2);
            for (New n : out) if (Objects.equals(n.frameId(), e.parentFrameId) && Math.abs(n.x() - e.x) < width(e) / 2)
                bottom = Math.max(bottom, n.y() + n.width() * TALL / 2);
            double y = bottom + GAP + h / 2;
            double left = make.size() == 1 ? e.x : e.x - w / 2 - GAP / 2;
            double right = left + (make.size() - 1) * (w + GAP);
            // the row below the timeline (or anything else) in the way: go under it
            for (int guard = 0; guard < 50; guard++) {
                double[] want = new double[]{left - w / 2, y - h / 2, right + w / 2, y + h / 2};
                double[] hit = null;
                for (double[] t : taken) if (t[4] == frame && overlaps(want, t)) hit = hit == null || t[3] > hit[3] ? t : hit;
                if (hit == null) break;
                y = hit[3] + GAP + h / 2;
            }
            for (int i = 0; i < make.size(); i++) {
                double x = left + i * (w + GAP);
                out.add(new New(e.id, make.get(i)[0], make.get(i)[1], e.parentFrameId, x, y, w));
                taken.add(box(x, y, w, h, frame));
            }
            if (e.parentFrameId != null) lowest.merge(e.parentFrameId, y + h / 2, Math::max);
        }
        Map<String, Double> grow = new LinkedHashMap<>();
        for (Map.Entry<String, Double> l : lowest.entrySet()) {
            Frame f = frames.get(l.getKey());
            if (f != null && l.getValue() + MARGIN > f.height()) grow.put(l.getKey(), l.getValue() + MARGIN);
        }
        return new Placement(out, grow, gone);
    }

    // =====================================================================
    // helpers
    // =====================================================================

    /** n is in e's column, on its row or below it (where people and systems go). */
    static boolean under(Sticky e, Sticky n) {
        return Objects.equals(e.parentFrameId, n.parentFrameId) && n != e
                && Math.abs(n.x - e.x) <= Math.max(width(e), 100) * 0.6 && n.y > e.y - height(e) / 2;
    }

    private static boolean has(Input in, String eventId, String name) {
        return in.beside().getOrDefault(eventId, List.of()).stream().anyMatch(s -> same(s.text, name));
    }

    /** A name as the AI wrote it: trimmed, the board's spelling when it means the same, "" when too long. */
    private static String name(String raw, int max, List<String> onBoard, String alias, List<String> fixes) {
        String t = Texts.oneLine(raw);
        if (t.length() > max) {
            fixes.add(alias + ": 「" + t + "」 too long");
            return "";
        }
        for (String b : onBoard) if (same(b, t)) return b;
        return t;
    }

    static boolean same(String a, String b) {
        return Texts.oneLine(a).replaceAll("\\s+", "").equalsIgnoreCase(Texts.oneLine(b).replaceAll("\\s+", ""));
    }

    private static List<String> distinct(List<String> names) {
        List<String> out = new ArrayList<>();
        for (String n : names) if (!n.isEmpty() && out.stream().noneMatch(x -> same(x, n))) out.add(n);
        return out;
    }

    private static double width(Sticky s) {
        return s.width > 0 ? s.width : 200;
    }

    private static double height(Sticky s) {
        return s.height > 0 ? s.height : width(s) * TALL;
    }

    private static int key(String frameId, List<String> keys) {
        String k = String.valueOf(frameId);
        int i = keys.indexOf(k);
        if (i >= 0) return i;
        keys.add(k);
        return keys.size() - 1;
    }

    private static double[] box(double x, double y, double w, double h, int frame) {
        return new double[]{x - w / 2, y - h / 2, x + w / 2, y + h / 2, frame};
    }

    private static boolean overlaps(double[] a, double[] b) {
        return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3];
    }
}

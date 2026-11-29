package ntou.soselab.chatops4msa.Service.EventStormingService.check;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Link;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;

import java.util.*;
import java.util.function.BiFunction;

/**
 * Deterministic checks. Pure functions with no Discord or Miro calls, so they can be tested
 * offline against the answer-key board (experiment E1). Same input, same output, every time.
 */
public final class StormRules {

    private StormRules() {
    }

    /** Provisional word list for "too technical". Built from general software terms, not from the test board. */
    public static final List<String> TECH_WORDS = List.of(
            "DB", "資料庫", "資料表", "API", "log", "伺服器", "server", "SQL", "MySQL", "JSON",
            "cache", "快取", "queue", "微服務", "AD 帳號", "Excel", "寫入", "呼叫", "batch", "批次");

    // ---------- similarity ----------

    /** Character-bigram Jaccard similarity, the fallback when no SBERT service is configured. */
    public static double bigramJaccard(String a, String b) {
        Set<String> x = bigrams(normalize(a));
        Set<String> y = bigrams(normalize(b));
        if (x.isEmpty() || y.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(x);
        inter.retainAll(y);
        Set<String> union = new HashSet<>(x);
        union.addAll(y);
        return (double) inter.size() / union.size();
    }

    /**
     * Groups stickies whose pairwise similarity reaches the threshold (union-find).
     * Pairs a person already decided to keep apart (key "idA|idB", sorted) are never grouped again.
     */
    public static List<List<Sticky>> similarGroups(List<Sticky> stickies, BiFunction<Sticky, Sticky, Double> sim,
                                                   double threshold, Set<String> keptApartPairs) {
        int n = stickies.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (keptApartPairs.contains(pairKey(stickies.get(i).id, stickies.get(j).id))) continue;
                if (sim.apply(stickies.get(i), stickies.get(j)) >= threshold) union(parent, i, j);
            }
        }
        Map<Integer, List<Sticky>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(stickies.get(i));
        return groups.values().stream().filter(g -> g.size() > 1).toList();
    }

    public static String pairKey(String a, String b) {
        return a.compareTo(b) < 0 ? a + "|" + b : b + "|" + a;
    }

    // ---------- single-sticky evidence (the LLM makes the final label) ----------

    public static boolean looksLikeQuestion(String text) {
        String t = text == null ? "" : text.trim();
        return t.endsWith("?") || t.endsWith("？") || t.contains("怎麼辦") || t.endsWith("嗎");
    }

    public static List<String> techWordsIn(String text) {
        List<String> found = new ArrayList<>();
        if (text == null) return found;
        String lower = text.toLowerCase();
        for (String w : TECH_WORDS) if (lower.contains(w.toLowerCase())) found.add(w);
        return found;
    }

    // ---------- Process Modeling: missing triggers (PM3) ----------

    /**
     * Events with no Command sticky shortly to their left on roughly the same row, and Commands
     * with no Actor near them. A spatial heuristic: the team places Command and Actor left of the event.
     */
    public static List<Sticky> eventsMissingCommand(List<Sticky> all) {
        List<Sticky> commands = all.stream().filter(s -> s.type == StickyType.COMMAND).toList();
        List<Sticky> missing = new ArrayList<>();
        for (Sticky e : all) {
            if (e.type != StickyType.EVENT) continue;
            boolean found = commands.stream().anyMatch(c -> c.x < e.x && e.x - c.x < 450 && Math.abs(c.y - e.y) < 250);
            if (!found) missing.add(e);
        }
        return missing;
    }

    public static List<Sticky> commandsMissingActor(List<Sticky> all) {
        List<Sticky> actors = all.stream().filter(s -> s.type == StickyType.ACTOR).toList();
        List<Sticky> missing = new ArrayList<>();
        for (Sticky c : all) {
            if (c.type != StickyType.COMMAND) continue;
            boolean found = actors.stream().anyMatch(a -> Math.abs(a.x - c.x) < 300 && Math.abs(a.y - c.y) < 300);
            if (!found) missing.add(c);
        }
        return missing;
    }

    // ---------- Software Design: the two rules (SD3) and boundaries (SD4) ----------

    public record Violation(String rule, Sticky from, Sticky to, String suggestion) {
    }

    /** Event directly causing an event, or a command directly causing a command. */
    public static List<Violation> twoRules(Map<String, Sticky> byId, List<Link> links) {
        List<Violation> out = new ArrayList<>();
        for (Link l : links) {
            Sticky from = byId.get(l.fromId);
            Sticky to = byId.get(l.toId);
            if (from == null || to == null) continue;
            if (from.type == StickyType.EVENT && to.type == StickyType.EVENT)
                out.add(new Violation("事件→事件", from, to, "中間插入 Policy（例如「當…時就…」）或一個 Command"));
            if (from.type == StickyType.COMMAND && to.type == StickyType.COMMAND)
                out.add(new Violation("Command→Command", from, to, "中間插入產生的事件，或拆成兩個 Aggregate 之間的 Policy"));
        }
        return out;
    }

    public record CrossLink(Link link, Sticky from, Sticky to, String fromContext, String toContext) {
    }

    /** Links whose two ends sit in different bounded contexts. contextOf maps sticky id to context name. */
    public static List<CrossLink> crossContextLinks(Map<String, Sticky> byId, List<Link> links, Map<String, String> contextOf) {
        List<CrossLink> out = new ArrayList<>();
        for (Link l : links) {
            String a = contextOf.get(l.fromId);
            String b = contextOf.get(l.toId);
            if (a != null && b != null && !a.equals(b))
                out.add(new CrossLink(l, byId.get(l.fromId), byId.get(l.toId), a, b));
        }
        return out;
    }

    // ---------- Proper AI Speaking: "adding has slowed down" ----------

    /**
     * Provisional rule (to be tuned in the pilot): at least 5 minutes of brainstorming and 10 stickies,
     * and the last 2 minutes added fewer than 30% of the average 2-minute amount of the 10 minutes before.
     */
    public static boolean slowedDown(Collection<Long> firstSeen, long brainstormStart, long now) {
        if (now - brainstormStart < 5 * 60_000L || firstSeen.size() < 10) return false;
        long recent = firstSeen.stream().filter(t -> t > now - 2 * 60_000L).count();
        long before = firstSeen.stream().filter(t -> t <= now - 2 * 60_000L && t > now - 12 * 60_000L).count();
        double minutes = Math.min(10, (now - 2 * 60_000L - brainstormStart) / 60_000.0);
        if (minutes <= 0) return false;
        double avgPerTwoMinutes = before / minutes * 2;
        return avgPerTwoMinutes > 0 && recent < 0.3 * avgPerTwoMinutes;
    }

    public static List<Sticky> byX(List<Sticky> stickies) {
        return stickies.stream().sorted(Comparator.comparingDouble(s -> s.x)).toList();
    }

    // ---------- helpers ----------

    private static String normalize(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[\\s\\p{Punct}，。、？！：；「」（）]", "");
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new HashSet<>();
        if (s.length() == 1) out.add(s);
        for (int i = 0; i + 1 < s.length(); i++) out.add(s.substring(i, i + 2));
        return out;
    }

    private static int find(int[] p, int i) {
        while (p[i] != i) i = p[i] = p[p[i]];
        return i;
    }

    private static void union(int[] p, int a, int b) {
        p[find(p, a)] = find(p, b);
    }
}

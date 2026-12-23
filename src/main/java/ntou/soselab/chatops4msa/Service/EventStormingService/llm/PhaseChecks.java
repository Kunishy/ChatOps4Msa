package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan.Phase;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.oneLine;

/**
 * What the bot fixes in the phases of a timeline before anyone sees them, by code: which events may start or end a
 * phase. Each fix is described in fixes, shown once with the proposal. textOf gives a sticky's text by id.
 */
public final class PhaseChecks {

    private static final List<String> BRANCH_WORDS = List.of("退件", "退回", "駁回", "未錄取", "不錄取", "撤回", "取消",
            "未出席", "缺席", "改期", "延期", "婉拒", "拒絕", "失敗", "沒過", "未通過", "不通過", "放棄", "逾期", "作廢");

    private PhaseChecks() {
    }

    /** Written as a branch off the main line: rejected, withdrawn, cancelled, did not show up, ... */
    public static boolean branch(String text) {
        String t = text == null ? "" : text;
        return BRANCH_WORDS.stream().anyMatch(t::contains);
    }

    /** Can start or end a phase: not a branch, and not a question written on an orange sticky. */
    static boolean mainLine(String text) {
        String t = text == null ? "" : text.trim();
        return !branch(t) && !t.endsWith("？") && !t.endsWith("?");
    }

    /** A phase that starts with a branch gives that branch back to the phase before it. */
    static List<Phase> branchesBack(List<Phase> in, Function<String, String> textOf, List<String> fixes) {
        List<Phase> phases = new ArrayList<>(in);
        for (int k = 1; k < phases.size(); k++) {
            Phase p = phases.get(k), before = phases.get(k - 1);
            List<List<String>> columns = new ArrayList<>(p.columns()), moved = new ArrayList<>();
            while (columns.size() > 1 && columns.get(0).stream().allMatch(id -> branch(textOf.apply(id)))) moved.add(columns.remove(0));
            if (moved.isEmpty()) continue;
            List<List<String>> grown = new ArrayList<>(before.columns());
            grown.addAll(moved);
            phases.set(k - 1, before.withColumns(grown));
            phases.set(k, p.withColumns(columns));
            List<String> texts = moved.stream().flatMap(List::stream).map(id -> quoted(textOf.apply(id))).toList();
            fixes.add("「" + p.name() + "」開頭的分支" + String.join("、", texts) + "移回前一段「" + before.name() + "」，接在它分岔的那一段裡");
        }
        return phases;
    }

    /**
     * The start is the first main-line event in the phase's order; the end (the turning point the timeline is cut
     * after; other events may still follow it) is the model's choice when it is a main-line event of the phase,
     * otherwise the last main-line event; the scope is written from start and end.
     */
    static List<Phase> fix(List<Phase> in, Function<String, String> textOf, List<String> fixes) {
        List<Phase> phases = new ArrayList<>();
        for (Phase p : in) {
            String from = firstMainLine(p, textOf), to = p.to();
            if (!p.from().isEmpty() && p.has(p.from()) && !mainLine(textOf.apply(p.from())) && !from.equals(p.from()))
                fixes.add("「" + p.name() + "」的起點" + quoted(textOf.apply(p.from())) + notMainLine(textOf.apply(p.from()))
                        + "，改成" + quoted(textOf.apply(from)));
            if (to.isEmpty() || !p.has(to) || !mainLine(textOf.apply(to)) || p.columnOf(to) < p.columnOf(from)) {
                String fixed = lastMainLine(p, textOf);
                if (!to.isEmpty() && p.has(to) && !mainLine(textOf.apply(to)))
                    fixes.add("「" + p.name() + "」的終點" + quoted(textOf.apply(to)) + notMainLine(textOf.apply(to))
                            + "，改成主線的" + quoted(textOf.apply(fixed)));
                to = fixed;
            }
            boolean last = phases.size() + 1 == in.size();
            phases.add(new Phase(p.name(), p.columns(), scope(from, to, textOf, p.scope()), from, to, p.owners(), p.outcome(),
                    last ? "" : p.cut()));
        }
        return phases;
    }

    /** 「從「…」到「…」」; fallback when one of them is missing. */
    static String scope(String from, String to, Function<String, String> textOf, String fallback) {
        if (from == null || to == null || from.isEmpty() || to.isEmpty()) return fallback;
        String start = "「" + oneLine(textOf.apply(from), 24) + "」";
        return from.equals(to) ? start : "從" + start + "到「" + oneLine(textOf.apply(to), 24) + "」";
    }

    private static String firstMainLine(Phase p, Function<String, String> textOf) {
        for (List<String> c : p.columns()) for (String id : c) if (mainLine(textOf.apply(id))) return id;
        return p.columns().isEmpty() ? "" : p.columns().get(0).get(0);
    }

    private static String lastMainLine(Phase p, Function<String, String> textOf) {
        for (int i = p.columns().size() - 1; i >= 0; i--)
            for (String id : p.columns().get(i)) if (mainLine(textOf.apply(id))) return id;
        return p.columns().isEmpty() ? "" : p.columns().get(p.columns().size() - 1).get(0);
    }

    private static String notMainLine(String text) {
        return branch(text) ? "是分支" : "是問句，不是事件";
    }

    private static String quoted(String text) {
        return "「" + oneLine(text) + "」";
    }
}

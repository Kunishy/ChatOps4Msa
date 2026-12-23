package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import java.util.*;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;

/**
 * What people read of a flow chart: the draft in Discord with its question buttons, a Mermaid copy and the
 * Markdown kept with a locked version.
 */
public final class FlowText {

    private FlowText() {
    }

    /** Column of every node left to right (longest path from the start, loops back not counted). */
    public record Ranks(Map<String, Integer> rank, Set<String> back) {
        boolean isBack(FlowEdge e) {
            return back.contains(e.from + ">" + e.to);
        }
    }

    public static Ranks ranks(FlowChart c) {
        Map<String, List<FlowEdge>> outs = new HashMap<>();
        for (FlowEdge e : c.edges) outs.computeIfAbsent(e.from, k -> new ArrayList<>()).add(e);
        Set<String> back = new HashSet<>(), done = new HashSet<>(), onStack = new HashSet<>();
        Deque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{"start", 0});
        onStack.add("start");
        while (!stack.isEmpty()) {
            Object[] top = stack.peek();
            String id = (String) top[0];
            int i = (int) top[1];
            List<FlowEdge> es = outs.getOrDefault(id, List.of());
            if (i < es.size()) {
                top[1] = i + 1;
                String to = es.get(i).to;
                if (onStack.contains(to)) back.add(id + ">" + to);
                else if (!done.contains(to)) {
                    stack.push(new Object[]{to, 0});
                    onStack.add(to);
                }
            } else {
                stack.pop();
                onStack.remove(id);
                done.add(id);
            }
        }
        Map<String, Integer> rank = new HashMap<>(), indeg = new HashMap<>();
        for (FlowNode n : c.nodes) indeg.put(n.id, 0);
        for (FlowEdge e : c.edges) if (!back.contains(e.from + ">" + e.to)) indeg.merge(e.to, 1, Integer::sum);
        Deque<String> queue = new ArrayDeque<>();
        for (FlowNode n : c.nodes)
            if (indeg.get(n.id) == 0) {
                queue.add(n.id);
                rank.put(n.id, 0);
            }
        while (!queue.isEmpty()) {
            String id = queue.poll();
            for (FlowEdge e : outs.getOrDefault(id, List.of())) {
                if (back.contains(e.from + ">" + e.to)) continue;
                rank.merge(e.to, rank.get(id) + 1, Math::max);
                if (indeg.merge(e.to, -1, Integer::sum) == 0) queue.add(e.to);
            }
        }
        for (FlowNode n : c.nodes) rank.putIfAbsent(n.id, 0);
        return new Ranks(rank, back);
    }

    /** Nodes in reading order: by column, then lane, then as drafted. */
    static List<FlowNode> reading(FlowChart c, Ranks r) {
        Map<String, Integer> laneIndex = new HashMap<>();
        for (int i = 0; i < c.lanes.size(); i++) laneIndex.put(c.lanes.get(i).id, i);
        List<FlowNode> out = new ArrayList<>(c.nodes);
        Map<String, Integer> pos = new HashMap<>();
        for (int i = 0; i < c.nodes.size(); i++) pos.put(c.nodes.get(i).id, i);
        out.sort(Comparator.comparingInt((FlowNode n) -> r.rank().get(n.id))
                .thenComparingInt(n -> laneIndex.getOrDefault(n.lane, 99)).thenComparingInt(n -> pos.get(n.id)));
        return out;
    }

    private static final String NUMBERS = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳";

    static Map<String, String> numbers(FlowChart c, Ranks r) {
        Map<String, String> out = new HashMap<>();
        int n = 0;
        for (FlowNode x : reading(c, r))
            if ("ACTION".equals(x.kind)) {
                n++;
                out.put(x.id, n <= NUMBERS.length() ? String.valueOf(NUMBERS.charAt(n - 1)) : "(" + n + ")");
            }
        return out;
    }

    /** The draft as people read it in Discord. */
    public static String text(FlowChart c) {
        Ranks r = ranks(c);
        Map<String, String> num = numbers(c, r);
        Map<String, String> laneName = new HashMap<>();
        c.lanes.forEach(l -> laneName.put(l.id, l.name));
        StringBuilder sb = new StringBuilder("**流程圖草稿：" + c.name + "**（UML 活動圖）\n");
        if (!c.byLlm) sb.append("（這次 LLM 沒有給出可用的結果，路徑只照事件牆的欄位排。）\n");
        sb.append("橫條（誰在做）：").append(String.join("｜", c.lanes.stream().map(l -> l.name).toList())).append("\n");
        if (c.roleNames != null && c.rolesFromBoard)
            sb.append("（橫條照白板上的人員：").append(String.join("、", c.roleNames))
                    .append("；白板沒寫誰的步驟由 AI 分給他們。要改按［填參與角色］。）\n");
        else if (c.roleNames != null)
            sb.append("（主持人寫了參與的角色：").append(String.join("、", c.roleNames))
                    .append("。每一步是誰做由 AI 分配，白板上寫的「誰」只當參考；要改按［填參與角色］，清空就改回照白板寫的。）\n");
        else if (c.roles != null)
            sb.append("（主持人說這個流程有 ").append(c.roles).append(" 個人參與，角色名稱和誰做哪一步由 AI 分配，白板上寫的「誰」只當參考。")
                    .append("要改按［填參與角色］，清空就改回照白板寫的。）\n");
        else if (c.lanes.stream().anyMatch(l -> FlowWall.NO_LANE.equals(l.name)))
            sb.append("（有步驟還沒寫是誰做的，放在「").append(FlowWall.NO_LANE).append("」。主持人可以按［填參與角色］寫出這個流程有哪些人，")
                    .append("AI 會把每一步分給他們。）\n");
        List<FlowNode> read = reading(c, r);
        for (int i = 0; i < read.size(); i++) {
            FlowNode x = read.get(i);
            String next = i + 1 < read.size() ? read.get(i + 1).id : null;
            switch (x.kind) {
                case "ACTION" -> {
                    sb.append(num.get(x.id)).append(" 〔").append(laneName.getOrDefault(x.lane, "")).append("〕");
                    if (x.commandId != null) sb.append(x.text).append(" → ").append(x.eventText);
                    else sb.append(x.eventText).append("（還沒有指令）");
                    if (x.policy != null) sb.append("（自動：").append(x.policy).append("）");
                    List<FlowEdge> outs = FlowPaths.out(c, x.id);
                    if (outs.size() == 1 && !outs.get(0).to.equals(next)) sb.append(" → ").append(target(c, outs.get(0), r, num));
                    sb.append("\n");
                    for (String note : x.notes) sb.append("　　").append(note).append("\n");
                }
                case "DECISION" -> {
                    sb.append("◇ ").append(x.text).append("\n　");
                    List<String> ways = new ArrayList<>();
                    for (FlowEdge e : FlowPaths.out(c, x.id)) ways.add("［" + e.guard + "］→ " + target(c, e, r, num));
                    sb.append(String.join("　", ways)).append("\n");
                }
                case "FORK" -> sb.append("▮ 同時進行：").append(String.join("、",
                        FlowPaths.out(c, x.id).stream().map(e -> target(c, e, r, num)).toList())).append("\n");
                case "JOIN" -> sb.append("▮ 都完成後 → ").append(String.join("、",
                        FlowPaths.out(c, x.id).stream().map(e -> target(c, e, r, num)).toList())).append("\n");
                default -> {
                }
            }
        }
        if (!c.warnings.isEmpty()) {
            sb.append("\n想一想：\n");
            c.warnings.forEach(w -> sb.append("- ").append(w).append("\n"));
        }
        List<FlowQuestion> open = c.questions.stream().filter(q -> q.answer == null).toList();
        if (!open.isEmpty()) {
            sb.append("\n❓ 待確認（照下面按鈕的順序，大家都可以按）：\n");
            int k = 0;
            for (FlowQuestion q : c.questions) {
                k++;
                if (q.answer != null) continue;
                FlowEdge now = FlowPaths.out(c, q.about).stream().findFirst().orElse(null);
                sb.append(k).append(". ").append(q.text)
                        .append(now == null ? "" : "（圖上先畫成：" + optionText(c, q, now.to) + "）").append("\n");
            }
        }
        sb.append("\n主持人按［畫到白板］會開一個「").append(FlowWall.FRAME_PREFIX).append(c.name).append("」白板框來畫；")
                .append("順序照事件牆由左到右，要改順序請先用 /storming timeline arrange 重排，再用 /storming uml 重新起草。");
        return sb.toString();
    }

    private static String target(FlowChart c, FlowEdge e, Ranks r, Map<String, String> num) {
        FlowNode t = FlowPaths.node(c, e.to);
        return switch (t.kind) {
            case "END" -> "◎ 結束";
            case "ACTION" -> (r.isBack(e) ? "回到 " : "") + num.get(t.id);
            case "DECISION" -> "◇ " + t.text;
            case "FORK" -> "▮ 同時進行";
            case "JOIN" -> "▮ 匯合";
            default -> t.id;
        };
    }

    /** Words on a button and in a reply for one place a path can go. */
    static String optionText(FlowChart c, FlowQuestion q, String to) {
        if ("end".equals(to)) return "流程結束";
        FlowNode t = FlowPaths.node(c, to), about = FlowPaths.node(c, q.about);
        if ("DECISION".equals(t.kind)) return "往下到「" + Texts.oneLine(t.text, 12) + "」";
        if ("FORK".equals(t.kind)) return "往下到同時進行的那一段";
        return (t.column < about.column ? "回到「" : "接到「") + Texts.oneLine(t.text, 12) + "」";
    }

    /**
     * Rows of buttons: one row per open question (st:{session}:fl:{flow}:q:{i}:{k}), then draw or skip.
     * Discord allows five rows, so at most four questions.
     */
    public static List<ActionRow> rows(Session s, FlowChart c) {
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < c.questions.size() && rows.size() < FlowPaths.MAX_QUESTIONS; i++) {
            FlowQuestion q = c.questions.get(i);
            if (q.answer != null) continue;
            List<Button> bs = new ArrayList<>();
            for (int k = 0; k < q.options.size() && k < 4; k++)
                bs.add(Button.secondary(StormIds.button(s, "fl", c.id, "q", String.valueOf(i), String.valueOf(k)),
                        (i + 1) + ". " + StormKit.truncate(optionText(c, q, q.options.get(k)), 70)));
            rows.add(ActionRow.of(bs));
        }
        rows.add(ActionRow.of(Button.primary(StormIds.button(s, "fl", c.id, "apply"), "畫到白板"),
                Button.secondary(StormIds.button(s, "fl", c.id, "skip"), "先不畫"),
                Button.secondary(StormIds.button(s, "fl", c.id, "roles"), "填參與角色")));
        return rows;
    }

    // Mermaid copy
    /** The diagram as a Mermaid flowchart (lanes as subgraphs), for the Markdown export. */
    public static String mermaid(FlowChart c) {
        StringBuilder sb = new StringBuilder("flowchart LR\n");
        Map<String, List<FlowNode>> byLane = new LinkedHashMap<>();
        c.lanes.forEach(l -> byLane.put(l.id, new ArrayList<>()));
        for (FlowNode n : c.nodes) if (!"END".equals(n.kind)) byLane.computeIfAbsent(n.lane, k -> new ArrayList<>()).add(n);
        Map<String, String> laneName = new HashMap<>();
        c.lanes.forEach(l -> laneName.put(l.id, l.name));
        Map<String, String> endLane = new HashMap<>();
        for (FlowEdge e : c.edges) if ("end".equals(e.to)) endLane.put("fin_" + e.from, FlowPaths.node(c, e.from).lane);
        for (Map.Entry<String, List<FlowNode>> e : byLane.entrySet()) {
            sb.append("  subgraph ").append(e.getKey()).append("[\"").append(esc(laneName.getOrDefault(e.getKey(), ""))).append("\"]\n");
            for (FlowNode n : e.getValue()) sb.append("    ").append(mermaidNode(n)).append("\n");
            endLane.forEach((id, lane) -> {
                if (lane != null && lane.equals(e.getKey())) sb.append("    ").append(id).append("(((\"結束\")))\n");
            });
            sb.append("  end\n");
        }
        for (FlowEdge e : c.edges) {
            String to = "end".equals(e.to) ? "fin_" + e.from : mid(e.to);
            sb.append("  ").append(mid(e.from)).append(" -->")
                    .append(e.guard == null || e.guard.isBlank() ? " " : "|\"" + esc(e.guard) + "\"| ").append(to).append("\n");
        }
        return sb.toString();
    }

    private static String mermaidNode(FlowNode n) {
        String id = mid(n.id);
        return switch (n.kind) {
            case "START" -> id + "((\"開始\"))";
            case "DECISION" -> id + "{\"" + esc(n.text) + "\"}";
            case "FORK" -> id + "{{\"同時進行\"}}";
            case "JOIN" -> id + "{{\"都完成後\"}}";
            default -> id + "[\"" + esc(n.commandId != null ? n.text + "<br/>→ " + n.eventText : n.eventText)
                    + (n.policy != null ? "<br/>（自動：" + esc(n.policy) + "）" : "") + "\"]";
        };
    }

    /** "end" is a Mermaid keyword; node ids get a prefix. */
    private static String mid(String id) {
        return "n_" + id;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\"", "#quot;").replace("\n", " ");
    }

    /** The Markdown file attached when a diagram is drawn, and the section in the version export. */
    public static String markdown(FlowChart c) {
        return markdown(c, "流程圖：" + c.name);
    }

    public static String markdown(FlowChart c, String heading) {
        StringBuilder sb = new StringBuilder("## " + heading + "\n\n");
        sb.append("UML 活動圖風格：橫條是誰在做，◇ 是分岔（箭頭上寫條件），▮ 是同時進行。\n\n");
        sb.append("```mermaid\n").append(mermaid(c)).append("```\n");
        List<FlowQuestion> open = c.questions.stream().filter(q -> q.answer == null).toList();
        if (!open.isEmpty()) {
            sb.append("\n還沒確認的路徑：\n");
            for (FlowQuestion q : open) {
                FlowEdge now = FlowPaths.out(c, q.about).stream().findFirst().orElse(null);
                sb.append("- ").append(q.text).append(now == null ? "" : "（先畫成：" + optionText(c, q, now.to) + "）").append("\n");
            }
        }
        if (!c.warnings.isEmpty()) {
            sb.append("\n想一想：\n");
            c.warnings.forEach(w -> sb.append("- ").append(w).append("\n"));
        }
        return sb.toString();
    }
}

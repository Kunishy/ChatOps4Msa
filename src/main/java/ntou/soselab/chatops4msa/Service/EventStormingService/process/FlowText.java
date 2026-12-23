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

    /** Steps numbered as {@link #text} tells them: the main line, and at each diamond the ways that leave it. */
    private static Map<String, String> numbers(FlowChart c, List<FlowNode> main) {
        Map<String, String> out = new HashMap<>();
        for (FlowNode x : main) {
            if ("ACTION".equals(x.kind)) out.put(x.id, number(out.size()));
            for (List<FlowNode> way : ways(c, x)) for (FlowNode step : way) out.put(step.id, number(out.size()));
        }
        return out;
    }

    private static String number(int before) {
        return before < NUMBERS.length() ? String.valueOf(NUMBERS.charAt(before)) : "(" + (before + 1) + ")";
    }

    /** The steps of each way that leaves the main line at this diamond. */
    private static List<List<FlowNode>> ways(FlowChart c, FlowNode diamond) {
        List<List<FlowNode>> out = new ArrayList<>();
        if (!"DECISION".equals(diamond.kind)) return out;
        for (FlowEdge e : FlowPaths.out(c, diamond.id)) {
            List<FlowNode> way = new ArrayList<>();
            for (FlowNode x = FlowPaths.node(c, e.to); x.side; x = FlowPaths.node(c, FlowPaths.out(c, x.id).get(0).to)) way.add(x);
            if (!way.isEmpty()) out.add(way);
        }
        return out;
    }

    /** The draft as people read it in Discord. */
    public static String text(FlowChart c) {
        Ranks r = ranks(c);
        List<FlowNode> main = reading(c, r).stream().filter(x -> !x.side).toList();
        Map<String, String> num = numbers(c, main);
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
        boolean commands = c.nodes.stream().anyMatch(x -> x.commandId != null);
        int part = -1;
        for (FlowNode x : main) {
            if (!c.phases.isEmpty() && x.phase != part && !"END".equals(x.kind)) {
                part = x.phase;
                sb.append("\n**").append(c.phases.get(part)).append("**\n");
            }
            switch (x.kind) {
                case "ACTION" -> {
                    sb.append(step(x, num, laneName, commands)).append("\n");
                    for (String note : x.notes) sb.append("　　").append(note).append("\n");
                }
                case "DECISION" -> {
                    sb.append("◇ ").append(x.text).append("\n");
                    for (List<FlowNode> way : ways(c, x)) {
                        String guard = c.edges.stream().filter(e -> e.to.equals(way.get(0).id)).findFirst().orElseThrow().guard;
                        FlowEdge last = FlowPaths.out(c, way.get(way.size() - 1).id).get(0);
                        sb.append("　［").append(guard).append("］→ ")
                                .append(String.join(" → ", way.stream().map(s -> step(s, num, laneName, commands)).toList()))
                                .append(" → ").append(target(c, last, r, num)).append("\n");
                        for (FlowNode s : way) for (String note : s.notes) sb.append("　　").append(note).append("\n");
                    }
                    FlowPaths.out(c, x.id).stream().filter(e -> !FlowPaths.node(c, e.to).side).forEach(e ->
                            sb.append("　［").append(e.guard).append("］→ ").append("end".equals(e.to) ? "◎ 結束" : "往下").append("\n"));
                }
                case "FORK" -> sb.append("▮ 同時進行：\n");
                case "JOIN" -> sb.append("▮ 都完成後往下\n");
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

    /** One step on a line; that it has no command yet is only worth saying when others have one. */
    private static String step(FlowNode x, Map<String, String> num, Map<String, String> laneName, boolean commands) {
        return num.get(x.id) + " 〔" + laneName.getOrDefault(x.lane, "") + "〕"
                + (x.commandId != null ? x.text + " → " + x.eventText : x.eventText + (commands ? "（還沒有指令）" : ""))
                + (x.policy != null ? "（自動：" + x.policy + "）" : "");
    }

    private static String target(FlowChart c, FlowEdge e, Ranks r, Map<String, String> num) {
        FlowNode t = FlowPaths.node(c, e.to);
        return switch (t.kind) {
            case "END" -> "◎ 結束";
            case "ACTION" -> (r.isBack(e) ? "回到 " : "接 ") + num.get(t.id);
            default -> "接 ▮ 同時進行";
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

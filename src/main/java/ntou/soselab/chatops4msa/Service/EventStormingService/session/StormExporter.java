package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.design.AggregateCanvases;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowPaths;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowText;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Turns a locked version into Markdown (for people) and a Mermaid context map (for SD).
 * JSON export is done with the store's ObjectMapper.
 */
public final class StormExporter {

    private StormExporter() {
    }

    public static String markdown(Version v, Map<String, Integer> votes) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(v.id).append("\n\n");
        sb.append("- 鎖定時間：").append(new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(v.lockedAt))).append("\n");
        sb.append("- 主軸：").append(v.focus == null ? "（未提供）" : v.focus).append("\n\n");
        if (v.summary != null && !v.summary.isBlank()) sb.append("## 討論摘要（待確認）\n\n").append(v.summary).append("\n\n");

        sb.append("## 事件時間軸\n\n");
        int i = 1;
        for (Sticky s : StormRules.byX(v.stickies.stream().filter(s -> s.type == StickyType.EVENT).toList()))
            sb.append(i++).append(". ").append(s.text).append("\n");

        sb.append("\n## Hot Spot 與投票\n\n");
        for (Sticky s : v.stickies.stream().filter(s -> s.type == StickyType.HOTSPOT).toList())
            sb.append("- ").append(s.text).append("（").append(votes.getOrDefault(s.id, 0)).append(" 票）\n");

        sb.append("\n## 待查問題與待辦\n\n");
        for (OpenItem o : v.openItems)
            sb.append("- [").append(o.status).append("] ").append(o.text)
                    .append(o.ownerId == null ? "" : "（負責人 <@" + o.ownerId + ">" + (o.due == null ? "" : "，期限 " + o.due) + "）")
                    .append(o.acceptedBy == null ? "" : "（由 <@" + o.acceptedBy + "> 接受風險）").append("\n");
        if (!v.deferredQuestions.isEmpty()) {
            sb.append("\n## 留給下一場的問題\n\n");
            for (String q : v.deferredQuestions) sb.append("- ").append(q).append("\n");
        }

        if (!v.groups.isEmpty()) {
            Map<String, Sticky> byId = new HashMap<>();
            for (Sticky s : v.stickies) byId.put(s.id, s);
            sb.append("\n## Aggregate 候選\n\n");
            for (Group g : v.groups) {
                if ("REVISED".equals(g.status)) continue;   // the AI's newer version is listed instead
                sb.append("- **").append(g.name).append("**（").append(g.status).append("）：");
                List<String> names = new ArrayList<>();
                for (String id : g.stickyIds) names.add(byId.containsKey(id) ? byId.get(id).text : id);
                sb.append(String.join("、", names)).append("。理由：").append(g.reason).append("\n");
            }
        }
        if (v.canvases != null && !AggregateCanvases.latest(v.canvases).isEmpty()) {
            sb.append("\n## Aggregate 設計畫布\n\n");
            for (AggregateCanvas c : AggregateCanvases.latest(v.canvases)) {
                List<String> kept = c.rules.stream().filter(AggregateCanvases::kept).map(r -> r.text).toList();
                List<String> asked = c.rules.stream().filter(AggregateCanvases::pending).map(r -> r.text).toList();
                sb.append("- **").append(c.name).append("**（").append("DRAWN".equals(c.status) ? "已畫到白板" : "草稿").append("）狀態：")
                        .append(String.join(" → ", c.states)).append("；一定要守的規則：").append(kept.isEmpty() ? "無" : String.join("；", kept))
                        .append(asked.isEmpty() ? "" : "；待確認：" + String.join("；", asked)).append("\n");
            }
        }
        FlowChart flow = v.flows == null ? null : FlowPaths.latest(v.flows);
        if (flow != null)
            sb.append("\n").append(FlowText.markdown(flow, "流程圖：" + flow.name + "（" + ("DRAWN".equals(flow.status) ? "已畫到白板" : "草稿") + "）"));
        if (!v.contexts.isEmpty()) {
            sb.append("\n## Bounded Context\n\n");
            for (BoundedContext c : v.contexts) sb.append("- ").append(c.name).append("：").append(String.join("、", c.groupNames))
                    .append(c.why == null || c.why.isBlank() ? "" : "（" + c.why + "）").append("\n");
        }

        sb.append("\n## 決策紀錄\n\n");
        for (Decision d : v.decisions)
            sb.append("- ").append(d.type).append(" ").append(d.choice == null ? "" : d.choice)
                    .append(d.privately ? "（作者私下決定）\n"
                            : (d.reason == null ? "" : "（理由：" + d.reason + "）") + " by <@" + d.byDiscordId + ">\n");
        return sb.toString();
    }
}

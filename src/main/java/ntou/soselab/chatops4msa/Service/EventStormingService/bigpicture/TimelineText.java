package ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture;

import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Mode;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.StickyType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** What the room reads in Discord about a proposed timeline. */
final class TimelineText {

    private TimelineText() {
    }

    private static final int PHASE_LINE_LIMIT = 120;

    /**
     * The proposal message: each phase with where it starts and ends, who does it, what it produces and why
     * it is cut there, what the bot already fixed itself, what will not go on the timeline, and what applying
     * will move. People only decide (the buttons and menus under it).
     */
    static String proposal(TimelinePlan plan, List<Sticky> board, TimelineLayout.Result layout, Mode mode) {
        Map<String, Sticky> byId = new HashMap<>();
        for (Sticky s : board) byId.put(s.id, s);
        StringBuilder sb = new StringBuilder();
        sb.append("我把流程切成 ").append(plan.phases().size()).append(" 段，共 ").append(plan.eventCount())
                .append(" 張事件，由左到右：");
        for (int i = 0; i < plan.phases().size(); i++) sb.append(phase(plan, i, byId));
        if (mode == Mode.NOVICE)
            sb.append("\n\n（「／」＝同一欄上下疊：意思相同或同時發生；✂＝關鍵事件，流程在那裡轉折。）");

        if (!plan.fixes().isEmpty()) {
            sb.append("\n\n我先自己修正了：");
            for (String f : plan.fixes()) sb.append("\n・").append(f);
        }
        if (!plan.off().isEmpty()) {
            sb.append("\n\n不排進時間軸的 ").append(plan.off().size()).append(" 張（放到時間軸下方，不刪除）：");
            sb.append(String.join("、", plan.off().stream().map(o -> text(byId, o.id())).toList()));
        }
        if (!plan.wrongColor().isEmpty()) {
            sb.append("\n\n不是橙色但讀起來是事件，排進了時間軸（顏色沒改）：");
            sb.append(String.join("、", plan.wrongColor().stream().map(id -> text(byId, id)).toList()));
        }
        if (!plan.unsure().isEmpty()) {
            sb.append("\n\n段內先後拿不準的 ").append(plan.unsure().size()).append(" 張（套用後可以在白板上調）：");
            sb.append(String.join("、", plan.unsure().stream().map(u -> text(byId, u.id())).toList()));
        }
        int attached = (int) plan.attach().keySet().stream().filter(byId::containsKey).count();
        long others = board.stream().filter(s -> s.type != StickyType.EVENT && !plan.wrongColor().contains(s.id)
                && String.valueOf(s.parentFrameId).equals(String.valueOf(layout.frameId()))).count();
        if (others > 0)
            sb.append("\n\n其他顏色的 ").append(others).append(" 張：").append(attached)
                    .append(" 張跟著事件移動，其餘放到時間軸下方。");
        sb.append("\n\n套用會移動 ").append(layout.moves().size()).append(" 張、加段名和分隔線（只改位置，不刪除）");
        if (layout.growsFrame())
            sb.append("，白板框加大到 ").append(Math.round(layout.newWidth())).append("×").append(Math.round(layout.newHeight()));
        sb.append("，可以 /storming undo 還原。");
        if (!layout.notInFrame().isEmpty())
            sb.append("有 ").append(layout.notInFrame().size()).append(" 張事件不在同一個白板框裡，不會移動。");
        return sb.toString();
    }

    private static String phase(TimelinePlan plan, int i, Map<String, Sticky> byId) {
        TimelinePlan.Phase p = plan.phases().get(i);
        StringBuilder sb = new StringBuilder("\n\n**").append(i + 1).append(". ").append(p.name()).append("**（").append(p.size()).append(" 張）");
        sb.append(p.scope());
        if (p.size() > TimelinePlan.MAX_PHASE) sb.append("　⚠ 偏大，可以再切");
        else if (p.size() < TimelinePlan.MIN_PHASE && plan.phases().size() > 1) sb.append("　⚠ 偏小，可以和隔壁合併");
        List<String> facts = new ArrayList<>();
        if (!p.owners().isEmpty()) facts.add("主要的人：" + p.owners());
        if (!p.outcome().isEmpty()) facts.add("成果：" + p.outcome());
        if (!facts.isEmpty()) sb.append("\n　").append(String.join("｜", facts));
        String line = String.join(" → ", p.columns().stream()
                .map(c -> String.join("／", c.stream().map(id -> text(byId, id)).toList())).toList());
        sb.append("\n　事件：").append(line.length() > PHASE_LINE_LIMIT ? line.substring(0, PHASE_LINE_LIMIT) + "…" : line);
        if (i + 1 < plan.phases().size() && !p.to().isEmpty())
            sb.append("\n　✂ 切在「").append(text(byId, p.to())).append("」之後").append(p.cut().isEmpty() ? "" : "：" + p.cut());
        return sb.toString();
    }

    /** The questions only people can answer: which of two phases an event belongs to. Null when there are none. */
    static String questions(TimelinePlan plan, List<Sticky> board) {
        List<TimelinePlan.Question> open = plan.openQuestions();
        if (open.isEmpty()) return null;
        Map<String, Sticky> byId = new HashMap<>();
        for (Sticky s : board) byId.put(s.id, s);
        StringBuilder sb = new StringBuilder("這 " + open.size() + " 題請大家選（沒人選就照我的判斷）：");
        int n = 1;
        for (TimelinePlan.Question q : plan.questions()) {
            if (q.answered()) continue;
            TimelinePlan.Phase a = plan.phases().get(q.phase()), b = plan.phases().get(q.alt());
            sb.append("\n").append(n++).append(". 「").append(text(byId, q.id())).append("」放第 ").append(q.phase() + 1)
                    .append(" 段「").append(a.name()).append("」還是第 ").append(q.alt() + 1).append(" 段「").append(b.name()).append("」？")
                    .append(q.why().isEmpty() ? "" : "（" + q.why() + "）");
        }
        return sb.toString();
    }

    private static String text(Map<String, Sticky> byId, String id) {
        Sticky s = byId.get(id);
        return s == null ? "（已不在白板上）" : s.text;
    }
}

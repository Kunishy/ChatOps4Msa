package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;

import java.util.List;

/**
 * What happens in each step: what the people do, what the bot does and the commands that help. Posted when a
 * step starts (the same in novice and familiar mode), told to someone who asks the bot privately "what should I
 * do now", and given to the LLM as context for private answers. Pure, so it can be checked without Discord.
 */
public final class StepGuide {

    private static final String HOTSPOT_ADD = "`/storming hotspot add`";

    private StepGuide() {
    }

    /** What the people do in the step, in one sentence. */
    public static String whatToDo(Step step) {
        return switch (step) {
            case BP_SETUP -> "主持人用 `/storming join` 加人，大家投票選模式。";
            case BP_BRAINSTORM -> "在 Miro 貼橘色便利貼，寫業務上發生的事（例如「履歷已投遞」），先不討論、不排序。";
            case BP_GAPS -> "看 bot 問的缺口，漏掉的事件補貼上去。";
            case BP_TIMELINE -> "回答整理便利貼的問題，再看 bot 切的段落；主持人決定怎麼切、要不要套用到白板。";
            case BP_PEOPLE -> "看 AI 猜的人員（黃）和外部系統（淺黃）：對就由主持人貼到白板，不對就提出修改，也可以自己貼。";
            case BP_HOTSPOTS -> "有疑問或爭議的地方貼粉紅色 Hot Spot，標出改變流程走向的關鍵事件。";
            case BP_VOTING -> "每人 " + StepRunner.HOTSPOT_VOTES + " 票，投給最想先處理的 Hot Spot。";
            case PM_SETUP -> "主持人用 `/storming join` 加人，大家投票選模式；看 AI 起草的範圍，主持人確認。";
            case PM_EVENTS -> "把範圍內的事件寫細貼上白板，先不討論、不排序。";
            case PM_TRIGGERS -> "替每個事件補上 Command（藍，貼在事件左邊）、按的人（黃）、看的資料（綠）和自動規則（紫）。";
            case PM_EXCEPTIONS -> "想想出錯、取消、逾時會怎樣，補上事件或 Hot Spot。";
            case PM_FLOW -> "看 bot 畫的流程圖，回答分岔怎麼走；主持人決定要不要畫到白板。";
            case PM_CONFIRM -> "領域專家逐段確認事件牆。";
            case SD_REVIEW -> "主持人用 `/storming join` 加人，大家投票選模式，再一起看一遍事件牆。";
            case SD_AGGREGATES -> "看 AI 分的 Aggregate 候選：主持人逐群接受或拒絕；要改就按［提出修改］告訴 AI。";
            case SD_RULES -> "看 bot 找到的地方，需要的話調整白板。";
            case SD_CANVAS -> "回答設計畫布的問題（規則、流量、大小），主持人決定要不要畫到白板。";
            case SD_CONTEXTS -> "看 AI 劃的 Bounded Context：對就由主持人按［採用］，不對就按［提出修改］。";
            case SD_EXPORT -> "看 bot 產生的 user story 和 Given-When-Then，人工審過才用。";
            case CLOSED -> "這場已經結束並鎖定。";
        };
    }

    /** What the bot does in the step on its own, with the buttons it posts; null when it does nothing. */
    public static String botDoes(Step step) {
        return switch (step) {
            case BP_SETUP -> "貼範例和模式投票（多數決）。";
            case PM_SETUP -> "貼範例和模式投票，並依主軸起草範圍（［範圍確認］［提出修改］）。";
            case SD_REVIEW -> "貼範例和模式投票；有上一場就列出沒做完的事。";
            case BP_BRAINSTORM, PM_EVENTS -> "只記錄不說話；新增變慢時問主持人要不要結束。";
            case BP_GAPS -> "提出可能漏掉的事件（［補上了］／［沒人知道，列為待查］）。";
            case BP_TIMELINE -> "先問重複和雜訊；答完（或主持人按［開始排時間軸］）就切段、排順序，主持人按［全部照這樣，套用到白板］才會動白板。";
            case BP_PEOPLE -> "AI 猜誰做哪些事、碰到哪些外部系統（［貼到白板］［提出修改］［我們自己貼］）。";
            case BP_HOTSPOTS -> "列出關鍵事件；整理時像問題的便利貼，會問要不要改成 Hot Spot。";
            case BP_VOTING -> "每個 Hot Spot 一顆投票按鈕；投票時不提新問題。";
            case PM_TRIGGERS -> "列出還缺 Command、人、資料或規則的事件，補好按［重新檢查］。";
            case PM_EXCEPTIONS -> "問可能漏掉的例外，列出還沒解決的 Hot Spot。";
            case PM_FLOW -> "照事件牆畫 UML 活動圖草稿；橫條照白板上的人員，沒寫誰的步驟由 AI 分給他們。";
            case PM_CONFIRM -> "把事件牆分段貼出來，每段一顆［確認這一段］。";
            case SD_AGGREGATES -> "AI 把事件分成幾群並附理由；有人提出修改就照著改一版，白板改過可按［重新分群］。";
            case SD_RULES -> "檢查「事件直接接事件」和「Command 直接接 Command」。";
            case SD_CANVAS -> "替每個接受的 Aggregate 起草設計畫布，不確定的規則會問；可按［重新起草這個］或［重新起草全部畫布］。";
            case SD_CONTEXTS -> "AI 把接受的 Aggregate 分成幾個 Context，附理由和跨界的地方；採用後列出每個跨界要怎麼接，畫出 Context 關係圖。";
            case SD_EXPORT -> "產生 user story 和 Given-When-Then 草稿。";
            case CLOSED -> null;
        };
    }

    /** The commands that help in the step, each "`/storming …` what for". Empty when Miro and the buttons are enough. */
    public static List<String> commands(Step step) {
        return switch (step) {
            case BP_SETUP, PM_SETUP, SD_REVIEW -> List.of(
                    "`/storming join` 加人（主持人從伺服器選；其他人打就是自己加入）",
                    "`/storming role` 指定領域專家或觀察者");
            case BP_TIMELINE -> List.of("`/storming timeline arrange` 補了事件或想重來時重切");
            case BP_HOTSPOTS, PM_EXCEPTIONS -> List.of(HOTSPOT_ADD + " 記 Hot Spot（可填 `owner:` 負責人、`due:` 期限）");
            case BP_VOTING -> List.of("`/storming close` 投完後結束並鎖定");
            case PM_FLOW -> List.of("`/storming uml` 重畫（`roles:` 可寫參與的角色或人數）");
            case PM_CONFIRM -> List.of("`/storming close` 確認完結束並鎖定", "`/storming fix` 鎖定後的小修正");
            case SD_RULES -> List.of("`/storming check rules` 調整後重新檢查");
            case SD_CONTEXTS -> List.of("`/storming context add name:<Context 名稱> contains:<Aggregate,Aggregate>` 自己劃一個（同名會覆蓋）");
            case SD_EXPORT -> List.of("`/storming export backlog` 重新產生", "`/storming close` 結束並鎖定");
            case BP_BRAINSTORM, BP_GAPS, BP_PEOPLE, PM_EVENTS, PM_TRIGGERS, SD_AGGREGATES, SD_CANVAS, CLOSED -> List.of();
        };
    }

    /** Commands that work in every step: said once on the opening card, not at every step. */
    public static final String ANYTIME = "隨時可用：" + HOTSPOT_ADD + " 記疑問｜`/storming undo` 還原（`/storming history` 看紀錄）｜私訊我問「現在要做什麼」";

    /**
     * The message that opens a step, the same in novice and familiar mode: what the people do, what the bot does
     * and the commands that help. readsBoard false (a demo board): the bot asks nothing, so its part is left out.
     */
    public static String intro(Step step, boolean readsBoard) {
        List<Step> steps = Step.stepsOf(step.stage);
        int n = steps.indexOf(step) + 1;
        StringBuilder sb = new StringBuilder("**▶ ").append(StormOpening.number(n - 1)).append(step.label).append("**（第 ")
                .append(n).append("／").append(steps.size()).append(" 步）");
        sb.append("\n你們：").append(whatToDo(step));
        String bot = botDoes(step);
        if (readsBoard && bot != null) sb.append("\nbot：").append(bot);
        List<String> commands = commands(step);
        if (commands.size() == 1) sb.append("\n指令：").append(commands.get(0));
        else if (!commands.isEmpty()) {
            sb.append("\n指令：");
            commands.forEach(c -> sb.append("\n- ").append(c));
        }
        return sb.toString();
    }
}

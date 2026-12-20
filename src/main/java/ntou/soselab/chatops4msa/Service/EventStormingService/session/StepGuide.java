package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;

import java.util.ArrayList;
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

    /** What the people do in the step, in one or two sentences. */
    public static String whatToDo(Step step) {
        return switch (step) {
            case BP_SETUP -> "主持人用 /storming join 從伺服器選人加進來（其他人也可以自己打 /storming join）；想讓 bot 認出自己寫的便利貼，可以按［對應我的 Miro 帳號］（選填）。大家投票選新手或熟悉模式。";
            case BP_BRAINSTORM -> "在 Miro 上貼橘色便利貼，寫業務上會發生的事，用「已經發生」的寫法（例如「履歷已投遞」）。先不用討論、不用排順序。";
            case BP_GAPS -> "看 bot 問的缺口，有漏掉的事件就補貼上去。";
            case BP_CLEANUP -> "回答 bot 對便利貼的問題：重複的要不要合併、超出範圍或看不懂的怎麼處理。";
            case BP_TIMELINE -> "看 bot 切的段落和順序，回答它不確定的地方；主持人決定段落要不要合併或再切、要不要套用到白板。";
            case BP_PEOPLE -> "在事件旁補上會用到的人（黃色）和外部系統（淺黃色），回答 bot 對順序的問題。";
            case BP_HOTSPOTS -> "有疑問、有爭議或還不清楚的地方貼粉紅色 Hot Spot，並標出改變流程走向的關鍵事件。";
            case BP_VOTING -> "每人 " + StepRunner.HOTSPOT_VOTES + " 票，投給最想先處理的 Hot Spot，再按一次可以取消。";
            case PM_SETUP -> "主持人用 /storming join 加人，大家投票選模式；主持人說明這次要拉近哪一段流程（開場填的 focus 就是主軸），大家確認範圍。";
            case PM_EVENTS -> "把這一段的事件寫細，貼在白板上。先不用討論、不用排順序。";
            case PM_TRIGGERS -> "替每個事件補上造成它的 Command（藍色，貼在事件左邊）、按的人（黃色）、看的資料（綠色）和自動規則（紫色）。";
            case PM_EXCEPTIONS -> "想想出錯、取消、逾時的時候會怎樣，補上事件或 Hot Spot，回答 bot 的缺口問題。";
            case PM_FLOW -> "看 bot 畫的流程圖，回答分岔要怎麼走。主持人可以按［填參與角色］寫出有哪些人（例如 HR、候選人、面試官），讓 AI 分配誰做哪一步，再決定要不要畫到白板。";
            case PM_CONFIRM -> "領域專家逐段確認事件牆，確認後按按鈕。";
            case SD_REVIEW -> "主持人用 /storming join 加人，大家投票選模式；再一起看一遍白板上的事件牆，有問題先提出來。";
            case SD_AGGREGATES -> "看 bot 提出的 Aggregate 候選和理由，主持人逐群接受、修改或拒絕。";
            case SD_RULES -> "看 bot 檢查出來的地方，需要的話調整白板。";
            case SD_CANVAS -> "回答 Aggregate 設計畫布的問題（規則、流量、大小），主持人決定要不要畫到白板。";
            case SD_CONTEXTS -> "用 /storming context add 把 Aggregate 分到 Bounded Context。";
            case SD_EXPORT -> "看 bot 產生的 user story 和 Given-When-Then 草稿，人工審過才用。";
            case CLOSED -> "這場已經結束並鎖定。";
        };
    }

    /** What the bot does in the step on its own, with the buttons it posts; null when it does nothing. */
    public static String botDoes(Step step) {
        return switch (step) {
            case BP_SETUP, PM_SETUP -> "貼範例白板和模式投票。主持人按［結束投票］或［下一步］時決定模式（多數決，平手由主持人決定）。";
            case SD_REVIEW -> "貼範例白板和模式投票；有上一場的話，列出上一場沒做完的事。主持人按［結束投票］或［下一步］時決定模式。";
            case BP_BRAINSTORM, PM_EVENTS -> "只記錄、不說話。新增的便利貼明顯變少時，問主持人要不要結束（［結束］／［再等等］）。";
            case BP_GAPS -> "讀白板，提出可能漏掉的事件；每題按［補上了］或［沒人知道，列為待查］。";
            case BP_CLEANUP -> "找出重複、顏色貼錯、超出主軸或看不懂的便利貼來問（［合併］［保留］［跳過］、［改成橙色］等）；跟寫法有關的會私訊作者本人。";
            case BP_TIMELINE -> "把事件切段、排順序（大約半分鐘）。選單可以合併兩段或把一段再切；主持人按［全部照這樣，套用到白板］才會動白板。";
            case BP_PEOPLE -> "檢查事件順序，看起來不對的會問（［已調整］／［不用改］）；提醒還沒寫到人或外部系統的人。";
            case BP_HOTSPOTS -> "列出切時間軸時找到的關鍵事件；還沒切過的話，提醒大家標出來。";
            case BP_VOTING -> "每個 Hot Spot 貼一顆投票按鈕；投票期間不提新問題。";
            case PM_TRIGGERS -> "列出還缺 Command、人、資料或規則的事件；補好後按［重新檢查］。";
            case PM_EXCEPTIONS -> "提出可能漏掉的例外，每題按［補上了］或［沒人知道，列為待查］；列出還沒解決的 Hot Spot。";
            case PM_FLOW -> "照事件牆的順序畫流程圖草稿（UML 活動圖），不確定的分岔會問；主持人按［畫到白板］才會畫上去，按［先不畫］就先留著。";
            case PM_CONFIRM -> "把事件牆分段貼出來，每段一顆［確認這一段］。";
            case SD_AGGREGATES -> "讀白板，提出 Aggregate 候選和理由；每一群有［接受］［修改］［拒絕］。";
            case SD_RULES -> "檢查「事件直接接事件」和「Command 直接接 Command」，列出要調整的地方。";
            case SD_CANVAS -> "替接受的 Aggregate 起草設計畫布，不確定的規則會問（［是］／［不是］）；主持人按［全部照這樣，畫到白板］才會畫上去。";
            case SD_CONTEXTS -> "這一步不提問，等你們用指令劃邊界。";
            case SD_EXPORT -> "產生 user story 和 Given-When-Then 草稿。";
            case CLOSED -> null;
        };
    }

    /** The commands that help in the step, each "`/storming …` — what for". Empty when Miro and the buttons are enough. */
    public static List<String> commands(Step step) {
        return switch (step) {
            case BP_SETUP, PM_SETUP, SD_REVIEW -> List.of(
                    "`/storming join` — 主持人從伺服器選人或整個身分組加進來；其他人打就是自己加入",
                    "`/storming role` — 主持人指定誰是領域專家、參與者或觀察者");
            case BP_TIMELINE -> List.of("`/storming timeline arrange` — 有人補了新事件，或想重來時，再切一次");
            case BP_PEOPLE -> List.of("`/storming timeline arrange` — 順序改了很多，想重新排時間軸時用");
            case BP_HOTSPOTS -> List.of(
                    HOTSPOT_ADD + " — 記一個 Hot Spot，可以用 `owner:` 指定負責人、`due:` 填期限（yyyy-mm-dd）",
                    "`/storming timeline arrange` — 想換關鍵事件或切法時重切");
            case BP_VOTING -> List.of("`/storming close` — 投完後主持人結束並鎖定這一場");
            case PM_EXCEPTIONS -> List.of(HOTSPOT_ADD + " — 記一個 Hot Spot，可以用 `owner:` 指定負責人、`due:` 填期限（yyyy-mm-dd）");
            case PM_FLOW -> List.of("`/storming uml` — 重畫流程圖；`roles:` 可以寫參與的角色（例如「HR、候選人、面試官」）或人數，寫 0 改回照白板");
            case PM_CONFIRM -> List.of(
                    "`/storming close` — 確認完主持人結束並鎖定；鎖定後 bot 會告訴你接 Software Design 要打的指令",
                    "`/storming fix` — 鎖定後的小修正（主持人或領域專家）");
            case SD_AGGREGATES -> List.of("`/storming agg propose` — 白板改過之後，重新提出候選");
            case SD_RULES -> List.of("`/storming check rules` — 調整完白板後重新檢查");
            case SD_CANVAS -> List.of("`/storming agg canvas` — 重新起草畫布；`name:` 只起草某一個 Aggregate");
            case SD_CONTEXTS -> List.of("`/storming context add` — `name:` 填 Context 名稱，`contains:` 填裡面的 Aggregate（逗號分隔）");
            case SD_EXPORT -> List.of(
                    "`/storming export backlog` — 重新產生草稿",
                    "`/storming close` — 結束並鎖定這一場");
            case BP_BRAINSTORM, BP_GAPS, BP_CLEANUP, PM_EVENTS, PM_TRIGGERS, CLOSED -> List.of();
        };
    }

    /**
     * The message that opens a step, the same in novice and familiar mode: what the people do, what the bot does
     * and the commands that help. readsBoard false (a demo board): the bot asks nothing, so its part is left out.
     */
    public static String intro(Step step, boolean readsBoard) {
        List<Step> steps = Step.stepsOf(step.stage);
        StringBuilder sb = new StringBuilder("▶ 第 ").append(steps.indexOf(step) + 1).append(" 步（共 ").append(steps.size())
                .append(" 步）：**").append(step.label).append("**");
        sb.append("\n你們要做的：").append(whatToDo(step));
        String bot = botDoes(step);
        if (readsBoard && bot != null) sb.append("\nbot 會做的：").append(bot);
        List<String> commands = commands(step);
        if (commands.isEmpty()) sb.append("\n這一步用不到指令，在 Miro 上做、按 bot 的按鈕就好。");
        else {
            sb.append("\n這一步可能用到的指令：");
            commands.forEach(c -> sb.append("\n- ").append(c));
        }
        List<String> anytime = new ArrayList<>();
        if (commands.stream().noneMatch(c -> c.startsWith(HOTSPOT_ADD))) anytime.add(HOTSPOT_ADD + " 記一個疑問");
        anytime.add("`/storming undo` 還原上一個動作（`/storming history` 看可以還原哪些）");
        anytime.add("私訊 bot 問「現在要做什麼」");
        sb.append("\n隨時可用：").append(String.join("；", anytime)).append("。");
        return sb.toString();
    }
}

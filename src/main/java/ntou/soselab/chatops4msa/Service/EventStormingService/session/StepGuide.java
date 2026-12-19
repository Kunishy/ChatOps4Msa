package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;

/**
 * What the people in a session do in each step, in one or two sentences. Told to someone who asks the bot
 * privately "what should I do now", and given to the LLM as context for private answers. Pure, so it can be
 * checked without Discord.
 */
public final class StepGuide {

    private StepGuide() {
    }

    public static String whatToDo(Step step) {
        return switch (step) {
            case BP_SETUP -> "主持人用 /storming join 從伺服器選人加進來（其他人也可以自己打 /storming join）；想讓 bot 認出自己寫的便利貼，可以按［對應我的 Miro 帳號］（選填）。再用按鈕投票決定新手或熟悉模式。";
            case BP_BRAINSTORM -> "在 Miro 上貼橘色便利貼，寫業務上會發生的事，用「已經發生」的寫法（例如「履歷已投遞」）。這段時間 bot 只記錄、不說話。";
            case BP_GAPS -> "看 bot 在討論串問的缺口，有漏掉的事件就補貼上去。";
            case BP_CLEANUP -> "回答 bot 對便利貼的問題：重複的要不要合併、超出範圍或看不懂的怎麼處理。跟你自己寫法有關的會私訊問你。";
            case BP_TIMELINE -> "bot 會把事件切段、排順序。回答它的問題、決定段落要不要合併或拆開，主持人決定要不要套用到白板。";
            case BP_PEOPLE -> "在事件旁補上會用到的人（黃色）和外部系統（淺黃色），回答 bot 對順序的問題。";
            case BP_HOTSPOTS -> "有疑問、有爭議或還不清楚的地方貼粉紅色 Hot Spot，並標出改變流程走向的關鍵事件。";
            case BP_VOTING -> "每人 " + StepRunner.HOTSPOT_VOTES + " 票，投給最想先處理的 Hot Spot，再按一次可以取消。";
            case PM_SETUP -> "主持人選要拉近的那一段流程、寫一句主軸，大家確認範圍。";
            case PM_EVENTS -> "把這一段的事件寫細，貼在 bot 開的框裡。這段時間 bot 只記錄、不說話。";
            case PM_TRIGGERS -> "替每個事件補上造成它的 Command（藍色，貼在事件左邊）、按的人（黃色）、看的資料（綠色）和自動規則（紫色）。bot 會列出還缺的。";
            case PM_EXCEPTIONS -> "想想出錯、取消、逾時的時候會怎樣，補上事件或 Hot Spot，回答 bot 的缺口問題。";
            case PM_FLOW -> "看 bot 畫的流程圖，回答分岔要怎麼走，主持人決定要不要畫到白板。主持人可以按流程圖下的［填參與角色］寫出有哪些人（例如 HR、候選人、面試官），讓 AI 分配誰做哪一步。";
            case PM_CONFIRM -> "領域專家逐段確認事件牆，確認後按按鈕。";
            case SD_REVIEW -> "一起回顧上一場鎖定的事件牆，有問題先提出來。";
            case SD_AGGREGATES -> "看 bot 提出的 Aggregate 候選和理由，主持人逐群接受、修改或拒絕。";
            case SD_RULES -> "看 bot 檢查的兩條規則（事件不直接接事件、Command 不直接接 Command），需要的話調整白板。";
            case SD_CANVAS -> "回答 Aggregate 設計畫布的問題（規則、流量、大小），主持人決定要不要畫到白板。";
            case SD_CONTEXTS -> "用 /storming context add 把 Aggregate 分到 Bounded Context。";
            case SD_EXPORT -> "看 bot 產生的 user story 和 Given-When-Then 草稿，人工審過才用。";
            case CLOSED -> "這場已經結束並鎖定。";
        };
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.session;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Stage;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Texts for the start of a session: the opening card that says what kind of meeting this is, and the
 * demo board shown under it. Pure functions, so they can be checked without Discord.
 */
public final class StormOpening {

    private StormOpening() {
    }

    private static final String NUMBERS = "①②③④⑤⑥⑦⑧⑨⑩";

    /** /storming start type option value → stage; null when missing or unknown. */
    public static Stage parseType(String value) {
        if (value == null) return null;
        return switch (value.trim()) {
            case "big_picture" -> Stage.BIG_PICTURE;
            case "process" -> Stage.PROCESS;
            case "design" -> Stage.DESIGN;
            default -> null;
        };
    }

    public static String stageLabel(Stage stage) {
        return switch (stage) {
            case BIG_PICTURE -> "Big Picture";
            case PROCESS -> "Process Modelling";
            case DESIGN -> "Software Design";
        };
    }

    static String goal(Stage stage) {
        return switch (stage) {
            case BIG_PICTURE -> "把整個業務從頭到尾發生過的事貼出來、排成時間軸，找出不清楚和有爭議的地方。";
            case PROCESS -> "挑一段流程，寫清楚誰看了什麼資料、按了什麼，系統接著做什麼，並找出例外。";
            case DESIGN -> "把鎖定的流程切成程式：哪些事情要一起改、一起檢查（Aggregate），哪些放在同一個模組（Context）。";
        };
    }

    static String output(Stage stage) {
        return switch (stage) {
            case BIG_PICTURE -> "排好的事件時間軸和投票選出的 Hot Spot，鎖定成版本，給 Process Modelling 接著用。";
            case PROCESS -> "確認過的流程牆，鎖定成版本，給 Software Design 接著用。";
            case DESIGN -> "Aggregate 清單、Context 關係圖和 API 草稿、backlog.md（全部待人工審核），鎖定成版本。";
        };
    }

    static String steps(Stage stage) {
        List<Step> steps = Step.stepsOf(stage);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) sb.append(" → ");
            sb.append(i < NUMBERS.length() ? String.valueOf(NUMBERS.charAt(i)) : (i + 1) + ".").append(steps.get(i).label);
        }
        return sb.toString();
    }

    /** The first message of the thread. */
    public static String card(Session s) {
        StormTemplate t = StormTemplate.of(s);
        StringBuilder sb = new StringBuilder();
        sb.append("**").append(s.name).append("**（").append(stageLabel(s.stage)).append("）\n");
        sb.append("這場要做什麼：").append(goal(s.stage)).append("\n");
        sb.append("最後會得到：").append(output(s.stage)).append("\n");
        sb.append("會走的步驟：").append(steps(s.stage)).append("\n");
        sb.append("白板：").append(t.label).append("（範例在下一則）");
        if (!t.readsBoard) sb.append("。這種白板 bot 目前只提供範例，不讀白板、也不提問；主持人照樣按［下一步］走步驟。");
        sb.append("\n");
        sb.append("主軸：").append(s.focus == null || s.focus.isBlank() ? "（未提供，這場不檢查超出範圍）" : s.focus).append("\n");
        if (t.readsBoard)
            sb.append("規則：大家在 Miro 上貼便利貼；各自發想時我只記錄、不說話；我只提問，不會自己改白板，所有修改都由你們決定。\n");
        else
            sb.append("規則：大家在 Miro 上照範例填；我負責帶步驟和做紀錄。\n");
        sb.append("主持人用 `/storming join` 從伺服器選人加進這一場（其他人也可以自己打 `/storming join`）。每一步做完，主持人按［下一步］往下走；最後用 `/storming close` 結束。");
        return sb.toString();
    }

    /** Text above a demo image. withMenu: the message also carries the "看其他白板的例子" menu. */
    public static String demoText(StormTemplate t, boolean withMenu) {
        return "範例：" + t.label + "（" + stageLabel(t.stage) + "）\n"
                + t.summary + "。\n"
                + "這是「招募 → 面試」的示範資料，你們的白板會長得像這樣，內容換成你們自己的。"
                + (withMenu ? "\n想看這個類型的其他白板，用下面的選單（只有你看得到）。" : "");
    }

    /** Name shown in the template autocomplete list (Discord allows 100 characters). */
    public static String choiceName(StormTemplate t, boolean withStage) {
        String name = (withStage ? stageLabel(t.stage) + "｜" : "") + t.label + (t.readsBoard ? "（主白板，bot 會讀）" : "（只看範例）");
        return name.length() <= 100 ? name : name.substring(0, 100);
    }

    /** Null when the template text is empty or belongs to the stage; otherwise the reply to the facilitator. */
    public static String templateError(Stage stage, String text) {
        if (text == null || text.isBlank()) return null;
        StormTemplate t = StormTemplate.find(text);
        if (t != null && t.stage == stage) return null;
        StringBuilder sb = new StringBuilder();
        if (t == null) sb.append("找不到「").append(text.trim()).append("」這種白板。");
        else sb.append("「").append(t.label).append("」是 ").append(stageLabel(t.stage)).append(" 的白板，不是 ").append(stageLabel(stage)).append(" 的。");
        sb.append(stageLabel(stage)).append(" 可以選：");
        List<StormTemplate> options = StormTemplate.of(stage);
        for (int i = 0; i < options.size(); i++) sb.append(i == 0 ? "" : "、").append(options.get(i).label);
        sb.append("。不選就用").append(StormTemplate.main(stage).label).append("。");
        return sb.toString();
    }

    /** The demo image bytes, or null when the file is missing from the classpath. */
    public static byte[] image(StormTemplate t) {
        try (InputStream in = StormOpening.class.getClassLoader().getResourceAsStream(t.image())) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }
}

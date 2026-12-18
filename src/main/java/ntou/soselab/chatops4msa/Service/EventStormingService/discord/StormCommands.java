package ntou.soselab.chatops4msa.Service.EventStormingService.discord;

import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;

import java.util.List;
import java.util.Set;

/**
 * EventStorming slash commands. Registered by hand (like /miro_connect), not generated from the
 * low-code yml, so they never count toward the size of the generated /get, /set ... commands.
 * Option names are ASCII; descriptions are in Chinese.
 */
public final class StormCommands {

    private StormCommands() {
    }

    /**
     * Every EventStorming command is a subcommand of /storming (e.g. /storming timeline arrange), so typing
     * /storming lists them all and none can be mixed up with the low-code commands.
     */
    public static final Set<String> NAMES = Set.of("storming");

    /** Choices for the type option of /storming start; values are read by StormOpening.parseType. */
    static OptionData typeOption() {
        return new OptionData(OptionType.STRING, "type", "這場的類型", true)
                .addChoice("Big Picture — 看整個業務", "big_picture")
                .addChoice("Process Modelling — 拉近一段流程", "process")
                .addChoice("Software Design — 把流程切成程式", "design");
    }

    /** Free text with autocomplete: the listener suggests the boards of the chosen type. */
    static OptionData templateOption() {
        return new OptionData(OptionType.STRING, "template", "白板（選填，不選就用主白板；進去後會貼範例圖）", false, true);
    }

    public static List<CommandData> definitions() {
        OptionData role = new OptionData(OptionType.STRING, "role", "這一場的角色", true)
                .addChoice("主持人", "FACILITATOR")
                .addChoice("領域專家", "DOMAIN_EXPERT")
                .addChoice("參與者", "PARTICIPANT")
                .addChoice("觀察者", "OBSERVER");
        return List.of(Commands.slash("storming", "EventStorming：開場、時間軸、流程圖、Aggregate 等所有指令")
                .addSubcommands(
                        new SubcommandData("start", "開一場 EventStorming：選類型、建立討論串並綁定 Miro 白板")
                                .addOption(OptionType.STRING, "name", "場次名稱，例如「招募 Big Picture」", true)
                                .addOption(OptionType.STRING, "board", "Miro board ID（網址 /board/ 後面那段）", true)
                                .addOptions(typeOption(), templateOption())
                                .addOption(OptionType.STRING, "focus", "主軸：一句會議重點；沒寫就不檢查超出範圍", false)
                                .addOption(OptionType.STRING, "source", "接續的上一場版本，例如「招募 Big Picture v1」", false),
                        new SubcommandData("join", "加入這一場；主持人用來從伺服器選人加進來（加入就表示同意被記錄）"),
                        new SubcommandData("role", "指定角色（主持人限定）")
                                .addOption(OptionType.USER, "user", "要指定的人", true)
                                .addOptions(role),
                        new SubcommandData("close", "結束並鎖定這一場（主持人限定）"),
                        new SubcommandData("undo", "還原最近一個動作（主持人，或做那個動作的人）"),
                        new SubcommandData("history", "列出可以還原的動作"),
                        new SubcommandData("reset", "清除所有 EventStorming 紀錄（伺服器管理員限定；先移到備份資料夾，不會直接刪掉）"),
                        new SubcommandData("uml", "照事件牆的順序畫流程圖（UML 活動圖），大家確認後畫到白板（Process Modelling）")
                                .addOptions(new OptionData(OptionType.INTEGER, "roles",
                                        "這個流程有幾個人（角色）參與，AI 依人數分配泳道；0 改回照白板寫的（主持人）", false).setRequiredRange(0, 10)),
                        new SubcommandData("fix", "對鎖定的版本做小修正並保留紀錄")
                                .addOption(OptionType.STRING, "content", "修正內容", true))
                .addSubcommandGroups(
                        new SubcommandGroupData("timeline", "時間軸").addSubcommands(
                                new SubcommandData("arrange", "依發生先後提出事件順序，主持人按套用後由 bot 排到白板上")),
                        new SubcommandGroupData("hotspot", "Hot Spot").addSubcommands(
                                new SubcommandData("add", "記錄一個 Hot Spot，並指定負責人與期限")
                                        .addOption(OptionType.STRING, "content", "Hot Spot 內容", true)
                                        .addOption(OptionType.USER, "owner", "負責人", false)
                                        .addOption(OptionType.STRING, "due", "期限 yyyy-mm-dd", false)),
                        new SubcommandGroupData("design", "Software Design").addSubcommands(
                                new SubcommandData("start", "載入鎖定的 Process 版本，開一場 Software Design")
                                        .addOption(OptionType.STRING, "name", "場次名稱", true)
                                        .addOption(OptionType.STRING, "board", "Miro board ID", true)
                                        .addOption(OptionType.STRING, "source", "上一場版本，例如「面試流程 v1」", true)
                                        .addOption(OptionType.STRING, "focus", "主軸（不填就沿用上一場）", false)
                                        .addOptions(templateOption())),
                        new SubcommandGroupData("agg", "Aggregate").addSubcommands(
                                new SubcommandData("propose", "提出 Aggregate 候選與理由，由主持人逐群決定"),
                                new SubcommandData("canvas", "替接受的 Aggregate 起草設計畫布（Aggregate Design Canvas），大家確認後畫到白板")
                                        .addOption(OptionType.STRING, "name", "只起草這一個 Aggregate（不填就全部）", false)),
                        new SubcommandGroupData("check", "檢查").addSubcommands(
                                new SubcommandData("rules", "檢查「事件→事件」「Command→Command」")),
                        new SubcommandGroupData("context", "Bounded Context").addSubcommands(
                                new SubcommandData("add", "劃一個 Bounded Context")
                                        .addOption(OptionType.STRING, "name", "Context 名稱", true)
                                        .addOption(OptionType.STRING, "contains", "包含的 Aggregate 名稱，用逗號分隔", true)),
                        new SubcommandGroupData("export", "匯出").addSubcommands(
                                new SubcommandData("backlog", "產生 user story 與 Given-When-Then 草稿（待人工審核）"))));
    }
}

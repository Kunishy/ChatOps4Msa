package ntou.soselab.chatops4msa.Service.EventStormingService.model;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Stage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The board a session works on, picked at /storming start. Each stage has one main board, which the bot
 * reads and asks about, and companion boards (canvases, maps, example mapping) for which the bot only
 * shows a demo image. The id is also the demo image name: resources/storming/demo/{id}.png.
 */
public enum StormTemplate {
    BP_TIMELINE(Stage.BIG_PICTURE, "bp-timeline", "事件時間軸", true,
            "整個業務發生過的事照時間排成一長條，再圈出可能的邊界"),
    BP_CORE_DOMAIN_CHART(Stage.BIG_PICTURE, "bp-core-domain-chart", "Core Domain Chart", false,
            "把每一塊業務放到「跟對手比有多不同 × 有多複雜」上，決定哪塊值得自己做"),
    PM_PROCESS_WALL(Stage.PROCESS, "pm-process-wall", "流程牆", true,
            "誰看了什麼、按了什麼，系統接著做什麼"),
    PM_MESSAGE_FLOW(Stage.PROCESS, "pm-message-flow", "情境清單＋Domain Message Flow", false,
            "先列情境，再畫每個情境裡模組之間傳了哪些訊息"),
    PM_EXAMPLE_MAPPING(Stage.PROCESS, "pm-example-mapping", "Example Mapping", false,
            "一條需求拆成幾條規則，每條規則配具體例子"),
    SD_DESIGN_WALL(Stage.DESIGN, "sd-design-wall", "設計牆", true,
            "指令 → Aggregate → 事件，再分成幾個 Context"),
    SD_AGGREGATE_CANVAS(Stage.DESIGN, "sd-aggregate-canvas", "Aggregate Design Canvas", false,
            "每個 Aggregate 一張規格表：要守的規則、處理的指令、產生的事件"),
    SD_BOUNDED_CONTEXT_CANVAS(Stage.DESIGN, "sd-bounded-context-canvas", "Bounded Context Canvas", false,
            "每個模組一張規格表：目的、收到和送出的訊息、業務規則"),
    SD_CONTEXT_MAP(Stage.DESIGN, "sd-context-map", "Context Map", false,
            "模組之間誰依賴誰、怎麼合作");

    public final Stage stage;
    public final String id;
    public final String label;
    /** true: the bot reads this board and asks about it; false: demo image only. */
    public final boolean readsBoard;
    public final String summary;

    StormTemplate(Stage stage, String id, String label, boolean readsBoard, String summary) {
        this.stage = stage;
        this.id = id;
        this.label = label;
        this.readsBoard = readsBoard;
        this.summary = summary;
    }

    /** Classpath location of the demo image. */
    public String image() {
        return "storming/demo/" + id + ".png";
    }

    /** The stage's boards, main board first. */
    public static List<StormTemplate> of(Stage stage) {
        List<StormTemplate> out = new ArrayList<>();
        for (StormTemplate t : values()) if (t.stage == stage) out.add(t);
        return out;
    }

    public static StormTemplate main(Stage stage) {
        for (StormTemplate t : values()) if (t.stage == stage && t.readsBoard) return t;
        throw new IllegalArgumentException("no main board for " + stage);
    }

    /** The session's board. Sessions saved before templates existed use the stage's main board. */
    public static StormTemplate of(Session s) {
        StormTemplate t = find(s.template);
        return t != null && t.stage == s.stage ? t : main(s.stage);
    }

    /** Matches an id ("pm-example-mapping"), a label ("Example Mapping") or the enum name, ignoring case and spaces. */
    public static StormTemplate find(String text) {
        if (text == null || text.isBlank()) return null;
        String key = norm(text);
        for (StormTemplate t : values())
            if (norm(t.id).equals(key) || norm(t.label).equals(key) || norm(t.name()).equals(key)) return t;
        return null;
    }

    /** For autocomplete: boards of the stage (every stage when null) whose label or id contains the typed text. */
    public static List<StormTemplate> suggest(Stage stage, String typed) {
        String key = typed == null ? "" : norm(typed);
        List<StormTemplate> out = new ArrayList<>();
        for (StormTemplate t : values()) {
            if (stage != null && t.stage != stage) continue;
            if (key.isEmpty() || norm(t.label).contains(key) || norm(t.id).contains(key)) out.add(t);
        }
        return out;
    }

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-+＋]", "");
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;

import java.util.function.Function;

/**
 * [提出修改] under something the AI drafted (people, the range, an Aggregate, the contexts): anyone who joined writes
 * what to change, the AI redoes the draft, and the new version is posted for the facilitator to decide. The steps
 * are the same everywhere; only redoing the draft is the stage's own.
 */
public record Suggestion(String by, String text) {

    /** For a draft that was decided or replaced meanwhile. */
    public static final String GONE = "這一版已經處理過了（或有更新的版本）。";

    /** example: a suggestion someone could write here. */
    public static Form form(Session s, String actor, String example) {
        return StormKit.takesPart(s, actor) ? Form.paragraph("給 AI 的修改建議", "要怎麼改？", example) : Form.refused(StormKit.JOIN_FIRST);
    }

    /**
     * What sending the form does.
     *
     * @param open the draft under the button can still be changed
     * @param redo makes and posts the new version, or says why there is none (the old one then stays)
     */
    public static ButtonResult take(Session s, String actor, String actorName, String text, boolean open, Function<Suggestion, Answer> redo) {
        if (!StormKit.takesPart(s, actor)) return ButtonResult.reply(StormKit.JOIN_FIRST);
        if (!open) return ButtonResult.reply(GONE);
        if (text.isEmpty()) return ButtonResult.reply("沒有寫要改什麼。");
        return redo.apply(new Suggestion(actorName, text)).press(ButtonResult.done(actorName + " 提出修改，新的版本在下面"));
    }

    /** The first line of the new version. changes: what is different, in brackets, or "". */
    public String header(String changes) {
        return "→ " + by + " 建議：「" + StormKit.truncate(text, 100) + "」。AI 改好的版本" + changes + "：";
    }

    /** As kept in the decisions. */
    public String kept() {
        return StormKit.truncate(text, 200);
    }

    /** For the prompt; "" the first time, when nobody suggested anything yet. */
    public static String textOf(Suggestion suggestion) {
        return suggestion == null ? "" : suggestion.text;
    }
}

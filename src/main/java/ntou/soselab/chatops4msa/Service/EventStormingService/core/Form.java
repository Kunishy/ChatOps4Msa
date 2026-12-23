package ntou.soselab.chatops4msa.Service.EventStormingService.core;

/**
 * The form a button opens: one question, answered in text. A form for someone who may not fill it in is only the
 * reason why ({@link #refused}).
 *
 * @param hint     shown in the empty field, or null
 * @param value    what the field starts with, or null
 * @param refusal  why there is no form, or null
 */
public record Form(String title, String question, String hint, String value, boolean required, boolean oneLine,
                   int maxLength, String refusal) {

    public static Form paragraph(String title, String question, String hint) {
        return new Form(title, question, hint, null, true, false, 500, null);
    }

    public static Form line(String title, String question, String hint) {
        return new Form(title, question, hint, null, true, true, 200, null);
    }

    public static Form refused(String why) {
        return new Form(null, null, null, null, false, false, 0, why);
    }

    /** May be sent empty, and starts with this text. */
    public Form optional(String value, int maxLength) {
        return new Form(title, question, hint, value == null || value.isBlank() ? null : StormKit.truncate(value, maxLength),
                false, oneLine, maxLength, null);
    }
}

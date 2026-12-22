package ntou.soselab.chatops4msa.Service.EventStormingService.core;

/**
 * What a button or a form did. The message that was pressed is the receipt: a line is added to it and the settled
 * buttons go away, so a press that worked gets no reply of its own. A private reply (only the presser sees it) is
 * for what needs attention: refused, expired, failed.
 *
 * @param ephemeral    the private reply, or null
 * @param append       the line added to the message, or null
 * @param clearButtons all of the message's buttons go; otherwise only those of the question that was answered
 */
public record ButtonResult(String ephemeral, String append, boolean clearButtons) {

    /** Starts a line that says what was done, by whom. */
    public static final String DONE = "✅ ";
    /** Starts a line that says it was done, but something needs doing by hand. */
    public static final String WARN = "⚠️ ";
    /** Starts the running count of a vote; a new count replaces the old one. */
    public static final String TALLY = "🗳️ ";

    /** Only a private reply; the message stays as it is. */
    public static ButtonResult reply(String text) {
        return new ButtonResult(text, null, false);
    }

    /** A private reply, and the buttons go: they cannot do anything any more. */
    public static ButtonResult expired(String text) {
        return new ButtonResult(text, null, true);
    }

    /** Settled: a line is added and all buttons go away. */
    public static ButtonResult done(String line) {
        return new ButtonResult(null, DONE + line, true);
    }

    /** One question is answered: a line is added and only that question's buttons go away (see Press.questionPrefix). */
    public static ButtonResult answered(String line) {
        return new ButtonResult(null, DONE + line, false);
    }

    /** Like {@link #answered}, but part of it did not work. */
    public static ButtonResult answeredBut(String line) {
        return new ButtonResult(null, WARN + line, false);
    }

    /** A vote was counted: the message shows the count, the buttons stay. */
    public static ButtonResult tally(String count) {
        return new ButtonResult(null, TALLY + count, false);
    }
}

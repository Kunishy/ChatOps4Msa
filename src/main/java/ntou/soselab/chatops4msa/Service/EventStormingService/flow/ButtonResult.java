package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

/**
 * What the Discord listener does after a button or a form: a reply only the presser sees, a line added to the
 * message, and whether the message's buttons go away.
 */
public record ButtonResult(String ephemeral, String append, boolean clearButtons) {

    /** Only a reply to the presser; the message stays as it is. */
    public static ButtonResult reply(String text) {
        return new ButtonResult(text, null, false);
    }

    /** Settled: a line is added to the message and its buttons go away. */
    public static ButtonResult done(String append) {
        return new ButtonResult(null, append, true);
    }
}

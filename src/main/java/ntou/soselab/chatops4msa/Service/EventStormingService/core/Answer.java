package ntou.soselab.chatops4msa.Service.EventStormingService.core;

/** What a command did, or why it did not; text is for the person who asked. */
public record Answer(boolean done, String text) {

    public static Answer done(String text) {
        return new Answer(true, text);
    }

    public static Answer no(String why) {
        return new Answer(false, why);
    }

    /** The same for a press: what the pressed message shows when it worked, else the reason, told privately. */
    public ButtonResult press(ButtonResult whenDone) {
        return done ? whenDone : ButtonResult.reply(text);
    }
}

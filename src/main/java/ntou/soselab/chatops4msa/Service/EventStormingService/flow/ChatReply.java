package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import net.dv8tion.jda.api.interactions.components.buttons.Button;

import java.util.List;

/** The bot's reply to a private message: text, and buttons when the person has something to decide. */
public record ChatReply(String text, List<Button> buttons) {

    public static ChatReply of(String text) {
        return new ChatReply(text, List.of());
    }
}

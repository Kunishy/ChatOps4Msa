package ntou.soselab.chatops4msa.Service.EventStormingService.discord;

import net.dv8tion.jda.api.entities.channel.Channel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * An EventStorming thread is for EventStorming only: there the bot's other commands (the ChatOps ones) are turned
 * away, so the meeting's record holds the meeting and nothing else. Called by the listener of those commands.
 */
@Service
public class StormThreadGuard {

    /** Besides /storming: connecting Miro is part of taking part, and its reply is private anyway. */
    static final Set<String> ALSO_ALLOWED = Set.of("miro_connect", "miro_disconnect");

    static final String NOTICE = "這個討論串只做 EventStorming，只能用 /storming 開頭的指令（連線 Miro 的 /miro_connect 也可以）。"
            + "其他指令請到一般頻道使用。";

    private final StormStore store;

    public StormThreadGuard(StormStore store) {
        this.store = store;
    }

    /** True for the thread of a session, open or closed. */
    public boolean isStormingThread(Channel channel) {
        return channel != null && channel.getType().isThread() && store.byThread(channel.getId()).isPresent();
    }

    public static boolean allowedInThread(String commandName) {
        return StormCommands.NAMES.contains(commandName) || ALSO_ALLOWED.contains(commandName);
    }

    /** Turns the command away (only its user sees why) when it is not allowed here. True when it did. */
    public boolean turnAway(SlashCommandInteractionEvent event) {
        if (allowedInThread(event.getName()) || !isStormingThread(event.getChannel())) return false;
        event.reply(NOTICE).setEphemeral(true).queue();
        return true;
    }
}

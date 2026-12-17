package ntou.soselab.chatops4msa.Service.DiscordService;

import jakarta.annotation.PostConstruct;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Exception.DiscordIdException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.List;

@Service
public class JDAService {

    private final JDA jda;
    private final String GUILD_ID;
    private final String CHATOPS_CHANNEL_ID;
    private TextChannel chatOpsChannel;

    @Autowired
    public JDAService(Environment env,
                      SlashCommandListener slashCommandListener,
                      MessageListener messageListener,
                      ButtonListener buttonListener,
                      MiroConnectListener miroConnectListener,
                      ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormCommandListener stormCommandListener) {

        final String APP_TOKEN = env.getProperty("discord.application.token");
        try {
            this.jda = JDABuilder.createDefault(APP_TOKEN)
                    .enableIntents(GatewayIntent.MESSAGE_CONTENT)
                    .enableIntents(GatewayIntent.GUILD_MEMBERS)
                    .addEventListeners(slashCommandListener)
                    .addEventListeners(messageListener)
                    .addEventListeners(buttonListener)
                    .addEventListeners(miroConnectListener)
                    .addEventListeners(stormCommandListener)
                    .build()
                    .awaitReady();

        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        this.GUILD_ID = env.getProperty("discord.guild.id");
        this.CHATOPS_CHANNEL_ID = env.getProperty("discord.channel.chatops.id");

        System.out.println();
        System.out.println("[DEBUG] JDA START!");
        System.out.println();
    }

    @PostConstruct
    private void loadChatOpsChannel() {
        try {
            Guild guild = jda.getGuildById(GUILD_ID);
            if (guild == null) {
                System.out.println("[ERROR] the guild ID is incorrect");
                throw new DiscordIdException("the guild ID is incorrect");
            }

            TextChannel channel = guild.getTextChannelById(CHATOPS_CHANNEL_ID);
            if (channel == null) {
                System.out.println("[ERROR] the chatops channel ID is incorrect");
                throw new DiscordIdException("the chatops channel ID is incorrect");
            }

            this.chatOpsChannel = channel;

        } catch (DiscordIdException e) {
            throw new RuntimeException(e);
        }
    }

    public JDA getJDA() {
        return this.jda;
    }

    public void sendChatOpsChannelInfoMessage(String message) {
        sendChatOpsChannelMessage("```yaml\n" + message + "```");
    }

    public void sendChatOpsChannelWarningMessage(String message) {
        sendChatOpsChannelMessage("```prolog\n" + message + "```");
    }

    public void sendChatOpsChannelErrorMessage(String message) {
        sendChatOpsChannelMessage("```ml\n" + message + "```");
    }

    public void sendChatOpsChannelBlocksMessage(String message) {
        sendChatOpsChannelMessage("```\n" + message + "```");
    }

    public void sendChatOpsChannelMessage(String message) {
        target().sendMessage(message).queue();
    }

    public void sendChatOpsChannelEmbedMessage(MessageEmbed embedMessage) {
        target().sendMessageEmbeds(embedMessage).queue();
    }
    public void sendChatOpsChannelFile(String filename, InputStream inputStream) {
        MessageChannel channel = ReplyChannel.get() != null ? ReplyChannel.get() : jda.getTextChannelById(CHATOPS_CHANNEL_ID);
        if (channel != null) {
            channel.sendFiles(FileUpload.fromData(inputStream, filename)).queue();
        }
    }

    /** The ChatOps channel, or the private message the running capability was started from (see ReplyChannel). */
    private MessageChannel target() {
        MessageChannel reply = ReplyChannel.get();
        return reply != null ? reply : chatOpsChannel;
    }

    /**
     * The user's role names in the bot's server. A command or button in a private message carries no server
     * member, so capabilities started there check access with these; empty when they are not in the server.
     */
    public List<String> roleNamesInGuild(User user) {
        Guild guild = jda.getGuildById(GUILD_ID);
        if (guild == null) return List.of();
        try {
            Member member = guild.retrieveMember(user).complete();
            return member.getRoles().stream().map(Role::getName).toList();
        } catch (Exception e) {
            return List.of();
        }
    }
}

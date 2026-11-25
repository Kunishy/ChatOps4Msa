package ntou.soselab.chatops4msa.Service.DiscordService;

import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONArray;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * Lets every Discord user register their own Miro access token.
 * /miro_connect opens a private form (modal), so the token never appears in the channel,
 * in the slash command options, or in the logs. All replies are ephemeral (only the user sees them).
 */
@Service
public class MiroConnectListener extends ListenerAdapter {

    public static final String CONNECT_COMMAND = "miro_connect";
    public static final String DISCONNECT_COMMAND = "miro_disconnect";
    public static final Set<String> COMMANDS = Set.of(CONNECT_COMMAND, DISCONNECT_COMMAND);

    private static final String MODAL_ID = "miro_connect_modal";
    private static final String TOKEN_INPUT_ID = "miro_token";

    private final MiroTokenStore tokenStore;
    private final MiroClient miroClient;

    @Autowired
    public MiroConnectListener(MiroTokenStore tokenStore, MiroClient miroClient) {
        this.tokenStore = tokenStore;
        this.miroClient = miroClient;
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        String commandName = event.getFullCommandName();

        if (CONNECT_COMMAND.equals(commandName)) {
            TextInput tokenInput = TextInput.create(TOKEN_INPUT_ID, "Miro access token", TextInputStyle.SHORT)
                    .setPlaceholder("Paste the OAuth token from your Miro app")
                    .setRequired(true)
                    .setMaxLength(4000)
                    .build();
            Modal modal = Modal.create(MODAL_ID, "Connect your Miro account")
                    .addComponents(ActionRow.of(tokenInput))
                    .build();
            event.replyModal(modal).queue();

        } else if (DISCONNECT_COMMAND.equals(commandName)) {
            boolean removed = tokenStore.remove(event.getUser().getId());
            event.reply(removed ? "Your Miro token has been removed." : "You had no Miro token connected.")
                    .setEphemeral(true).queue();
        }
    }

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        if (!MODAL_ID.equals(event.getModalId())) return;

        ModalMapping mapping = event.getValue(TOKEN_INPUT_ID);
        String token = mapping == null ? "" : mapping.getAsString().trim();
        if (token.isEmpty()) {
            event.reply("The token was empty.").setEphemeral(true).queue();
            return;
        }

        // Miro may take a moment to answer, and Discord only waits 3 seconds for a reply.
        event.deferReply(true).queue();
        String userId = event.getUser().getId();
        System.out.println("[Miro] verifying the token of user " + event.getUser().getName());

        try {
            JSONArray boards = miroClient.listBoards(token, 50);
            tokenStore.save(userId, token);
            int count = boards == null ? 0 : boards.length();
            event.getHook().sendMessage("Miro connected. Your token can see " + count + " board(s). "
                    + "Try /get miro boards.").queue();
            System.out.println("[Miro] token verified and saved for user " + event.getUser().getName());

        } catch (MiroClient.MiroApiException e) {
            event.getHook().sendMessage("Miro connection failed: " + e.toUserMessage()).queue();
            System.out.println("[Miro] token verification failed with status " + e.getStatus());

        } catch (Exception e) {
            event.getHook().sendMessage("Miro connection failed: could not reach Miro.").queue();
            System.out.println("[Miro] token verification failed: " + e.getClass().getSimpleName());
        }
    }
}

package ntou.soselab.chatops4msa.Service.DiscordService;

import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import ntou.soselab.chatops4msa.Exception.CapabilityRoleException;
import ntou.soselab.chatops4msa.Exception.ToolkitFunctionException;
import ntou.soselab.chatops4msa.Service.CapabilityOrchestrator.CapabilityOrchestrator;
import ntou.soselab.chatops4msa.Service.ChatOpsQueryLanguageService.CQLSubscriber;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormThreadGuard;
import ntou.soselab.chatops4msa.Service.LowCodeService.CapabilityConfigLoader;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class SlashCommandListener extends ListenerAdapter {
    private final CapabilityOrchestrator orchestrator;
    private final CQLSubscriber cqlSubscriber;
    private final JDAService jdaService;
    private final MiroTokenStore miroTokenStore;
    private final CapabilityConfigLoader configLoader;
    private final StormThreadGuard stormThreadGuard;

    @Lazy
    @Autowired
    public SlashCommandListener(CapabilityOrchestrator orchestrator,
                                CQLSubscriber cqlSubscriber,
                                JDAService jdaService,
                                MiroTokenStore miroTokenStore,
                                CapabilityConfigLoader configLoader,
                                StormThreadGuard stormThreadGuard) {

        this.orchestrator = orchestrator;
        this.cqlSubscriber = cqlSubscriber;
        this.jdaService = jdaService;
        this.miroTokenStore = miroTokenStore;
        this.configLoader = configLoader;
        this.stormThreadGuard = stormThreadGuard;
    }

    /**
     * Suggests the service names for the service_name option while the user types.
     */
    @Override
    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        if (!"service_name".equals(event.getFocusedOption().getName())) return;

        String typed = event.getFocusedOption().getValue().toLowerCase();
        List<String> serviceNames = new ArrayList<>(configLoader.getAllServiceNameList());
        serviceNames.add("all_service");

        List<String> matches = serviceNames.stream()
                .filter(name -> name.toLowerCase().contains(typed))
                .limit(25) // Discord shows at most 25 suggestions
                .toList();
        event.replyChoiceStrings(matches).queue();
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {

        // handled by MiroConnectListener, which must give the first reply (a modal)
        if (MiroConnectListener.COMMANDS.contains(event.getFullCommandName())) return;
        // handled by StormCommandListener
        if (ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormCommands.NAMES.contains(event.getName())) return;
        // an EventStorming thread is for EventStorming only: other commands are turned away there
        if (stormThreadGuard.turnAway(event)) return;

        System.out.println(">>> trigger slash command event");

        // a Miro command may carry the user's own token: save it, and only the user sees the reply
        OptionMapping miroApiKey = event.getOption(MiroTokenStore.API_KEY_OPTION);
        if (miroApiKey != null && !miroApiKey.getAsString().isBlank()) {
            miroTokenStore.save(event.getUser().getId(), miroApiKey.getAsString().trim());
            event.reply("got it (your Miro api_key is saved; next time you can leave it empty)\n").setEphemeral(true).queue();
        } else {
            event.reply("got it\n").queue();
        }

        // started in a private message: the output goes back there instead of the ChatOps channel
        ReplyChannel.set(event.isFromGuild() ? null : event.getChannel());
        try {
            perform(event);
        } finally {
            ReplyChannel.clear();
        }
    }

    private void perform(SlashCommandInteractionEvent event) {
        // print time
        System.out.println("[Time] " + new Date());

        // print command
        String commandName = event.getFullCommandName();
        String declaredFunctionName = commandNameToDeclaredFunctionName(commandName);
        System.out.println("[Command] /" + declaredFunctionName);

        // perform "check_all_subscription"
        if (commandName.equals("check_all_subscription")) {
            cqlSubscriber.checkAllSubscription();
            System.out.println("<<< end of current slash command event");
            System.out.println();
            return;
        }

        // perform "unsubscribe_all_capability"
        if (commandName.equals("unsubscribe_all_capability")) {
            cqlSubscriber.unsubscribeAllCapability();
            System.out.println("<<< end of current slash command event");
            System.out.println();
            return;
        }

        // print options
        Map<String, String> optionMap = new HashMap<>();
        for (OptionMapping optionMapping : event.getOptions()) {
            // never log or pass on the Miro token
            if (MiroTokenStore.API_KEY_OPTION.equals(optionMapping.getName())) continue;
            optionMap.put(optionMapping.getName(), optionMapping.getAsString());
        }
        System.out.println("[Options] " + optionMap);

        // print user name
        String username = event.getUser().getName();
        System.out.println("[User Name] " + username);

        // print user roles
        List<String> roleNameList = new ArrayList<>();
        Member member = event.getMember();
        if (member != null) {
            for (Role role : member.getRoles()) {
                roleNameList.add(role.getName());
            }
        } else {
            // typed in a private message: no member there, so use the person's roles in the server
            roleNameList.addAll(jdaService.roleNamesInGuild(event.getUser()));
        }
        System.out.println("[User Role] " + roleNameList);
        String userId = event.getUser().getId();  // 取出 Discord userId
        UserContextHolder.setUserId(userId);
        // perform the capability
        try {
            if (optionMap.containsKey("subscribe")) {
                String cron = optionMap.get("subscribe");
                cqlSubscriber.subscribeTheCapability(username, roleNameList, declaredFunctionName, optionMap, cron);
            } else {
                orchestrator.performTheCapability(declaredFunctionName, optionMap, roleNameList);
            }

        } catch (CapabilityRoleException e) {
            e.printStackTrace();
            String warningMessage = "[WARNING] " + e.getLocalizedMessage();
            System.out.println(warningMessage);
            jdaService.sendChatOpsChannelWarningMessage(warningMessage);

        } catch (ToolkitFunctionException e) {
            e.printStackTrace();
            String errorMessage = "[ERROR] " + e.getLocalizedMessage();
            System.out.println(errorMessage);
            jdaService.sendChatOpsChannelErrorMessage(errorMessage);
        }

        System.out.println("<<< end of current slash command event");
        System.out.println();
    }

    private String commandNameToDeclaredFunctionName(String commandName) {
        return commandName.replaceAll(" ", "-");
    }
}

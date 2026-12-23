package ntou.soselab.chatops4msa.Service.DiscordService;

import ntou.soselab.chatops4msa.Service.EventStormingService.chat.ChatReply;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PrivateChatLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PrivateChatLlm.Route;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.LowCodeService.CapabilityConfigLoader;
import ntou.soselab.chatops4msa.Service.NLPService.DialogueTracker;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * Private messages to the bot. One LLM call picks the feature (code checks the answer), then:
 * <ul>
 *   <li>NAVIGATE: where the person's EventStorming session is and what waits for them (no LLM)</li>
 *   <li>ASK: a private answer about EventStorming or their board</li>
 *   <li>CONCERN: a Hot Spot drafted from their concern, posted without their name only if they press the button</li>
 *   <li>CHATOPS: the same ChatOps conversation as @bot in the ChatOps channel; results come back here</li>
 *   <li>OTHER: what the bot can do in a private message</li>
 * </ul>
 * Nothing about who wrote what is printed or logged here.
 */
@Service
public class DirectMessageRouter {

    static final String HELP = """
            我可以在私訊裡幫你：
            ・問「現在在哪一步、我該做什麼」：照你參加的那一場回答
            ・私下問 EventStorming 的問題，或問白板上的東西，只有你看得到
            ・說「匿名提出：（想說的話）」：我整理成 Hot Spot 給你看，你按確認後才不具名貼到討論串
            ・ChatOps：查 GitHub、SonarQube、Prometheus 等，例如「看 reviews 最近的活動」""";

    private final StormingService storm;
    private final PrivateChatLlm llm;
    private final DialogueTracker dialogue;
    private final CapabilityConfigLoader config;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile String tools;

    public DirectMessageRouter(@Lazy StormingService storm, PrivateChatLlm llm, @Lazy DialogueTracker dialogue,
                               @Lazy CapabilityConfigLoader config) {
        this.storm = storm;
        this.llm = llm;
        this.dialogue = dialogue;
        this.config = config;
    }

    /** A message someone sent the bot privately. The work runs off the Discord event thread. */
    public void handle(MessageReceivedEvent event) {
        String text = event.getMessage().getContentRaw().trim();
        if (text.isEmpty()) return;
        MessageChannel channel = event.getChannel();
        User user = event.getAuthor();
        channel.sendTyping().queue();
        workers.submit(() -> {
            try {
                reply(channel, user, text);
            } catch (Exception e) {
                System.out.println("[DM] failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                channel.sendMessage("處理失敗，請稍後再試一次。").queue();
            }
        });
    }

    private void reply(MessageChannel channel, User user, String text) {
        String id = user.getId();
        Optional<Session> session = storm.privateSession(id);
        Route route = llm.route(session.map(s -> s.id).orElse(PrivateChatLlm.NO_SESSION), text,
                session.map(s -> s.name).orElse(null), dialogue.waitingCapability(id), tools());
        System.out.println("[DM] route " + route);
        switch (route) {
            case NAVIGATE -> send(channel, ChatReply.of(storm.privateStatus(id)));
            case ASK -> send(channel, storm.privateAnswer(id, text));
            case CONCERN -> send(channel, storm.privateConcern(id, text));
            case CHATOPS -> chatOps(channel, user, text);
            default -> send(channel, ChatReply.of(HELP));
        }
    }

    /** The ChatOps conversation, as in the ChatOps channel; its [Perform] button answers here too (ButtonListener). */
    private void chatOps(MessageChannel channel, User user, String text) {
        UserContextHolder.setUserId(user.getId());
        try {
            channel.sendMessage(dialogue.sendMessage(user.getId(), user.getName(), text)).queue();
        } finally {
            UserContextHolder.clear();
        }
    }

    private static void send(MessageChannel channel, ChatReply reply) {
        if (reply.buttons().isEmpty()) channel.sendMessage(reply.text()).queue();
        else channel.sendMessage(reply.text()).setActionRow(reply.buttons()).queue();
    }

    /** One line per DevOps tool with its commands, so the router can tell ChatOps requests apart. */
    private String tools() {
        if (tools == null) {
            tools = toolLines(config.getAllNonPrivateDeclaredFunctionMap().keySet(), name -> {
                var tool = config.getDevOpsToolObj(name);
                return tool == null ? null : tool.getDescription();
            });
            List<String> services = config.getAllServiceNameList();
            if (!services.isEmpty()) tools += "\n- 微服務：" + String.join("、", services);
        }
        return tools;
    }

    /** functionNames like get-github-issue_progress_timeline → "- github：description（get issue_progress_timeline、…）". */
    public static String toolLines(Collection<String> functionNames, Function<String, String> toolDescription) {
        Map<String, List<String>> byTool = new TreeMap<>();
        for (String name : functionNames) {
            String[] p = name.split("-", 3);
            if (p.length < 3) continue;
            byTool.computeIfAbsent(p[1], k -> new ArrayList<>()).add(p[0] + " " + p[2]);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<String>> e : byTool.entrySet()) {
            Collections.sort(e.getValue());
            String description = toolDescription.apply(e.getKey());
            if (sb.length() > 0) sb.append("\n");
            sb.append("- ").append(e.getKey());
            if (description != null && !description.isBlank()) sb.append("：").append(description.trim());
            sb.append("（").append(String.join("、", e.getValue())).append("）");
        }
        return sb.toString();
    }
}

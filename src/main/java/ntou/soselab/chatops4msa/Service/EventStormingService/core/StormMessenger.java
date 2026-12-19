package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.DiscordService.JDAService;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Posts into a session's Discord thread and sends DMs. Splits long text (Discord allows 2000 characters)
 * and puts at most 5 buttons per row, 5 rows per message.
 */
@Component
public class StormMessenger {

    private final JDAService jdaService;

    public StormMessenger(@Lazy JDAService jdaService) {
        this.jdaService = jdaService;
    }

    private JDA jda() {
        return jdaService.getJDA();
    }

    public ThreadChannel thread(Session session) {
        return jda().getThreadChannelById(session.threadId);
    }

    public void post(Session session, String text) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        for (String part : split(text)) t.sendMessage(part).queue();
    }

    public void post(Session session, String text, List<Button> buttons) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        List<String> parts = split(text);
        for (int i = 0; i < parts.size() - 1; i++) t.sendMessage(parts.get(i)).queue();
        String last = parts.get(parts.size() - 1);
        List<ActionRow> rows = rows(buttons);
        if (rows.isEmpty()) t.sendMessage(last).queue();
        else t.sendMessage(last).setComponents(rows).queue();
    }

    public void postFiles(Session session, String text, List<FileUpload> files) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        t.sendMessage(text).addFiles(files).queue();
    }

    /** A demo board: text, the image (skipped when null) and an optional select menu, in one message. */
    public void postDemo(Session session, String text, String fileName, byte[] image, StringSelectMenu menu) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        MessageCreateAction action = t.sendMessage(text);
        if (image != null) action = action.addFiles(FileUpload.fromData(image, fileName));
        if (menu != null) action = action.setComponents(ActionRow.of(menu));
        action.queue();
    }

    /** Text with a select menu on the first row and buttons below it. */
    public void postMenu(Session session, String text, StringSelectMenu menu, List<Button> buttons) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        List<String> parts = split(text);
        for (int i = 0; i < parts.size() - 1; i++) t.sendMessage(parts.get(i)).queue();
        List<ActionRow> rows = new ArrayList<>();
        if (menu != null) rows.add(ActionRow.of(menu));
        rows.addAll(rows(buttons));
        t.sendMessage(parts.get(parts.size() - 1)).setComponents(rows).queue();
    }

    /** Text with ready-made rows of components (select menus, buttons) on its last part; at most 5 rows. */
    public void postRows(Session session, String text, List<ActionRow> rows) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        List<String> parts = split(text);
        for (int i = 0; i < parts.size() - 1; i++) t.sendMessage(parts.get(i)).queue();
        String last = parts.get(parts.size() - 1);
        if (rows.isEmpty()) t.sendMessage(last).queue();
        else t.sendMessage(last).setComponents(rows.subList(0, Math.min(5, rows.size()))).queue();
    }

    public static FileUpload file(String name, String content) {
        return FileUpload.fromData(content.getBytes(StandardCharsets.UTF_8), name);
    }

    /**
     * Sends a private message now and says whether it arrived: false when the person does not accept DMs
     * from server members, or Discord cannot be reached. Blocks, so never call it from a JDA callback.
     */
    public boolean dmNow(String discordUserId, String text, List<ActionRow> rows) {
        try {
            PrivateChannel pc = jda().retrieveUserById(discordUserId).complete().openPrivateChannel().complete();
            List<String> parts = split(text);
            for (int i = 0; i < parts.size() - 1; i++) pc.sendMessage(parts.get(i)).complete();
            String last = parts.get(parts.size() - 1);
            if (rows.isEmpty()) pc.sendMessage(last).complete();
            else pc.sendMessage(last).setComponents(rows.subList(0, Math.min(5, rows.size()))).complete();
            return true;
        } catch (Exception e) {
            System.out.println("[Storm] could not DM user " + discordUserId + ": " + e.getMessage());
            return false;
        }
    }

    public void dm(String discordUserId, String text) {
        jda().retrieveUserById(discordUserId).queue(
                user -> user.openPrivateChannel().queue(pc -> pc.sendMessage(text).queue(), err -> {
                }),
                err -> System.out.println("[Storm] could not DM user " + discordUserId));
    }

    /** The last messages of the thread, oldest first, as "name: text". */
    public List<String> recentMessages(Session session, int limit) {
        ThreadChannel t = thread(session);
        List<String> out = new ArrayList<>();
        if (t == null) return out;
        List<Message> messages = t.getHistory().retrievePast(Math.min(100, limit)).complete();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (!m.getContentDisplay().isBlank()) out.add(m.getAuthor().getName() + ": " + m.getContentDisplay());
        }
        return out;
    }

    public void lock(Session session) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        try {
            t.getManager().setLocked(true).queue(ok -> {
            }, err -> System.out.println("[Storm] could not lock thread (needs Manage Threads)"));
        } catch (Exception e) {
            System.out.println("[Storm] could not lock thread: " + e.getClass().getSimpleName());
        }
    }

    /** Used when /storming undo reverts a /storming close. */
    public void unlock(Session session) {
        ThreadChannel t = thread(session);
        if (t == null) return;
        try {
            t.getManager().setLocked(false).queue(ok -> {
            }, err -> System.out.println("[Storm] could not unlock thread (needs Manage Threads)"));
        } catch (Exception e) {
            System.out.println("[Storm] could not unlock thread: " + e.getClass().getSimpleName());
        }
    }

    public static List<ActionRow> rows(List<Button> buttons) {
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < buttons.size() && rows.size() < 5; i += 5)
            rows.add(ActionRow.of(buttons.subList(i, Math.min(buttons.size(), i + 5))));
        return rows;
    }

    static List<String> split(String text) {
        List<String> parts = new ArrayList<>();
        String rest = text == null ? "" : text;
        while (rest.length() > 1900) {
            int cut = rest.lastIndexOf('\n', 1900);
            if (cut < 500) cut = 1900;
            parts.add(rest.substring(0, cut));
            rest = rest.substring(cut).stripLeading();
        }
        parts.add(rest.isEmpty() ? "…" : rest);
        return parts;
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.discord;

import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormOpening;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.callbacks.IMessageEditCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.ItemComponent;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Role;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Stage;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Discord side of EventStorming: the /storming commands, and the buttons, menus and forms the bot posts (ids in
 * {@link StormIds}). Whatever touches a session may have to wait for it (the AI, Miro, an earlier action), so the
 * interaction is acknowledged first and the work runs on a worker thread: Discord gives up after 3 seconds, and its
 * event thread serves everyone. Other bot commands inside a storming thread are turned
 * away by {@link StormThreadGuard}.
 */
@Service
public class StormCommandListener extends ListenerAdapter {

    private final StormingService storm;
    /** Grows as needed: people waiting for one busy session must not take the threads the others need. */
    private final ExecutorService workers = Executors.newCachedThreadPool();
    /** /storming reset waiting for its confirm button: nonce → {Discord id, asked at}. */
    private final Map<String, String[]> pendingResets = new ConcurrentHashMap<>();
    private static final long RESET_CONFIRM_MS = 5 * 60_000L;
    /** Messages someone pressed lately, by id: see {@link PressedMessage}. The longest unused go first. */
    private final Map<String, PressedMessage> pressedMessages = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, PressedMessage> eldest) {
            return size() > 500;
        }
    };
    /** Work that takes longer than this shows "處理中" on the message; a quick answer is shown at once. */
    private static final long SHOW_WAITING_MS = 700;
    private static final String FORM_FIELD = "reason";
    /** Every session's thread is named storming-{name}, like the command. */
    static final String THREAD_PREFIX = "storming-";

    /** Everything goes through StormingService so every state change gets an undo record. */
    public StormCommandListener(@Lazy StormingService storm) {
        this.storm = storm;
    }

    // ---------------- slash commands ----------------

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        if (!StormCommands.NAMES.contains(event.getName())) return;
        String full = event.getFullCommandName();
        User user = event.getUser();

        if (full.equals("storming start")) {
            startSession(event);
            return;
        }
        if (full.equals("storming reset")) {
            askReset(event);
            return;
        }

        Optional<Session> found = event.getChannelType().isThread() ? storm.byThread(event.getChannel().getId()) : Optional.empty();
        if (found.isEmpty()) {
            event.reply("請在 EventStorming 的討論串裡使用這個指令（先用 /storming start 開一場）。").setEphemeral(true).queue();
            return;
        }
        Session s = found.get();

        switch (full) {
            case "storming join" -> {
                // the facilitator picks people from the server; anyone else joins themselves
                if (s.isFacilitator(user.getId())) {
                    // Discord lets a menu take at most 25 picks: a role counts as one and brings everyone in it,
                    // and the menu stays, so the next 25 can be picked with it again
                    EntitySelectMenu people = EntitySelectMenu.create(StormIds.menu(StormIds.PEOPLE_MENU, s),
                                    EntitySelectMenu.SelectTarget.USER, EntitySelectMenu.SelectTarget.ROLE)
                            .setPlaceholder("選人或身分組（選身分組會加入裡面所有人）").setRequiredRange(1, 25).build();
                    event.reply("從這個伺服器選要加進「" + s.name + "」的人。選了就直接加入，bot 會在討論串 @ 他們。\n"
                                    + "一次最多選 25 個。人多的話可以直接選身分組（會加入裡面所有人），或選完再用這個選單選下一批。")
                            .addActionRow(people).addActionRow(StormingService.miroLinkButton(s)).setEphemeral(true).queue();
                } else {
                    replyLater(event, () -> storm.join(s, user.getId(), user.getName(), null, null), StormingService.miroLinkButton(s));
                }
            }
            case "storming role" -> {
                OptionMapping target = event.getOption("user");
                OptionMapping role = event.getOption("role");
                if (target == null || role == null) {
                    event.reply("請指定人與角色。").setEphemeral(true).queue();
                    return;
                }
                replyLater(event, () -> storm.role(s, user.getId(), target.getAsUser().getId(), target.getAsUser().getName(),
                        Role.valueOf(role.getAsString())));
            }
            case "storming close" -> replyLater(event, () -> storm.close(s, user.getId()));
            case "storming hotspot add" -> replyLater(event, () -> storm.hotspotAdd(s, user.getId(), str(event, "content"),
                    event.getOption("owner") == null ? null : event.getOption("owner").getAsUser().getId(), str(event, "due")));
            case "storming fix" -> replyLater(event, () -> storm.fix(s, user.getId(), str(event, "content")));
            case "storming undo" -> replyLater(event, () -> storm.undo(s, user.getId()));
            case "storming history" -> replyLater(event, () -> storm.history(s));
            case "storming timeline arrange" -> replyLater(event, () -> storm.timelineArrange(s, user.getId()));
            case "storming uml" -> {
                String roles = str(event, "roles");
                replyLater(event, () -> storm.flowDraft(s, user.getId(), roles));
            }
            case "storming check rules" -> replyLater(event, () -> storm.checkRules(s));
            case "storming context add" -> replyLater(event, () -> storm.contextAdd(s, user.getId(), str(event, "name"), str(event, "contains")));
            case "storming export backlog" -> replyLater(event, () -> storm.exportBacklog(s));
            default -> event.reply("不認得的指令。").setEphemeral(true).queue();
        }
    }

    private void startSession(SlashCommandInteractionEvent event) {
        if (event.getChannelType() != ChannelType.TEXT) {
            event.reply("請在一般文字頻道使用，bot 會在這裡開一個討論串。").setEphemeral(true).queue();
            return;
        }
        String name = str(event, "name");
        String board = str(event, "board");
        String focus = str(event, "focus");
        // only Software Design continues from a locked version; the other types start from the board
        String source = str(event, "source");
        Stage stage = StormOpening.parseType(str(event, "type"));
        if (stage == null) {
            event.reply("請選這場的類型：Big Picture、Process Modelling 或 Software Design。").setEphemeral(true).queue();
            return;
        }
        String sourceError = storm.sourceError(stage, source);
        if (sourceError != null) {
            event.reply(sourceError).setEphemeral(true).queue();
            return;
        }
        // template is free text with suggestions, so someone may type a board of another type
        String templateText = str(event, "template");
        String templateError = StormOpening.templateError(stage, templateText);
        if (templateError != null) {
            event.reply(templateError).setEphemeral(true).queue();
            return;
        }
        StormTemplate template = templateText == null || templateText.isBlank() ? StormTemplate.main(stage) : StormTemplate.find(templateText);
        event.deferReply().queue();
        workers.submit(() -> {
            try {
                ThreadChannel thread = event.getChannel().asTextChannel().createThreadChannel(THREAD_PREFIX + name).complete();
                Session s = storm.start(event.getGuild() == null ? null : event.getGuild().getId(), event.getChannel().getId(),
                        thread.getId(), event.getUser().getId(), event.getUser().getName(), name, board, focus, stage, template, source);
                event.getHook().sendMessage("已開始「" + s.name + "」（" + StormOpening.stageLabel(stage) + "・" + template.label + "）："
                        + thread.getAsMention()).queue();
            } catch (Exception e) {
                event.getHook().sendMessage("開場失敗：" + e.getMessage()).queue();
            }
        });
    }

    // ---------------- buttons ----------------

    @Override
    public void onButtonInteraction(ButtonInteractionEvent event) {
        String id = event.getComponentId();
        if (id.startsWith(StormIds.RESET + ":")) {
            onResetButton(event, id.split(":"));
            return;
        }
        if (!id.startsWith(StormIds.BUTTON + ":")) return;
        Press b = Press.of(id);
        // a private message is not in the thread: find the session by id. Only two kinds of buttons are sent
        // privately: answers to a sticky question (StickyQuestions checks the presser is the author it was sent to)
        // and a concern to post without a name (PrivateChat checks the presser wrote it)
        boolean privateKind = (b.is("p") || b.is("anon")) && b.args().size() > 1;
        Optional<Session> found = event.getChannelType() == ChannelType.PRIVATE
                ? (privateKind ? storm.activeById(b.sessionId()) : Optional.empty())
                : storm.byThread(event.getChannel().getId());
        if (found.isEmpty() || !found.get().id.equals(b.sessionId())) {
            event.reply("這個按鈕已失效。").setEphemeral(true).queue();
            return;
        }
        Session s = found.get();
        String actor = event.getUser().getId();
        String name = event.getUser().getName();

        if (b.is("miro")) {
            pickMiroAccount(event, s, actor);
            return;
        }
        // a form must be the first response to the press
        Form form = storm.form(s, actor, b);
        if (form != null) {
            if (form.refusal() != null) event.reply(form.refusal()).setEphemeral(true).queue();
            else event.replyModal(modal(s, b, form)).queue();
            return;
        }

        // an answer to one question of several: only that question's buttons go away; a vote holds no buttons at all
        onMessage(event, event.getMessage(), b.questionPrefix(), !b.isToggle(), () -> storm.onButton(s, actor, name, b));
    }

    /** The form, with the parts of the button that opened it as its id. */
    private static Modal modal(Session s, Press b, Form form) {
        List<String> parts = new ArrayList<>(List.of(b.action()));
        parts.addAll(b.args());
        TextInput.Builder field = TextInput.create(FORM_FIELD, form.question(), form.oneLine() ? TextInputStyle.SHORT : TextInputStyle.PARAGRAPH)
                .setRequired(form.required()).setMaxLength(form.maxLength());
        if (form.hint() != null) field.setPlaceholder(form.hint());
        if (form.value() != null) field.setValue(form.value());
        return Modal.create(StormIds.modal(s, parts.toArray(String[]::new)), form.title()).addComponents(ActionRow.of(field.build())).build();
    }

    /**
     * Runs what a press, a form or a menu asks for, and shows the outcome on the message it belongs to: "處理中"
     * when it takes a while, then a line saying who did what. Only what needs attention is told privately.
     */
    private void onMessage(IMessageEditCallback event, Message message, String prefix, boolean hold, Supplier<ButtonResult> work) {
        event.deferEdit().queue();
        PressedMessage pressed = pressedMessage(message);
        Object turn = pressed.begin(event.getUser().getName(), prefix, hold);
        CompletableFuture.delayedExecutor(SHOW_WAITING_MS, TimeUnit.MILLISECONDS).execute(() -> pressed.showWaiting(turn));
        workers.submit(() -> {
            ButtonResult r;
            try {
                r = work.get();
            } catch (Throwable e) {
                System.out.println("[Storm] press failed: " + e);
                r = ButtonResult.reply("處理失敗：" + e.getMessage());
            }
            pressed.finish(turn, r, text -> event.getHook().sendMessage(text).setEphemeral(true).queue());
        });
    }

    /** The kept state of this message; read from Discord's copy only the first time. */
    private PressedMessage pressedMessage(Message message) {
        synchronized (pressedMessages) {
            return pressedMessages.computeIfAbsent(message.getId(), id ->
                    new PressedMessage(message.getContentRaw(), message.getActionRows(), new PressedMessage.Target() {
                        @Override
                        public void edit(String content, List<ActionRow> rows, Runnable ok, Runnable failed) {
                            message.editMessage(content).setComponents(rows).queue(done -> ok.run(), err -> {
                                System.out.println("[Storm] could not edit message: " + err.getMessage());
                                failed.run();
                            });
                        }

                        @Override
                        public void reply(String line) {
                            message.reply(line).queue();
                        }
                    }));
        }
    }

    // ---------------- /storming reset ----------------

    /** Clears every session for everyone, so only server admins may, and only after a confirm button. */
    private void askReset(SlashCommandInteractionEvent event) {
        Member m = event.getMember();
        if (m == null || !(m.hasPermission(Permission.ADMINISTRATOR) || m.hasPermission(Permission.MANAGE_SERVER))) {
            event.reply("只有伺服器管理員（有「管理伺服器」權限的人）可以清除紀錄。").setEphemeral(true).queue();
            return;
        }
        String nonce = StormKit.shortId(8);
        pendingResets.put(nonce, new String[]{event.getUser().getId(), String.valueOf(System.currentTimeMillis())});
        replyLater(event, storm::resetSummary, Button.danger(StormIds.RESET + ":yes:" + nonce, "確定清除"),
                Button.secondary(StormIds.RESET + ":no:" + nonce, "取消"));
    }

    private void onResetButton(ButtonInteractionEvent event, String[] parts) {
        String[] pending = parts.length > 2 ? pendingResets.remove(parts[2]) : null;
        if (pending == null || !pending[0].equals(event.getUser().getId())) {
            event.editMessage("這個按鈕已失效，沒有清除任何東西。").setComponents().queue();
            return;
        }
        if (System.currentTimeMillis() - Long.parseLong(pending[1]) > RESET_CONFIRM_MS) {
            event.editMessage("超過 5 分鐘了，沒有清除任何東西。要清除請重新 /storming reset。").setComponents().queue();
            return;
        }
        if (!"yes".equals(parts[1])) {
            event.editMessage("已取消，沒有清除任何東西。").setComponents().queue();
            return;
        }
        String actor = event.getUser().getId();
        event.editMessage("清除中…").setComponents().queue();
        workers.submit(() -> {
            String result;
            try {
                result = storm.resetAll(actor);
            } catch (Exception e) {
                result = "清除失敗：" + e.getMessage();
            }
            event.getHook().editOriginal(result).queue();
        });
    }

    // ---------------- modals ----------------

    @Override
    public void onModalInteraction(ModalInteractionEvent event) {
        String id = event.getModalId();
        if (!id.startsWith(StormIds.MODAL + ":")) return;
        Press b = Press.of(id);
        Optional<Session> found = storm.byThread(event.getChannel().getId());
        if (found.isEmpty() || !found.get().id.equals(b.sessionId())) {
            event.reply("這個表單已失效。").setEphemeral(true).queue();
            return;
        }
        ModalMapping field = event.getValue(FORM_FIELD);
        String text = field == null ? "" : field.getAsString();
        onMessage(event, event.getMessage(), null, true,
                () -> storm.onForm(found.get(), event.getUser().getId(), event.getUser().getName(), b, text));
    }

    // ---------------- /storming start suggestions: template and source ----------------

    @Override
    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        if (!event.getFullCommandName().equals("storming start")) return;
        String focused = event.getFocusedOption().getName();
        OptionMapping type = event.getOption("type");
        Stage stage = StormOpening.parseType(type == null ? null : type.getAsString());
        List<Command.Choice> choices = new ArrayList<>();
        if ("template".equals(focused)) {
            for (StormTemplate t : StormTemplate.suggest(stage, event.getFocusedOption().getValue()))
                if (choices.size() < 25) choices.add(new Command.Choice(StormOpening.choiceName(t, stage == null), t.id));
        } else if ("source".equals(focused) && (stage == null || stage == Stage.DESIGN)) {
            for (String[] c : StormOpening.sourceChoices(event.getFocusedOption().getValue(), storm.processVersions()))
                if (choices.size() < 25) choices.add(new Command.Choice(c[0], c[1]));
        } else return;
        event.replyChoices(choices).queue();
    }

    // ---------------- /storming join picker and the demo board menu ----------------

    @Override
    public void onStringSelectInteraction(StringSelectInteractionEvent event) {
        String id = event.getComponentId();
        if (id.startsWith(StormIds.DEMO_MENU + ":")) {
            showDemo(event, Press.of(id).sessionId());
            return;
        }
        if (id.startsWith(StormIds.SEGMENT_MENU + ":")) {
            pickSegment(event, Press.of(id).sessionId());
            return;
        }
        if (id.startsWith(StormIds.TIMELINE_MENU + ":")) {
            timelineMenu(event, id.split(":"));
            return;
        }
        if (!id.startsWith(StormIds.JOIN_MENU + ":")) return;
        Optional<Session> found = storm.byThread(event.getChannel().getId());
        if (found.isEmpty() || !found.get().id.equals(Press.of(id).sessionId()) || event.getSelectedOptions().isEmpty()) {
            event.reply("這個選單已失效。").setEphemeral(true).queue();
            return;
        }
        var option = event.getSelectedOptions().get(0);
        replyLater(event, () -> storm.linkMiro(found.get(), event.getUser().getId(), event.getUser().getName(),
                option.getValue(), option.getLabel()));
    }

    /** ［對應我的 Miro 帳號（選填）］: only the presser sees the board members to pick from. */
    private void pickMiroAccount(ButtonInteractionEvent event, Session s, String actor) {
        if (s.roleOf(actor) == null) {
            event.reply(StormingService.NOT_JOINED).setEphemeral(true).queue();
            return;
        }
        event.deferReply(true).queue();
        workers.submit(() -> {
            List<String[]> members;
            try {
                members = storm.boardMembers(s);
            } catch (Exception e) {
                members = List.of();
            }
            if (members.isEmpty()) {
                event.getHook().sendMessage("讀不到白板成員（主持人要先 /miro_connect）。不對應也可以照常參加。").queue();
                return;
            }
            StringSelectMenu.Builder menu = StringSelectMenu.create(StormIds.menu(StormIds.JOIN_MENU, s)).setPlaceholder("你在 Miro 上是哪一位？");
            for (String[] m : members) menu.addOption(StormKit.truncate(m[1], 100), m[0]);
            event.getHook().sendMessage("選出你在 Miro 上的帳號，bot 就能認出哪些便利貼是你寫的。")
                    .addActionRow(menu.build()).queue();
        });
    }

    /** The facilitator's /storming join picker: the people chosen from the server are in right away. */
    @Override
    public void onEntitySelectInteraction(EntitySelectInteractionEvent event) {
        String id = event.getComponentId();
        if (!id.startsWith(StormIds.PEOPLE_MENU + ":")) return;
        Optional<Session> found = storm.byThread(event.getChannel().getId());
        if (found.isEmpty() || !found.get().id.equals(Press.of(id).sessionId())) {
            event.reply("這個選單已失效。").setEphemeral(true).queue();
            return;
        }
        Map<String, String> people = new LinkedHashMap<>();   // discord id → name
        for (User u : event.getMentions().getUsers())
            if (!u.isBot()) people.put(u.getId(), u.getName());
        List<net.dv8tion.jda.api.entities.Role> roles = event.getMentions().getRoles();
        Guild guild = event.getGuild();
        replyLater(event, () -> {
            // the members of a role have to be loaded from Discord: they are not all cached
            try {
                for (net.dv8tion.jda.api.entities.Role role : roles)
                    for (Member m : (role.isPublicRole() ? guild.loadMembers() : guild.findMembersWithRoles(role)).get())
                        if (!m.getUser().isBot()) people.putIfAbsent(m.getId(), m.getUser().getName());
            } catch (Exception e) {
                return "讀不到身分組的成員：" + e.getMessage();
            }
            if (people.isEmpty())
                return roles.isEmpty() ? "選到的都是 bot，沒有加任何人。" : "選到的身分組裡沒有人（bot 不算），沒有加任何人。";
            return storm.addPeople(found.get(), event.getUser().getId(), pairs(people));
        });
    }

    private static List<String[]> pairs(Map<String, String> people) {
        List<String[]> out = new ArrayList<>();
        people.forEach((id, name) -> out.add(new String[]{id, name}));
        return out;
    }

    /** "看其他白板的例子": only the person who picked sees the image. */
    private void showDemo(StringSelectInteractionEvent event, String sessionId) {
        Optional<Session> found = storm.byThread(event.getChannel().getId());
        StormTemplate t = event.getValues().isEmpty() ? null : StormTemplate.find(event.getValues().get(0));
        if (found.isEmpty() || !found.get().id.equals(sessionId) || t == null) {
            event.reply("這個選單已失效。").setEphemeral(true).queue();
            return;
        }
        storm.logDemoView(found.get(), event.getUser().getId(), t);
        byte[] png = StormOpening.image(t);
        ReplyCallbackAction reply = event.reply(StormOpening.demoText(t, false)).setEphemeral(true);
        if (png != null) reply = reply.addFiles(FileUpload.fromData(png, t.id + ".png"));
        reply.queue();
    }

    /** "選一段": the segment of the Big Picture version this Process Modelling session zooms into. */
    private void pickSegment(StringSelectInteractionEvent event, String sessionId) {
        Optional<Session> found = storm.byThread(event.getChannel().getId());
        int number;
        try {
            number = Integer.parseInt(event.getValues().get(0));
        } catch (RuntimeException e) {
            number = 0;
        }
        if (found.isEmpty() || !found.get().id.equals(sessionId) || number <= 0) {
            event.reply("這個選單已失效。").setEphemeral(true).queue();
            return;
        }
        int picked = number;
        onMessage(event, event.getMessage(), null, true, () -> storm.pickSegment(found.get(), event.getUser().getId(), picked));
    }

    /**
     * The timeline proposal's menus (stt:{session}:{proposal}:merge|split): the old proposal message loses its
     * menus and buttons when a new one is posted.
     */
    private void timelineMenu(StringSelectInteractionEvent event, String[] parts) {
        Optional<Session> found = storm.byThread(event.getChannel().getId());
        int k;
        try {
            k = Integer.parseInt(event.getValues().get(0));
        } catch (RuntimeException e) {
            k = -1;
        }
        if (parts.length < 4 || found.isEmpty() || !found.get().id.equals(parts[1]) || k < 0) {
            event.reply("這個選單已失效。").setEphemeral(true).queue();
            return;
        }
        int picked = k;
        onMessage(event, event.getMessage(), null, true, () ->
                storm.timelineMenu(found.get(), event.getUser().getId(), event.getUser().getName(), parts[2], parts[3], picked));
    }

    // ---------------- helpers ----------------

    /** A private answer to a command or a menu: "思考中" at once, the outcome (with these buttons) when it is there. */
    private void replyLater(IReplyCallback event, Supplier<String> work, ItemComponent... buttons) {
        event.deferReply(true).queue();
        workers.submit(() -> {
            String reply;
            try {
                reply = work.get();
            } catch (Throwable e) {   // an Error too: nobody should be left with 思考中
                reply = "處理失敗：" + e.getMessage();
                System.out.println("[Storm] command failed: " + e);
            }
            var message = event.getHook().sendMessage(reply == null || reply.isBlank() ? "完成。" : reply);
            (buttons.length == 0 ? message : message.addActionRow(buttons)).queue();
        });
    }

    private static String str(SlashCommandInteractionEvent event, String option) {
        OptionMapping m = event.getOption(option);
        return m == null ? null : m.getAsString().trim();
    }

}

package ntou.soselab.chatops4msa.storming;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.components.*;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.interactions.components.selections.*;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.modals.*;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.requests.restaction.*;
import net.dv8tion.jda.api.requests.restaction.interactions.*;
import net.dv8tion.jda.api.utils.data.DataObject;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Group;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.springframework.core.env.StandardEnvironment;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * What people see after a press: the message changes, and only problems are told privately. (A) PressedMessage alone;
 * (B) real JDA events into the real StormCommandListener and StormingService, with Discord, Miro and the LLM faked.
 */
public class AckHarness {

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    // ---------------- a fake Discord ----------------

    /** Answers by method name; anything else returns the proxy itself when it fits (fluent calls), or an empty value. */
    interface Answer {
        Object of(String method, Object[] args);
    }

    static final Object PASS = new Object();

    @SuppressWarnings("unchecked")
    static <T> T fake(Class<T> type, Answer answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, args) -> {
            if (m.getName().equals("hashCode") && args == null) return System.identityHashCode(p);
            if (m.getName().equals("equals")) return p == args[0];
            if (m.getName().equals("toString") && args == null) return type.getSimpleName();
            Object r = answer.of(m.getName(), args);
            if (r != PASS) return r;
            if (m.isDefault()) return java.lang.reflect.InvocationHandler.class == null ? null : invokeDefault(p, m, args);
            Class<?> t = m.getReturnType();
            if (t == boolean.class) return false;
            if (t == int.class) return 0;
            if (t == long.class) return 0L;
            return t.isInstance(p) ? p : null;
        });
    }

    static Object invokeDefault(Object p, java.lang.reflect.Method m, Object[] args) throws Throwable {
        return java.lang.invoke.MethodHandles.privateLookupIn(m.getDeclaringClass(), java.lang.invoke.MethodHandles.lookup())
                .unreflectSpecial(m, m.getDeclaringClass()).bindTo(p).invokeWithArguments(args == null ? new Object[0] : args);
    }

    static final ScheduledExecutorService wire = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "discord");
        t.setDaemon(true);
        return t;
    });
    static final int LATENCY = 40;
    static int ids = 1;

    /** A message in the thread, as it is on Discord; every edit is kept. */
    static class Msg {
        final String id = "m" + ids++;
        volatile String content;
        volatile List<ActionRow> rows;
        volatile boolean broken;
        final List<String> history = Collections.synchronizedList(new ArrayList<>());
        final List<String> replies = Collections.synchronizedList(new ArrayList<>());

        Msg(String content, List<ActionRow> rows) {
            this.content = content;
            this.rows = rows;
        }

        /** The copy Discord sends with a press: as the message is at that moment. */
        Message snapshot() {
            String c = content;
            List<ActionRow> r = rows;
            return fake(Message.class, (m, a) -> switch (m) {
                case "getId" -> id;
                case "getContentRaw" -> c;
                case "getActionRows" -> r;
                case "editMessage" -> editAction((CharSequence) a[0]);
                case "reply" -> fake(MessageCreateAction.class, (m2, a2) -> {
                    if (m2.equals("queue")) {
                        replies.add(String.valueOf(a[0]));
                        return null;
                    }
                    return PASS;
                });
                default -> throw new IllegalStateException("Message." + m);
            });
        }

        @SuppressWarnings("unchecked")
        private MessageEditAction editAction(CharSequence text) {
            List<ActionRow> next = new ArrayList<>();
            return fake(MessageEditAction.class, (m, a) -> {
                if (m.equals("setComponents")) {
                    next.addAll((Collection<ActionRow>) a[0]);
                    return PASS2(m);
                }
                if (m.equals("queue")) {
                    wire.schedule(() -> {
                        if (broken) {
                            ((Consumer<Throwable>) a[1]).accept(new RuntimeException("Unknown Message"));
                            return;
                        }
                        content = text.toString();
                        rows = next;
                        history.add(show());
                        ((Consumer<Object>) a[0]).accept(null);
                    }, LATENCY, TimeUnit.MILLISECONDS);
                    return null;
                }
                return PASS;
            });
        }

        String show() {
            StringBuilder sb = new StringBuilder(content);
            for (ActionRow row : rows)
                for (ItemComponent c : row.getComponents())
                    if (c instanceof Button b) sb.append(b.isDisabled() ? "(" : "［").append(b.getLabel()).append(b.isDisabled() ? ")" : "］");
                    else if (c instanceof SelectMenu s) sb.append(s.isDisabled() ? "(選單)" : "［選單］");
            return sb.toString();
        }

        Button button(String label) {
            for (ActionRow row : rows)
                for (ItemComponent c : row.getComponents()) if (c instanceof Button b && b.getLabel().contains(label)) return b;
            return null;
        }
    }

    /** the fluent call keeps the same proxy */
    static Object PASS2(String m) {
        return PASS;
    }

    /** What each person was told privately, and any "thinking…" reply opened. */
    static final Map<String, List<String>> privately = new ConcurrentHashMap<>();
    static final List<String> thinking = Collections.synchronizedList(new ArrayList<>());
    static final JDA jda = fake(JDA.class, (m, a) -> PASS);

    static User user(String id, String name) {
        return fake(User.class, (m, a) -> switch (m) {
            case "getId" -> id;
            case "getName" -> name;
            default -> PASS;
        });
    }

    static Answer interaction(Msg msg, String thread, String id, String name, Map<String, Object> more) {
        Message copy = msg.snapshot();
        InteractionHook hook = fake(InteractionHook.class, (m, a) -> {
            if (!m.equals("sendMessage")) return PASS;
            boolean[] hidden = {false};
            return fake(WebhookMessageCreateAction.class, (m2, a2) -> {
                if (m2.equals("setEphemeral")) hidden[0] = (Boolean) a2[0];
                if (m2.equals("queue")) {
                    privately.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>()).add((hidden[0] ? "" : "PUBLIC ") + a[0]);
                    return null;
                }
                return PASS;
            });
        });
        return (m, a) -> {
            if (more.containsKey(m)) return more.get(m);
            return switch (m) {
                case "getMessage" -> copy;
                case "getUser" -> user(id, name);
                case "getChannel", "getMessageChannel" -> fake(MessageChannelUnion.class, (m2, a2) -> switch (m2) {
                    case "getId" -> thread;
                    case "getType" -> ChannelType.GUILD_PUBLIC_THREAD;
                    default -> PASS;
                });
                case "getChannelType" -> ChannelType.GUILD_PUBLIC_THREAD;
                case "getHook" -> hook;
                case "deferEdit" -> fake(MessageEditCallbackAction.class, (m2, a2) -> m2.equals("queue") ? null : PASS);
                case "deferReply", "reply", "replyModal" -> {
                    if (m.equals("replyModal")) opened = (Modal) a[0];
                    thinking.add(m + (a == null ? "" : " " + a[0]));
                    yield m.equals("replyModal") ? fake(ModalCallbackAction.class, (m2, a2) -> m2.equals("queue") ? null : PASS)
                            : fake(ReplyCallbackAction.class, (m2, a2) -> {
                                if (m2.equals("setContent")) saidAtOnce = (String) a2[0];
                                return m2.equals("queue") ? null : PASS;
                            });
                }
                default -> PASS;
            };
        };
    }

    static StormCommandListener listener;
    /** The form the last press opened. */
    static Modal opened;
    /** The reply that was the first response to the last press. */
    static String saidAtOnce;

    static void press(Msg m, String thread, String id, String name, String label) {
        Button b = m.button(label);
        if (b == null) throw new IllegalStateException("no button " + label + " on " + m.show());
        pressId(m, thread, id, name, b.getId());
    }

    static void pressId(Msg m, String thread, String id, String name, String button) {
        ButtonInteraction i = fake(ButtonInteraction.class, interaction(m, thread, id, name, Map.of("getComponentId", button)));
        listener.onButtonInteraction(new ButtonInteractionEvent(jda, 1, i));
    }

    static void choose(Msg m, String thread, String id, String name, String menu, String value) {
        StringSelectInteraction i = fake(StringSelectInteraction.class,
                interaction(m, thread, id, name, Map.of("getComponentId", menu, "getValues", List.of(value))));
        listener.onStringSelectInteraction(new StringSelectInteractionEvent(jda, 1, i));
    }

    static void form(Msg m, String thread, String id, String name, String modal, String text) {
        ModalMapping field = new ModalMapping(DataObject.empty().put("custom_id", "reason").put("value", text).put("type", 4));
        ModalInteraction i = fake(ModalInteraction.class,
                interaction(m, thread, id, name, Map.of("getModalId", modal, "getValues", List.of(field))));
        listener.onModalInteraction(new ModalInteractionEvent(jda, 1, i));
    }

    static List<String> told(String id) {
        return privately.getOrDefault(id, List.of());
    }

    static void clean() {
        privately.clear();
        thinking.clear();
    }

    static void rest(int ms) throws Exception {
        Thread.sleep(ms);
    }

    // ---------------- the bot's side ----------------

    static final List<Msg> thread = new CopyOnWriteArrayList<>();

    static class Messenger extends JoinHarness.Messenger {
        @Override
        public void post(Session s, String text) {
            super.post(s, text);
            thread.add(new Msg(text, List.of()));
        }

        @Override
        public void post(Session s, String text, List<Button> bs) {
            super.post(s, text, bs);
            thread.add(new Msg(text, StormMessenger.rows(bs)));
        }

        @Override
        public void postRows(Session s, String text, List<ActionRow> rows) {
            thread.add(new Msg(text, rows));
        }

        @Override
        public void postMenu(Session s, String text, StringSelectMenu menu, List<Button> buttons) {
            List<ActionRow> rows = new ArrayList<>(List.of(ActionRow.of(menu)));
            rows.addAll(StormMessenger.rows(buttons));
            thread.add(new Msg(text, rows));
        }
    }

    static Msg with(String part) {
        return thread.stream().filter(m -> m.content.contains(part)).reduce((x, y) -> y).orElseThrow(() -> new IllegalStateException("no message: " + part));
    }

    /** Two phases; as slow as told, and it can fail. */
    static class SlowLlm extends MergeHarness.FakeLlm {
        volatile int ms = 0;
        volatile boolean broken = false;

        SlowLlm(StandardEnvironment env, StormStore store, Map<String, List<String>> labels) {
            super(env, store, labels);
        }

        @Override
        public TimelinePlan planTimeline(Session session, List<Sticky> e, List<Sticky> others) {
            timelineCalls++;
            try {
                Thread.sleep(ms);
            } catch (InterruptedException x) {
                throw new IllegalStateException(x);
            }
            if (broken) throw new IllegalStateException("LLM timeout");
            int half = e.size() / 2;
            return new TimelinePlan(List.of(new TimelinePlan.Phase("開缺", e.subList(0, half).stream().map(x -> List.of(x.id)).toList()),
                    new TimelinePlan.Phase("面試", e.subList(half, e.size()).stream().map(x -> List.of(x.id)).toList())),
                    List.of(), Map.of(), List.of(), List.of(), List.of());
        }
    }

    static StormStore store;
    static StormingService storm;
    static MiroTokenStore tokens;

    static Session start(String t, Stage stage, Step step) {
        thread.clear();
        Session s = storm.start("g", "c", t, "fac", "主持人", "招募 " + t, "board-1", "招募：從開缺到報到", stage, StormTemplate.main(stage), null);
        storm.join(s, "p1", "小明", null, null);
        storm.join(s, "p2", "小華", null, null);
        if (step == null) return s;
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "modeend"));
        s = store.byId(s.id).get();
        s.step = step;
        store.save(s);
        thread.clear();
        return s;
    }

    static class Hand implements PressedMessage.Target {
        final List<String> edits = new ArrayList<>(), replies = new ArrayList<>();
        final List<List<ActionRow>> rows = new ArrayList<>();
        final Deque<Runnable[]> open = new ArrayDeque<>();

        public void edit(String content, List<ActionRow> r, Runnable ok, Runnable failed) {
            edits.add(content);
            rows.add(r);
            open.add(new Runnable[]{ok, failed});
        }

        public void reply(String line) {
            replies.add(line);
        }

        String last() {
            return edits.get(edits.size() - 1);
        }

        String buttons() {
            StringBuilder sb = new StringBuilder();
            for (ActionRow row : rows.get(rows.size() - 1))
                for (ItemComponent c : row.getComponents()) if (c instanceof Button b) sb.append(b.getLabel()).append(b.isDisabled() ? "- " : " ");
            return sb.toString().trim();
        }

        void ok() {
            open.poll()[0].run();
        }

        void fail() {
            open.poll()[1].run();
        }
    }

    static List<ActionRow> two() {
        return List.of(ActionRow.of(Button.primary("st:s:p:a:keep", "①保留"), Button.danger("st:s:p:a:delete", "①刪除")),
                ActionRow.of(Button.primary("st:s:p:b:keep", "②保留"), Button.danger("st:s:p:b:delete", "②刪除")));
    }

    static final Consumer<String> NOBODY = x -> check(false, "nobody should be told: " + x);

    static void alone() {
        System.out.println("=== A. PressedMessage alone ===");
        Hand h = new Hand();
        PressedMessage m = new PressedMessage("兩題", two(), h);
        Object t = m.begin("小明", "st:s:p:a:", true);
        check(h.edits.isEmpty(), "a press alone changes nothing yet");
        m.finish(t, ButtonResult.answered("小明：保留"), NOBODY);
        m.showWaiting(t);
        check(h.edits.size() == 1 && h.last().equals("兩題\n✅ 小明：保留") && h.buttons().equals("②保留 ②刪除"),
                "a quick answer is one edit: " + h.last().replace("\n", " / ") + " [" + h.buttons() + "]");

        // the first edit has not reached Discord yet; two more answers wait and go out together
        Object u = m.begin("小華", "st:s:p:b:", true);
        m.showWaiting(u);
        check(h.edits.size() == 1, "one edit at a time");
        h.ok();
        check(h.last().endsWith("✅ 小明：保留\n⏳ 處理中…（小華）") && h.buttons().equals("②保留- ②刪除-"), "waiting shows who, and holds that question: " + h.buttons());
        m.finish(u, ButtonResult.answeredBut("小華：刪除（Miro 沒有改成功，請手動處理）"), NOBODY);
        h.ok();
        check(h.last().equals("兩題\n✅ 小明：保留\n⚠️ 小華：刪除（Miro 沒有改成功，請手動處理）") && h.buttons().isEmpty(), "both lines are there, no buttons left");
        h.ok();

        h = new Hand();
        m = new PressedMessage("草稿", two(), h);
        List<String> told = new ArrayList<>();
        m.finish(m.begin("小明", null, true), ButtonResult.reply("由主持人決定。"), told::add);
        check(h.edits.isEmpty() && told.equals(List.of("由主持人決定。")), "refused: told privately, the message is untouched");
        t = m.begin("主持人", null, true);
        m.showWaiting(t);
        check(h.buttons().equals("①保留- ①刪除- ②保留- ②刪除-"), "without a question all buttons are held");
        h.ok();
        m.finish(t, ButtonResult.reply("處理失敗：timeout"), told::add);
        check(h.last().equals("草稿") && h.buttons().equals("①保留 ①刪除 ②保留 ②刪除") && told.size() == 2, "failed: the waiting line goes and the buttons work again");
        h.ok();
        m.finish(m.begin("主持人", null, true), ButtonResult.expired("這個按鈕已經過期"), told::add);
        check(h.last().equals("草稿") && h.buttons().isEmpty() && told.size() == 3, "expired: told privately, the buttons go");

        h = new Hand();
        m = new PressedMessage("選模式", two(), h);
        m.finish(m.begin("小明", null, false), ButtonResult.tally("新手 1・熟悉 0"), NOBODY);
        h.ok();
        t = m.begin("小華", null, false);
        m.showWaiting(t);
        check(h.buttons().equals("①保留 ①刪除 ②保留 ②刪除"), "a vote that waits does not hold the buttons for others");
        h.ok();
        m.finish(t, ButtonResult.tally("新手 1・熟悉 1"), NOBODY);
        check(h.last().equals("選模式\n🗳️ 新手 1・熟悉 1"), "a new count replaces the old one");

        h = new Hand();
        told.clear();
        m = new PressedMessage("題目", two(), h);
        m.finish(m.begin("小明", "st:s:p:a:", true), ButtonResult.answered("小明：保留"), told::add);
        h.fail();
        check(told.equals(List.of("✅ 小明：保留")), "when Discord refuses the edit the presser is told privately");

        h = new Hand();
        String longText = "長".repeat(1990);
        m = new PressedMessage(longText, two(), h);
        m.finish(m.begin("小明", "st:s:p:a:", true), ButtonResult.answered("小明：保留第一張便利貼"), NOBODY);
        check(h.last().equals(longText) && h.replies.equals(List.of("✅ 小明：保留第一張便利貼")) && h.buttons().equals("②保留 ②刪除"),
                "no room left: the line is a message under it, nothing is cut");

        h = new Hand();
        m = new PressedMessage("兩題\n✅ 小明：保留\n🗳️ 舊票數\n⏳ 處理中…（小華）", two(), h);
        m.finish(m.begin("小華", null, false), ButtonResult.tally("新票數"), NOBODY);
        check(h.last().equals("兩題\n✅ 小明：保留\n🗳️ 新票數"), "after a restart the earlier lines are read back, a stuck waiting line goes");
    }

    static void prefixes() {
        System.out.println("=== B0. which buttons an answer takes away ===");
        check("st:s:agg:canvas:g1".equals(Press.of("st:s:agg:canvas:g1").questionPrefix()) && Press.of("st:s:agg:canvas").questionPrefix() == null
                && Press.of("st:s:agg:propose").questionPrefix() == null, "[重新起草這個] takes only itself away; [重新分群] takes nothing");
    }

    static void run() throws Exception {
        alone();
        prefixes();

        String dataDir = Bench.dataDir("ack");
        StandardEnvironment env = Bench.env(dataDir);
        store = new StormStore(env);
        TimelineFlowHarness.Miro miro = new TimelineFlowHarness.Miro();
        tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        boolean[] offline = {false};
        BoardReader reader = new BoardReader(miro, tokens) {
            @Override
            public BoardSnapshot read(Session s) {
                if (offline[0]) throw new IllegalStateException("讀不到白板（測試）");
                return super.read(s);
            }
        };
        Messenger msg = new Messenger();
        Map<String, List<String>> labels = new HashMap<>();
        labels.put("e2", List.of("unclear"));
        labels.put("e5", List.of("out_of_scope"));
        SlowLlm llm = new SlowLlm(env, store, labels);
        storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);
        listener = new StormCommandListener(storm);
        miro.addFrame("F0", "Big Picture 牆", 2000, 500, 4000, 1000);
        String[] texts = {"職缺已開立", "處理一下", "履歷已投遞", "面試已安排", "員工旅遊已報名", "錄取通知已寄出"};
        for (int i = 0; i < texts.length; i++) {
            Sticky st = new Sticky();
            st.id = "e" + (i + 1);
            st.text = texts[i];
            st.color = "orange";
            st.x = 200 + i * 300;
            st.y = 400;
            st.width = 200;
            st.height = 228;
            st.parentFrameId = "F0";
            miro.addSticky(st);
        }

        System.out.println("=== B1. the mode vote ===");
        start("t-vote", Stage.BIG_PICTURE, null);
        Msg vote = with("選模式");
        press(vote, "t-vote", "p1", "小明", "新手模式");
        rest(200);
        System.out.println("  | " + vote.show().replace("\n", " / "));
        check(vote.content.endsWith("🗳️ 目前票數：新手 1・熟悉 0"), "the count is on the message");
        press(vote, "t-vote", "p2", "小華", "熟悉模式");
        press(vote, "t-vote", "fac", "主持人", "新手模式");
        rest(300);
        check(vote.content.endsWith("🗳️ 目前票數：新手 2・熟悉 1") && vote.content.indexOf("🗳️") == vote.content.lastIndexOf("🗳️"), "one count, up to date");
        check(privately.isEmpty() && thinking.isEmpty(), "nobody got a private reply");
        press(vote, "t-vote", "p1", "小明", "新手模式");
        rest(200);
        check(told("p1").equals(List.of("你已經投新手模式了；要改就按另一個。")), "the same vote again: " + told("p1"));
        clean();
        press(vote, "t-vote", "p1", "小明", "結束投票");
        rest(200);
        check(told("p1").equals(List.of("由主持人結束投票。")) && vote.button("結束投票") != null, "a participant cannot end it: " + told("p1"));
        press(vote, "t-vote", "fac", "主持人", "結束投票");
        rest(200);
        System.out.println("  | " + vote.show().replace("\n", " / "));
        check(vote.content.endsWith("🗳️ 目前票數：新手 2・熟悉 1\n✅ 投票結束：這場用新手模式") && vote.rows.isEmpty() && told("fac").isEmpty(), "ended: on the message, no buttons, no reply");
        clean();

        System.out.println("=== B2. two people answer at the same moment ===");
        Session s = start("t-two", Stage.BIG_PICTURE, Step.BP_GAPS);
        Bench.next(storm, s, "fac");
        List<Msg> asked = thread.stream().filter(m -> m.rows.stream().flatMap(r -> r.getComponents().stream())
                .anyMatch(c -> c instanceof Button b && b.getId() != null && b.getId().contains(":p:"))).toList();
        asked.forEach(m -> System.out.println("  | " + m.show().replace("\n", " / ")));
        Msg q = asked.get(0);
        if (asked.size() == 1) {
            Set<String> qs = new LinkedHashSet<>();
            q.rows.forEach(r -> r.getButtons().forEach(b -> qs.add(b.getId().substring(0, b.getId().lastIndexOf(':')))));
            List<String> two = new ArrayList<>(qs);
            Session f = s;
            pressId(q, "t-two", "p1", "小明", two.get(0) + ":skip");
            pressId(q, "t-two", "p2", "小華", two.get(1) + ":skip");
            rest(400);
            System.out.println("  | " + q.show().replace("\n", " / "));
            check(q.content.contains("✅ 小明：") && q.content.contains("✅ 小華："), "both answers are on the message");
            check(q.rows.isEmpty() && privately.isEmpty() && thinking.isEmpty(), "both questions' buttons are gone, nobody was told anything");
        } else check(false, "expected both questions in one message");
        clean();

        System.out.println("=== B3. slow work, and who may ===");
        s = start("t-slow", Stage.BIG_PICTURE, Step.BP_GAPS);
        Bench.next(storm, s, "fac");
        Msg wait = with("問題都答完我就排時間軸");
        llm.ms = 1500;
        press(wait, "t-slow", "p1", "小明", "開始排時間軸");
        rest(200);
        check(told("p1").equals(List.of("由主持人決定什麼時候開始排。")) && wait.history.isEmpty(), "refused: only 小明 sees why, the message did not change");
        clean();
        press(wait, "t-slow", "fac", "主持人", "開始排時間軸");
        rest(300);
        check(wait.history.isEmpty(), "nothing in the first 0.3 s");
        rest(700);
        System.out.println("  | " + wait.show().replace("\n", " / "));
        check(wait.content.endsWith("⏳ 處理中…（主持人）") && wait.button("開始排時間軸").isDisabled(), "after 0.7 s it says so and holds the button");
        rest(1000);
        System.out.println("  | " + wait.show().replace("\n", " / "));
        check(wait.content.endsWith("✅ 主持人開始排時間軸") && !wait.content.contains("⏳") && wait.rows.isEmpty() && wait.history.size() == 2, "then what was done (2 edits in all)");
        check(privately.isEmpty() && thinking.isEmpty(), "no private reply");
        llm.ms = 0;

        System.out.println("=== B4. the timeline: menu, a board that cannot be read, applied ===");
        Msg plan = thread.stream().filter(m -> m.button("套用") != null).reduce((x, y) -> y).orElseThrow();
        System.out.println("  | " + plan.show().replace("\n", " / "));
        offline[0] = true;
        press(plan, "t-slow", "fac", "主持人", "套用");
        rest(250);
        check(told("fac").equals(List.of("讀不到白板，沒有套用。")) && !plan.content.contains("✅") && plan.button("套用") != null,
                "board unreadable: told why, the message does not claim it was applied, the button still works");
        offline[0] = false;
        clean();
        String menu = plan.rows.stream().flatMap(r -> r.getComponents().stream()).filter(c -> c instanceof SelectMenu).map(c -> ((SelectMenu) c).getId())
                .filter(x -> x.endsWith(":merge")).findFirst().orElseThrow();
        choose(plan, "t-slow", "fac", "主持人", menu, "0");
        rest(300);
        check(plan.content.endsWith("✅ 主持人 改了切法，新的提案在下面") && plan.rows.isEmpty() && privately.isEmpty() && thinking.isEmpty(), "merging two phases: the old proposal says so");
        Msg plan2 = thread.stream().filter(m -> m.button("套用") != null).reduce((x, y) -> y).orElseThrow();
        press(plan2, "t-slow", "fac", "主持人", "套用");
        rest(400);
        check(plan2.content.endsWith("✅ 主持人套用了這個順序") && plan2.rows.isEmpty() && privately.isEmpty(), "applied");
        clean();

        System.out.println("=== B5. an error, a double click ===");
        s = start("t-err", Stage.BIG_PICTURE, Step.BP_GAPS);
        Bench.next(storm, s, "fac");
        wait = with("問題都答完我就排時間軸");
        llm.ms = 900;
        llm.broken = true;
        press(wait, "t-err", "fac", "主持人", "開始排時間軸");
        rest(1300);
        System.out.println("  | " + wait.show().replace("\n", " / ") + "   private: " + told("fac"));
        check(told("fac").equals(List.of("處理失敗：LLM timeout")) && !wait.content.contains("⏳") && !wait.button("開始排時間軸").isDisabled(), "failed: told privately, the button is back");
        llm.broken = false;
        llm.ms = 0;
        clean();
        s = start("t-dbl", Stage.BIG_PICTURE, Step.BP_SETUP);
        Msg next = new Msg("做完這一步，主持人按：", List.of(ActionRow.of(Button.primary("st:" + s.id + ":next:" + Step.BP_SETUP.next().name(), "下一步"))));
        press(next, "t-dbl", "fac", "主持人", "下一步");
        press(next, "t-dbl", "fac", "主持人", "下一步");
        rest(400);
        System.out.println("  | " + next.show().replace("\n", " / ") + "   private: " + told("fac"));
        check(store.byId(s.id).get().step == Step.BP_SETUP.next() && told("fac").size() == 1 && told("fac").get(0).contains("已經過期"), "pressed twice: one step on, the second press is told so");
        check(next.content.equals("做完這一步，主持人按：\n✅ 主持人進入「" + Step.BP_SETUP.next().label + "」") && next.rows.isEmpty(), "the message says it once");
        clean();

        System.out.println("=== B6. [結束] left on an old message ===");
        Session e = store.byId(s.id).get();
        e.step = Step.BP_TIMELINE;
        store.save(e);
        Msg end = new Msg("要結束發想嗎？", List.of(ActionRow.of(Button.primary("st:" + s.id + ":end:yes", "結束"))));
        press(end, "t-dbl", "fac", "主持人", "結束");
        rest(250);
        check(store.byId(s.id).get().step == Step.BP_TIMELINE && told("fac").get(0).contains("已經過期") && end.rows.isEmpty(), "it does not move the session on again: " + told("fac"));
        clean();

        System.out.println("=== B7. Hot Spot votes stay private ===");
        Msg hot = new Msg("Hot Spot（1–1）", List.of(ActionRow.of(Button.secondary("st:" + s.id + ":vote:h1", "offer 可以重發嗎？"))));
        press(hot, "t-dbl", "p1", "小明", "offer");
        rest(200);
        check(told("p1").equals(List.of("你目前投了 1 票。")) && hot.history.isEmpty(), "only 小明 sees it: " + told("p1"));
        clean();

        System.out.println("=== B8. forms and [重新檢查] in Process Modelling ===");
        s = start("t-pm", Stage.PROCESS, Step.PM_TRIGGERS);
        Msg pick = new Msg("選一段", List.of(ActionRow.of(StringSelectMenu.create("stg:x").addOption("面試", "1").build()), ActionRow.of(Button.secondary("st:" + s.id + ":bf:write", "自己寫主軸"))));
        form(pick, "t-pm", "fac", "主持人", "stm:" + s.id + ":bf:write", "  ");
        rest(200);
        check(told("fac").equals(List.of("主軸是空的，沒有改。")) && pick.history.isEmpty(), "an empty 主軸: told privately, the message does not say it was written");
        clean();
        form(pick, "t-pm", "fac", "主持人", "stm:" + s.id + ":bf:write", "面試安排");
        rest(250);
        System.out.println("  | " + pick.show().replace("\n", " / "));
        check(pick.content.endsWith("✅ 主持人 自己寫了主軸") && pick.show().contains("［選單］") && privately.isEmpty() && thinking.isEmpty(), "written: on the message, the menu stays");
        Msg re = new Msg("已補齊 0／6 個事件的 Command。", List.of(ActionRow.of(Button.secondary("st:" + s.id + ":recheck", "重新檢查"))));
        press(re, "t-pm", "p1", "小明", "重新檢查");
        rest(250);
        check(re.content.endsWith("✅ 小明 重新檢查了，新的結果在下面") && re.rows.isEmpty() && privately.isEmpty() && with("已補齊").button("重新檢查") != null, "checked again: the new report has the button");
        offline[0] = true;
        Msg re2 = with("已補齊");
        press(re2, "t-pm", "p1", "小明", "重新檢查");
        rest(250);
        check(told("p1").size() == 1 && told("p1").get(0).startsWith("沒有重新檢查") && re2.button("重新檢查") != null, "board unreadable: " + told("p1"));
        offline[0] = false;
        clean();

        System.out.println("=== B8b. every form opens at once, for those who may fill it in ===");
        // who presses, the button, what the form says, required, longest answer
        Object[][] forms = {
                {"p1", "grp:g1:modify", "給 AI 的修改建議", "要怎麼改？", true, 500}, {"fac", "grp:g1:reject", "拒絕這一群", "為什麼拒絕？", true, 500},
                {"p1", "pp:x:edit", "給 AI 的修改建議", "要怎麼改？", true, 500}, {"p1", "bc:x:edit", "給 AI 的修改建議", "要怎麼改？", true, 500},
                {"p1", "sc:edit", "給 AI 的修改建議", "要怎麼改？", true, 500}, {"fac", "sc:write", "這場的主軸", "一句話寫這次要拉近哪一段流程", true, 200},
                {"fac", "bf:write", "這場的主軸", "一句話寫這場要拉近的範圍", true, 200}, {"fac", "fl:f1:roles", "參與角色", "這個流程有哪些人參與？", false, 300}};
        for (Object[] f : forms) {
            opened = null;
            Msg under = new Msg("草稿", List.of(ActionRow.of(Button.secondary("st:" + s.id + ":" + f[1], "開表單"))));
            press(under, "t-pm", (String) f[0], "誰", "開表單");   // no waiting: the form is the first response
            TextInput field = opened == null ? null : (TextInput) opened.getComponents().get(0).getComponents().get(0);
            check(field != null && opened.getId().equals("stm:" + s.id + ":" + f[1]) && opened.getTitle().equals(f[2]) && field.getLabel().equals(f[3])
                    && field.isRequired() == (Boolean) f[4] && field.getMaxLength() == (Integer) f[5], "[" + f[1] + "] opens 「" + f[2] + "」");
            opened = null;
            saidAtOnce = null;
            press(under, "t-pm", "nobody", "路人", "開表單");
            check(opened == null && saidAtOnce != null, "  a stranger is told why not: " + saidAtOnce);
        }
        clean();
        s = store.byId(s.id).get();
        Group g1 = new Group();
        g1.id = "g1";
        g1.name = "面試";
        g1.stickyIds = new ArrayList<>(List.of("gone"));   // nothing left to group again: no AI call
        g1.status = "PROPOSED";
        s.groups.add(g1);
        store.save(s);
        Msg card = new Msg("面試（1 張）", List.of(ActionRow.of(Button.success("st:" + s.id + ":grp:g1:accept", "接受"), Button.danger("st:" + s.id + ":grp:g1:reject", "拒絕"))));
        form(card, "t-pm", "fac", "主持人", "stm:" + s.id + ":grp:g1:reject", "這不是一個 Aggregate");
        rest(200);
        check(card.show().equals("面試（1 張）\n✅ 主持人：拒絕") && privately.isEmpty() && store.byId(s.id).get().groups.get(0).status.equals("REJECTED"), "[拒絕] with a reason: " + card.show().replace("\n", " / "));
        clean();

        System.out.println("=== B9. Discord refuses the edit ===");
        Msg gone = with("已補齊");
        gone.broken = true;
        press(gone, "t-pm", "p1", "小明", "重新檢查");
        rest(300);
        check(told("p1").equals(List.of("✅ 小明 重新檢查了，新的結果在下面")), "the presser still gets an answer: " + told("p1"));
    }
}

package ntou.soselab.chatops4msa.storming;

import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.data.DataObject;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Proposals;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormCommandListener;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONObject;
import org.springframework.core.env.StandardEnvironment;

import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * While the AI works for one session: the others go on, Discord always gets its answer at once, the session's own
 * actions wait their turn and none is lost, and clearing everything waits.
 */
class BusyHarness extends AckHarness {

    /** Discord gives up after 3 seconds; anything near this means the event thread waited for something. */
    static final long AT_ONCE_MS = 500;
    static final int AI_MS = 2500;

    /** Types a command; returns how long Discord's event thread was held. */
    static long command(String thread, String id, String name, String full, Map<String, String> options) {
        String[] words = full.split(" ");   // storming history, storming hotspot add
        Map<String, Object> more = new HashMap<>();
        more.put("getName", words[0]);
        more.put("getSubcommandGroup", words.length > 2 ? words[1] : null);
        more.put("getSubcommandName", words[words.length - 1]);
        more.put("getOptions", options.entrySet().stream().map(o -> option(o.getKey(), o.getValue())).toList());
        SlashCommandInteraction i = fake(SlashCommandInteraction.class, interaction(new Msg("", List.of()), thread, id, name, more));
        long t0 = System.nanoTime();
        listener.onSlashCommandInteraction(new SlashCommandInteractionEvent(jda, 1, i));
        return (System.nanoTime() - t0) / 1_000_000;
    }

    static OptionMapping option(String name, String value) {
        boolean person = name.equals("user");
        gnu.trove.map.hash.TLongObjectHashMap<Object> resolved = new gnu.trove.map.hash.TLongObjectHashMap<>();
        if (person) resolved.put(Long.parseLong(value), user(value, "新來的"));
        return new OptionMapping(DataObject.empty().put("name", name).put("value", value).put("type", person ? 6 : 3), resolved, null, null);
    }

    static boolean within(int ms, BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < end) {
            if (done.getAsBoolean()) return true;
            Thread.sleep(10);
        }
        return done.getAsBoolean();
    }

    /** Starts an AI call in the session and returns once it is running. */
    static Thread busy(Session s, SlowLlm llm) throws Exception {
        int before = llm.timelineCalls;
        Thread ai = new Thread(() -> storm.timelineArrange(s, "fac"));
        ai.start();
        if (!within(5000, () -> llm.timelineCalls > before)) throw new IllegalStateException("the AI call did not start");
        return ai;
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("busy");
        StandardEnvironment env = Bench.env(dataDir);
        store = new StormStore(env);
        TimelineFlowHarness.Miro miro = new TimelineFlowHarness.Miro() {
            @Override
            public JSONObject createStickyNote(String token, String boardId, String content, String shape, String color, Double x, Double y) {
                if (content.startsWith("斷線")) throw new IllegalStateException("api.miro.com unreachable");
                return new JSONObject().put("id", "made-" + content);
            }
        };
        tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        Messenger msg = new Messenger();
        SlowLlm llm = new SlowLlm(env, store, new HashMap<>()) {
            @Override
            public Summary summarizeThread(Session session, List<String> messages) {
                return new Summary("", List.of(), List.of());
            }
        };
        storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);
        listener = new StormCommandListener(storm);
        miro.addFrame("F0", "Big Picture 牆", 2000, 500, 4000, 1000);
        String[] texts = {"職缺已開立", "履歷已投遞", "面試已安排", "錄取通知已寄出"};
        for (int k = 0; k < texts.length; k++) {
            Sticky st = new Sticky();
            st.id = "e" + (k + 1);
            st.text = texts[k];
            st.color = "orange";
            st.x = 200 + k * 300;
            st.y = 400;
            st.width = 200;
            st.height = 228;
            st.parentFrameId = "F0";
            miro.addSticky(st);
        }
        Session a = start("t-a", Stage.BIG_PICTURE, Step.BP_TIMELINE);
        Session b = start("t-b", Stage.BIG_PICTURE, Step.BP_BRAINSTORM);
        clean();

        System.out.println("=== 1. the AI works in session A; people go on in session B ===");
        llm.ms = AI_MS;
        Thread ai = busy(a, llm);
        long held = command("t-b", "p1", "小明", "storming history", Map.of());
        check(held < AT_ONCE_MS, "/storming history in B lets go of Discord's event thread at once");
        check(within(1000, () -> !told("p1").isEmpty()) && ai.isAlive(), "and is answered while A is still busy");
        Msg end = new Msg("要結束發想嗎？", List.of(ActionRow.of(Button.secondary(StormIds.button(b, "end", "wait"), "再等等"))));
        press(end, "t-b", "p1", "小明", "再等等");
        check(within(1000, () -> end.content.contains("✅")) && ai.isAlive(), "a button in B works while A is busy");

        System.out.println("=== 2. ten people press in the busy session: B still has threads ===");
        List<Msg> waiting = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Msg m = new Msg("⏳", List.of(ActionRow.of(Button.secondary(StormIds.button(a, "end", "wait"), "再等等"))));
            waiting.add(m);
            press(m, "t-a", "p2", "小華", "再等等");
        }
        clean();
        command("t-b", "p1", "小明", "storming history", Map.of());
        check(within(1000, () -> !told("p1").isEmpty()) && ai.isAlive(), "/storming history in B is answered while they wait");

        System.out.println("=== 3. commands in the busy session itself: answered at once, done when it is their turn ===");
        int undoBefore = store.byId(a.id).get().undo.size();
        clean();
        long worst = 0;
        worst = Math.max(worst, command("t-a", "9001", "小美", "storming join", Map.of()));
        worst = Math.max(worst, command("t-a", "fac", "主持人", "storming role", Map.of("user", "9002", "role", "DOMAIN_EXPERT")));
        worst = Math.max(worst, command("t-a", "fac", "主持人", "storming fix", Map.of("content", "改一個錯字")));
        worst = Math.max(worst, command("t-a", "fac", "主持人", "storming hotspot add", Map.of("content", "誰核准？")));
        worst = Math.max(worst, command("t-a", "p1", "小明", "storming history", Map.of()));
        check(worst < AT_ONCE_MS, "none of them holds Discord's event thread");
        check(ai.isAlive() && told("fac").isEmpty() && told("p1").isEmpty(), "they wait for the AI");
        check(thinking.stream().filter(t -> t.startsWith("deferReply")).count() == 5, "and all five showed 思考中 meanwhile");
        ai.join();
        check(within(3000, () -> told("9001").size() == 1 && told("fac").size() == 3 && told("p1").size() == 1), "then every one of them is answered");
        check(within(2000, () -> told("p2").size() == waiting.size()), "and the ten presses too");
        Session now = store.byId(a.id).get();
        check(now.roleOf("9001") != null && now.roleOf("9002") == Role.DOMAIN_EXPERT && now.openItems.size() == 1
                && now.decisions.stream().anyMatch(d -> "改一個錯字".equals(d.choice)), "nothing anybody did is lost");
        check(now.undo.size() == undoBefore + 5, "each has its own undo record, and so has the timeline: " + (now.undo.size() - undoBefore));

        System.out.println("=== 4. the brainstorm check passes over a busy session ===");
        Session c = start("t-c", Stage.BIG_PICTURE, Step.BP_TIMELINE);
        ai = busy(c, llm);
        store.byId(c.id).get().step = Step.BP_BRAINSTORM;   // as if it were polled right now
        long t0 = System.nanoTime();
        storm.pollBrainstorming();
        check((System.nanoTime() - t0) / 1_000_000 < AT_ONCE_MS && ai.isAlive(), "polling does not wait for it");
        ai.join();

        System.out.println("=== 5. two sessions of the same name close at the same moment ===");
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> closing = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(() -> {
                Version v = new Version();
                v.sessionName = "同名的場次";
                try {
                    go.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                store.saveNew(v);
            });
            t.start();
            closing.add(t);
        }
        go.countDown();
        for (Thread t : closing) t.join();
        check(store.versions().stream().filter(v -> "同名的場次".equals(v.sessionName)).map(v -> v.number).sorted().toList()
                .equals(List.of(1, 2, 3, 4, 5, 6, 7, 8)), "every version has a number of its own");

        System.out.println("=== 6. closing with one question and an open timeline draft ===");
        Session d = start("t-d", Stage.BIG_PICTURE, Step.BP_VOTING);
        llm.ms = 0;
        storm.timelineArrange(d, "fac");
        d = store.byId(d.id).get();
        Proposal q = new Proposal();
        q.id = "gap001";
        q.kind = Proposals.GAP;
        q.text = "面試後怎麼通知？";
        d.proposals.add(q);
        store.save(d);
        check(storm.close(d, "fac").startsWith("還有 1 項未處理") && with("則提問沒有回答").content.contains("還有 1 則"), "one question is left to answer");
        String risk = storm.onButton(d, "fac", "主持人", Bench.press(d, "riskall")).append();
        check(risk.contains("具名接受 1 則未回答的提問"), "the button accepts exactly that one: " + risk);
        d = store.byId(d.id).get();
        check(Proposals.unanswered(d).isEmpty() && Proposals.anyOpen(d, Proposals.TIMELINE), "the timeline draft stays open");
        check(storm.close(d, "fac").startsWith("已結束並鎖定"), "and does not keep the session from closing");
        llm.ms = AI_MS;

        System.out.println("=== 6b. a Hot Spot while Miro cannot be reached ===");
        Session offline = start("t-offline", Stage.BIG_PICTURE, null);
        String kept = storm.hotspotAdd(offline, "fac", "斷線時提出的疑問", null, null);
        check(kept.startsWith("已記錄 Hot Spot") && !kept.contains("白板") && store.byId(offline.id).get().openItems.size() == 1, "it is kept, and nothing says it is on the board: " + kept);

        System.out.println("=== 7. clearing everything waits for the session that is busy ===");
        ai = busy(a, llm);
        String cleared = storm.resetAll("admin");
        check(!ai.isAlive() || within(200, new Gone(ai)), "it waited until the AI was done");
        check(cleared.startsWith("已清除") && store.all().isEmpty(), "then everything is gone, and nothing comes back");
        Session again = start("t-new", Stage.BIG_PICTURE, null);
        check(store.byId(again.id).isPresent(), "a new session can start right after");
    }

    private record Gone(Thread t) implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            return !t.isAlive();
        }
    }
}

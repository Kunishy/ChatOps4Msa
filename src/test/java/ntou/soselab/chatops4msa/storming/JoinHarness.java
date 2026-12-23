package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StepGuide;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONObject;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * /storming join: anyone joins themselves; the facilitator adds people picked from the Discord server (in right
 * away, the thread is told); the Miro account is linked separately and is optional.
 * usage: JoinHarness dataDir
 */
public class JoinHarness {

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    static class Messenger extends FlowHarness.FakeMessenger {
        final List<String> posts = new ArrayList<>();
        final List<List<Button>> buttons = new ArrayList<>();

        @Override
        public void post(Session s, String text) {
            posts.add(text);
            buttons.add(List.of());
        }

        @Override
        public void post(Session s, String text, List<Button> bs) {
            posts.add(text);
            buttons.add(bs);
        }
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("join");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        TimelineFlowHarness.Miro miro = new TimelineFlowHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        BoardReader reader = new BoardReader(miro, tokens);
        Messenger msg = new Messenger();
        StormLlm llm = new StormLlm(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store),
                new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        Session s = storm.start("g", "c", "t-join", "fac", "主持人", "招募 Big Picture", "board-1", null,
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        String opening = String.join("\n", msg.posts);
        check(opening.contains("`/storming join` 加人（主持人從伺服器選"), "the opening tells the facilitator to add people with /storming join");
        check(StepGuide.whatToDo(Step.BP_SETUP).contains("/storming join") && StepGuide.commands(Step.BP_SETUP).get(0).contains("從伺服器選"),
                "the step guide says the same");
        check(StormIds.owns(StormIds.menu(StormIds.PEOPLE_MENU, s)), "the people picker's id belongs to the storming bot");

        System.out.println("=== 1. joining yourself ===");
        String j1 = storm.join(s, "p1", "小明", null, null);
        Session live = store.byId(s.id).get();
        check(j1.startsWith("已加入") && live.participants.get("p1").consented && live.participants.get("p1").miroUserId == null,
                "p1 joins without picking a Miro account: " + j1);
        check(storm.join(s, "p1", "小明", null, null).contains("已經在"), "joining again just says you're in");
        storm.role(s, "fac", "p5", "阿五", Role.OBSERVER);
        check(!store.byId(s.id).get().participants.get("p5").consented, "a role given before joining is not an agreement");
        String j5 = storm.join(s, "p5", "阿五", null, null);
        live = store.byId(s.id).get();
        check(j5.startsWith("已加入") && live.participants.get("p5").consented && live.participants.get("p5").role == Role.OBSERVER,
                "p5 (role set first) can still join, keeps the observer role");

        System.out.println("=== 2. the facilitator adds people from the server ===");
        int postsBefore = msg.posts.size();
        String notFac = storm.addPeople(s, "p1", List.<String[]>of(new String[]{"p2", "小華"}));
        check(notFac.contains("只有主持人") && !store.byId(s.id).get().participants.containsKey("p2") && msg.posts.size() == postsBefore,
                "a participant cannot add others: " + notFac);
        storm.role(s, "fac", "p6", "阿六", Role.PARTICIPANT);
        String added = storm.addPeople(s, "fac", List.of(new String[]{"p2", "小華"}, new String[]{"p1", "小明"},
                new String[]{"fac", "主持人"}, new String[]{"p6", "阿六"}));
        System.out.println("  reply: " + added);
        live = store.byId(s.id).get();
        check(added.startsWith("已把 2 人") && added.contains("小明、主持人 已經在"), "2 added, the two already in are named");
        check(live.participants.get("p2").consented && live.participants.get("p2").role == Role.PARTICIPANT
                && "小華".equals(live.participants.get("p2").name), "p2 is in as a participant, no button to press");
        check(live.participants.get("p6").consented, "p6 (role set first) counts as added");
        String post = msg.posts.get(msg.posts.size() - 1);
        System.out.println("  thread: " + post.replace("\n", " / "));
        check(post.contains("<@fac> 把 <@p2>、<@p6> 加進「招募 Big Picture」") && post.contains("會被記錄"),
                "the thread @-mentions who was added and says it is recorded");
        List<Button> bs = msg.buttons.get(msg.buttons.size() - 1);
        check(bs.size() == 1 && bs.get(0).getId().equals(StormIds.button(s, "miro")) && bs.get(0).getLabel().contains("選填"),
                "the message carries the optional ［對應我的 Miro 帳號］ button");
        List<JSONObject> acts = DmHarness.actions(dataDir);
        JSONObject last = acts.get(acts.size() - 1);
        check("storm_add_people".equals(last.optString("action")) && "fac".equals(last.optString("actor"))
                && last.toString().contains("p2") && last.toString().contains("p6"), "the action log has who added whom");
        int n = msg.posts.size();
        check(storm.addPeople(s, "fac", List.<String[]>of(new String[]{"p2", "小華"})).startsWith("選的人都已經在")
                && msg.posts.size() == n, "adding only people already in posts nothing");

        System.out.println("=== 3. undo ===");
        String hist = storm.history(s);
        check(hist.contains("加入（小華、小明、主持人、阿六）"), "history shows the add");
        String u = storm.undo(s, "fac");
        live = store.byId(s.id).get();
        check(u.startsWith("已還原") && !live.participants.containsKey("p2") && !live.participants.get("p6").consented,
                "undo takes them out again: " + u);
        storm.addPeople(s, "fac", List.of(new String[]{"p2", "小華"}, new String[]{"p6", "阿六"}));

        System.out.println("=== 4. linking a Miro account (optional) ===");
        String outsider = storm.linkMiro(s, "x9", "路人", "m9", "路人甲");
        check(outsider.equals(StormingService.NOT_JOINED) && !store.byId(s.id).get().participants.containsKey("x9"),
                "someone not in the session cannot link: " + outsider);
        String l1 = storm.linkMiro(s, "p1", "小明", "m1", "Ming");
        live = store.byId(s.id).get();
        check(l1.contains("Ming") && "m1".equals(live.participants.get("p1").miroUserId) && "Ming".equals(live.participants.get("p1").miroName),
                "p1 links to Miro m1: " + l1);
        String taken = storm.linkMiro(s, "p2", "小華", "m1", "Ming");
        check(taken.contains("<@p1>") && store.byId(s.id).get().participants.get("p2").miroUserId == null,
                "the same Miro account cannot be taken twice: " + taken);
        check(storm.linkMiro(s, "p1", "小明", "m3", "Ming2").contains("Ming2") && "m3".equals(store.byId(s.id).get().participants.get("p1").miroUserId),
                "p1 can pick again");
        check(storm.linkMiro(s, "fac", "主持人", "m2", "Host").contains("Host")
                && store.byId(s.id).get().roleOf("fac") == Role.FACILITATOR, "the facilitator can link too and stays facilitator");
        storm.join(s, "p1", "小明", null, null);
        check("m3".equals(store.byId(s.id).get().participants.get("p1").miroUserId), "joining again keeps the Miro link");
        check(store.byId(s.id).get().participants.values().stream().filter(p -> "m3".equals(p.miroUserId)).map(p -> p.discordId).toList()
                .equals(List.of("p1")), "a sticky by m3 is now known to be p1's");
    }
}

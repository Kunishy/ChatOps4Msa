package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * /storming reset with Discord and Miro faked: two sessions, a locked version and both logs are moved to
 * cleared/<time>/, the store starts empty (also after a restart), and a new session works afterwards.
 * usage: ResetHarness application.properties dataDir
 */
public class ResetHarness {

    static void run() throws Exception {
        String dataDir = Bench.dataDir("reset");
        Path data = Path.of(dataDir);
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = load(env);
        PrivateAskHarness.Miro miro = new PrivateAskHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        PrivateAskHarness.Messenger msg = new PrivateAskHarness.Messenger();
        StormLlm llm = new PrivateAskHarness.FixedLlm(env, store, Map.of());
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);
        miro.addFrame("F0", "Big Picture 牆", 2000, 500, 4000, 1000);

        System.out.println("=== 1. some test garbage ===");
        Session s1 = storm.start("g", "c", "t-a", "fac", "主持人", "測試一", "board-1", null, Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        Session s2 = storm.start("g", "c", "t-b", "fac", "主持人", "測試二", "board-1", null, Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        storm.join(s1, "p1", "小明", "m1", "小明");
        Version v = new Version();
        v.id = "測試一 v1";
        v.sessionName = "測試一";
        v.number = 1;
        store.save(v);
        Files.writeString(data.resolve("llm-calls.jsonl"), "{\"task\":\"fake\"}\n", StandardCharsets.UTF_8);
        long actionsBefore = Files.readAllLines(data.resolve("actions.jsonl")).size();

        String summary = storm.resetSummary();
        System.out.println(summary);
        check(summary.contains("場次 2 場（還在進行的 2 場）") && summary.contains("鎖定的版本 1 個")
                && summary.contains("動作紀錄 " + actionsBefore + " 筆") && summary.contains("LLM 呼叫紀錄 1 筆"), "the confirm text counts what will be moved");
        check(!store.all().isEmpty(), "asking does not clear anything");

        System.out.println("\n=== 2. reset ===");
        String result = storm.resetAll("admin");
        System.out.println(result);
        check(store.all().isEmpty() && store.version("測試一 v1").isEmpty(), "no sessions or versions left in memory");
        check(storm.byThread("t-a").isEmpty() && storm.activeById(s2.id).isEmpty(), "old threads and DM buttons find no session (buttons say 已失效)");

        List<Path> cleared = list(data.resolve("cleared"));
        check(cleared.size() == 1, "one folder under cleared/: " + cleared.stream().map(p -> p.getFileName().toString()).toList());
        Path c = cleared.get(0);
        check(list(c.resolve("sessions")).size() == 2 && list(c.resolve("versions")).size() == 1, "the 2 sessions and 1 version were moved, not deleted");
        check(Files.readAllLines(c.resolve("actions.jsonl")).size() == actionsBefore && Files.exists(c.resolve("llm-calls.jsonl")),
                "both logs were moved whole");
        check(list(data.resolve("sessions")).isEmpty() && list(data.resolve("versions")).isEmpty() && !Files.exists(data.resolve("llm-calls.jsonl")),
                "the data folder starts empty");
        List<String> newLog = Files.readAllLines(data.resolve("actions.jsonl"));
        check(newLog.size() == 1 && newLog.get(0).contains("\"reset\"") && newLog.get(0).contains("\"admin\""),
                "the new action log starts with who reset and where it went");

        System.out.println("\n=== 3. after a restart, and a new session ===");
        StormStore restarted = load(env);
        check(restarted.all().isEmpty(), "a restarted bot loads nothing from cleared/");
        Session s3 = storm.start("g", "c", "t-c", "fac", "主持人", "正式一", "board-1", null, Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        check(store.all().size() == 1 && storm.byThread("t-c").isPresent() && list(data.resolve("sessions")).size() == 1, "a new session works after the reset");

        System.out.println("\n=== 4. reset again in the same second ===");
        System.out.println(storm.resetAll("admin"));
        List<Path> twice = list(data.resolve("cleared"));
        check(twice.size() == 2, "a second reset gets its own folder: " + twice.stream().map(p -> p.getFileName().toString()).toList());
        check(store.all().isEmpty(), "and the store is empty again");
    }

    /** What Spring does on start: construct, then the @PostConstruct load(). */
    static StormStore load(StandardEnvironment env) throws Exception {
        StormStore store = new StormStore(env);
        Method load = StormStore.class.getDeclaredMethod("load");
        load.setAccessible(true);
        load.invoke(store);
        return store;
    }

    static List<Path> list(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.sorted().toList();
        }
    }

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }
}

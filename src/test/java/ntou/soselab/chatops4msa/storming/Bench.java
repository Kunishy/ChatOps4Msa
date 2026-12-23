package ntou.soselab.chatops4msa.storming;

import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;

/**
 * What every storming harness starts from: the boards in src/test/resources/storming, an empty data folder under
 * target/, and the settings. No network and no API key: the LLM's answers were recorded (see {@link RecordedLlm}).
 */
final class Bench {

    /** Set to an application.properties with an API key to ask the LLM for answers that are not recorded yet. */
    static final String RECORD = System.getProperty("storming.record");

    private static String current = "none";
    private static int checks;
    private static final List<String> failed = Collections.synchronizedList(new ArrayList<>());

    // a call the fakes do not cover must not reach the real Miro (or anything else): it fails, and so does the test
    static {
        if (RECORD == null) ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                failed.add("tried to reach " + uri.getHost());
                throw new IllegalStateException("tests run offline: " + uri.getHost());
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException e) {
            }
        });
    }

    private Bench() {
    }

    interface Harness {
        void run() throws Exception;
    }

    /** Runs one harness and fails when a check failed, or when a prompt has no recorded answer. */
    static void run(Harness harness) throws Exception {
        checks = 0;
        failed.clear();
        RecordedLlm.forget();
        harness.run();
        List<String> problems = new ArrayList<>(failed);
        RecordedLlm.missing.forEach(m -> problems.add("no recorded answer (the prompt changed?): " + m));
        System.out.println("\nRESULT " + current + ": " + checks + " checks, " + (problems.isEmpty() ? "all passed" : problems.size() + " FAILED"));
        if (!problems.isEmpty()) throw new AssertionError(current + ": " + String.join("\n  ", problems));
        if (checks == 0) throw new AssertionError(current + " checked nothing");
    }

    static synchronized void check(boolean ok, String what) {
        checks++;
        if (!ok) failed.add(what);
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
    }

    // ---------------- pressing what the bot posted ----------------

    /** The button with this action and arguments, as it reads its id. */
    static Press press(Session s, String... rest) {
        return Press.of("st:" + s.id + ":" + String.join(":", rest));
    }

    /** What people see of a press: the line on the message, else the private reply. */
    static String told(ButtonResult r) {
        return r.append() != null ? r.append() : r.ephemeral();
    }

    /** The [下一步] button under the current step's messages. */
    static String next(StormingService storm, Session s, String actor) {
        Session live = storm.byThread(s.threadId).orElseThrow();
        Step to = live.step.next();
        return told(storm.onButton(live, actor, "主持人", press(live, "next", to == null ? "" : to.name())));
    }

    /**
     * Presses a button that opens a form, fills it in and sends it. Someone who gets no form cannot get around that
     * by sending one anyway.
     */
    static String fill(StormingService storm, Session s, String actor, String name, Press b, String text) {
        Form form = storm.form(s, actor, b);
        if (form == null) {
            check(false, "[" + b.action() + "] opens no form");
            return null;
        }
        ButtonResult r = storm.onForm(s, actor, name, b, text);
        if (form.refusal() == null) return told(r);
        check(r.append() == null && form.refusal().equals(r.ephemeral()), name + " gets no form, and sending one is refused too");
        return form.refusal();
    }

    /** An empty data folder for this harness, as StormStore makes it when Spring starts. */
    static String dataDir(String name) throws IOException {
        current = name;
        Path dir = Path.of("target", "storming-tests", name, "data");
        delete(dir.getParent());
        Files.createDirectories(dir.resolve("sessions"));
        Files.createDirectories(dir.resolve("versions"));
        return dir.toString();
    }

    /** Where a harness puts files to look at afterwards. */
    static Path outDir() throws IOException {
        Path dir = Path.of("target", "storming-tests", current, "out");
        Files.createDirectories(dir);
        return dir;
    }

    static String board(String file) {
        return Path.of("src", "test", "resources", "storming", file).toString();
    }

    static StandardEnvironment env(String dataDir) throws IOException {
        Map<String, Object> m = new HashMap<>();
        if (RECORD != null) {
            Properties props = new Properties();
            try (InputStreamReader r = new InputStreamReader(Files.newInputStream(Path.of(RECORD)), StandardCharsets.UTF_8)) {
                props.load(r);
            }
            for (String k : props.stringPropertyNames())
                if (k.startsWith("openai.") || k.startsWith("storming.")) m.put(k, props.getProperty(k));
        }
        m.put("storming.data.dir", dataDir);
        m.put("storming.sbert.url", "");
        m.put("storming.test.name", current);
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("bench", m));
        return env;
    }

    private static void delete(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        List<Path> all;
        try (Stream<Path> s = Files.walk(dir)) {
            all = s.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path p : all) Files.delete(p);
    }
}

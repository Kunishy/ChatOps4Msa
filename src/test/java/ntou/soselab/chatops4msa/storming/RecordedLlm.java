package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlmClient;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Answers a prompt with what the real model said when it was recorded (src/test/resources/storming/llm/{harness}.json).
 * A prompt that is not there means the prompt or its input changed: the call fails and is listed in {@link #missing}.
 * To record it, run the harness with -Dstorming.record={an application.properties with the API key}.
 */
class RecordedLlm extends StormLlmClient {

    /** Prompts nobody recorded, since the last {@link #forget}. */
    static final List<String> missing = Collections.synchronizedList(new ArrayList<>());

    private static final Map<String, Map<String, JSONObject>> files = new LinkedHashMap<>();

    /** Every call: system, user, answer, millis. */
    final List<String[]> calls = Collections.synchronizedList(new ArrayList<>());
    private final String file;

    RecordedLlm(Environment env) {
        super(env);
        this.file = env.getProperty("storming.test.name", "none");
    }

    static void forget() {
        missing.clear();
    }

    @Override
    public Result chatJson(String system, String user) {
        String id = id(system, user);
        JSONObject known;
        synchronized (files) {
            known = answers(file).get(id);
        }
        Result r;
        if (known != null) r = new Result(known.getJSONObject("answer").toString(), 0, 0);
        else if (Bench.RECORD != null) {
            r = super.chatJson(system, user);
            synchronized (files) {
                answers(file).put(id, new JSONObject().put("id", id).put("about", about(system, user)).put("answer", new JSONObject(r.content())));
                save(file);
            }
        } else {
            missing.add(about(system, user));
            throw new IllegalStateException("no recorded answer: " + about(system, user));
        }
        calls.add(new String[]{system, user, r.content(), String.valueOf(r.millis())});
        return r;
    }

    private static Map<String, JSONObject> answers(String file) {
        return files.computeIfAbsent(file, f -> {
            Map<String, JSONObject> out = new LinkedHashMap<>();
            try {
                if (!Files.exists(path(f))) return out;
                JSONArray arr = new JSONArray(Files.readString(path(f), StandardCharsets.UTF_8));
                for (int i = 0; i < arr.length(); i++) out.put(arr.getJSONObject(i).getString("id"), arr.getJSONObject(i));
                return out;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    private static void save(String file) {
        try {
            Files.createDirectories(path(file).getParent());
            Files.writeString(path(file), new JSONArray(answers(file).values()).toString(1) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path path(String file) {
        return Path.of("src", "test", "resources", "storming", "llm", file + ".json");
    }

    /** The start of the prompt, so a person can tell which one it is. */
    private static String about(String system, String user) {
        String s = (system + " | " + user).replaceAll("\\s+", " ").trim();
        return s.length() <= 80 ? s : s.substring(0, 80) + "…";
    }

    private static String id(String system, String user) {
        try {
            byte[] sha = MessageDigest.getInstance("SHA-256").digest((system + "\n=== USER ===\n" + user).getBytes(StandardCharsets.UTF_8));
            // the project compiles as Java 16 (pom.xml), so no java.util.HexFormat (Java 17)
            StringBuilder hex = new StringBuilder();
            for (byte b : sha) hex.append(String.format("%02x", b));
            return hex.substring(0, 16);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

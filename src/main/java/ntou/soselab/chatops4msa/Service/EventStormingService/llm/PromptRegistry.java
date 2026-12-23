package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.util.FileCopyUtils;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Loads prompts/storming/{task}_v{version}.txt. A prompt file has a system part, then a line
 * "=== USER ===", then the user template with {placeholders}. The version used for each task comes from
 * storming.prompts.{task}.version (default: the newest file of that task) and is written to the call log
 * with the prompt's hash.
 */
@Component
public class PromptRegistry {

    private final Environment env;
    private final Map<String, Prompt> cache = new ConcurrentHashMap<>();

    public PromptRegistry(Environment env) {
        this.env = env;
    }

    public record Prompt(String task, int version, String system, String userTemplate, String hash) {
        public String user(Map<String, String> values) {
            String out = userTemplate;
            for (Map.Entry<String, String> e : values.entrySet()) out = out.replace("{" + e.getKey() + "}", e.getValue());
            return out;
        }
    }

    public Prompt get(String task) {
        String configured = env.getProperty("storming.prompts." + task + ".version");
        int version = configured == null ? newest.computeIfAbsent(task, PromptRegistry::newestVersion) : Integer.parseInt(configured);
        return cache.computeIfAbsent(task + "_v" + version, key -> load(task, version));
    }

    private final Map<String, Integer> newest = new ConcurrentHashMap<>();

    /** The highest n with prompts/storming/{task}_v{n}.txt on the classpath, counting up from 1. */
    static int newestVersion(String task) {
        int version = 1;
        while (new ClassPathResource("prompts/storming/" + task + "_v" + (version + 1) + ".txt").exists()) version++;
        return version;
    }

    private Prompt load(String task, int version) {
        String path = "prompts/storming/" + task + "_v" + version + ".txt";
        try (InputStreamReader reader = new InputStreamReader(new ClassPathResource(path).getInputStream(), StandardCharsets.UTF_8)) {
            // Git checks files out with other line endings on Windows: the prompt, and its hash in the log, must not depend on it
            String text = FileCopyUtils.copyToString(reader).replace("\r\n", "\n");
            String[] parts = text.split("(?m)^=== USER ===\\s*$", 2);
            String system = parts[0].trim();
            String user = parts.length > 1 ? parts[1].trim() : "";
            return new Prompt(task, version, system, user, sha256(text).substring(0, 12));
        } catch (IOException e) {
            throw new IllegalStateException("Missing prompt file " + path, e);
        }
    }

    static String sha256(String text) {
        try {
            // the project compiles as Java 16 (pom.xml), so no java.util.HexFormat (Java 17)
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}

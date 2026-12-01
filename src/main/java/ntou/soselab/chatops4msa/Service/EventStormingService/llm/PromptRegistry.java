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
 * storming.prompts.{task}.version (default 1) and is written to the call log with the prompt's hash.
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
        int version = Integer.parseInt(env.getProperty("storming.prompts." + task + ".version", "1"));
        return cache.computeIfAbsent(task + "_v" + version, key -> load(task, version));
    }

    private Prompt load(String task, int version) {
        String path = "prompts/storming/" + task + "_v" + version + ".txt";
        try (InputStreamReader reader = new InputStreamReader(new ClassPathResource(path).getInputStream(), StandardCharsets.UTF_8)) {
            String text = FileCopyUtils.copyToString(reader);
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

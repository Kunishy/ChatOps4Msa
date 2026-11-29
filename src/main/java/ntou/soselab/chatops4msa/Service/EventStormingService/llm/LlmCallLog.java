package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

/**
 * One line per LLM call in storm-data/llm-calls.jsonl: task, prompt version and hash, model, input hash,
 * raw output, time, tokens and whether the output passed validation. Lets experiments be re-run offline.
 */
@Component
public class LlmCallLog {

    private final StormStore store;

    public LlmCallLog(StormStore store) {
        this.store = store;
    }

    public synchronized void write(String sessionId, PromptRegistry.Prompt prompt, String model, String inputHash,
                                   String rawOutput, long millis, int tokens, boolean cached, String validation) {
        JSONObject line = new JSONObject()
                .put("at", System.currentTimeMillis())
                .put("session", sessionId)
                .put("task", prompt.task())
                .put("promptVersion", prompt.version())
                .put("promptHash", prompt.hash())
                .put("model", model)
                .put("inputHash", inputHash)
                .put("output", rawOutput)
                .put("millis", millis)
                .put("tokens", tokens)
                .put("cached", cached)
                .put("validation", validation);
        try {
            Files.writeString(store.dataDir().resolve("llm-calls.jsonl"), line + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.out.println("[Storm] could not write llm-calls.jsonl: " + e.getMessage());
        }
    }
}

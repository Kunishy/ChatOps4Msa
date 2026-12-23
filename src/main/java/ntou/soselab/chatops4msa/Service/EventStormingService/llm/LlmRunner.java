package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs one prompt task: fills the prompt file's template, calls the model (or reuses the answer to the exact same
 * input), parses the JSON and writes failures to the call log. Callers check the output and log the result with
 * {@link Raw#log}. Shared by every LLM toolkit, so all calls are reproducible the same way.
 */
final class LlmRunner {

    private final StormLlmClient client;
    private final PromptRegistry prompts;
    private final LlmCallLog callLog;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    LlmRunner(StormLlmClient client, PromptRegistry prompts, LlmCallLog callLog) {
        this.client = client;
        this.prompts = prompts;
        this.callLog = callLog;
    }

    /** Null when the call or the JSON failed (already logged). sessionId goes into the call log. */
    Raw call(String sessionId, String task, Map<String, String> values) {
        PromptRegistry.Prompt prompt = prompts.get(task);
        String user = prompt.user(values);
        Raw raw = new Raw();
        raw.sessionId = sessionId;
        raw.prompt = prompt;
        raw.model = client.model();
        raw.inputHash = PromptRegistry.sha256(prompt.hash() + "|" + raw.model + "|" + user).substring(0, 16);
        try {
            String cachedContent = cache.get(raw.inputHash);
            if (cachedContent != null) {
                raw.content = cachedContent;
                raw.cached = true;
            } else {
                StormLlmClient.Result r = client.chatJson(prompt.system(), user);
                raw.content = r.content();
                raw.millis = r.millis();
                raw.tokens = r.tokens();
            }
            raw.json = new JSONObject(raw.content);
            if (!raw.cached) cache.put(raw.inputHash, raw.content);
            return raw;
        } catch (Exception e) {
            raw.content = raw.content == null ? "" : raw.content;
            raw.log("error: " + e.getClass().getSimpleName());
            System.out.println("[Storm] LLM task " + task + " failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** One model answer and how it was made. */
    final class Raw {
        private String sessionId;
        private PromptRegistry.Prompt prompt;
        private String model;
        private String inputHash;
        private String content;
        private long millis;
        private int tokens;
        private boolean cached;
        JSONObject json;

        /** Into the call log, with what the caller found when it checked the answer. */
        void log(String validation) {
            callLog.write(sessionId, prompt, model, inputHash, content, millis, tokens, cached, validation);
        }
    }
}

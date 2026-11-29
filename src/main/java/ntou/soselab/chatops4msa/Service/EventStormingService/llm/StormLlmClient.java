package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/**
 * Calls the chat-completions API for EventStorming only. It has its own settings
 * (storming.llm.*, falling back to openai.api.*), temperature 0, a fixed seed and forced JSON output,
 * so results can be reproduced. It keeps no conversation history: every call is built from the store.
 */
@Component
public class StormLlmClient {

    private final String url;
    private final String key;
    private final String model;
    private final double temperature;
    private final int seed;
    private final RestTemplate rest = new RestTemplate();

    public StormLlmClient(Environment env) {
        this.url = env.getProperty("storming.llm.url", env.getProperty("openai.api.url", "https://api.openai.com/v1/chat/completions"));
        this.key = env.getProperty("storming.llm.key", env.getProperty("openai.api.key", ""));
        this.model = env.getProperty("storming.llm.model", env.getProperty("openai.api.model", "gpt-4o-mini"));
        this.temperature = Double.parseDouble(env.getProperty("storming.llm.temperature", "0"));
        this.seed = Integer.parseInt(env.getProperty("storming.llm.seed", "7"));
    }

    public record Result(String content, int tokens, long millis) {
    }

    public Result chatJson(String system, String user) {
        JSONObject body = new JSONObject()
                .put("model", model)
                .put("temperature", temperature)
                .put("seed", seed)
                .put("response_format", new JSONObject().put("type", "json_object"))
                .put("messages", new JSONArray()
                        .put(new JSONObject().put("role", "system").put("content", system))
                        .put(new JSONObject().put("role", "user").put("content", user)));
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(key);
        headers.setContentType(MediaType.APPLICATION_JSON);

        long start = System.currentTimeMillis();
        String response = rest.postForObject(url, new HttpEntity<>(body.toString(), headers), String.class);
        long millis = System.currentTimeMillis() - start;

        JSONObject json = new JSONObject(response);
        String content = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "{}");
        int tokens = json.optJSONObject("usage") == null ? 0 : json.getJSONObject("usage").optInt("total_tokens", 0);
        return new Result(content, tokens, millis);
    }

    public String model() {
        return model;
    }
}

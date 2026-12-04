package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/**
 * Calls the chat-completions API for EventStorming only. It has its own settings
 * (storming.llm.*, falling back to openai.api.*), temperature 0, a fixed seed and forced JSON output,
 * so results can be reproduced. It keeps no conversation history: every call is built from the store.
 * Output length and waiting time are capped: a model that starts repeating itself once ran for five minutes.
 */
@Component
public class StormLlmClient {

    private final String url;
    private final String key;
    private final String model;
    private final double temperature;
    private final int seed;
    private final int maxTokens;
    private final RestTemplate rest;

    public StormLlmClient(Environment env) {
        this.url = prop(env, "storming.llm.url", prop(env, "openai.api.url", "https://api.openai.com/v1/chat/completions"));
        this.key = prop(env, "storming.llm.key", prop(env, "openai.api.key", ""));
        this.model = prop(env, "storming.llm.model", prop(env, "openai.api.model", "gpt-4o-mini"));
        this.temperature = Double.parseDouble(prop(env, "storming.llm.temperature", "0"));
        this.seed = Integer.parseInt(prop(env, "storming.llm.seed", "7"));
        this.maxTokens = Integer.parseInt(prop(env, "storming.llm.max-tokens", "4000"));
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(Integer.parseInt(prop(env, "storming.llm.timeout-seconds", "90")) * 1000);
        this.rest = new RestTemplate(factory);
    }

    /** An empty value (as in application-template.properties) means "not set", so the fallback applies. */
    private static String prop(Environment env, String key, String fallback) {
        String value = env.getProperty(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    public record Result(String content, int tokens, long millis) {
    }

    public Result chatJson(String system, String user) {
        JSONObject body = new JSONObject()
                .put("model", model)
                .put("temperature", temperature)
                .put("seed", seed)
                .put("max_completion_tokens", maxTokens)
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
        JSONObject choice = json.getJSONArray("choices").getJSONObject(0);
        if ("length".equals(choice.optString("finish_reason")))
            throw new IllegalStateException("LLM output was cut off at " + maxTokens + " tokens");
        String content = choice.getJSONObject("message").optString("content", "{}");
        int tokens = json.optJSONObject("usage") == null ? 0 : json.getJSONObject("usage").optInt("total_tokens", 0);
        return new Result(content, tokens, millis);
    }

    public String model() {
        return model;
    }
}

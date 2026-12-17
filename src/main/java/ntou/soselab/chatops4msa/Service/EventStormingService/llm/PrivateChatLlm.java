package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The LLM tasks behind private messages to the bot: which feature a message is for, a private answer to a
 * question, and a draft Hot Spot for a concern someone wants to raise without their name. Like {@link StormLlm} it
 * only returns text; the caller decides what to do with it and the person decides whether anything is posted.
 * The person's own message is never written to the call log, only the model's output.
 */
@Component
public class PrivateChatLlm {

    /** Which feature handles a private message. */
    public enum Route {NAVIGATE, ASK, CONCERN, CHATOPS, OTHER}

    /** A Hot Spot sentence to post without a name, or (hotspot empty) a question back when there was nothing to post. */
    public record Concern(String hotspot, String ask) {
    }

    /** Session id written to the call log when the person is in no session. */
    public static final String NO_SESSION = "dm";
    static final int ANSWER_MAX = 1800;   // a Discord message holds 2000 characters
    static final int HOTSPOT_MAX = 60;

    private final LlmRunner runner;
    private final LlmCallLog callLog;

    public PrivateChatLlm(StormLlmClient client, PromptRegistry prompts, LlmCallLog callLog) {
        this.runner = new LlmRunner(client, prompts, callLog);
        this.callLog = callLog;
    }

    /**
     * session: the name of the person's open session, or null. chatopsWaiting: the ChatOps capability still waiting
     * for this person to give a missing value, or null. chatopsTools: one line per DevOps tool, for telling them apart.
     * OTHER when the model fails or answers something else.
     */
    public Route route(String sessionId, String message, String session, String chatopsWaiting, String chatopsTools) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("chatops_tools", chatopsTools == null || chatopsTools.isBlank() ? "（沒有）" : chatopsTools);
        values.put("session", session == null ? "" : session);
        values.put("waiting", chatopsWaiting == null ? "" : chatopsWaiting);
        values.put("message", message);
        LlmRunner.Raw raw = runner.call(sessionId, "dm_route", values);
        if (raw == null) return Route.OTHER;
        String said = raw.json.optString("route", "").trim().toUpperCase();
        for (Route r : Route.values()) {
            if (r.name().equals(said)) {
                raw.log(callLog, "ok");
                return r;
            }
        }
        raw.log(callLog, "unknown route");
        return Route.OTHER;
    }

    /** A private answer, or null when the model gave nothing usable. session and wall are JSON, empty when unknown. */
    public String answer(String sessionId, String session, String wall, String question) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("session", session == null ? "" : session);
        values.put("wall", wall == null ? "" : wall);
        values.put("question", question);
        LlmRunner.Raw raw = runner.call(sessionId, "dm_answer", values);
        if (raw == null) return null;
        String answer = raw.json.optString("answer", "").trim();
        if (answer.isEmpty()) {
            raw.log(callLog, "no answer");
            return null;
        }
        raw.log(callLog, answer.length() > ANSWER_MAX ? "cut to " + ANSWER_MAX : "ok");
        return answer.length() > ANSWER_MAX ? answer.substring(0, ANSWER_MAX) + "…" : answer;
    }

    /** A draft Hot Spot for the concern, or null when the model failed. */
    public Concern draftConcern(String sessionId, String focus, String message) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("focus", focus == null || focus.isBlank() ? "（未提供）" : focus);
        values.put("message", message);
        LlmRunner.Raw raw = runner.call(sessionId, "dm_concern", values);
        if (raw == null) return null;
        String hotspot = raw.json.optString("hotspot", "").trim();
        String ask = raw.json.optString("ask", "").trim();
        if (hotspot.isEmpty() && ask.isEmpty()) {
            raw.log(callLog, "empty");
            return null;
        }
        raw.log(callLog, hotspot.length() > HOTSPOT_MAX ? "long hotspot" : "ok");
        return new Concern(hotspot.length() > HOTSPOT_MAX ? hotspot.substring(0, HOTSPOT_MAX) : hotspot, ask);
    }
}

package ntou.soselab.chatops4msa.Service.MiroService;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.util.List;

/**
 * Thin wrapper around the Miro REST API v2. Every call uses the token passed in,
 * so each Discord user acts on Miro as themselves.
 */
@Component
public class MiroClient {

    private static final String BASE_URL = "https://api.miro.com/v2";

    private final RestTemplate restTemplate = new RestTemplate();

    /**
     * @return the "data" array of GET /v2/boards
     */
    public JSONArray listBoards(String token, int limit) {
        String body = send(token, HttpMethod.GET, BASE_URL + "/boards?limit=" + limit, null);
        return new JSONObject(body).optJSONArray("data");
    }

    /**
     * @return the created sticky note as JSON
     */
    public JSONObject createStickyNote(String token, String boardId, String content) {
        JSONObject payload = new JSONObject()
                .put("data", new JSONObject().put("content", content).put("shape", "square"));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/sticky_notes", payload.toString());
        return new JSONObject(body);
    }

    private String send(String token, HttpMethod method, String url, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (jsonBody != null) headers.setContentType(MediaType.APPLICATION_JSON);

        try {
            ResponseEntity<String> response = restTemplate.exchange(url, method, new HttpEntity<>(jsonBody, headers), String.class);
            return response.getBody();
        } catch (HttpStatusCodeException e) {
            throw new MiroApiException(e.getStatusCode().value());
        }
    }

    public static class MiroApiException extends RuntimeException {
        private final int status;

        public MiroApiException(int status) {
            super("Miro API returned " + status);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }

        /** A short explanation that is safe to show in Discord. */
        public String toUserMessage() {
            if (status == 401) return "Miro rejected your token (401). Run /miro_connect again with a valid token.";
            if (status == 403) return "Your Miro token lacks permission (403). Make sure the app has boards:read and boards:write.";
            if (status == 404) return "Miro could not find that board (404). Check the board_id.";
            if (status == 429) return "Miro rate limit reached (429). Try again later.";
            return "Miro API error (" + status + ").";
        }
    }
}

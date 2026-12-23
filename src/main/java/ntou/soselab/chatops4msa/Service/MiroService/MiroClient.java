package ntou.soselab.chatops4msa.Service.MiroService;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.OkHttp3ClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Thin wrapper around the Miro REST API v2. Every call uses the token passed in,
 * so each Discord user acts on Miro as themselves.
 * OkHttp is used because the JDK HttpURLConnection behind the default RestTemplate cannot send PATCH.
 */
@Component
public class MiroClient {

    private static final String BASE_URL = "https://api.miro.com/v2";
    private static final String V1_URL = "https://api.miro.com/v1";

    private final RestTemplate restTemplate = new RestTemplate(new OkHttp3ClientHttpRequestFactory());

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
        return createStickyNote(token, boardId, content, "square", null, null, null);
    }

    public JSONObject createStickyNote(String token, String boardId, String content, String shape,
                                       String fillColor, Double x, Double y) {
        JSONObject data = new JSONObject().put("content", content).put("shape", shape);
        JSONObject payload = new JSONObject().put("data", data);
        if (fillColor != null) payload.put("style", new JSONObject().put("fillColor", fillColor));
        if (x != null && y != null) payload.put("position", new JSONObject().put("x", x).put("y", y));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/sticky_notes", payload.toString());
        return new JSONObject(body);
    }

    /**
     * A sticky inside a frame; x and y are its center relative to the frame's top-left corner. frameId null: a
     * sticky on the board itself, x and y on the board. Returns the new id.
     */
    public String createStickyInFrame(String token, String boardId, String frameId, String content, String fillColor,
                                      double x, double y, double width) {
        JSONObject payload = new JSONObject()
                .put("data", new JSONObject().put("content", content).put("shape", "square"))
                .put("position", new JSONObject().put("x", x).put("y", y))
                .put("geometry", new JSONObject().put("width", width));
        if (frameId != null) payload.put("parent", new JSONObject().put("id", frameId));
        if (fillColor != null && !fillColor.isBlank()) payload.put("style", new JSONObject().put("fillColor", fillColor));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/sticky_notes", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    /**
     * A frame; x and y are its center on the board. Returns the new id.
     */
    public String createFrame(String token, String boardId, String title, double x, double y, double width, double height) {
        JSONObject payload = new JSONObject()
                .put("data", new JSONObject().put("title", title).put("format", "custom").put("type", "freeform"))
                .put("position", new JSONObject().put("x", x).put("y", y))
                .put("geometry", new JSONObject().put("width", width).put("height", height));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/frames", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    /**
     * All items of one type on a board (sticky_note, frame, shape, text ...), following the cursor.
     */
    public List<JSONObject> listItems(String token, String boardId, String type) {
        List<JSONObject> items = new ArrayList<>();
        String cursor = null;
        do {
            String url = BASE_URL + "/boards/" + boardId + "/items?limit=50&type=" + type
                    + (cursor == null ? "" : "&cursor=" + cursor);
            JSONObject page = new JSONObject(send(token, HttpMethod.GET, url, null));
            JSONArray data = page.optJSONArray("data");
            if (data != null) for (int i = 0; i < data.length(); i++) items.add(data.getJSONObject(i));
            cursor = page.optString("cursor", null);
            if (cursor != null && cursor.isBlank()) cursor = null;
        } while (cursor != null);
        return items;
    }

    /**
     * All connectors on a board, following the cursor.
     */
    public List<JSONObject> listConnectors(String token, String boardId) {
        List<JSONObject> items = new ArrayList<>();
        String cursor = null;
        do {
            String url = BASE_URL + "/boards/" + boardId + "/connectors?limit=50"
                    + (cursor == null ? "" : "&cursor=" + cursor);
            JSONObject page = new JSONObject(send(token, HttpMethod.GET, url, null));
            JSONArray data = page.optJSONArray("data");
            if (data != null) for (int i = 0; i < data.length(); i++) items.add(data.getJSONObject(i));
            cursor = page.optString("cursor", null);
            if (cursor != null && cursor.isBlank()) cursor = null;
        } while (cursor != null);
        return items;
    }

    /**
     * Members of a board, used by /storming join so each person can say which Miro account is theirs.
     */
    public JSONArray listBoardMembers(String token, String boardId) {
        String body = send(token, HttpMethod.GET, BASE_URL + "/boards/" + boardId + "/members?limit=50", null);
        return new JSONObject(body).optJSONArray("data");
    }

    /**
     * Changes a sticky's text and/or color. Only called after a person decided it.
     */
    public void updateSticky(String token, String boardId, String itemId, String content, String fillColor) {
        JSONObject payload = new JSONObject();
        if (content != null) payload.put("data", new JSONObject().put("content", content));
        if (fillColor != null) payload.put("style", new JSONObject().put("fillColor", fillColor));
        send(token, HttpMethod.PATCH, BASE_URL + "/boards/" + boardId + "/sticky_notes/" + itemId, payload.toString());
    }

    /**
     * Moves a sticky into a frame (for example the parking lot). Only called after a person decided it.
     */
    public void moveStickyToFrame(String token, String boardId, String itemId, String frameId) {
        JSONObject payload = new JSONObject().put("parent", new JSONObject().put("id", frameId));
        send(token, HttpMethod.PATCH, BASE_URL + "/boards/" + boardId + "/sticky_notes/" + itemId, payload.toString());
    }

    /**
     * One sticky with everything needed to re-create it (content, style, position, geometry, parent).
     */
    public JSONObject getSticky(String token, String boardId, String itemId) {
        return new JSONObject(send(token, HttpMethod.GET, BASE_URL + "/boards/" + boardId + "/sticky_notes/" + itemId, null));
    }

    /**
     * Re-creates a sticky from a {@link #getSticky} snapshot (used by undo). Returns the new item id;
     * Miro gives re-created items a new id.
     */
    public String createStickyFromSnapshot(String token, String boardId, JSONObject snapshot) {
        JSONObject payload = new JSONObject();
        JSONObject data = snapshot.optJSONObject("data");
        payload.put("data", new JSONObject()
                .put("content", data == null ? "" : data.optString("content", ""))
                .put("shape", data == null ? "square" : data.optString("shape", "square")));
        JSONObject style = snapshot.optJSONObject("style");
        if (style != null && style.has("fillColor")) payload.put("style", new JSONObject().put("fillColor", style.getString("fillColor")));
        JSONObject pos = snapshot.optJSONObject("position");
        if (pos != null) payload.put("position", new JSONObject().put("x", pos.optDouble("x", 0)).put("y", pos.optDouble("y", 0)));
        JSONObject geometry = snapshot.optJSONObject("geometry");
        if (geometry != null && geometry.has("width")) payload.put("geometry", new JSONObject().put("width", geometry.getDouble("width")));
        JSONObject parent = snapshot.optJSONObject("parent");
        if (parent != null && parent.has("id")) payload.put("parent", new JSONObject().put("id", parent.getString("id")));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/sticky_notes", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    /**
     * Moves a sticky within its current parent (x/y in the same coordinates the board returned).
     */
    public void updateStickyPosition(String token, String boardId, String itemId, double x, double y) {
        JSONObject payload = new JSONObject().put("position", new JSONObject().put("x", x).put("y", y));
        send(token, HttpMethod.PATCH, BASE_URL + "/boards/" + boardId + "/sticky_notes/" + itemId, payload.toString());
    }

    /**
     * Resizes and moves a frame. x and y are the frame's new center on the board.
     */
    public void updateFrame(String token, String boardId, String frameId, double x, double y, double width, double height) {
        JSONObject payload = new JSONObject()
                .put("position", new JSONObject().put("x", x).put("y", y))
                .put("geometry", new JSONObject().put("width", width).put("height", height));
        send(token, HttpMethod.PATCH, BASE_URL + "/boards/" + boardId + "/frames/" + frameId, payload.toString());
    }

    /**
     * A text item (content may hold &lt;p&gt; and &lt;strong&gt;); x and y relative to the frame's top-left when
     * frameId is given, otherwise on the board. Height follows the text. Returns the new id.
     */
    public String createText(String token, String boardId, String frameId, String content, double x, double y, double width, int fontSize) {
        JSONObject payload = new JSONObject()
                .put("data", new JSONObject().put("content", content))
                .put("style", new JSONObject().put("fontSize", String.valueOf(fontSize)).put("textAlign", "left").put("color", "#1a1a1a"))
                .put("position", new JSONObject().put("x", x).put("y", y))
                .put("geometry", new JSONObject().put("width", width));
        if (frameId != null) payload.put("parent", new JSONObject().put("id", frameId));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/texts", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    /** A filled rectangle (used as a line between phases); position as in {@link #createText}. Returns the new id. */
    public String createRectangle(String token, String boardId, String frameId, String fillColor, double x, double y, double width, double height) {
        return createShape(token, boardId, frameId, "rectangle", fillColor, fillColor, x, y, width, height);
    }

    /** A shape (rectangle, round_rectangle, ...) with its own border color; position as in {@link #createText}. */
    public String createShape(String token, String boardId, String frameId, String shape, String fillColor, String borderColor,
                              double x, double y, double width, double height) {
        JSONObject payload = new JSONObject()
                .put("data", new JSONObject().put("shape", shape))
                .put("style", new JSONObject().put("fillColor", fillColor).put("fillOpacity", "1.0").put("borderColor", borderColor))
                .put("position", new JSONObject().put("x", x).put("y", y))
                .put("geometry", new JSONObject().put("width", width).put("height", height));
        if (frameId != null) payload.put("parent", new JSONObject().put("id", frameId));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/shapes", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    /** Any item (type, data, style, position, geometry, parent), for undo of a deleted text or shape. */
    public JSONObject getItem(String token, String boardId, String itemId) {
        return new JSONObject(send(token, HttpMethod.GET, BASE_URL + "/boards/" + boardId + "/items/" + itemId, null));
    }

    /** Re-creates a text or shape from a {@link #getItem} snapshot; returns the new id (null for other types). */
    public String createItemFromSnapshot(String token, String boardId, JSONObject snapshot) {
        String type = snapshot.optString("type");
        JSONObject data = snapshot.optJSONObject("data"), style = snapshot.optJSONObject("style");
        JSONObject pos = snapshot.optJSONObject("position"), geometry = snapshot.optJSONObject("geometry");
        JSONObject parent = snapshot.optJSONObject("parent");
        String frameId = parent != null && parent.has("id") ? parent.getString("id") : null;
        double x = pos == null ? 0 : pos.optDouble("x", 0), y = pos == null ? 0 : pos.optDouble("y", 0);
        double width = geometry == null ? 100 : geometry.optDouble("width", 100);
        if ("text".equals(type)) {
            int fontSize = 24;
            try {
                fontSize = (int) Double.parseDouble(style == null ? "24" : style.optString("fontSize", "24"));
            } catch (NumberFormatException ignored) {
            }
            return createText(token, boardId, frameId, data == null ? "" : data.optString("content", ""), x, y, width, fontSize);
        }
        if ("shape".equals(type)) {
            String fill = style == null ? "#1a1a1a" : style.optString("fillColor", "#1a1a1a");
            String shape = data == null ? "rectangle" : data.optString("shape", "rectangle");
            double height = geometry == null ? 100 : geometry.optDouble("height", 100);
            String content = data == null ? "" : data.optString("content", "");
            if (!content.isBlank()) {
                int fontSize = 16;
                try {
                    fontSize = (int) Double.parseDouble(style == null ? "16" : style.optString("fontSize", "16"));
                } catch (NumberFormatException ignored) {
                }
                return createShapeWithText(token, boardId, frameId, shape, content, fill,
                        style == null ? fill : style.optString("borderColor", fill), fontSize, x, y, width, height);
            }
            return createShape(token, boardId, frameId, shape, fill,
                    style == null ? fill : style.optString("borderColor", fill), x, y, width, height);
        }
        return null;
    }

    /**
     * A shape with text in it (content may hold &lt;p&gt; and &lt;strong&gt;), centered; position as in
     * {@link #createText}. Returns the new id.
     */
    public String createShapeWithText(String token, String boardId, String frameId, String shape, String content, String fillColor,
                                      String borderColor, int fontSize, double x, double y, double width, double height) {
        JSONObject payload = new JSONObject()
                .put("data", new JSONObject().put("shape", shape).put("content", content))
                .put("style", new JSONObject().put("fillColor", fillColor).put("fillOpacity", "1.0").put("borderColor", borderColor)
                        .put("borderWidth", "2").put("fontSize", String.valueOf(fontSize)).put("textAlign", "center")
                        .put("textAlignVertical", "middle").put("color", "#1a1a1a"))
                .put("position", new JSONObject().put("x", x).put("y", y))
                .put("geometry", new JSONObject().put("width", width).put("height", height));
        if (frameId != null) payload.put("parent", new JSONObject().put("id", frameId));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/shapes", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    /**
     * An arrow from one item to another, drawn with right angles; fromSide and toSide are where it leaves and
     * enters (auto, top, right, bottom, left). caption may be null; captionAt is where on the arrow it goes, in
     * percent of its length. Returns the new id.
     */
    public String createConnector(String token, String boardId, String fromId, String toId, String fromSide, String toSide, String caption,
                                  int captionAt) {
        JSONObject payload = new JSONObject()
                .put("startItem", new JSONObject().put("id", fromId).put("snapTo", fromSide))
                .put("endItem", new JSONObject().put("id", toId).put("snapTo", toSide))
                .put("shape", "elbowed")
                .put("style", new JSONObject().put("endStrokeCap", "stealth").put("strokeColor", "#424242").put("strokeWidth", "2")
                        .put("fontSize", "18").put("textOrientation", "horizontal"));
        if (caption != null && !caption.isBlank())
            payload.put("captions", new JSONArray().put(new JSONObject().put("content", caption).put("position", captionAt + "%")));
        String body = send(token, HttpMethod.POST, BASE_URL + "/boards/" + boardId + "/connectors", payload.toString());
        return new JSONObject(body).optString("id", null);
    }

    public JSONObject getConnector(String token, String boardId, String connectorId) {
        return new JSONObject(send(token, HttpMethod.GET, BASE_URL + "/boards/" + boardId + "/connectors/" + connectorId, null));
    }

    public void deleteConnector(String token, String boardId, String connectorId) {
        send(token, HttpMethod.DELETE, BASE_URL + "/boards/" + boardId + "/connectors/" + connectorId, null);
    }

    /**
     * Re-creates a connector from a {@link #getConnector} snapshot; its ends are looked up in remap first (the
     * items it joined may have been re-created with new ids). Returns the new id.
     */
    public String createConnectorFromSnapshot(String token, String boardId, JSONObject snapshot, Map<String, String> remap) {
        JSONObject start = snapshot.optJSONObject("startItem"), end = snapshot.optJSONObject("endItem");
        if (start == null || end == null) return null;
        String from = remap.getOrDefault(start.optString("id"), start.optString("id"));
        String to = remap.getOrDefault(end.optString("id"), end.optString("id"));
        String caption = null;
        int captionAt = 50;
        JSONArray captions = snapshot.optJSONArray("captions");
        if (captions != null && !captions.isEmpty()) {
            caption = captions.getJSONObject(0).optString("content", null);
            String at = captions.getJSONObject(0).optString("position").replaceAll("[.%].*", "");
            if (at.matches("\\d{1,3}")) captionAt = Integer.parseInt(at);
        }
        return createConnector(token, boardId, from, to, start.optString("snapTo", "auto"), end.optString("snapTo", "auto"), caption, captionAt);
    }

    /**
     * Deletes an item. Only called after a person decided it.
     */
    public void deleteItem(String token, String boardId, String itemId) {
        send(token, HttpMethod.DELETE, BASE_URL + "/boards/" + boardId + "/items/" + itemId, null);
    }

    /**
     * Who owns this token (GET /v1/oauth-token).
     */
    public JSONObject tokenContext(String token) {
        return new JSONObject(send(token, HttpMethod.GET, V1_URL + "/oauth-token", null));
    }

    private String send(String token, HttpMethod method, String url, String jsonBody) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (jsonBody != null) headers.setContentType(MediaType.APPLICATION_JSON);

        try {
            ResponseEntity<String> response = restTemplate.exchange(url, method, new HttpEntity<>(jsonBody, headers), String.class);
            return response.getBody() == null ? "{}" : response.getBody();
        } catch (HttpStatusCodeException e) {
            // Miro says what was wrong with a request in the body (never holds the token); keep it for debugging
            String body = e.getResponseBodyAsString();
            System.out.println("[Miro] " + method + " " + url.replace(BASE_URL, "") + " → " + e.getStatusCode().value()
                    + (body == null || body.isBlank() ? "" : ": " + (body.length() > 300 ? body.substring(0, 300) + "…" : body)));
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
            if (status == 404) return "Miro could not find that board or item (404). Check the board_id.";
            if (status == 429) return "Miro rate limit reached (429). Try again later.";
            return "Miro API error (" + status + ").";
        }
    }
}

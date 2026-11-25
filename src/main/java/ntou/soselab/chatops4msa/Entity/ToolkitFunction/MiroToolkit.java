package ntou.soselab.chatops4msa.Entity.ToolkitFunction;

import ntou.soselab.chatops4msa.Service.DiscordService.UserContextHolder;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Miro toolkit functions. Each call uses the Miro token of the Discord user who ran the command
 * (registered with /miro_connect), never a shared bot-wide token.
 * The return value is a ready-to-send text, so the low-code can pass it to toolkit-discord-text.
 */
@Component
public class MiroToolkit extends ToolkitFunction {

    private static final String NOT_CONNECTED =
            "You have not connected Miro yet. Fill in the api_key field with your own Miro access token, or run /miro_connect.";

    private final MiroTokenStore tokenStore;
    private final MiroClient miroClient;

    @Autowired
    public MiroToolkit(MiroTokenStore tokenStore, MiroClient miroClient) {
        this.tokenStore = tokenStore;
        this.miroClient = miroClient;
    }

    /**
     * toolkit-miro-list_boards
     */
    public String toolkitMiroListBoards() {
        String token = currentUserToken();
        if (token == null) return NOT_CONNECTED;

        try {
            JSONArray boards = miroClient.listBoards(token, 50);
            if (boards == null || boards.isEmpty()) return "Connected to Miro, but you have no boards in this team.";

            StringBuilder sb = new StringBuilder("Your Miro boards:\n");
            for (int i = 0; i < boards.length(); i++) {
                JSONObject board = boards.getJSONObject(i);
                sb.append("- ").append(board.optString("name", "(untitled)"))
                        .append("  `").append(board.optString("id")).append("`\n");
            }
            return sb.toString();
        } catch (MiroClient.MiroApiException e) {
            return e.toUserMessage();
        }
    }

    /**
     * toolkit-miro-create_sticky_note
     */
    public String toolkitMiroCreateStickyNote(String board_id, String content) {
        String token = currentUserToken();
        if (token == null) return NOT_CONNECTED;

        try {
            String boardId = board_id.trim();
            JSONObject note = miroClient.createStickyNote(token, boardId, content);
            return "Sticky note created on board `" + boardId + "` (id `" + note.optString("id") + "`).";
        } catch (MiroClient.MiroApiException e) {
            return e.toUserMessage();
        }
    }

    private String currentUserToken() {
        return tokenStore.get(UserContextHolder.getUserId());
    }
}

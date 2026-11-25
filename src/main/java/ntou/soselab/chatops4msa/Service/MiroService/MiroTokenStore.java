package ntou.soselab.chatops4msa.Service.MiroService;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps each Discord user's own Miro access token, keyed by Discord user ID.
 * Tokens are held in memory only, so every user has to run /miro_connect again after the bot restarts.
 * Tokens are never logged.
 */
@Component
public class MiroTokenStore {

    /** subcommand group of the Miro commands, i.e. the file name capability/devops-tool/miro.yml */
    public static final String TOOL_NAME = "miro";
    /** optional slash command option that carries the user's Miro token */
    public static final String API_KEY_OPTION = "api_key";

    private final Map<String, String> tokenByUserId = new ConcurrentHashMap<>();

    public void save(String userId, String token) {
        tokenByUserId.put(userId, token);
    }

    public String get(String userId) {
        if (userId == null) return null;
        return tokenByUserId.get(userId);
    }

    public boolean remove(String userId) {
        return tokenByUserId.remove(userId) != null;
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;

import java.util.Arrays;
import java.util.List;

/**
 * One button press or form, read from its id {prefix}:{session}:{action}:{args...}. arg(0) is the first part
 * after the action. A missing part reads as "", so no handler ever reads past the end of the id.
 */
public record Press(String sessionId, String action, List<String> args) {

    public static Press of(String[] parts) {
        return new Press(parts.length > 1 ? parts[1] : "", parts.length > 2 ? parts[2] : "",
                parts.length > 3 ? List.of(Arrays.copyOfRange(parts, 3, parts.length)) : List.of());
    }

    public static Press of(String componentId) {
        return of(componentId.split(":"));
    }

    public boolean is(String action) {
        return this.action.equals(action);
    }

    public String arg(int i) {
        return i < args.size() ? args.get(i) : "";
    }

    public int intArg(int i, int otherwise) {
        try {
            return Integer.parseInt(arg(i));
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    /** Mode votes and Hot Spot votes are toggles: pressing again is their undo. */
    public boolean isToggle() {
        return is("mode") || is("vote");
    }

    /**
     * For a press that answers one question of a message holding several: the id prefix of that question's
     * buttons, which go away while the others stay. Null otherwise.
     */
    public String questionPrefix() {
        // [重新起草這個], one per Aggregate (st:{s}:agg:canvas:{group}): the button itself
        if (is("agg") && args.size() == 2) return StormIds.BUTTON + ":" + sessionId + ":" + action + ":" + String.join(":", args);
        int keep = switch (action) {
            case "p" -> 1;                                 // a sticky question: st:{s}:p:{proposal}:
            case "tl", "fl" -> "q".equals(arg(1)) ? 3 : 0; // a timeline or flow question: st:{s}:tl:{proposal}:q:{i}:
            case "cv" -> "r".equals(arg(1)) ? 3 : 0;       // a canvas rule: st:{s}:cv:{canvas}:r:{i}:
            default -> 0;
        };
        if (keep == 0 || args.size() < keep) return null;
        return StormIds.BUTTON + ":" + sessionId + ":" + action + ":" + String.join(":", args.subList(0, keep)) + ":";
    }
}

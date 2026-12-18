package ntou.soselab.chatops4msa.Service.EventStormingService.discord;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;

import java.util.Set;

/**
 * Ids of every button, menu and form the EventStorming bot posts. They all start with one of these prefixes, so the
 * other bot listeners can tell them apart ({@link #owns}) and leave them alone.
 */
public final class StormIds {

    /** Buttons: st:{session}:{action}:{args...} (Discord allows 100 characters). */
    public static final String BUTTON = "st";
    /** Forms opened by a button: stm:{session}:{action}:{args...}. */
    public static final String MODAL = "stm";
    /** "Which board member are you" (optional Miro link): stj:{session}. */
    public static final String JOIN_MENU = "stj";
    /** The facilitator's /storming join picker of server members: stp:{session}. */
    public static final String PEOPLE_MENU = "stp";
    /** "看其他白板的例子": std:{session}. */
    public static final String DEMO_MENU = "std";
    /** Process Modelling picks a Big Picture segment: sts:{session}. */
    public static final String SEGMENT_MENU = "sts";
    /** The timeline proposal's merge and split menus: stt:{session}:{proposal}:merge|split. */
    public static final String TIMELINE_MENU = "stt";
    /** /storming reset's confirm buttons: str:yes|no:{nonce} (not tied to a session). */
    public static final String RESET = "str";

    private static final Set<String> ALL = Set.of(BUTTON, MODAL, JOIN_MENU, PEOPLE_MENU, DEMO_MENU, SEGMENT_MENU, TIMELINE_MENU, RESET);

    private StormIds() {
    }

    public static String button(Session s, String... parts) {
        return join(BUTTON, s.id, parts);
    }

    public static String modal(Session s, String... parts) {
        return join(MODAL, s.id, parts);
    }

    public static String menu(String prefix, Session s, String... parts) {
        return join(prefix, s.id, parts);
    }

    /** True for an id the EventStorming bot made. */
    public static boolean owns(String componentId) {
        if (componentId == null) return false;
        int colon = componentId.indexOf(':');
        return colon > 0 && ALL.contains(componentId.substring(0, colon));
    }

    private static String join(String prefix, String sessionId, String... parts) {
        return prefix + ":" + sessionId + (parts.length == 0 ? "" : ":" + String.join(":", parts));
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.OpenItem;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;

/** A new Hot Spot, from /storming hotspot add or raised privately without a name. */
public final class HotSpots {

    private HotSpots() {
    }

    /**
     * Kept as an open item of the session and put on the board as a pink sticky. When Miro refuses or cannot be
     * reached, it is still kept (stickyId is then null). The caller logs it: only it knows whether a name may be.
     */
    public static OpenItem add(StormKit kit, MiroEditor editor, Session s, String text, String ownerId, String due) {
        OpenItem o = new OpenItem();
        o.id = StormKit.shortId(6);
        o.kind = "HOTSPOT";
        o.text = text;
        o.ownerId = ownerId;
        o.due = due;
        String token = kit.token(s);
        if (token != null) {
            try {
                o.stickyId = editor.create(token, s.boardId, text, "pink");
            } catch (RuntimeException e) {
                System.out.println("[Storm] could not add hot spot sticky: " + e.getClass().getSimpleName());
            }
        }
        s.openItems.add(o);
        kit.store.save(s);
        return o;
    }
}

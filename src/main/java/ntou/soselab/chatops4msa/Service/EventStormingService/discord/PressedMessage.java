package ntou.soselab.chatops4msa.Service.EventStormingService.discord;

import net.dv8tion.jda.api.interactions.components.ActionComponent;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.ItemComponent;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * One bot message with buttons, as it is now: its text, a line for every press that worked, the buttons still open
 * and who is waiting. The message is the only sign that a press was seen, so no line may get lost: the copy Discord
 * sends along with a press is as old as the press, and two people answering at the same time would overwrite each
 * other. Changes are made here instead, and sent one edit at a time, always the newest state.
 */
public final class PressedMessage {

    /** The message on Discord. */
    public interface Target {
        void edit(String content, List<ActionRow> rows, Runnable ok, Runnable failed);

        /** A message of its own under this one, for a line that does not fit any more. */
        void reply(String line);
    }

    /** One press that is being worked on. prefix: the buttons it holds (null: all of them); hold: whether it does. */
    private record Turn(String who, String prefix, boolean hold) {
    }

    static final int MAX = 2000;   // Discord's limit
    private static final String WAIT = "⏳ ";

    private final Target target;
    private final String body;
    private final List<String> lines = new ArrayList<>();
    private List<ActionRow> rows;
    /** Presses being worked on → whether "處理中" shows for them yet. */
    private final Map<Object, Turn> working = new LinkedHashMap<>(), shown = new LinkedHashMap<>();
    /** What to do for each line that is not on Discord yet when the edit fails. */
    private List<Runnable> unseen = new ArrayList<>();
    private boolean sending, changed;

    public PressedMessage(String content, List<ActionRow> rows, Target target) {
        this.target = target;
        this.rows = new ArrayList<>(rows);
        // the lines an earlier run of the bot added
        List<String> text = new ArrayList<>(Arrays.asList(content.split("\n", -1)));
        while (text.size() > 1) {
            String last = text.get(text.size() - 1);
            if (isLine(last)) lines.add(0, last);
            else if (!last.startsWith(WAIT)) break;
            text.remove(text.size() - 1);
        }
        this.body = String.join("\n", text);
    }

    private static boolean isLine(String s) {
        return s.startsWith(ButtonResult.DONE) || s.startsWith(ButtonResult.WARN) || s.startsWith(ButtonResult.TALLY);
    }

    /** Someone pressed. Nothing shows until {@link #showWaiting}, so a quick answer is one edit. */
    public synchronized Object begin(String who, String prefix, boolean hold) {
        Object turn = new Object();
        working.put(turn, new Turn(who, prefix, hold));
        return turn;
    }

    /** It takes a while: say so, and hold its buttons so nobody presses them again meanwhile. */
    public synchronized void showWaiting(Object turn) {
        Turn t = working.get(turn);
        if (t == null) return;   // done already
        shown.put(turn, t);
        send();
    }

    /**
     * The press is done. privately tells only the presser: the result's own reply, or the line itself when the
     * message could not be changed.
     */
    public void finish(Object turn, ButtonResult r, Consumer<String> privately) {
        String overflow = null;
        synchronized (this) {
            Turn t = working.remove(turn);
            boolean edit = shown.remove(turn) != null;
            String line = r.append();
            if (line != null) {
                if (line.startsWith(ButtonResult.TALLY)) lines.removeIf(x -> x.startsWith(ButtonResult.TALLY));
                lines.add(line);
                if (settled().length() > MAX) {
                    lines.remove(lines.size() - 1);
                    overflow = line;
                } else unseen.add(() -> privately.accept(line));
                edit = true;
            }
            if (r.clearButtons()) {
                edit |= !rows.isEmpty();
                rows = new ArrayList<>();
            } else if (line != null && t != null && t.prefix() != null) rows = without(rows, t.prefix());
            if (edit) send();
        }
        if (overflow != null) target.reply(overflow);
        if (r.ephemeral() != null) privately.accept(r.ephemeral());
    }

    // ---------------- what it looks like ----------------

    private String settled() {
        return lines.isEmpty() ? body : body + "\n" + String.join("\n", lines);
    }

    private String content() {
        String text = settled();
        if (shown.isEmpty()) return text;
        String wait = "\n" + WAIT + "處理中…（" + String.join("、", shown.values().stream().map(Turn::who).distinct().toList()) + "）";
        return text.length() + wait.length() > MAX ? text : text + wait;
    }

    private List<ActionRow> components() {
        List<Turn> holding = shown.values().stream().filter(Turn::hold).toList();
        if (holding.isEmpty()) return rows;
        List<ActionRow> out = new ArrayList<>();
        for (ActionRow row : rows) {
            List<ItemComponent> cells = new ArrayList<>();
            for (ItemComponent c : row.getComponents())
                cells.add(c instanceof ActionComponent a && a.getId() != null
                        && holding.stream().anyMatch(t -> t.prefix() == null || a.getId().startsWith(t.prefix())) ? a.asDisabled() : c);
            out.add(ActionRow.of(cells));
        }
        return out;
    }

    private static List<ActionRow> without(List<ActionRow> rows, String prefix) {
        List<ActionRow> out = new ArrayList<>();
        for (ActionRow row : rows) {
            List<ItemComponent> kept = row.getComponents().stream()
                    .filter(c -> !(c instanceof ActionComponent a) || a.getId() == null || !a.getId().startsWith(prefix)).toList();
            if (!kept.isEmpty()) out.add(ActionRow.of(kept));
        }
        return out;
    }

    // ---------------- sending ----------------

    /** One edit at a time; what changes meanwhile goes out together in the next one. */
    private void send() {
        if (sending) {
            changed = true;
            return;
        }
        sending = true;
        changed = false;
        List<Runnable> now = unseen;
        unseen = new ArrayList<>();
        try {
            target.edit(content(), components(), () -> sent(List.of()), () -> sent(now));
        } catch (RuntimeException e) {
            System.out.println("[Storm] could not edit message: " + e.getMessage());
            sent(now);
        }
    }

    private void sent(List<Runnable> failed) {
        failed.forEach(Runnable::run);
        synchronized (this) {
            sending = false;
            if (changed) send();
        }
    }
}

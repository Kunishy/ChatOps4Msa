package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * What every button and form does. Each stage lists its own in its buttons(...) method: the action in the id
 * (st:{session}:{action}:...), what a press does, what /storming history calls it, and the forms it opens. The rest
 * of the bot only looks things up here, so a new button is written in one file.
 */
public final class ButtonTable {

    /** What a press does. */
    public interface Pressed {
        ButtonResult run(Session s, String actor, String actorName, Press b);
    }

    /** What /storming history (and the undo notice) calls a press. */
    public interface Label {
        String of(Session s, Press b);
    }

    /** The form for this person, or {@link Form#refused}. It has to be ready at once: no AI, no Miro. */
    public interface Opens {
        Form form(Session s, String actor, Press b);
    }

    /** What a filled-in form does; b has the same parts as the button that opened it. */
    public interface Submitted {
        ButtonResult run(Session s, String actor, String actorName, Press b, String text);
    }

    private record FormEntry(Opens opens, Submitted submitted, Function<String, String> label) {
    }

    public static final class Entry {
        private final Pressed pressed;
        private final Label label;
        private final Map<String, FormEntry> forms = new HashMap<>();

        private Entry(Pressed pressed, Label label) {
            this.pressed = pressed;
            this.label = label;
        }

        /** The button whose id ends in :which opens a form first. label: what history calls sending this text. */
        public Entry form(String which, Opens opens, Submitted submitted, Function<String, String> label) {
            forms.put(which, new FormEntry(opens, submitted, label));
            return this;
        }

        public Entry form(String which, Opens opens, Submitted submitted, String label) {
            return form(which, opens, submitted, text -> label + "（" + StormKit.truncate(text, 20) + "）");
        }
    }

    private static final ButtonResult GONE = ButtonResult.reply("這個按鈕已失效。");

    private final Map<String, Entry> entries = new HashMap<>();

    public Entry on(String action, Pressed pressed, Label label) {
        Entry e = new Entry(pressed, label);
        if (entries.put(action, e) != null) throw new IllegalStateException("two buttons named " + action);
        return e;
    }

    public Entry on(String action, Pressed pressed, String label) {
        return on(action, pressed, (s, b) -> label);
    }

    // ---------------- looking up ----------------

    public ButtonResult press(Session s, String actor, String actorName, Press b) {
        Entry e = entries.get(b.action());
        return e == null ? GONE : e.pressed.run(s, actor, actorName, b);
    }

    public String label(Session s, Press b) {
        Entry e = entries.get(b.action());
        return e == null ? "按鈕 " + b.action() : e.label.of(s, b);
    }

    /** The form this button opens, or null when pressing it acts at once. */
    public Form form(Session s, String actor, Press b) {
        FormEntry f = formEntry(b);
        return f == null ? null : f.opens.form(s, actor, b);
    }

    public ButtonResult submit(Session s, String actor, String actorName, Press b, String text) {
        FormEntry f = formEntry(b);
        return f == null ? GONE : f.submitted.run(s, actor, actorName, b, text == null ? "" : text.trim());
    }

    public String formLabel(Press b, String text) {
        FormEntry f = formEntry(b);
        return f == null ? "表單 " + b.action() : f.label.apply(text == null ? "" : text.trim());
    }

    private FormEntry formEntry(Press b) {
        Entry e = entries.get(b.action());
        return e == null || b.args().isEmpty() ? null : e.forms.get(b.arg(b.args().size() - 1));
    }
}

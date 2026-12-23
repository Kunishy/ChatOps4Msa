package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Proposal;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The two sorts of things the bot puts to people: questions, which have to be answered (or accepted as a risk)
 * before a session closes, and drafts it offers, which nobody has to settle. This is the only place that says
 * which is which.
 */
public final class Proposals {

    // ---- questions
    /** Are these stickies the same thing? */
    public static final String MERGE = "MERGE";
    /** One sticky looks unclear, out of scope or not like an event. */
    public static final String LABEL = "LABEL";
    /** The same, kept until the step that is about it. */
    public static final String LABEL_LATER = "LABEL_LATER";
    /** What happens between two events? */
    public static final String GAP = "GAP";
    /** Is this event in the right place? */
    public static final String ORDER = "ORDER";

    // ---- drafts
    public static final String TIMELINE = "TIMELINE";
    /** Not shown: the timeline is made once the last cleanup question is answered. */
    public static final String TIMELINE_WAIT = "TIMELINE_WAIT";
    public static final String PEOPLE = "PEOPLE";
    public static final String CONTEXTS = "CONTEXTS";

    private static final Set<String> QUESTIONS = Set.of(MERGE, LABEL, LABEL_LATER, GAP, ORDER);

    private Proposals() {
    }

    /** The questions nobody has answered yet. */
    public static List<Proposal> unanswered(Session s) {
        return s.proposals.stream().filter(p -> !p.resolved && QUESTIONS.contains(p.kind)).toList();
    }

    /** This draft while it is still open, else null. */
    public static Proposal open(Session s, String kind, String id) {
        return open(s, kind).filter(p -> p.id.equals(id)).findFirst().orElse(null);
    }

    public static boolean anyOpen(Session s, String kind) {
        return open(s, kind).findAny().isPresent();
    }

    /** Settles the open drafts of this kind, e.g. because a new one replaces them; false when there was none. */
    public static boolean settle(Session s, String kind) {
        List<Proposal> open = open(s, kind).toList();
        open.forEach(p -> p.resolved = true);
        return !open.isEmpty();
    }

    private static Stream<Proposal> open(Session s, String kind) {
        return s.proposals.stream().filter(p -> !p.resolved && kind.equals(p.kind));
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;

/**
 * Proper AI Speaking, enforced in code: every message the bot starts on its own asks the gate first.
 * While people brainstorm the bot only records; after voting starts it raises no new questions.
 * (Replies to a command a person typed are not bot-initiated and do not pass through here.)
 */
public final class SpeechGate {

    private SpeechGate() {
    }

    public enum Kind {
        STEP_INFO, SLOWDOWN_PROPOSAL, GAP_QUESTION, NOISE_QUESTION, ORDER_QUESTION,
        PEOPLE_QUESTION, HOTSPOT_QUESTION, TRIGGER_REPORT, CONFIRM_CHECKLIST, VOTE, GROUP_PROPOSAL, RULE_REPORT,
        CANVAS_PROPOSAL, FLOW_PROPOSAL, PEOPLE_DRAFT, SCOPE_DRAFT, CONTEXT_DRAFT
    }

    public static boolean allow(Session session, Kind kind) {
        Step step = session.step;
        if (step == Step.CLOSED) return false;
        if (kind == Kind.STEP_INFO) return true;
        return switch (step) {
            case BP_BRAINSTORM, PM_EVENTS -> kind == Kind.SLOWDOWN_PROPOSAL;   // record only
            case BP_TIMELINE -> kind == Kind.NOISE_QUESTION;                    // cleanup first; the cut is the bot's own proposal
            case BP_VOTING -> kind == Kind.VOTE;                                // no new gaps after voting starts
            case BP_GAPS -> kind == Kind.GAP_QUESTION;
            case BP_PEOPLE -> kind == Kind.ORDER_QUESTION || kind == Kind.PEOPLE_QUESTION || kind == Kind.PEOPLE_DRAFT;
            case PM_SETUP -> kind == Kind.SCOPE_DRAFT;
            case BP_HOTSPOTS -> kind == Kind.HOTSPOT_QUESTION;
            case PM_TRIGGERS -> kind == Kind.TRIGGER_REPORT;
            case PM_EXCEPTIONS -> kind == Kind.GAP_QUESTION;
            case PM_FLOW -> kind == Kind.FLOW_PROPOSAL;
            case PM_CONFIRM -> kind == Kind.CONFIRM_CHECKLIST;
            case SD_AGGREGATES -> kind == Kind.GROUP_PROPOSAL;
            case SD_RULES -> kind == Kind.RULE_REPORT;
            case SD_CANVAS -> kind == Kind.CANVAS_PROPOSAL;
            case SD_CONTEXTS -> kind == Kind.CONTEXT_DRAFT;
            default -> false;
        };
    }

    /** Questions per batch; the next batch is posted only after the current one is answered. */
    public static final int BATCH_SIZE = 3;
}

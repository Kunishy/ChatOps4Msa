package ntou.soselab.chatops4msa.Service.EventStormingService.model;

import java.util.*;

/**
 * Data model of an EventStorming session. Plain public fields so Jackson can store it as JSON.
 * Principle: the bot records, checks, asks and proposes; every change is decided by a person
 * and recorded as a {@link Decision}.
 */
public final class StormModel {

    private StormModel() {
    }

    public enum Stage {BIG_PICTURE, PROCESS, DESIGN}

    public enum Mode {NOVICE, FAMILIAR}

    public enum Role {FACILITATOR, DOMAIN_EXPERT, PARTICIPANT, OBSERVER}

    /** Sticky type, derived from the Miro sticky color. */
    public enum StickyType {EVENT, COMMAND, ACTOR, POLICY, READ_MODEL, HOTSPOT, EXTERNAL, OTHER}

    /** Steps of each stage, advanced only by the facilitator with the [下一步] button. */
    public enum Step {
        // Big Picture
        BP_SETUP(Stage.BIG_PICTURE, "開場"),
        BP_BRAINSTORM(Stage.BIG_PICTURE, "各自發想"),
        BP_GAPS(Stage.BIG_PICTURE, "找缺口"),
        BP_TIMELINE(Stage.BIG_PICTURE, "整理並排時間軸"),
        BP_PEOPLE(Stage.BIG_PICTURE, "人員與外部系統"),
        BP_HOTSPOTS(Stage.BIG_PICTURE, "Hot Spot 與關鍵事件"),
        BP_VOTING(Stage.BIG_PICTURE, "投票"),
        // Process Modeling
        PM_SETUP(Stage.PROCESS, "框定範圍"),
        PM_EVENTS(Stage.PROCESS, "收集事件"),
        PM_TRIGGERS(Stage.PROCESS, "補觸發元素"),
        PM_EXCEPTIONS(Stage.PROCESS, "例外與 Hot Spot"),
        PM_FLOW(Stage.PROCESS, "流程圖"),
        PM_CONFIRM(Stage.PROCESS, "確認事件牆"),
        // Software Design
        SD_REVIEW(Stage.DESIGN, "回顧事件牆"),
        SD_AGGREGATES(Stage.DESIGN, "Aggregate 候選"),
        SD_RULES(Stage.DESIGN, "檢查兩條規則"),
        SD_CANVAS(Stage.DESIGN, "Aggregate 設計畫布"),
        SD_CONTEXTS(Stage.DESIGN, "劃邊界"),
        SD_EXPORT(Stage.DESIGN, "匯出開發工作"),
        CLOSED(null, "已結束");

        public final Stage stage;
        public final String label;

        Step(Stage stage, String label) {
            this.stage = stage;
            this.label = label;
        }

        /**
         * Reads a stored step name. 整理重複與雜訊 (BP_CLEANUP) used to be a step of its own and is now the first half
         * of 整理並排時間軸, so sessions saved in it (and its old [下一步] buttons) land there.
         */
        @com.fasterxml.jackson.annotation.JsonCreator
        public static Step fromName(String name) {
            return "BP_CLEANUP".equals(name) ? BP_TIMELINE : valueOf(name);
        }

        public static List<Step> stepsOf(Stage stage) {
            List<Step> steps = new ArrayList<>();
            for (Step s : values()) if (s.stage == stage) steps.add(s);
            return steps;
        }

        public static Step firstOf(Stage stage) {
            return stepsOf(stage).get(0);
        }

        /** The step after this one in the same stage, or null when this is the last one. */
        public Step next() {
            List<Step> steps = stepsOf(stage);
            int i = steps.indexOf(this);
            return i >= 0 && i + 1 < steps.size() ? steps.get(i + 1) : null;
        }
    }

    public static class Participant {
        public String discordId;
        public String name;
        public String miroUserId;
        public String miroName;
        public Role role = Role.PARTICIPANT;
        public boolean consented;
    }

    /** A sticky note read from the Miro board (never edited by the bot without a Decision). */
    public static class Sticky {
        public String id;
        public String text;
        public String color;
        public StickyType type;
        public double x;
        public double y;
        public double width;
        public double height;
        public String authorMiroId;
        public String parentFrameId;
    }

    /** A Miro connector between two items. */
    public static class Link {
        public String id;
        public String fromId;
        public String toId;
    }

    /** Something a person decided, with who and why. */
    public static class Decision {
        public String id;
        public String type;          // MERGE, KEEP, DELETE, SKIP, PARK, RECOLOR, TO_HOTSPOT, GROUP_ACCEPT, GROUP_MODIFY, GROUP_REJECT, FIX, ACCEPT_RISK, MODE, END_BRAINSTORM
        public List<String> subjects = new ArrayList<>();
        public String choice;
        public String reason;
        public String byDiscordId;
        public long at;
        /** Decided by a sticky's author in a private message: exports leave out who and why. */
        public boolean privately;
    }

    /** Hot spot, open question or to-do that must be handled or accepted before closing. */
    public static class OpenItem {
        public String id;
        public String kind;          // HOTSPOT, QUESTION, TODO
        public String text;
        public String ownerId;
        public String due;           // yyyy-MM-dd
        public String status = "OPEN"; // OPEN, DONE, RISK_ACCEPTED
        public String acceptedBy;
        public String stickyId;
        public long lastRemindedAt;
    }

    /** A question the bot asked with buttons, waiting for a person's answer. */
    public static class Proposal {
        public String id;
        public String kind;          // MODE, END_BRAINSTORM, MERGE, LABEL, GROUP, CLOSE_ITEM
        public String label;         // for LABEL: out_of_scope, unclear, question, ...
        public List<String> stickyIds = new ArrayList<>();
        public String text;
        public String messageId;
        public boolean resolved;
        public int batch;
        /** Discord id of the sticky's author when the question was sent to them privately, else null. */
        public String privateTo;
    }

    /** An Aggregate candidate (P3). */
    public static class Group {
        public String id;
        public String name;
        public List<String> stickyIds = new ArrayList<>();
        public String reason;
        /** MODIFIED: accepted with a note (older sessions); REVISED: replaced by the AI's new version of it. */
        public String status = "PROPOSED"; // PROPOSED, ACCEPTED, MODIFIED, REJECTED, REVISED
        /** The group this one is the AI's new version of, after someone asked for a change. */
        public String revisedFrom;
    }

    public static class BoundedContext {
        public String name;
        public List<String> groupNames = new ArrayList<>();
        /** Why these Aggregates are one context (the AI's draft, or empty when typed by hand). */
        public String why;
    }

    /**
     * One Aggregate Design Canvas (adapted from DDD Crew's canvas, CC BY-SA 4.0), drafted by the bot from an
     * accepted Aggregate group and the wall around it. People answer the rules and pick the two levels; the
     * facilitator draws it on the board. Commands and events come from the board (connectors), not from the LLM.
     */
    public static class AggregateCanvas {
        public String id;
        public String groupId;
        public String name;
        public String description;
        public List<String> states = new ArrayList<>();
        /** "from → to：by" lines; from is empty for the state a new instance starts in. */
        public List<Transition> transitions = new ArrayList<>();
        /** Enforced invariants: the ones with evidence, then the questions the board could not answer (ask = true). */
        public List<CanvasRule> rules = new ArrayList<>();
        public List<CanvasRule> policies = new ArrayList<>();
        /** Questions the LLM could not put as a rule to answer yes or no; shown and exported, never kept as rules. */
        public List<String> openQuestions = new ArrayList<>();
        /** Handled commands with the events each creates (sticky ids on the board when drafted). */
        public List<CommandEvents> commands = new ArrayList<>();
        public List<String> eventIds = new ArrayList<>();
        /** Texts of the stickies above, so the canvas can be drawn and exported after the board changes. */
        public Map<String, String> texts = new LinkedHashMap<>();
        public Map<String, String> colors = new LinkedHashMap<>();
        public Estimate throughput = new Estimate();
        public Estimate size = new Estimate();
        public List<String> warnings = new ArrayList<>();
        public String status = "PROPOSED"; // PROPOSED, DRAWN, SKIPPED, REPLACED
        public String frameId;
        /** What the bot put in the frame: copied stickies, and texts and boxes. */
        public List<String> noteIds = new ArrayList<>();
        public List<String> itemIds = new ArrayList<>();
    }

    /**
     * A UML activity diagram of one Process Modelling wall, drafted by the bot from the timeline the wall was
     * laid out in and the stickies people added: swimlanes are who acts, actions are commands with the events
     * they create, diamonds are branches, bars are things that happen at the same time. People answer where
     * unclear paths go; the facilitator draws it on the board.
     */
    public static class FlowChart {
        public String id;
        public String name;
        public List<FlowLane> lanes = new ArrayList<>();
        public List<FlowNode> nodes = new ArrayList<>();
        public List<FlowEdge> edges = new ArrayList<>();
        public List<FlowQuestion> questions = new ArrayList<>();
        public List<String> warnings = new ArrayList<>();
        /** The parts it is drawn in, one under the other: the phases of the timeline. Empty: one part. */
        public List<String> phases = new ArrayList<>();
        /** false: the LLM gave nothing usable, so the paths follow the wall's columns only. */
        public boolean byLlm;
        /** The number of people the facilitator gave; set when the LLM put the steps in that many roles (lanes). */
        public Integer roles;
        /** The role names the facilitator wrote; set when the LLM put the steps in them. */
        public List<String> roleNames;
        /** roleNames are the people stickies on the board (nobody wrote roles): the LLM gave them the steps nobody wrote a person for. */
        public boolean rolesFromBoard;
        public String status = "PROPOSED"; // PROPOSED, DRAWN, SKIPPED, REPLACED
        public String frameId;
        /** What the bot put in the frame: shapes and texts, and the arrows between them. */
        public List<String> itemIds = new ArrayList<>();
        public List<String> connectorIds = new ArrayList<>();
    }

    public static class FlowLane {
        public String id;
        public String name;
        public String kind;          // ACTOR, EXTERNAL, SYSTEM, NONE
    }

    public static class FlowNode {
        /**
         * e1.. for the wall's events (in timeline order); d_{event} the diamond after that event of the main line,
         * f_{event}/j_{event} the bars around the events that happen together with it; start, end.
         */
        public String id;
        public String kind;          // START, END, ACTION, DECISION, FORK, JOIN
        /** Column of the wall it belongs to, from 1 (0 for start and end). */
        public int column;
        /** Which of the chart's phases it is drawn in, from 0. */
        public int phase;
        /** On a way that leaves the main line (something went wrong), not on the main line itself. */
        public boolean side;
        public String lane;
        /** The command (or the event itself when no command creates it yet); the question of a diamond. */
        public String text;
        public String eventId;
        public String eventText;
        public String commandId;
        /** The policy that runs the command by itself, when there is one. */
        public String policy;
        /** true when the command was matched to its event by position (no connector on the board). */
        public boolean byPosition;
        /** Hot Spots and read models next to it, as shown on the diagram. */
        public List<String> notes = new ArrayList<>();
    }

    public static class FlowEdge {
        public String from;
        public String to;
        public String guard;         // the condition on an arrow out of a diamond
    }

    /** Where an unclear path goes next: options are node ids ("end" = the flow ends there). */
    public static class FlowQuestion {
        public String about;
        public String text;
        public List<String> options = new ArrayList<>();
        public String answer;
        public String answeredBy;
    }

    public static class Transition {
        public String from;
        public String to;
        public String by;
    }

    public static class CanvasRule {
        public String text;
        public String basis;
        public List<String> evidenceIds = new ArrayList<>();
        /** true: the board did not show it, so the bot asks instead of assuming. */
        public boolean ask;
        public String answer;        // null until someone answers: YES or NO
        public String answeredBy;
    }

    public static class CommandEvents {
        public String commandId;
        public List<String> eventIds = new ArrayList<>();
        /** true when the bot matched them by position (no connector on the board). */
        public boolean byPosition;
    }

    /** Throughput (a: command rate, b: clients) or size (a: events per instance, b: lifetime), with a level. */
    public static class Estimate {
        public String a;
        public String b;
        public String level;         // LOW, MEDIUM, HIGH
        public String why;
        public String chosen;        // the level a person picked, null = the bot's
        public String chosenBy;

        public String levelNow() {
            return chosen != null ? chosen : level;
        }
    }

    public static class Session {
        public String id;
        public String name;
        public Stage stage;
        /** StormTemplate id of the board this session works on; null in sessions saved before templates existed. */
        public String template;
        public Step step;
        public Mode mode;
        public String guildId;
        public String channelId;
        public String threadId;
        public String boardId;
        public String focus;
        public String facilitatorId;
        public String sourceVersionId;
        public long createdAt;
        public long stepStartedAt;
        public Map<String, Participant> participants = new LinkedHashMap<>();
        public Map<String, String> modeVotes = new LinkedHashMap<>();
        public Map<String, List<String>> hotspotVotes = new LinkedHashMap<>();
        public Map<String, Long> stickyFirstSeen = new LinkedHashMap<>();
        public long lastSlowdownProposalAt;
        public List<Decision> decisions = new ArrayList<>();
        public List<OpenItem> openItems = new ArrayList<>();
        public List<Proposal> proposals = new ArrayList<>();
        public List<Group> groups = new ArrayList<>();
        public List<BoundedContext> contexts = new ArrayList<>();
        public List<AggregateCanvas> canvases = new ArrayList<>();
        public List<FlowChart> flows = new ArrayList<>();
        /** /storming uml roles:N — how many people the facilitator says take part in the process; null: lanes as written on the board. */
        public Integer flowRoles;
        /** The roles the facilitator wrote ([填參与角色] or /storming uml roles:HR、候選人); the LLM puts every step a person does in one of them. */
        public List<String> flowRoleNames;
        /** Questions found during voting, carried to the next session instead of being asked now. */
        public List<String> deferredQuestions = new ArrayList<>();
        public List<String> versionIds = new ArrayList<>();
        /** The /storming timeline arrange plan (TimelinePlan JSON) last applied to the board; saved with the locked version. */
        public String timeline;
        /** Phase titles and the lines between phases the bot put on the board with that timeline (Miro item ids). */
        public List<String> timelineLabels = new ArrayList<>();
        /**
         * Process Modelling from a Big Picture version: the segments offered to pick from (TimelinePlan JSON,
         * the version's own timeline or one made at the start), the segment picked (1-based, 0 = none yet) and
         * the frame the bot made for it. While workFrameId is set the bot reads only the stickies in that frame.
         */
        public String sourcePlan;
        public int pickedSegment;
        public String workFrameId;
        /** Process Modelling: the range of the process this session zooms into (框定範圍); null before it is drafted. */
        public Scope scope;
        /** Undo stack, newest last. /storming undo reverts the newest record. */
        public List<UndoRecord> undo = new ArrayList<>();

        public boolean isFacilitator(String discordId) {
            Participant p = participants.get(discordId);
            return discordId != null && (discordId.equals(facilitatorId) || (p != null && p.role == Role.FACILITATOR));
        }

        public Role roleOf(String discordId) {
            if (isFacilitator(discordId)) return Role.FACILITATOR;
            Participant p = participants.get(discordId);
            return p == null ? null : p.role;
        }
    }

    /**
     * The range of a Process Modelling session: where the process starts and ends, and what is in and out. The AI
     * drafts it from the 主軸; people suggest changes; the facilitator confirms it.
     */
    public static class Scope {
        public String focus;
        public String start;
        public String end;
        public List<String> includes = new ArrayList<>();
        public List<String> excludes = new ArrayList<>();
        public String status = "PROPOSED"; // PROPOSED, CONFIRMED
        public String confirmedBy;

        /** One line for the AI and the step messages: 主軸（從「起點」到「終點」；不談：…）. */
        public String line() {
            return focus + "（從「" + start + "」到「" + end + "」"
                    + (excludes.isEmpty() ? "" : "；不談：" + String.join("、", excludes)) + "）";
        }

        public boolean confirmed() {
            return "CONFIRMED".equals(status);
        }
    }

    /**
     * One undoable action: the session state before it, plus the reverse of every Miro change it made.
     * Undo restores the board first (newest change first), then the session.
     */
    public static class UndoRecord {
        public String id;
        public String label;
        public String by;
        public long at;
        public String sessionBefore;
        public List<MiroUndoOp> miroOps = new ArrayList<>();
        public List<String> versionsCreated = new ArrayList<>();
        public boolean threadLocked;
    }

    /**
     * Reverse of one Miro change.
     * RESTORE: re-create a deleted sticky from snapshot; REPLACE: delete stickyId and re-create snapshot
     * (used when a sticky was moved into another frame); SET_COLOR: put color back;
     * SET_POSITION: put x/y back; DELETE: remove a sticky the action created.
     */
    public static class MiroUndoOp {
        public String type;
        public String stickyId;
        public String snapshot;
        public String color;
        public Double x;
        public Double y;
    }

    /** A locked snapshot, the starting point of the next session. */
    public static class Version {
        public String id;            // e.g. "招募 Big Picture v1"
        public String sessionId;
        public String sessionName;
        public Stage stage;
        public int number;
        public String focus;
        public long lockedAt;
        public List<Sticky> stickies = new ArrayList<>();
        public List<Link> links = new ArrayList<>();
        public List<Decision> decisions = new ArrayList<>();
        public List<OpenItem> openItems = new ArrayList<>();
        public List<Group> groups = new ArrayList<>();
        public List<BoundedContext> contexts = new ArrayList<>();
        public List<AggregateCanvas> canvases = new ArrayList<>();
        public List<FlowChart> flows = new ArrayList<>();
        public List<String> deferredQuestions = new ArrayList<>();
        public String summary;
        /** The applied /storming timeline arrange plan (TimelinePlan JSON), null when the session never applied one. */
        public String timeline;
        /** Hot Spot sticky id to the number of votes it got. Empty in versions locked before votes were kept. */
        public Map<String, Integer> votes = new LinkedHashMap<>();
    }
}

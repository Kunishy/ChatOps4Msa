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

    /** Steps of each stage, advanced only by the facilitator with /storm next. */
    public enum Step {
        // Big Picture
        BP_SETUP(Stage.BIG_PICTURE, "開場"),
        BP_BRAINSTORM(Stage.BIG_PICTURE, "各自發想"),
        BP_GAPS(Stage.BIG_PICTURE, "找缺口"),
        BP_CLEANUP(Stage.BIG_PICTURE, "整理重複與雜訊"),
        BP_TIMELINE(Stage.BIG_PICTURE, "排時間軸"),
        BP_PEOPLE(Stage.BIG_PICTURE, "人員與外部系統"),
        BP_HOTSPOTS(Stage.BIG_PICTURE, "Hot Spot 與關鍵事件"),
        BP_VOTING(Stage.BIG_PICTURE, "投票"),
        // Process Modeling
        PM_SETUP(Stage.PROCESS, "框定範圍"),
        PM_EVENTS(Stage.PROCESS, "收集事件"),
        PM_TRIGGERS(Stage.PROCESS, "補觸發元素"),
        PM_EXCEPTIONS(Stage.PROCESS, "例外與 Hot Spot"),
        PM_CONFIRM(Stage.PROCESS, "確認事件牆"),
        // Software Design
        SD_REVIEW(Stage.DESIGN, "回顧事件牆"),
        SD_AGGREGATES(Stage.DESIGN, "Aggregate 候選"),
        SD_RULES(Stage.DESIGN, "檢查兩條規則"),
        SD_CONTEXTS(Stage.DESIGN, "劃邊界"),
        SD_EXPORT(Stage.DESIGN, "匯出開發工作"),
        CLOSED(null, "已結束");

        public final Stage stage;
        public final String label;

        Step(Stage stage, String label) {
            this.stage = stage;
            this.label = label;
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
    }

    /** An Aggregate candidate (P3). */
    public static class Group {
        public String id;
        public String name;
        public List<String> stickyIds = new ArrayList<>();
        public String reason;
        public String status = "PROPOSED"; // PROPOSED, ACCEPTED, MODIFIED, REJECTED
    }

    public static class BoundedContext {
        public String name;
        public List<String> groupNames = new ArrayList<>();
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
        /** Questions found during voting, carried to the next session instead of being asked now. */
        public List<String> deferredQuestions = new ArrayList<>();
        public List<String> versionIds = new ArrayList<>();
        /** The /timeline plan (TimelinePlan JSON) last applied to the board; saved with the locked version. */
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
        /** Undo stack, newest last. /storm undo reverts the newest record. */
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
        public List<String> deferredQuestions = new ArrayList<>();
        public String summary;
        /** The applied /timeline plan (TimelinePlan JSON), null when the session never applied one. */
        public String timeline;
        /** Hot Spot sticky id to the number of votes it got. Empty in versions locked before votes were kept. */
        public Map<String, Integer> votes = new LinkedHashMap<>();
    }
}

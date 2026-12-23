package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SessionLocks;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.TimelinePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * From Big Picture to Process Modelling: a Process Modelling session started from a Big Picture version picks one
 * segment of its timeline, which sets the 主軸, and the facilitator may copy that segment's stickies into a new
 * frame (the wall this session works on). The pure parts (segments, layout, texts) are in {@link StormBridge}.
 */
public class SegmentPicker {

    private static final String ALREADY_MOVED = "已經搬過一段了；要換一段的話，先用 /storming undo 收回。";

    private final StormKit kit;
    private final StormLlm llm;
    private final MiroEditor editor;
    /** The segments may be made in the background: they are stored like every other action of the session. */
    private final SessionLocks locks;

    public SegmentPicker(StormKit kit, StormLlm llm, MiroEditor editor, SessionLocks locks) {
        this.kit = kit;
        this.llm = llm;
        this.editor = editor;
        this.locks = locks;
    }

    public void buttons(ButtonTable t) {
        t.on("bf", this::onButton, (s, b) -> "move".equals(b.arg(0)) ? "把第 " + b.arg(1) + " 段搬到白板" : "先不搬")
                .form("write", (s, actor, b) -> s.isFacilitator(actor)
                                ? Form.line("這場的主軸", "一句話寫這場要拉近的範圍", null) : Form.refused(ScopeCard.FACILITATOR_WRITES),
                        this::onFocus, "自己寫主軸");
    }

    /** Offers the segments of the Big Picture version; without its own timeline, the LLM splits it first. */
    public void offer(Session s, Version v) {
        if (StormBridge.llmEvents(v).isEmpty()) {
            kit.msg.post(s, "上一場「" + v.id + "」沒有事件，沒有可以拉近的段落。");
            return;
        }
        if (v.timeline != null) {
            storeSegments(s.id, v, v.timeline, true);
            return;
        }
        kit.msg.post(s, "上一場沒有套用 /storming timeline arrange，我先把它分段，大約需要半分鐘。");
        CompletableFuture.runAsync(() -> {
            String json = null;
            try {
                List<Sticky> events = StormBridge.llmEvents(v), others = StormBridge.llmOthers(v);
                TimelinePlan plan = llm.planTimeline(s, v.focus, events, others);
                List<Sticky> seen = new ArrayList<>(events);
                seen.addAll(others);
                if (plan != null) json = TimelinePlan.withSeen(plan.toJson(), seen);
            } catch (Exception e) {
                System.out.println("[Storm] segmenting " + v.id + " failed: " + e.getClass().getSimpleName());
            }
            storeSegments(s.id, v, json, false);
        });
    }

    private void storeSegments(String sessionId, Version v, String planJson, boolean fromStoredTimeline) {
        locks.run(sessionId, () -> kit.store.byId(sessionId).ifPresent(s -> postSegments(s, v, planJson, fromStoredTimeline)));
    }

    private void postSegments(Session s, Version v, String planJson, boolean fromStoredTimeline) {
        List<StormBridge.Segment> segs = planJson == null ? List.of() : StormBridge.segments(v, planJson, votesOf(v));
        Button write = Button.secondary(StormIds.button(s, "bf", "write"), "自己寫主軸");
        if (segs.isEmpty()) {
            kit.msg.post(s, "這次沒有分出段落（LLM 沒有回傳可用的結果），主軸可以直接自己寫。", List.of(write));
            return;
        }
        s.sourcePlan = planJson;
        kit.store.save(s);
        boolean hasVotes = !votesOf(v).isEmpty();
        StormTemplate t = StormTemplate.of(s);
        String kept = focusReplaceable(s, v, segs) ? null : s.focus, demoBoard = t.readsBoard ? null : t.label;
        String text = StormBridge.pickerText(v.id, segs, fromStoredTimeline, hasVotes, kept, demoBoard);
        if (!StormBridge.pickable(kept, demoBoard)) {
            kit.msg.post(s, text);
            return;
        }
        StringSelectMenu.Builder b = StringSelectMenu.create(StormIds.menu(StormIds.SEGMENT_MENU, s)).setPlaceholder("選一段");
        for (StormBridge.Segment g : segs.subList(0, Math.min(25, segs.size())))
            b.addOption(StormKit.truncate(g.number() + ". " + g.name(), 100), String.valueOf(g.number()),
                    StormKit.truncate(StormBridge.counts(g, hasVotes), 100));
        kit.msg.postMenu(s, text, b.build(), List.of(write));
    }

    /** The facilitator picked a segment in the menu: set the 主軸 and show what would be brought over. */
    public ButtonResult pick(Session s, String actor, int number) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人選這場要拉近哪一段。");
        if (s.workFrameId != null) return ButtonResult.reply(ALREADY_MOVED);
        Version v = kit.store.version(s.sourceVersionId).orElse(null);
        StormBridge.Segment g = segment(s, number).orElse(null);
        if (v == null || g == null) return ButtonResult.reply("找不到上一場的這一段。");
        String focusNote;
        if (focusReplaceable(s, v, StormBridge.segments(v, s.sourcePlan, votesOf(v)))) {
            s.focus = g.focusLine();
            focusNote = "主軸改成：" + s.focus;
        } else focusNote = "主軸維持你寫的：" + s.focus;
        s.pickedSegment = number;
        kit.decide(s, "PICK_SEGMENT", List.of(), g.number() + ". " + g.name(), null, actor);
        boolean demoOnly = !StormTemplate.of(s).readsBoard;
        String text = StormBridge.previewText(g, focusNote, demoOnly);
        if (demoOnly) kit.msg.post(s, text);
        else kit.msg.post(s, text, List.of(
                Button.primary(StormIds.button(s, "bf", "move", String.valueOf(number)), "搬到白板"),
                Button.secondary(StormIds.button(s, "bf", "skip", String.valueOf(number)), "先不搬")));
        kit.store.save(s);
        // the menu stays: another segment can still be picked
        return ButtonResult.answered("主持人選第 " + number + " 段「" + g.name() + "」");
    }

    /** st:{session}:bf:move|skip:{segment}. */
    private ButtonResult onButton(Session s, String actor, String actorName, Press b) {
        if ("move".equals(b.arg(0))) return move(s, actor, b.intArg(1, 0));
        if ("skip".equals(b.arg(0))) {
            if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要搬。");
            return ButtonResult.done("主持人決定先不搬（之後還可以從上面的選單重選）");
        }
        return ButtonResult.reply("這個按鈕已失效。");
    }

    /** [自己寫主軸]. The segment menu stays: a segment can still be picked to bring its stickies over. */
    private ButtonResult onFocus(Session s, String actor, String actorName, Press b, String text) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply(ScopeCard.FACILITATOR_WRITES);
        String focus = text.replaceAll("\\s+", " ");
        if (focus.isEmpty()) return ButtonResult.reply("主軸是空的，沒有改。");
        s.focus = focus;
        kit.decide(s, "FOCUS", List.of(), focus, null, actor);
        kit.msg.post(s, "主軸改成：" + focus + "（<@" + actor + "> 寫的）");
        kit.store.save(s);
        return ButtonResult.answered(actorName + " 自己寫了主軸");
    }

    /** Makes the frame and copies the segment's stickies into it; all of it is one undoable action. */
    private ButtonResult move(Session s, String actor, int number) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要搬。");
        if (s.workFrameId != null) return ButtonResult.reply(ALREADY_MOVED);
        if (s.pickedSegment != number) return ButtonResult.reply("這不是目前選的那一段，請從選單重新選。");
        StormBridge.Segment g = segment(s, number).orElse(null);
        if (g == null) return ButtonResult.reply("找不到上一場的這一段。");
        String token = kit.token(s);
        if (token == null) return ButtonResult.reply("主持人還沒有連線 Miro，請先跑 /miro_connect。");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return ButtonResult.reply("讀不到白板，沒有搬。");

        StormBridge.Layout layout = StormBridge.layout(g);
        double[] center = StormBridge.frameCenter(layout, snap.frames().values(), snap.stickies());
        String frameId;
        try {
            frameId = editor.createFrame(token, s.boardId, layout.title(), center[0], center[1], layout.width(), layout.height());
        } catch (MiroClient.MiroApiException e) {
            return ButtonResult.reply("白板框建不起來（" + e.toUserMessage() + "），沒有搬任何便利貼。");
        }
        if (frameId == null) return ButtonResult.reply("白板框建不起來，沒有搬任何便利貼。");
        List<String> made = new ArrayList<>(), failed = new ArrayList<>();
        for (StormBridge.Placement pl : layout.placements()) {
            Sticky src = pl.source();
            String id = MiroEditor.tried(() -> editor.createInFrame(token, s.boardId, frameId, src.text, src.color, pl.x(), pl.y(),
                    src.width > 0 ? src.width : StormBridge.DEFAULT_SIZE));
            if (id == null) failed.add(src.text);
            else made.add(id);
        }
        s.workFrameId = frameId;
        kit.decide(s, "BRING_SEGMENT", made, g.number() + ". " + g.name() + "：" + made.size() + " 張", null, actor);
        kit.msg.post(s, "已搬好：白板框「" + layout.title() + "」，" + made.size() + " 張"
                + (failed.isEmpty() ? "" : "；有 " + failed.size() + " 張沒建成功：" + String.join("、", failed))
                + "。\n這場之後我只讀這個白板框裡的便利貼。要收回可以用 /storming undo。"
                + "\n補上指令、人員和 Policy 之後，到「流程圖」那一步我會把這面牆整理成流程圖；想先看骨架可以隨時用 /storming uml。");
        kit.store.save(s);
        return ButtonResult.done("主持人搬到白板了");
    }

    /** The 主軸 is not the facilitator's own: empty, copied from the version, or set by picking a segment. */
    private static boolean focusReplaceable(Session s, Version v, List<StormBridge.Segment> segs) {
        if (s.focus == null || s.focus.isBlank() || s.focus.equals(v.focus)) return true;
        return segs.stream().anyMatch(g -> g.focusLine().equals(s.focus));
    }

    /** Votes kept with the version; for versions locked before that, the votes still in the old session. */
    private Map<String, Integer> votesOf(Version v) {
        if (v.votes != null && !v.votes.isEmpty()) return v.votes;
        if (v.sessionId == null) return Map.of();
        return kit.store.byId(v.sessionId).map(StormKit::voteCounts).orElse(Map.of());
    }

    private Optional<StormBridge.Segment> segment(Session s, int number) {
        Version v = kit.store.version(s.sourceVersionId).orElse(null);
        if (v == null || s.sourcePlan == null) return Optional.empty();
        return StormBridge.segments(v, s.sourcePlan, votesOf(v)).stream().filter(g -> g.number() == number).findFirst();
    }
}

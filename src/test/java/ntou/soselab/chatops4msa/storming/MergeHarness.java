package ntou.soselab.chatops4msa.storming;

import net.dv8tion.jda.api.interactions.components.buttons.Button;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StepGuide;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 整理並排時間軸, the Big Picture step that took over 整理重複與雜訊: the cleanup questions come first, the timeline
 * is cut once they are answered or when the facilitator presses [開始排時間軸], and only once. The LLM is a fake.
 */
public class MergeHarness {


    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    /** Fixed labels for the classifier; the timeline is one phase in board order, and the cuts are counted. */
    static class FakeLlm extends StormLlm {
        final Map<String, List<String>> labels;
        int timelineCalls = 0;

        FakeLlm(StandardEnvironment env, StormStore store, Map<String, List<String>> labels) {
            super(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
            this.labels = labels;
        }

        @Override
        public List<Label> classifyStickies(Session session, List<Sticky> stickies) {
            List<Label> out = new ArrayList<>();
            for (Sticky st : stickies)
                if (labels.containsKey(st.id)) out.add(new Label(st.id, labels.get(st.id), 0.9, "測試用"));
            return out;
        }

        @Override
        public TimelinePlan planTimeline(Session session, List<Sticky> eventsByX, List<Sticky> others) {
            timelineCalls++;
            return new TimelinePlan(List.of(new TimelinePlan.Phase("全部", eventsByX.stream().map(e -> List.of(e.id)).toList())),
                    List.of(), Map.of(), List.of(), List.of(), List.of());
        }
    }

    /** Records posts with rows too (the timeline proposal), as text plus its buttons. */
    static class Messenger extends JoinHarness.Messenger {
        @Override
        public void postRows(Session s, String text, List<net.dv8tion.jda.api.interactions.components.ActionRow> rows) {
            List<Button> bs = new ArrayList<>();
            for (var row : rows) for (var c : row.getComponents()) if (c instanceof Button b) bs.add(b);
            posts.add(text);
            buttons.add(bs);
        }
    }

    static StormStore store;
    static Messenger msg;
    static FakeLlm llm;
    static StormingService storm;

    /** A Big Picture session with one participant, mode decided, standing at 找缺口. */
    static Session atGaps(String thread) {
        Session s = storm.start("g", "c", thread, "fac", "主持人", "招募 Big Picture " + thread, "board-1", "招募：從開缺到報到",
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        storm.join(s, "p1", "小明", null, null);
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "modeend"));
        s = store.byId(s.id).get();
        s.step = Step.BP_GAPS;
        store.save(s);
        msg.posts.clear();
        msg.buttons.clear();
        return s;
    }

    static List<Proposal> openCleanup(Session s) {
        return store.byId(s.id).get().proposals.stream()
                .filter(p -> !p.resolved && ("MERGE".equals(p.kind) || "LABEL".equals(p.kind)) && p.batch > 0).toList();
    }

    static boolean posted(String part) {
        return msg.posts.stream().anyMatch(p -> p.contains(part));
    }

    static long countPosts(String part) {
        return msg.posts.stream().filter(p -> p.contains(part)).count();
    }

    static String startButtonId() {
        for (List<Button> row : msg.buttons)
            for (Button b : row) if ("開始排時間軸".equals(b.getLabel())) return b.getId();
        return null;
    }

    static ButtonResult press(Session s, String who, String name, String... rest) {
        return storm.onButton(s, who, name, Bench.press(s, rest));
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("merge");
        StandardEnvironment env = Bench.env(dataDir);

        store = new StormStore(env);
        TimelineFlowHarness.Miro miro = new TimelineFlowHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        msg = new Messenger();
        Map<String, List<String>> labels = new HashMap<>();
        labels.put("e2", List.of("unclear"));
        labels.put("e5", List.of("out_of_scope"));
        llm = new FakeLlm(env, store, labels);
        storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        miro.addFrame("F0", "Big Picture 牆", 2000, 500, 4000, 1000);
        String[] texts = {"職缺已開立", "處理一下", "履歷已投遞", "面試已安排", "員工旅遊已報名", "錄取通知已寄出"};
        for (int i = 0; i < texts.length; i++) {
            Sticky st = new Sticky();
            st.id = "e" + (i + 1);
            st.text = texts[i];
            st.color = "orange";
            st.x = 200 + i * 300;
            st.y = 400;
            st.width = 200;
            st.height = 228;
            st.parentFrameId = "F0";
            miro.addSticky(st);
        }

        System.out.println("=== 1. the steps ===");
        List<Step> bp = Step.stepsOf(Stage.BIG_PICTURE);
        System.out.println("  " + bp.stream().map(x -> x.label).toList());
        check(bp.size() == 7 && bp.get(3) == Step.BP_TIMELINE && "整理並排時間軸".equals(Step.BP_TIMELINE.label),
                "Big Picture has 7 steps, the 4th is 整理並排時間軸");
        check(Step.fromName("BP_CLEANUP") == Step.BP_TIMELINE && Step.fromName("BP_GAPS") == Step.BP_GAPS,
                "the old step name reads as the merged step");
        check(Step.BP_GAPS.next() == Step.BP_TIMELINE && Step.BP_TIMELINE.next() == Step.BP_PEOPLE, "找缺口 → 整理並排時間軸 → 人員與外部系統");
        String intro = StepGuide.intro(Step.BP_TIMELINE, true);
        System.out.println("  " + intro.replace("\n", "\n  "));
        check(intro.contains("第 4／7 步") && intro.contains("回答整理便利貼的問題") && intro.contains("［開始排時間軸］")
                && intro.contains("/storming timeline arrange"), "the intro tells both halves and the button");

        System.out.println("=== 2. a session saved in the old step still loads ===");
        Session old = atGaps("t-old");
        String json = store.mapper().writeValueAsString(store.byId(old.id).get()).replace("\"BP_GAPS\"", "\"BP_CLEANUP\"");
        Session read = store.mapper().readValue(json, Session.class);
        check(read.step == Step.BP_TIMELINE, "\"step\": \"BP_CLEANUP\" is read as 整理並排時間軸");
        ButtonResult oldNext = press(old, "fac", "主持人", "next", "BP_CLEANUP");
        System.out.println("  old [下一步：整理重複與雜訊] → " + oldNext.append() + " / " + oldNext.ephemeral());
        check("✅ 主持人進入「整理並排時間軸」".equals(oldNext.append()) && store.byId(old.id).get().step == Step.BP_TIMELINE,
                "an old [下一步：整理重複與雜訊] button at 找缺口 enters the merged step");

        System.out.println("=== 3. questions first; the last answer starts the timeline ===");
        Session s = atGaps("t-auto");
        int calls0 = llm.timelineCalls;
        System.out.println("  next → " + Bench.next(storm, s, "fac"));
        msg.posts.forEach(p -> System.out.println("  | " + p.replace("\n", " / ")));
        List<Proposal> asked = openCleanup(s);
        check(asked.size() >= 2, "the cleanup questions are asked (" + asked.size() + ")");
        check(posted("問題都答完我就排時間軸") && startButtonId() != null, "the bot says it waits, with [開始排時間軸]");
        check(llm.timelineCalls == calls0 && !posted("切段、排順序中"), "no timeline yet");
        check(SpeechGate.allow(store.byId(s.id).get(), SpeechGate.Kind.NOISE_QUESTION), "cleanup questions may be asked in this step");
        for (int i = 0; i < asked.size(); i++) {
            ButtonResult r = press(s, "p1", "小明", "p", asked.get(i).id, "keep");
            boolean last = i == asked.size() - 1;
            if (!last) check(llm.timelineCalls == calls0, "answer " + (i + 1) + ": still waiting (" + r.append() + ")");
            else check(llm.timelineCalls == calls0 + 1 && posted("切段、排順序中"),
                    "the last answer starts the timeline (" + r.append() + ")");
        }
        check(store.byId(s.id).get().proposals.stream().anyMatch(p -> "TIMELINE".equals(p.kind) && !p.resolved), "a timeline proposal is open");
        ButtonResult late = press(s, "fac", "主持人", "tlgo");
        System.out.println("  [開始排時間軸] afterwards → " + late.ephemeral());
        check(late.ephemeral() != null && late.ephemeral().contains("已經開始排了") && llm.timelineCalls == calls0 + 1,
                "pressing [開始排時間軸] afterwards does not cut again");

        System.out.println("=== 4. the facilitator starts early ===");
        Session f = atGaps("t-early");
        int calls1 = llm.timelineCalls;
        Bench.next(storm, f, "fac");
        ButtonResult notFac = press(f, "p1", "小明", "tlgo");
        check(notFac.ephemeral() != null && notFac.ephemeral().contains("主持人") && llm.timelineCalls == calls1,
                "a participant cannot start it: " + notFac.ephemeral());
        ButtonResult go = press(f, "fac", "主持人", "tlgo");
        check("✅ 主持人開始排時間軸".equals(go.append()) && llm.timelineCalls == calls1 + 1, "the facilitator starts it: " + go.append());
        for (Proposal p : openCleanup(f)) press(f, "p1", "小明", "p", p.id, "keep");
        check(llm.timelineCalls == calls1 + 1, "answering the rest later does not cut again");
        String hist = storm.history(f);
        check(hist.contains("開始排時間軸"), "history names the press");

        System.out.println("=== 5. /storming timeline arrange while waiting ===");
        Session g = atGaps("t-arrange");
        int calls2 = llm.timelineCalls;
        Bench.next(storm, g, "fac");
        String arr = storm.timelineArrange(g, "p1");
        check(arr.startsWith("已提出") && llm.timelineCalls == calls2 + 1, "arrange cuts it: " + arr);
        for (Proposal p : openCleanup(g)) press(g, "p1", "小明", "p", p.id, "keep");
        check(llm.timelineCalls == calls2 + 1, "the cleanup answers afterwards do not cut a second time");

        System.out.println("=== 6. nothing to ask: the timeline is cut right away ===");
        labels.clear();
        Session h = atGaps("t-clean");
        int calls3 = llm.timelineCalls;
        Bench.next(storm, h, "fac");
        msg.posts.forEach(p -> System.out.println("  | " + p.replace("\n", " / ")));
        check(posted("沒有發現需要整理的便利貼。") && posted("切段、排順序中") && llm.timelineCalls == calls3 + 1 && startButtonId() == null,
                "no questions → no wait, no button, timeline proposed");

        System.out.println("=== 7. the button after the step ===");
        Session k = atGaps("t-after");
        labels.put("e2", List.of("unclear"));
        Bench.next(storm, k, "fac");
        String id = startButtonId();
        check(id != null, "waiting again");
        Session live = store.byId(k.id).get();
        live.step = Step.BP_PEOPLE;
        store.save(live);
        ButtonResult after = press(k, "fac", "主持人", "tlgo");
        check(after.ephemeral() != null && after.ephemeral().contains("已經過期") && after.clearButtons(), "in a later step it has expired: " + after.ephemeral());
        check(countPosts("切段、排順序中") == 0, "and cuts nothing");

        System.out.println("=== 8. moving on without the timeline leaves nothing open for close ===");
        Session c = atGaps("t-skip");
        Bench.next(storm, c, "fac");
        Bench.next(storm, c, "fac");
        Session cl = store.byId(c.id).get();
        check(cl.step == Step.BP_PEOPLE && cl.proposals.stream().noneMatch(p -> "TIMELINE_WAIT".equals(p.kind) && !p.resolved),
                "[下一步] past the wait drops it");
        cl.proposals.stream().filter(p -> !p.resolved && ("LABEL".equals(p.kind) || "MERGE".equals(p.kind))).forEach(p -> p.resolved = true);
        store.save(cl);
        Session w = atGaps("t-close");
        Bench.next(storm, w, "fac");
        Session wl = store.byId(w.id).get();
        wl.proposals.stream().filter(p -> !p.resolved && ("LABEL".equals(p.kind) || "MERGE".equals(p.kind))).forEach(p -> p.resolved = true);
        store.save(wl);
        String closed = storm.close(store.byId(w.id).get(), "fac");
        System.out.println("  close while waiting → " + closed.replace("\n", " / "));
        check(!closed.contains("未處理") && !closed.contains("沒有回答"), "the wait marker is not an unanswered question at close");
    }
}

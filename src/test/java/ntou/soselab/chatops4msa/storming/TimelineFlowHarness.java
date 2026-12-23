package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormBridge;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.ItemComponent;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.SelectOption;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONObject;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * The real StormingService with Discord and Miro faked: entering 排時間軸 proposes the cut, a participant answers a
 * question, the facilitator drops a cut and cuts a phase again, applies (titles and lines on the board), undoes,
 * re-arranges (old titles replaced), undoes that, and the Hot Spot step names the pivotal events.
 * usage: TimelineFlowHarness snapshot.json application.properties dataDir
 */
public class TimelineFlowHarness {
    static final ObjectMapper OM = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    static class Messenger extends FlowHarness.FakeMessenger {
        @Override
        public void postRows(Session s, String text, List<ActionRow> rows) {
            StringBuilder sb = new StringBuilder();
            for (ActionRow row : rows) {
                for (ItemComponent c : row.getComponents()) {
                    if (c instanceof StringSelectMenu menu) {
                        sb.append("menu ").append(menu.getId()).append(" \"").append(menu.getPlaceholder()).append("\": ");
                        for (SelectOption o : menu.getOptions()) sb.append("{").append(o.getValue()).append(" ").append(o.getLabel())
                                .append(o.getDescription() == null ? "" : " / " + o.getDescription()).append("} ");
                    } else if (c instanceof Button b) sb.append("［").append(b.getLabel()).append("］(").append(b.getId()).append(") ");
                }
                sb.append("\n                 ");
            }
            String shown = text.length() > 700 ? text.substring(0, 700) + " …(" + text.length() + " chars)" : text;
            out("rows", shown, sb.toString().trim());
        }
    }

    static class Miro extends FlowHarness.FakeMiro {
        int moves = 0;

        @Override
        public void updateStickyPosition(String token, String boardId, String itemId, double x, double y) {
            JSONObject o = items.get(itemId);
            if (o == null) throw new MiroApiException(404);
            o.put("position", new JSONObject().put("x", x).put("y", y));
            moves++;
        }

        @Override
        public void updateFrame(String token, String boardId, String frameId, double x, double y, double w, double h) {
            items.get(frameId).put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", w).put("height", h));
            calls.add("updateFrame " + frameId + " " + Math.round(w) + "×" + Math.round(h));
        }

        @Override
        public String createText(String token, String boardId, String frameId, String content, double x, double y, double width, int fontSize) {
            String id = "T" + next++;
            items.put(id, new JSONObject().put("id", id).put("type", "text").put("data", new JSONObject().put("content", content))
                    .put("style", new JSONObject().put("fontSize", String.valueOf(fontSize)))
                    .put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", width))
                    .put("parent", new JSONObject().put("id", frameId)));
            calls.add("createText " + id + " (" + Math.round(x) + "," + Math.round(y) + ") w=" + Math.round(width) + " " + content);
            return id;
        }

        @Override
        public String createRectangle(String token, String boardId, String frameId, String fill, double x, double y, double w, double h) {
            String id = "R" + next++;
            items.put(id, new JSONObject().put("id", id).put("type", "shape").put("data", new JSONObject().put("shape", "rectangle"))
                    .put("style", new JSONObject().put("fillColor", fill))
                    .put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", w).put("height", h))
                    .put("parent", new JSONObject().put("id", frameId)));
            calls.add("createRectangle " + id + " (" + Math.round(x) + "," + Math.round(y) + ") " + Math.round(w) + "×" + Math.round(h));
            return id;
        }

        @Override
        public String createShape(String token, String boardId, String frameId, String shape, String fill, String border,
                                  double x, double y, double w, double h) {
            String id = "R" + next++;
            items.put(id, new JSONObject().put("id", id).put("type", "shape").put("data", new JSONObject().put("shape", shape))
                    .put("style", new JSONObject().put("fillColor", fill).put("borderColor", border))
                    .put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", w).put("height", h))
                    .put("parent", new JSONObject().put("id", frameId)));
            calls.add("createShape " + id + " " + shape + " (" + Math.round(x) + "," + Math.round(y) + ") " + Math.round(w) + "×" + Math.round(h));
            return id;
        }

        @Override
        public JSONObject getItem(String token, String boardId, String itemId) {
            JSONObject o = items.get(itemId);
            if (o == null) throw new MiroApiException(404);
            return new JSONObject(o.toString());
        }

        long count(String type) {
            return items.values().stream().filter(o -> o.getString("type").equals(type)).count();
        }
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("timeline");
        String snapshot = Bench.board("bp-wall.json");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        Miro miro = new Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        Messenger msg = new Messenger();
        StormLlm llm = new StormLlm(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store),
                new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        JsonNode root = OM.readTree(new File(snapshot));
        List<Sticky> board = OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        for (Sticky s : board) {
            s.text = BoardReader.stripHtml(s.text);
            if (s.height == 0) s.height = 183;
        }
        String frameId = board.get(0).parentFrameId;
        miro.addFrame(frameId, "Big Picture 牆", 3300, 950, 6600, 1900);
        board.forEach(miro::addSticky);
        Map<String, double[]> original = positions(miro);

        System.out.println("=== 1. Big Picture session, moved to 排時間軸 ===");
        Session s = storm.start("g", "c", "t-bp", "fac", "主持人", "招募 Big Picture", "board-1", "招募：從提出用人需求到新人報到",
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        System.out.println(storm.join(s, "p1", "小明", null, null));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        s = store.byId(s.id).get();
        s.step = Step.BP_GAPS;
        store.save(s);
        long t0 = System.currentTimeMillis();
        System.out.println("next → " + Bench.next(storm, s, "fac") + " (" + (System.currentTimeMillis() - t0) + " ms)");
        if (open(store, s) == null) {
            // 整理並排時間軸 asks the cleanup questions first; the facilitator does not wait for them
            ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult go = storm.onButton(s, "fac", "主持人", Bench.press(s, "tlgo"));
            System.out.println("[開始排時間軸] → " + go.append() + " (" + (System.currentTimeMillis() - t0) + " ms)");
        }
        Proposal p1 = open(store, s);
        check(p1 != null, "entering 排時間軸 posts a proposal");
        check(miro.moves == 0 && miro.count("text") == 0, "nothing on the board moved yet");
        TimelinePlan plan1 = TimelinePlan.fromJson(p1.text);
        check(p1.text.contains("\"seen\""), "the proposal keeps the stickies it was made from");

        System.out.println("\n=== 2. questions ===");
        if (!plan1.questions().isEmpty()) {
            TimelinePlan.Question q = plan1.questions().get(0);
            System.out.println("stranger answers → " + storm.onButton(s, "nobody", "路人", Bench.press(s, "tl", p1.id, "q", "0", String.valueOf(q.alt()))).ephemeral());
            ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult r = storm.onButton(s, "p1", "小明", Bench.press(s, "tl", p1.id, "q", "0", String.valueOf(q.alt())));
            System.out.println("小明 answers → " + r.ephemeral() + " / append: " + r.append() + " / clear all: " + r.clearButtons());
            TimelinePlan after = TimelinePlan.fromJson(open(store, s).text);
            check(after.questions().get(0).answer() == q.alt(), "answer stored in the proposal");
            check(after.phases().get(q.alt()).has(q.id()), "event moved to the chosen phase");
            check(open(store, s).text.contains("\"seen\""), "seen kept after answering");
            System.out.println("phase " + (q.alt() + 1) + " now: " + after.phases().get(q.alt()).scope());
        } else System.out.println("(no questions)");

        System.out.println("\n=== 3. drop a cut, cut a phase again ===");
        System.out.println("小明 tries to merge → " + Bench.told(storm.timelineMenu(s, "p1", "小明", p1.id, "merge", 0)));
        int before = TimelinePlan.fromJson(open(store, s).text).phases().size();
        System.out.println("facilitator merges 1+2 → " + Bench.told(storm.timelineMenu(s, "fac", "主持人", p1.id, "merge", 0)));
        Proposal p2 = open(store, s);
        check(p2 != null && !p2.id.equals(p1.id), "a new proposal replaces the old one");
        TimelinePlan plan2 = TimelinePlan.fromJson(p2.text);
        check(plan2.phases().size() == before - 1, "one phase fewer after merge");
        check(plan2.questions().stream().noneMatch(q -> !q.answered() && plan1.questions().get(0).id().equals(q.id())) , "answered question not asked again");
        System.out.println("old proposal's merge again → " + Bench.told(storm.timelineMenu(s, "fac", "主持人", p1.id, "merge", 0)));
        System.out.println("old proposal's apply → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "tl", p1.id, "apply")).ephemeral());
        int k = 0;
        for (int i = 0; i < plan2.phases().size(); i++) if (plan2.phases().get(i).size() > plan2.phases().get(k).size()) k = i;
        t0 = System.currentTimeMillis();
        System.out.println("facilitator cuts phase " + (k + 1) + " again → " + Bench.told(storm.timelineMenu(s, "fac", "主持人", p2.id, "split", k)) + " (" + (System.currentTimeMillis() - t0) + " ms)");
        Proposal p3 = open(store, s);
        TimelinePlan plan3 = TimelinePlan.fromJson(p3.text);
        check(plan3.phases().size() > plan2.phases().size(), "more phases after cutting again (" + plan2.phases().size() + " → " + plan3.phases().size() + ")");
        System.out.println("history:\n" + storm.history(s));

        System.out.println("\n=== 4. apply ===");
        miro.calls.clear();
        ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult applied = storm.onButton(s, "fac", "主持人", Bench.press(s, "tl", p3.id, "apply"));
        System.out.println("append: " + applied.append() + " / clear: " + applied.clearButtons());
        miro.calls.stream().filter(c -> !c.startsWith("createText") || true).limit(3).forEach(c -> System.out.println("  miro " + c));
        miro.calls.stream().filter(c -> c.startsWith("createText")).limit(2).forEach(c -> System.out.println("  miro " + c));
        s = store.byId(s.id).get();
        check(s.timelineLabels.size() == plan3.phases().size() * 2 - 1, "titles + lines recorded (" + s.timelineLabels.size() + ")");
        check(miro.count("text") == plan3.phases().size() && miro.count("shape") == plan3.phases().size() - 1, "titles and lines on the board");
        check(s.timeline != null && TimelinePlan.fromJson(s.timeline).phases().size() == plan3.phases().size(), "applied plan kept for the version");
        insideFrame(miro, frameId);

        System.out.println("\n=== 5. undo the apply ===");
        System.out.println(storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        check(miro.count("text") == 0 && miro.count("shape") == 0, "titles and lines gone");
        check(s.timelineLabels.isEmpty(), "no labels recorded");
        check(samePositions(original, positions(miro)), "every sticky back where it was");
        check(Math.round(miro.items.get(frameId).getJSONObject("geometry").getDouble("width")) == 6600, "frame back to 6600 wide");

        System.out.println("\n=== 6. apply again, then /timeline arrange again and apply: the old titles are replaced ===");
        System.out.println(storm.onButton(s, "fac", "主持人", Bench.press(s, "tl", p3.id, "apply")).append());
        s = store.byId(s.id).get();
        List<String> firstLabels = new ArrayList<>(s.timelineLabels);
        t0 = System.currentTimeMillis();
        System.out.println("arrange → " + storm.timelineArrange(s, "p1") + " (" + (System.currentTimeMillis() - t0) + " ms)");
        Proposal p4 = open(store, s);
        System.out.println(storm.onButton(s, "fac", "主持人", Bench.press(s, "tl", p4.id, "apply")).append());
        s = store.byId(s.id).get();
        check(firstLabels.stream().noneMatch(miro.items::containsKey), "old titles and lines deleted");
        check(miro.count("text") + miro.count("shape") == s.timelineLabels.size(), "only the new set on the board (" + s.timelineLabels.size() + ")");
        System.out.println("undo → " + storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        check(miro.count("text") + miro.count("shape") == firstLabels.size(), "undo brings the earlier titles back (" + (miro.count("text") + miro.count("shape")) + ")");
        check(s.timelineLabels.size() == firstLabels.size() && s.timelineLabels.stream().allMatch(miro.items::containsKey), "session points at the re-created labels");

        System.out.println("\n=== 7. the Hot Spot step names the pivotal events ===");
        s.step = Step.BP_PEOPLE;
        store.save(s);
        System.out.println(Bench.next(storm, s, "fac"));

        System.out.println("\n=== 8. close: the version keeps the cut ===");
        // the cleanup questions of 整理並排時間軸 are still open: the facilitator accepts the risk to close
        storm.onButton(s, "fac", "主持人", Bench.press(s, "riskall"));
        System.out.println(storm.close(store.byId(s.id).get(), "fac"));
        Version v = store.version("招募 Big Picture v1").orElseThrow();
        TimelinePlan vp = TimelinePlan.fromJson(v.timeline);
        check(!vp.phases().get(0).from().isEmpty() && !vp.phases().get(0).outcome().isEmpty(), "version timeline has start, end and outcome");
        List<StormBridge.Segment> segs = StormBridge.segments(v, v.timeline, Map.of());
        System.out.println("Process Modelling would offer: ");
        segs.forEach(g -> System.out.println("  " + g.number() + ". " + g.focusLine()));
    }

    static Proposal open(StormStore store, Session s) {
        return store.byId(s.id).get().proposals.stream().filter(x -> "TIMELINE".equals(x.kind) && !x.resolved).reduce((x, y) -> y).orElse(null);
    }

    static Map<String, double[]> positions(Miro miro) {
        Map<String, double[]> out = new HashMap<>();
        for (JSONObject o : miro.items.values())
            if (o.getString("type").equals("sticky_note"))
                out.put(o.getString("id"), new double[]{o.getJSONObject("position").getDouble("x"), o.getJSONObject("position").getDouble("y")});
        return out;
    }

    static boolean samePositions(Map<String, double[]> a, Map<String, double[]> b) {
        for (Map.Entry<String, double[]> e : a.entrySet()) {
            double[] o = b.get(e.getKey());
            if (o == null || Math.abs(o[0] - e.getValue()[0]) > 0.5 || Math.abs(o[1] - e.getValue()[1]) > 0.5) return false;
        }
        return true;
    }

    static void insideFrame(Miro miro, String frameId) {
        JSONObject geo = miro.items.get(frameId).getJSONObject("geometry");
        double w = geo.getDouble("width"), h = geo.getDouble("height");
        int outside = 0;
        for (JSONObject o : miro.items.values()) {
            if (o.getString("type").equals("frame")) continue;
            double x = o.getJSONObject("position").getDouble("x"), y = o.getJSONObject("position").getDouble("y");
            double iw = o.getJSONObject("geometry").optDouble("width", 160), ih = o.getJSONObject("geometry").optDouble("height", 60);
            if (x - iw / 2 < 0 || x + iw / 2 > w || y - ih / 2 < 0 || y + ih / 2 > h) outside++;
        }
        System.out.println("frame " + Math.round(w) + "×" + Math.round(h) + ", items outside: " + outside);
        check(outside == 0, "everything inside the frame");
    }


    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }
}

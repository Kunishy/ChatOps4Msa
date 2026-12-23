package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.TimelineLayout;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormBridge;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.SelectOption;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONArray;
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
 * The real StormingService with Discord and Miro replaced by in-memory fakes that print what the bot would post
 * and change: start a Process Modelling session from a Big Picture version, pick, move, read, undo, write a 主軸.
 * usage: FlowHarness snapshot.json plan.json application.properties dataDir
 */
public class FlowHarness {
    static final ObjectMapper OM = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    // ------------------------------------------------------------------ fakes
    static class FakeMessenger extends StormMessenger {
        FakeMessenger() {
            super(null);
        }

        void out(String kind, String text, String extra) {
            System.out.println("  [thread " + kind + "] " + text.replace("\n", "\n                 ") + (extra.isEmpty() ? "" : "\n                 " + extra));
        }

        static String buttons(List<Button> bs) {
            StringBuilder sb = new StringBuilder();
            for (Button b : bs) sb.append("［").append(b.getLabel()).append("］(").append(b.getId()).append(") ");
            return sb.toString().trim();
        }

        @Override
        public void post(Session s, String text) {
            out("post", text, "");
        }

        @Override
        public void post(Session s, String text, List<Button> bs) {
            out("post", text, buttons(bs));
        }

        @Override
        public void postFiles(Session s, String text, List<FileUpload> files) {
            out("files", text, files.size() + " files");
        }

        @Override
        public void postDemo(Session s, String text, String fileName, byte[] image, StringSelectMenu menu) {
            out("demo", text.split("\n")[0] + " …", fileName + (image == null ? " (no image)" : ""));
        }

        @Override
        public void postMenu(Session s, String text, StringSelectMenu menu, List<Button> bs) {
            StringBuilder m = new StringBuilder("menu " + menu.getId() + " \"" + menu.getPlaceholder() + "\": ");
            for (SelectOption o : menu.getOptions()) m.append("{").append(o.getValue()).append(" ").append(o.getLabel()).append(" / ").append(o.getDescription()).append("} ");
            out("menu", text, m + "\n                 " + buttons(bs));
        }

        @Override
        public List<String> recentMessages(Session s, int limit) {
            return List.of();
        }

        @Override
        public void lock(Session s) {
            System.out.println("  [thread locked]");
        }

        @Override
        public void unlock(Session s) {
            System.out.println("  [thread unlocked]");
        }
    }

    /** One in-memory Miro board: frames and stickies in the REST API's JSON shape. */
    static class FakeMiro extends MiroClient {
        final Map<String, JSONObject> items = new LinkedHashMap<>();
        int next = 1;
        final List<String> calls = new ArrayList<>();

        void addFrame(String id, String title, double x, double y, double w, double h) {
            items.put(id, new JSONObject().put("id", id).put("type", "frame").put("data", new JSONObject().put("title", title))
                    .put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", w).put("height", h)));
        }

        void addSticky(Sticky s) {
            JSONObject o = new JSONObject().put("id", s.id).put("type", "sticky_note")
                    .put("data", new JSONObject().put("content", "<p>" + s.text + "</p>").put("shape", "square"))
                    .put("style", new JSONObject().put("fillColor", s.color))
                    .put("position", new JSONObject().put("x", s.x).put("y", s.y))
                    .put("geometry", new JSONObject().put("width", s.width).put("height", s.height));
            if (s.parentFrameId != null) o.put("parent", new JSONObject().put("id", s.parentFrameId));
            items.put(s.id, o);
        }

        @Override
        public List<JSONObject> listItems(String token, String boardId, String type) {
            List<JSONObject> out = new ArrayList<>();
            for (JSONObject o : items.values()) if (o.getString("type").equals(type)) out.add(o);
            return out;
        }

        @Override
        public List<JSONObject> listConnectors(String token, String boardId) {
            return List.of();
        }

        @Override
        public JSONArray listBoardMembers(String token, String boardId) {
            return new JSONArray();
        }

        @Override
        public String createFrame(String token, String boardId, String title, double x, double y, double w, double h) {
            String id = "F" + next++;
            addFrame(id, title, x, y, w, h);
            calls.add("createFrame " + id + " \"" + title + "\" center=(" + Math.round(x) + "," + Math.round(y) + ") " + Math.round(w) + "×" + Math.round(h));
            return id;
        }

        @Override
        public String createStickyInFrame(String token, String boardId, String frameId, String content, String color,
                                          double x, double y, double width) {
            if (content.contains("Excel")) throw new MiroApiException(429);   // one failure, to see the message
            String id = "N" + next++;
            items.put(id, new JSONObject().put("id", id).put("type", "sticky_note")
                    .put("data", new JSONObject().put("content", content).put("shape", "square"))
                    .put("style", new JSONObject().put("fillColor", color))
                    .put("position", new JSONObject().put("x", x).put("y", y))
                    .put("geometry", new JSONObject().put("width", width).put("height", width * 1.14))
                    .put("parent", new JSONObject().put("id", frameId)));
            calls.add("createSticky " + id + " in " + frameId + " (" + Math.round(x) + "," + Math.round(y) + ") " + color + " " + content);
            return id;
        }

        @Override
        public void deleteItem(String token, String boardId, String itemId) {
            calls.add("delete " + itemId);
            items.remove(itemId);
        }
    }

    // ------------------------------------------------------------------ run
    static void run() throws Exception {
        String dataDir = Bench.dataDir("bp-to-pm");
        String snapshot = Bench.board("bp-wall.json");
        String planFile = Bench.board("bp-plan.json");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        FakeMiro miro = new FakeMiro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        FakeMessenger msg = new FakeMessenger();
        StormLlm llm = new StormLlm(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store),
                new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        // the Big Picture board after /timeline was applied and people added stickies (same as BridgeHarness A)
        JsonNode root = OM.readTree(new File(snapshot));
        List<Sticky> board = OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        for (Sticky s : board) {
            s.text = BoardReader.stripHtml(s.text);
            if (s.height == 0) s.height = 183;
        }
        String bpFrame = board.get(0).parentFrameId;
        String planJson = Files.readString(Path.of(planFile), StandardCharsets.UTF_8);
        TimelinePlan plan = TimelinePlan.fromJson(planJson);
        TimelineLayout.Result lay = TimelineLayout.compute(plan, board, Map.of(bpFrame, new BoardReader.Frame(bpFrame, "Big Picture 牆", 3300, 950, 6600, 1900)));
        Map<String, Sticky> byId = new HashMap<>();
        board.forEach(s -> byId.put(s.id, s));
        for (TimelineLayout.Move mv : lay.moves()) {
            byId.get(mv.id()).x = mv.x();
            byId.get(mv.id()).y = mv.y();
        }
        Sticky hs = new Sticky();
        hs.id = "new-hs";
        hs.text = "候選人沒出席怎麼辦？";
        hs.color = "pink";
        hs.type = StickyType.HOTSPOT;
        Sticky near = board.stream().filter(s -> s.text.equals("候選人未出席")).findFirst().get();
        hs.x = near.x;
        hs.y = near.y - 230;
        hs.width = 160;
        hs.height = 183;
        hs.parentFrameId = bpFrame;
        board.add(hs);
        miro.addFrame(bpFrame, "Big Picture 牆", 5631, 950, 11262, 1900);
        board.forEach(miro::addSticky);

        // ---- 1. a Big Picture session closes: the timeline and the votes go into the version
        System.out.println("=== 1. Big Picture session closes ===");
        Session bp = storm.start("g", "c", "t-bp", "fac", "主持人", "招募 Big Picture", "board-1", "招募：從提出用人需求到新人報到",
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        bp = store.byId(bp.id).get();
        bp.timeline = TimelinePlan.withSeen(plan.toJson(), board.subList(0, board.size() - 1));
        bp.hotspotVotes.put("u1", new ArrayList<>(List.of(id(board, "約時段要來回好幾封信"), id(board, "評分各自用 Excel，根本沒辦法比！"), "new-hs")));
        bp.hotspotVotes.put("u2", new ArrayList<>(List.of(id(board, "約時段要來回好幾封信"), "new-hs", id(board, "HR 系統只能每日批次"))));
        store.save(bp);
        System.out.println("close → " + storm.close(bp, "fac"));
        Version v = store.version("招募 Big Picture v1").orElseThrow();
        System.out.println("version " + v.id + ": stickies=" + v.stickies.size() + " timeline=" + (v.timeline != null) + " votes=" + v.votes.values());
        Bench.check(v.stickies.size() == 85 && v.timeline != null && v.votes.get("new-hs") == 2, "the version keeps the wall, the timeline and the votes");

        // ---- 2. Process Modelling from it, on the same Miro board
        System.out.println("\n=== 2. /storm start type:process source:招募 Big Picture v1 (no 主軸 typed) ===");
        Session pm = storm.start("g", "c", "t-pm", "fac", "主持人", "招募 面試流程", "board-1", null,
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), "招募 Big Picture v1");
        pm = store.byId(pm.id).get();
        System.out.println("focus after start: " + pm.focus);
        System.out.println(storm.join(pm, "p1", "小明", null, null));

        String refused = Bench.told(storm.pickSegment(pm, "p1", 3));
        System.out.println("\n=== 3. a participant picks → " + refused);
        Bench.check(refused.startsWith("由主持人選") && store.byId(pm.id).get().pickedSegment == 0, "only the facilitator picks a segment");
        System.out.println("=== 3. the facilitator picks 3 ===");
        System.out.println("ephemeral: " + Bench.told(storm.pickSegment(pm, "fac", 3)));
        System.out.println("focus: " + store.byId(pm.id).get().focus);
        Bench.check(store.byId(pm.id).get().pickedSegment == 3 && store.byId(pm.id).get().focus.equals("面試安排與進行"), "the segment's name becomes the 主軸");
        System.out.println("=== 3. presses the move button of segment 2 → " + storm.onButton(pm, "fac", "主持人", Bench.press(pm, "bf", "move", "2")).ephemeral());
        Bench.check(store.byId(pm.id).get().workFrameId == null, "a move button of another segment does nothing");

        System.out.println("\n=== 4. 搬到白板 ===");
        int before = miro.items.size();
        ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult r = storm.onButton(pm, "fac", "主持人", Bench.press(pm, "bf", "move", "3"));
        System.out.println("ephemeral: " + r.ephemeral() + " / append: " + r.append() + " / clear: " + r.clearButtons());
        miro.calls.stream().limit(4).forEach(c -> System.out.println("  miro " + c));
        System.out.println("  miro … " + miro.calls.size() + " calls, items " + before + " → " + miro.items.size());
        pm = store.byId(pm.id).get();
        String frame = pm.workFrameId;
        System.out.println("workFrameId=" + frame);
        BoardReader.BoardSnapshot snap = reader.read(pm);
        System.out.println("bot reads now: " + snap.stickies().size() + " stickies, all in " + frame + ": "
                + snap.stickies().stream().allMatch(s -> frame.equals(s.parentFrameId)));
        Bench.check("✅ 主持人搬到白板了".equals(r.append()) && r.clearButtons() && miro.items.size() == before + 20, "a frame and 19 stickies are made");
        Bench.check(snap.stickies().size() == 19 && snap.stickies().stream().allMatch(s -> frame.equals(s.parentFrameId)), "from now on only that frame is read");
        System.out.println("pick again → " + Bench.told(storm.pickSegment(pm, "fac", 2)));
        System.out.println("history:\n" + storm.history(pm));

        System.out.println("\n=== 5. /storm undo (the move) ===");
        miro.calls.clear();
        System.out.println(storm.undo(pm, "fac"));
        System.out.println("  miro " + miro.calls.size() + " calls, last: " + miro.calls.get(miro.calls.size() - 1) + "; items " + miro.items.size());
        Session afterUndo = store.byId(pm.id).get();
        System.out.println("workFrameId=" + afterUndo.workFrameId + " picked=" + afterUndo.pickedSegment + " sourcePlan kept=" + (afterUndo.sourcePlan != null)
                + " reads " + reader.read(afterUndo).stickies().size() + " stickies");
        Bench.check(afterUndo.workFrameId == null && afterUndo.pickedSegment == 3 && miro.items.size() == before && afterUndo.sourcePlan != null, "undo takes the frame away again");
        System.out.println("=== 5. /storm undo (the pick) ===");
        System.out.println(storm.undo(pm, "fac"));
        System.out.println("focus=" + store.byId(pm.id).get().focus + " picked=" + store.byId(pm.id).get().pickedSegment);
        Bench.check(store.byId(pm.id).get().pickedSegment == 0 && store.byId(pm.id).get().focus.startsWith("招募：從提出"), "undo takes the pick back");

        System.out.println("\n=== 6. 自己寫主軸, then pick 3 ===");
        System.out.println(Bench.fill(storm, pm, "fac", "主持人", Bench.press(pm, "bf", "write"), "  面試排程：從約時段到評分彙整 "));
        System.out.println("ephemeral: " + Bench.told(storm.pickSegment(pm, "fac", 3)));
        System.out.println("focus: " + store.byId(pm.id).get().focus);
        Bench.check(store.byId(pm.id).get().focus.equals("面試排程：從約時段到評分彙整"), "a 主軸 the facilitator wrote stays when a segment is picked");

        System.out.println("\n=== 7. 先不搬 ===");
        r = storm.onButton(pm, "fac", "主持人", Bench.press(pm, "bf", "skip", "3"));
        System.out.println("append: " + r.append() + " / clear: " + r.clearButtons());
        Bench.check(r.append() != null && store.byId(pm.id).get().workFrameId == null, "nothing is moved");

        System.out.println("\n=== 8. Process Modelling with a demo-only board (情境清單＋Domain Message Flow), 主軸 typed ===");
        Session demo = storm.start("g", "c", "t-demo", "fac", "主持人", "招募 面試訊息", "board-2", "面試排程",
                Stage.PROCESS, StormTemplate.find("pm-message-flow"), "招募 Big Picture v1");
        System.out.println("ephemeral: " + Bench.told(storm.pickSegment(demo, "fac", 3)));
        System.out.println("focus: " + store.byId(demo.id).get().focus);
        Bench.check(store.byId(demo.id).get().focus.equals("面試排程"), "a demo-only board keeps the 主軸 typed at the start");

        System.out.println("\n=== 9. a version locked without /timeline: the LLM splits it in the background ===");
        Version messy = OM.convertValue(root, Version.class);
        messy.id = "亂白板 v1";
        messy.sessionId = "none";
        messy.focus = "招募：從提出用人需求到新人報到";
        messy.stage = Stage.BIG_PICTURE;
        messy.stickies.forEach(s -> s.text = BoardReader.stripHtml(s.text));
        store.save(messy);
        long t0 = System.currentTimeMillis();
        Session pm2 = storm.start("g", "c", "t-pm2", "fac", "主持人", "招募 面試流程 2", "board-3", "面試",
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), "亂白板 v1");
        for (int i = 0; i < 120 && store.byId(pm2.id).get().sourcePlan == null; i++) Thread.sleep(500);
        System.out.println("segments ready after " + (System.currentTimeMillis() - t0) + " ms: " + (store.byId(pm2.id).get().sourcePlan != null));
        Bench.check(store.byId(pm2.id).get().sourcePlan != null, "a version without a timeline is cut in the background");
        Thread.sleep(500);

        System.out.println();
        System.out.println("=== 10. restart: load the saved files again ===");
        StormStore again = new StormStore(env);
        java.lang.reflect.Method load = StormStore.class.getDeclaredMethod("load");
        load.setAccessible(true);
        load.invoke(again);
        Version lv = again.version("招募 Big Picture v1").orElseThrow();
        Session ls = again.byId(pm.id).orElseThrow();
        System.out.println("version timeline=" + (lv.timeline != null && lv.timeline.contains("\"seen\"")) + " votes=" + lv.votes.size()
                + "; session sourcePlan=" + (ls.sourcePlan != null) + " picked=" + ls.pickedSegment + " focus=" + ls.focus
                + " segments=" + StormBridge.segments(lv, ls.sourcePlan, lv.votes).size());
        Bench.check(lv.timeline != null && lv.timeline.contains("\"seen\"") && ls.sourcePlan != null && ls.pickedSegment == 3
                && StormBridge.segments(lv, ls.sourcePlan, lv.votes).size() == 5, "everything is there again after a restart");
    }

    static String id(List<Sticky> board, String text) {
        return board.stream().filter(s -> s.text.equals(text)).findFirst().orElseThrow().id;
    }

}

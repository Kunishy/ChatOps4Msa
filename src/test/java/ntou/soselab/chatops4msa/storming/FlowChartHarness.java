package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.PhaseChecks;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowDrawing;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowPaths;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowText;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowWall;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormExporter;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.ItemComponent;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.StandardEnvironment;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * The Process Modelling flow diagram end to end, with the real LLM and Discord / Miro faked: reading the wall,
 * entering the 流程圖 step (one LLM call), the paths checked, people answering, drawing in its own frame,
 * drawing again (replaces), undo, a wrong LLM answer and no answer at all, and closing.
 * usage: FlowChartHarness pmwall.json application.properties dataDir outDir
 */
public class FlowChartHarness {
    static final ObjectMapper OM = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    static Path out;

    static class Messenger extends TimelineFlowHarness.Messenger {
        final List<String> texts = new ArrayList<>();
        final List<List<ActionRow>> rows = new ArrayList<>();

        @Override
        public void postRows(Session s, String text, List<ActionRow> rs) {
            texts.add(text);
            rows.add(rs);
            StringBuilder sb = new StringBuilder();
            for (ActionRow row : rs) {
                for (ItemComponent c : row.getComponents())
                    if (c instanceof Button b) sb.append("［").append(b.getLabel()).append("］(").append(b.getId()).append(") ");
                sb.append("\n                 ");
            }
            out("rows", text, sb.toString().trim());
        }

        @Override
        public void postFiles(Session s, String text, List<FileUpload> files) {
            out("files", text, files.stream().map(FileUpload::getName).toList().toString());
            for (FileUpload f : files) {
                try (var in = f.getData()) {
                    Files.write(out.resolve(f.getName()), in.readAllBytes());
                } catch (Exception e) {
                    System.out.println("could not save " + f.getName());
                }
            }
        }
    }

    /** The canvas harness's fake Miro plus shapes with text and connectors. */
    static class Miro extends CanvasHarness.Miro {
        @Override
        public String createShapeWithText(String token, String boardId, String frameId, String shape, String content, String fill,
                                          String border, int fontSize, double x, double y, double w, double h) {
            String id = "S" + next++;
            items.put(id, new JSONObject().put("id", id).put("type", "shape").put("data", new JSONObject().put("shape", shape).put("content", content))
                    .put("style", new JSONObject().put("fillColor", fill).put("borderColor", border).put("fontSize", String.valueOf(fontSize)))
                    .put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", w).put("height", h))
                    .put("parent", new JSONObject().put("id", frameId)));
            calls.add("createShapeWithText " + id + " " + shape + " (" + Math.round(x) + "," + Math.round(y) + ") " + content);
            return id;
        }

        @Override
        public String createConnector(String token, String boardId, String fromId, String toId, String fromSide, String toSide, String caption, int captionAt) {
            if (!items.containsKey(fromId) || !items.containsKey(toId)) throw new MiroApiException(400);
            String id = "C" + next++;
            JSONObject c = new JSONObject().put("id", id)
                    .put("startItem", new JSONObject().put("id", fromId).put("snapTo", fromSide))
                    .put("endItem", new JSONObject().put("id", toId).put("snapTo", toSide));
            if (caption != null && !caption.isBlank()) c.put("captions", new JSONArray().put(new JSONObject().put("content", caption)));
            connectors.add(c);
            calls.add("createConnector " + id + " " + fromId + "→" + toId + (caption == null ? "" : " [" + caption + "]"));
            return id;
        }

        @Override
        public JSONObject getConnector(String token, String boardId, String connectorId) {
            for (JSONObject c : connectors) if (c.getString("id").equals(connectorId)) return new JSONObject(c.toString());
            throw new MiroApiException(404);
        }

        @Override
        public void deleteConnector(String token, String boardId, String connectorId) {
            if (!connectors.removeIf(c -> c.getString("id").equals(connectorId))) throw new MiroApiException(404);
            calls.add("deleteConnector " + connectorId);
        }

        List<JSONObject> flowConnectors() {
            return connectors.stream().filter(c -> c.getString("id").startsWith("C")).toList();
        }
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("flow-chart");
        String fixture = Bench.board("pm-wall.json");
        out = Bench.outDir();
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        Miro miro = new Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        Messenger msg = new Messenger();
        RecordedLlm client = new RecordedLlm(env);
        StormLlm llm = new StormLlm(client, new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        JsonNode root = OM.readTree(new File(fixture));
        for (JsonNode f : root.get("frames"))
            miro.addFrame(f.get("id").asText(), f.get("title").asText(), f.get("x").asDouble(), f.get("y").asDouble(),
                    f.get("width").asDouble(), f.get("height").asDouble());
        List<Sticky> board = OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        board.forEach(miro::addSticky);
        Map<String, String> textOf = new HashMap<>();
        board.forEach(x -> textOf.put(x.id, x.text));
        for (JsonNode l : root.get("links"))
            miro.connectors.add(new JSONObject().put("id", l.get("id").asText())
                    .put("startItem", new JSONObject().put("id", l.get("fromId").asText()))
                    .put("endItem", new JSONObject().put("id", l.get("toId").asText())));

        Session s = storm.start("g", "c", "t-pm", "fac", "主持人", "招募 面試流程", "board-1", "招募：面試這一段",
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        System.out.println(storm.join(s, "p1", "小明", null, null));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        s = store.byId(s.id).get();
        s.workFrameId = "F0";
        s.step = Step.PM_EXCEPTIONS;
        store.save(s);

        System.out.println("\n=== 1. reading the wall (no LLM) ===");
        BoardReader.BoardSnapshot snap = reader.read(s);
        FlowWall.Wall w = FlowWall.wall(snap);
        int n = 0;
        for (List<FlowWall.Step> col : w.columns()) {
            System.out.println("column " + (w.columns().indexOf(col) + 1));
            for (FlowWall.Step st : col)
                System.out.println("   e" + (++n) + " " + st.event().text + " ← " + (st.command() == null ? "（沒有指令）" : st.command().text + (st.byPosition() ? " (by position)" : ""))
                        + " | 誰: " + (st.actor() == null ? "-" : st.actor().text) + " | 外部: " + (st.external() == null ? "-" : st.external().text)
                        + " | policy: " + (st.policy() == null ? "-" : st.policy().text)
                        + (st.notes().isEmpty() ? "" : " | notes: " + st.notes().stream().map(x -> x.text).toList()));
        }
        w.warnings().forEach(x -> System.out.println("   ⚠ " + x));
        List<FlowWall.Step> steps = w.steps();
        check(w.columns().size() == 7 && steps.size() == 11, "7 columns, 11 events");
        check(w.columns().get(2).size() == 3 && w.columns().get(5).size() == 2 && w.columns().get(6).size() == 2, "stacked columns kept together");
        Map<String, String> wantCommand = new LinkedHashMap<>();
        wantCommand.put("e1", "c1");
        wantCommand.put("e2", "c2");
        wantCommand.put("e3", "c3");
        wantCommand.put("e4", "c4");
        wantCommand.put("e5", null);
        wantCommand.put("e6", "c6");
        wantCommand.put("e7", "c7");
        wantCommand.put("e8", "c8");
        wantCommand.put("e9", "c9");
        wantCommand.put("e10", "c10");
        wantCommand.put("e11", "c11");
        boolean pairs = true;
        for (FlowWall.Step st : steps) {
            String want = wantCommand.get(st.event().id);
            String got = st.command() == null ? null : st.command().id;
            if (!Objects.equals(want, got)) {
                pairs = false;
                System.out.println("   ✗ " + st.event().text + " got " + got + ", want " + want);
            }
        }
        check(pairs, "every event gets the right command (connectors and positions)");
        check(byEvent(steps, "e2").policy() != null && byEvent(steps, "e2").actor() == null && byEvent(steps, "e2").external() != null,
                "寄送面試通知: policy by position, Email 服務 nearby, no person");
        check("候選人".equals(byEvent(steps, "e4").actor().text) && "候選人".equals(byEvent(steps, "e3").actor().text), "one 候選人 joined to two commands");
        check("HR".equals(byEvent(steps, "e9").actor().text), "HR joined to 聯絡推薦人");
        check(byEvent(steps, "e11").policy() != null && byEvent(steps, "e11").actor() == null, "寄送未錄取通知 run by a policy");
        check(byEvent(steps, "e7").notes().stream().anyMatch(x -> x.type == StickyType.HOTSPOT)
                && byEvent(steps, "e6").notes().stream().anyMatch(x -> x.type == StickyType.READ_MODEL), "Hot Spot and read model go with their events");
        check(w.warnings().stream().anyMatch(x -> x.contains("候選人未出席")) && w.warnings().stream().anyMatch(x -> x.contains("安排第二輪面試")),
                "warns about the event with no command and the command with no event");
        // without the work frame: the Big Picture frame's events are left out, with a warning
        s.workFrameId = null;
        FlowWall.Wall whole = FlowWall.wall(reader.read(s));
        s.workFrameId = "F0";
        check(whole.steps().size() == 11 && whole.warnings().stream().anyMatch(x -> x.contains("另外 2 張")), "only one frame is read as one wall");

        System.out.println("\n=== 2. without the LLM: paths from the columns alone ===");
        FlowChart base = FlowPaths.build(w, null, "面試").chart();
        System.out.println(FlowText.text(base));
        valid(base, 11, "baseline");
        check(base.nodes.stream().filter(x -> "DECISION".equals(x.kind)).count() == 2, "baseline: two diamonds (after 發送面試邀請 and before the end)");
        check(base.nodes.stream().filter(x -> x.side).map(x -> x.id).toList().equals(List.of("e4", "e5", "e11")),
                "baseline: 改期, 未出席 and 未錄取 leave the main line: " + base.nodes.stream().filter(x -> x.side).map(x -> x.eventText).toList());
        check(base.nodes.stream().filter(x -> "FORK".equals(x.kind)).count() == 1, "baseline: one fork (背景調查 and 推薦人 at the same time)");

        System.out.println("\n=== 3. an LLM answer with mistakes is fixed by the checks ===");
        JSONObject bad = new JSONObject("""
                {"not_events":["e2","e99"],
                "groups":[{"events":["e3","e4"],"kind":"same"},{"events":["e8","e9"],"kind":"same"},{"events":["e1","e42"],"kind":"same"}],
                "branches":[{"after":"e6","question":"?","go_on":"順利","ways":[{"when":"改期","steps":["e4"],"then":"e4"}]},
                {"after":"e2","question":"有來嗎？","go_on":"有","ways":[{"when":"改期","steps":["e5"],"then":"x9"},{"when":"空的","steps":["e77"],"then":"end"}]},
                {"after":"e10","question":"錄取嗎？","go_on":"錄取","ways":[{"when":"錄取","steps":["e10"],"then":"next"},{"when":"未錄取","steps":["e11"],"then":"e1"}]}],
                "unsure":[{"about":"e7","question":"?","options":["end","next"]},{"about":"e42"},{"about":"e5","question":"沒來怎麼辦？","options":["e2","e99","end"]}]}""");
        FlowPaths.Built fixed = FlowPaths.build(w, bad, "面試");
        fixed.fixes().forEach(x -> System.out.println("   fix: " + x));
        FlowChart f = fixed.chart();
        valid(f, 11, "wrong answer");
        check(f.nodes.stream().filter(x -> x.side).map(x -> x.id).toList().equals(List.of("e4", "e5", "e11")), "wrong answer: no event is lost, merged by mistake or taken off the main line");
        check(f.edges.stream().anyMatch(x -> x.from.equals("d_e2") && x.to.equals("e4")), "wrong answer: a way cannot leave after a later step");
        check(outOf(f, "e11").equals("e1") && f.edges.stream().anyMatch(x -> x.to.equals("e10") && "錄取".equals(x.guard)),
                "wrong answer: a loop back is kept, the way the main line goes is not a way off it");
        check(f.questions.stream().anyMatch(q -> q.about.equals("e5") && q.text.equals("沒來怎麼辦？") && !q.options.contains("e99")),
                "wrong answer: the doubt about a way is asked, with real options only");
        System.out.println(FlowText.text(f));

        System.out.println("\n=== 4. entering 流程圖: the bot drafts it (real LLM) ===");
        client.calls.clear();   // the range card at the start made one already
        long t0 = System.currentTimeMillis();
        System.out.println("next → " + Bench.next(storm, s, "fac") + " (" + (System.currentTimeMillis() - t0) + " ms)");
        s = store.byId(s.id).get();
        check(s.step == Step.PM_FLOW, "the step after 例外與 Hot Spot is 流程圖");
        check(client.calls.size() == 1, "one LLM call");
        String[] call = client.calls.get(0);
        Files.writeString(out.resolve("input.txt"), call[0] + "\n=== USER ===\n" + call[1]);
        Files.writeString(out.resolve("output.json"), new JSONObject(call[2]).toString(1));
        System.out.println("LLM " + call[3] + " ms\n--- INPUT (user part) ---\n" + call[1] + "\n--- OUTPUT ---\n" + new JSONObject(call[2]).toString(1));
        FlowChart c1 = s.flows.get(s.flows.size() - 1);
        check(c1.byLlm, "the draft uses the LLM's answer");
        check(c1.questions.stream().anyMatch(q -> q.about.equals("e4") || q.about.equals("e5")), "people are asked where a branch (改期 / 未出席) leads");
        Map<String, FlowNode> nodeOf = new HashMap<>();
        c1.nodes.forEach(x -> nodeOf.put(x.id, x));
        check(c1.edges.stream().filter(e -> nodeOf.get(e.to).column < nodeOf.get(e.from).column).allMatch(e -> nodeOf.get(e.from).side),
                "the columns keep their order (only a way off the main line goes back)");
        valid(c1, 11, "LLM draft");
        System.out.println("paths fixed after the LLM: " + FlowPaths.check(w, new JSONObject(call[2]), false));
        List<ActionRow> rows = msg.rows.get(msg.rows.size() - 1);
        check(rows.size() <= 5 && rows.stream().allMatch(r -> r.getComponents().size() <= 5), "at most 5 rows of at most 5 buttons");
        check(rows.stream().flatMap(r -> r.getComponents().stream()).allMatch(x -> ((Button) x).getId().length() <= 100), "button ids ≤ 100 chars");
        check(msg.texts.get(msg.texts.size() - 1).length() < 4000, "draft text short enough to post (split at 2000)");

        System.out.println("\n=== 5. people answer, only the facilitator draws ===");
        if (!c1.questions.isEmpty()) {
            FlowQuestion q = c1.questions.get(0);
            int k = q.options.size() - 1;
            String before = outOf(c1, q.about);
            ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult r = storm.onButton(s, "p1", "小明", Bench.press(s, "fl", c1.id, "q", "0", String.valueOf(k)));
            System.out.println("小明 answers 1 → " + r.ephemeral() + " / " + r.append());
            s = store.byId(s.id).get();
            c1 = s.flows.get(s.flows.size() - 1);
            String now = outOf(c1, c1.questions.get(0).about);
            check(now.equals(c1.questions.get(0).options.get(k)) && (k == 0 || !now.equals(before)), "the answer moves the path");
            valid(c1, 11, "after the answer");
            System.out.println("again → " + storm.onButton(s, "p1", "小明", Bench.press(s, "fl", c1.id, "q", "0", "0")).ephemeral());
        } else System.out.println("(no questions this time)");
        System.out.println("小明 presses draw → " + storm.onButton(s, "p1", "小明", Bench.press(s, "fl", c1.id, "apply")).ephemeral());
        check("PROPOSED".equals(store.byId(s.id).get().flows.get(s.flows.size() - 1).status), "a participant cannot draw");

        System.out.println("\n=== 6. the facilitator draws it ===");
        miro.calls.clear();
        ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult r = storm.onButton(s, "fac", "主持人", Bench.press(s, "fl", c1.id, "apply"));
        System.out.println("draw → " + r.ephemeral() + " / " + r.append());
        s = store.byId(s.id).get();
        c1 = s.flows.get(s.flows.size() - 1);
        check("DRAWN".equals(c1.status) && c1.frameId != null, "drawn");
        String flowFrame = c1.frameId;
        FlowDrawing.Layout l1 = FlowDrawing.layout(c1);
        drawn(miro, c1, l1, "first drawing");
        JSONObject frame = miro.items.get(flowFrame);
        check(frame.getJSONObject("data").getString("title").equals("流程圖：面試"), "frame titled 流程圖：面試 (segment name from the wall frame)");
        double frameTop = frame.getJSONObject("position").getDouble("y") - frame.getJSONObject("geometry").getDouble("height") / 2;
        double frameLeft = frame.getJSONObject("position").getDouble("x") - frame.getJSONObject("geometry").getDouble("width") / 2;
        check(frameTop >= 1700 && Math.abs(frameLeft) < 1, "placed under the wall frame, left edges lined up");
        check(Files.exists(out.resolve("flow-" + c1.id + ".md")), "Mermaid file attached");
        dump(miro, flowFrame, out.resolve("drawn-1.json"));
        BoardReader.BoardSnapshot after = reader.read(s);
        check(after.stickies().size() == snap.stickies().size() && after.links().size() == snap.links().size(),
                "the diagram is not read back as part of the wall");

        System.out.println("\n=== 7. /timeline flow again: a new draft, answers carried over, drawn over the old one ===");
        t0 = System.currentTimeMillis();
        System.out.println("小明 → " + storm.flowDraft(s, "p1", null) + " (" + (System.currentTimeMillis() - t0) + " ms)");
        s = store.byId(s.id).get();
        FlowChart c2 = s.flows.get(s.flows.size() - 1);
        check(!c2.id.equals(c1.id) && "PROPOSED".equals(c2.status), "a second draft");
        FlowChart c1f = c1;
        check(c1.questions.isEmpty() || c2.questions.stream().anyMatch(q -> q.answer != null && q.about.equals(c1f.questions.get(0).about)
                && q.answer.equals(c1f.questions.get(0).answer)), "the earlier answer is kept when the same question comes back");
        check(c2.questions.isEmpty() || outOf(c2, c2.questions.get(0).about).equals(c2.questions.get(0).answer == null ? outOf(c2, c2.questions.get(0).about) : c2.questions.get(0).answer),
                "the carried answer is drawn");
        int framesBefore = (int) miro.count("frame");
        miro.calls.clear();
        r = storm.onButton(s, "fac", "主持人", Bench.press(s, "fl", c2.id, "apply"));
        System.out.println("draw again → " + r.ephemeral());
        s = store.byId(s.id).get();
        c2 = s.flows.get(s.flows.size() - 1);
        check(miro.count("frame") == framesBefore && flowFrame.equals(c2.frameId), "drawn in the same frame");
        int firstDeleteItem = -1, lastDeleteConnector = -1;
        for (int i = 0; i < miro.calls.size(); i++) {
            if (miro.calls.get(i).startsWith("deleteConnector")) lastDeleteConnector = i;
            if (miro.calls.get(i).startsWith("delete ") && firstDeleteItem < 0) firstDeleteItem = i;
        }
        check(lastDeleteConnector >= 0 && lastDeleteConnector < firstDeleteItem, "old arrows deleted before the shapes they join");
        String c1id = c1.id;
        check("REPLACED".equals(s.flows.stream().filter(x -> x.id.equals(c1id)).findFirst().get().status), "the old one is marked replaced");
        drawn(miro, c2, FlowDrawing.layout(c2), "second drawing");

        System.out.println("\n=== 8. undo puts the first drawing back ===");
        System.out.println("undo → " + storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        List<JSONObject> inFrame = miro.in(flowFrame);
        check(inFrame.size() == l1.boxes().size(), "the first drawing's " + l1.boxes().size() + " shapes are back (" + inFrame.size() + ")");
        List<JSONObject> cons = miro.flowConnectors();
        check(cons.size() == l1.arrows().size(), "its " + l1.arrows().size() + " arrows are back (" + cons.size() + ")");
        Set<String> present = new HashSet<>();
        inFrame.forEach(o -> present.add(o.getString("id")));
        check(cons.stream().allMatch(x -> present.contains(x.getJSONObject("startItem").getString("id"))
                && present.contains(x.getJSONObject("endItem").getString("id"))), "the arrows join the re-created shapes");
        check(cons.stream().filter(x -> x.has("captions")).count() == c1.edges.stream().filter(e -> e.guard != null && !e.guard.isBlank()).count(),
                "conditions are back on the arrows");
        JSONObject fr = miro.items.get(flowFrame);
        check(Math.abs(fr.getJSONObject("geometry").getDouble("width") - l1.width()) < 1, "frame size back");
        System.out.println("undo again → " + storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        System.out.println("undo a third time → " + storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        check(!miro.items.containsKey(flowFrame) && miro.flowConnectors().isEmpty(), "second undo removes the first drawing and its frame");

        System.out.println("\n=== 9. other stages, close and export ===");
        Session bp = storm.start("g", "c", "t-bp", "fac", "主持人", "招募 BP", "board-1", "招募", Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        String inBp = storm.flowDraft(bp, "fac", null);
        System.out.println("BP → " + inBp);
        check(inBp.contains("Process Modelling"), "/timeline flow only in Process Modelling");
        // draw the latest proposal again so the version has a drawn diagram
        FlowChart latest = FlowPaths.latest(s.flows);
        System.out.println("latest: " + (latest == null ? null : latest.id + " " + latest.status));
        System.out.println(storm.close(store.byId(s.id).get(), "fac"));
        Optional<Version> v = store.version("招募 面試流程 v1");
        check(v.isPresent() && !v.get().flows.isEmpty(), "the version keeps the diagrams");
        if (v.isPresent()) {
            String md = StormExporter.markdown(v.get(), Map.of());
            int at = md.indexOf("## 流程圖");
            check(at >= 0 && md.contains("```mermaid"), "version Markdown has the diagram as Mermaid");
            if (at >= 0) System.out.println(md.substring(at, Math.min(md.length(), at + 1500)));
        }
    }

    static String outOf(FlowChart c, String id) {
        return c.edges.stream().filter(e -> e.from.equals(id)).findFirst().map(e -> e.to).orElse(null);
    }

    static FlowWall.Step byEvent(List<FlowWall.Step> steps, String id) {
        return steps.stream().filter(x -> x.event().id.equals(id)).findFirst().orElseThrow();
    }

    /** What every diagram must be: one start, every action on a path from it that ends, well-formed diamonds and bars. */
    static void valid(FlowChart c, int events, String what) {
        Map<String, FlowNode> byId = new HashMap<>();
        c.nodes.forEach(x -> byId.put(x.id, x));
        Map<String, List<String>> outs = new HashMap<>(), ins = new HashMap<>();
        for (FlowEdge e : c.edges) {
            outs.computeIfAbsent(e.from, k -> new ArrayList<>()).add(e.to);
            ins.computeIfAbsent(e.to, k -> new ArrayList<>()).add(e.from);
        }
        check(c.edges.stream().allMatch(e -> byId.containsKey(e.from) && byId.containsKey(e.to) && !e.from.equals(e.to)), what + ": edges join known nodes");
        long actions = c.nodes.stream().filter(x -> "ACTION".equals(x.kind)).count();
        check(actions == events, what + ": " + events + " events are actions (" + actions + ")");
        Set<String> fromStart = reach(outs, "start"), toEnd = reach(ins, "end");
        check(c.nodes.stream().allMatch(x -> fromStart.contains(x.id)), what + ": everything reachable from the start");
        check(c.nodes.stream().allMatch(x -> toEnd.contains(x.id)), what + ": every path can end");
        check(c.nodes.stream().filter(x -> "ACTION".equals(x.kind)).allMatch(x -> outs.getOrDefault(x.id, List.of()).size() == 1), what + ": one way out of each action");
        check(c.nodes.stream().filter(x -> "DECISION".equals(x.kind)).allMatch(x -> outs.getOrDefault(x.id, List.of()).size() >= 2
                && c.edges.stream().filter(e -> e.from.equals(x.id)).allMatch(e -> e.guard != null && !e.guard.isBlank())), what + ": diamonds have ≥2 ways out, each with a condition");
        check(c.nodes.stream().filter(x -> "DECISION".equals(x.kind)).allMatch(x -> c.edges.stream().filter(e -> e.from.equals(x.id)).map(e -> e.guard).distinct().count()
                == outs.get(x.id).size()), what + ": no two ways out with the same condition");
        check(c.nodes.stream().filter(x -> "FORK".equals(x.kind)).allMatch(x -> outs.getOrDefault(x.id, List.of()).size() >= 2)
                && c.nodes.stream().filter(x -> "JOIN".equals(x.kind)).allMatch(x -> ins.getOrDefault(x.id, List.of()).size() >= 2), what + ": bars split and join");
        check(c.questions.size() <= FlowPaths.MAX_QUESTIONS && c.questions.stream().allMatch(q -> q.options.size() >= 2
                && (q.answer == null ? q.options.get(0) : q.answer).equals(outs.get(q.about).get(0))),
                what + ": ≤4 questions, each with ≥2 options; drawn as answered, else as the first option");
        check(c.lanes.stream().map(l -> l.name).distinct().count() == c.lanes.size()
                && c.nodes.stream().allMatch(x -> "END".equals(x.kind) || c.lanes.stream().anyMatch(l -> l.id.equals(x.lane))), what + ": every node in a lane");
        System.out.println("   " + what + ": " + c.nodes.size() + " nodes, " + c.edges.size() + " edges, lanes " + c.lanes.stream().map(l -> l.name).toList()
                + ", questions " + c.questions.size());
    }

    static Set<String> reach(Map<String, List<String>> next, String from) {
        Set<String> seen = new HashSet<>(List.of(from));
        Deque<String> todo = new ArrayDeque<>(List.of(from));
        while (!todo.isEmpty()) for (String x : next.getOrDefault(todo.poll(), List.of())) if (seen.add(x)) todo.add(x);
        return seen;
    }

    /** What was drawn matches the layout: every shape inside the frame, none overlapping, an arrow per edge. */
    static void drawn(Miro miro, FlowChart c, FlowDrawing.Layout l, String what) {
        List<JSONObject> in = miro.in(c.frameId);
        check(in.size() == l.boxes().size() && c.itemIds.size() == in.size(), what + ": " + l.boxes().size() + " shapes and texts drawn (" + in.size() + ")");
        check(miro.flowConnectors().size() == l.arrows().size() && c.connectorIds.size() == l.arrows().size(), what + ": " + l.arrows().size() + " arrows drawn");
        laidOut(c, l, what);
        JSONObject f = miro.items.get(c.frameId);
        double fw = f.getJSONObject("geometry").getDouble("width"), fh = f.getJSONObject("geometry").getDouble("height");
        check(Math.abs(fw - l.width()) < 1 && Math.abs(fh - l.height()) < 1, what + ": frame sized to the layout " + Math.round(l.width()) + "×" + Math.round(l.height()));
    }

    /** The positions alone: every edge has its arrow, shapes in the frame, none on another, each in one lane. */
    static void laidOut(FlowChart c, FlowDrawing.Layout l, String what) {
        // an arrow to another part or back to an earlier step ends in a grey box that says where it goes
        check(c.edges.stream().allMatch(e -> l.arrows().stream().anyMatch(a -> a.from().equals(e.from)
                && List.of(e.to, "to:" + e.from, "end:" + e.from).contains(a.to()) && Objects.equals(a.caption(), e.guard))), what + ": an arrow for every edge");
        boolean inside = true, apart = true;
        List<FlowDrawing.Box> solid = l.boxes().stream().filter(b -> b.kind().equals("node") || b.kind().equals("note")).toList();
        for (FlowDrawing.Box b : l.boxes()) {
            double h = b.height() == 0 ? 40 : b.height();
            if (b.x() - b.width() / 2 < 0 || b.x() + b.width() / 2 > l.width() || b.y() - h / 2 < 0 || b.y() + h / 2 > l.height()) {
                inside = false;
                System.out.println("   ✗ outside: " + b.kind() + " " + b.key());
            }
        }
        for (int i = 0; i < solid.size(); i++)
            for (int j = i + 1; j < solid.size(); j++) {
                FlowDrawing.Box p = solid.get(i), q = solid.get(j);
                if (Math.abs(p.x() - q.x()) < (p.width() + q.width()) / 2 + 10 && Math.abs(p.y() - q.y()) < (p.height() + q.height()) / 2 + 10) {
                    apart = false;
                    System.out.println("   ✗ overlap: " + p.key() + " / " + q.key());
                }
            }
        check(inside, what + ": everything inside the frame");
        check(apart, what + ": no two shapes overlap");
        // node boxes stay inside their lane band
        Map<String, FlowDrawing.Box> lanes = new HashMap<>();
        l.boxes().stream().filter(b -> b.kind().equals("lane")).forEach(b -> lanes.put(b.key(), b));
        boolean inLane = true;
        for (FlowDrawing.Box b : solid) {
            boolean ok = lanes.values().stream().anyMatch(ln -> b.y() - b.height() / 2 >= ln.y() - ln.height() / 2 && b.y() + b.height() / 2 <= ln.y() + ln.height() / 2);
            if (!ok) {
                inLane = false;
                System.out.println("   ✗ crosses a lane edge: " + b.key());
            }
        }
        check(inLane, what + ": every shape inside one lane band");
    }

    static void dump(Miro miro, String frameId, Path file) throws Exception {
        JSONObject o = new JSONObject();
        o.put("frame", miro.items.get(frameId));
        o.put("items", new JSONArray(miro.in(frameId)));
        o.put("connectors", new JSONArray(miro.flowConnectors()));
        Files.writeString(file, o.toString(1));
    }

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }
}

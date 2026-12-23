package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.AggregateCanvases;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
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
import org.json.JSONObject;
import org.springframework.core.env.Environment;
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
 * Aggregate Design Canvas end to end, with the real LLM and Discord / Miro faked: the wall around each Aggregate,
 * entering the canvas step (four drafts), people answering rules and levels, drawing, undo, drawing again,
 * the backlog with the kept rules, and closing.
 * usage: CanvasHarness sdwall.json application.properties dataDir outDir
 */
public class CanvasHarness {
    static final ObjectMapper OM = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    static Path out;

    static class Messenger extends TimelineFlowHarness.Messenger {
        final List<String> texts = new ArrayList<>();

        @Override
        public void postRows(Session s, String text, List<ActionRow> rows) {
            texts.add(text);
            StringBuilder sb = new StringBuilder();
            for (ActionRow row : rows) {
                for (ItemComponent c : row.getComponents())
                    if (c instanceof Button b) sb.append("［").append(b.getLabel()).append("］");
                sb.append(" / ");
            }
            out("rows", text.length() > 300 ? text.substring(0, 300) + " …(" + text.length() + " chars)" : text, sb.toString());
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

    static class Miro extends TimelineFlowHarness.Miro {
        final List<JSONObject> connectors = new ArrayList<>();

        @Override
        public List<JSONObject> listConnectors(String token, String boardId) {
            return connectors;
        }

        @Override
        public String createShape(String token, String boardId, String frameId, String shape, String fill, String border,
                                  double x, double y, double w, double h) {
            String id = "B" + next++;
            items.put(id, new JSONObject().put("id", id).put("type", "shape").put("data", new JSONObject().put("shape", shape))
                    .put("style", new JSONObject().put("fillColor", fill).put("borderColor", border))
                    .put("position", new JSONObject().put("x", x).put("y", y)).put("geometry", new JSONObject().put("width", w).put("height", h))
                    .put("parent", new JSONObject().put("id", frameId)));
            calls.add("createShape " + id + " " + shape + " (" + Math.round(x) + "," + Math.round(y) + ") " + Math.round(w) + "×" + Math.round(h));
            return id;
        }

        @Override
        public JSONObject getSticky(String token, String boardId, String itemId) {
            JSONObject o = items.get(itemId);
            if (o == null) throw new MiroApiException(404);
            return new JSONObject(o.toString());
        }

        @Override
        public String createStickyFromSnapshot(String token, String boardId, JSONObject snapshot) {
            String id = "N" + next++;
            JSONObject o = new JSONObject(snapshot.toString()).put("id", id);
            items.put(id, o);
            calls.add("restoreSticky " + id);
            return id;
        }

        List<JSONObject> in(String frameId) {
            return items.values().stream().filter(o -> o.has("parent") && frameId.equals(o.getJSONObject("parent").optString("id"))).toList();
        }
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("canvas");
        String fixture = Bench.board("sd-wall.json");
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
        StormDesignService design = new StormDesignService(store, reader, llm, msg, new MiroEditor(miro));
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro, design, new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        JsonNode root = OM.readTree(new File(fixture));
        JsonNode fr = root.get("frame");
        String wallId = fr.get("id").asText();
        double wallW = fr.get("width").asDouble(), wallH = fr.get("height").asDouble();
        miro.addFrame(wallId, fr.get("title").asText(), wallW / 2, wallH / 2, wallW, wallH);
        List<Sticky> board = OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        board.forEach(miro::addSticky);
        Map<String, String> textOf = new HashMap<>();
        board.forEach(x -> textOf.put(x.id, x.text));
        for (JsonNode l : root.get("links"))
            miro.connectors.add(new JSONObject().put("id", l.get("id").asText())
                    .put("startItem", new JSONObject().put("id", l.get("fromId").asText()))
                    .put("endItem", new JSONObject().put("id", l.get("toId").asText())));
        int boardEvents = (int) board.stream().filter(x -> "orange".equals(x.color)).count();

        Session s = storm.start("g", "c", "t-sd", "fac", "主持人", "招募 Software Design", "board-1", "招募：從職缺開立到發出 offer",
                Stage.DESIGN, StormTemplate.main(Stage.DESIGN), null);
        System.out.println(storm.join(s, "p1", "小明", null, null));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        s = store.byId(s.id).get();
        for (JsonNode gn : root.get("groups")) {
            Group g = new Group();
            g.id = "g" + (s.groups.size() + 1);
            g.name = gn.get("name").asText();
            g.reason = gn.get("reason").asText();
            for (JsonNode id : gn.get("stickyIds")) g.stickyIds.add(id.asText());
            g.status = "ACCEPTED";
            s.groups.add(g);
        }
        s.step = Step.SD_RULES;
        store.save(s);

        System.out.println("\n=== 1. the wall around each Aggregate (from the board, no LLM) ===");
        BoardReader.BoardSnapshot snap = reader.read(s);
        Map<String, AggregateCanvases.Wall> walls = new LinkedHashMap<>();
        for (Group g : s.groups) {
            AggregateCanvases.Wall w = AggregateCanvases.wall(g, snap, s.groups);
            walls.put(g.name, w);
            System.out.println("「" + g.name + "」 events " + w.events().size() + ", commands " + w.commands().size() + ", context " + w.context().size());
            for (CommandEvents p : w.pairs())
                System.out.println("   " + textOf.get(p.commandId) + " → " + String.join("、", p.eventIds.stream().map(textOf::get).toList()) + (p.byPosition ? "  (by position)" : ""));
            System.out.println("   context: " + w.context().stream().map(x -> x.text).toList());
            w.warnings().forEach(x -> System.out.println("   ⚠ " + x));
        }
        AggregateCanvases.Wall job = walls.get("職缺"), interview = walls.get("面試"), offer = walls.get("錄取");
        check(job.pairs().stream().anyMatch(p -> textOf.get(p.commandId).equals("發布職缺") && p.eventIds.size() == 2), "one command creating two events");
        check(job.pairs().stream().anyMatch(p -> textOf.get(p.commandId).equals("下架職缺")), "a command triggered by a policy is still a handled command");
        check(job.context().stream().anyMatch(x -> x.text.equals("名額已滿就下架職缺")), "the policy that triggers 下架職缺 is in 職缺's context");
        check(job.context().stream().noneMatch(x -> x.text.equals("面試行事曆")), "far stickies are not in the context");
        check(interview.pairs().stream().anyMatch(p -> textOf.get(p.commandId).equals("申請改期") && p.byPosition), "申請改期 → 面試已改期 matched by position");
        check(interview.warnings().stream().anyMatch(x -> x.contains("候選人未出席") && x.contains("沒有指令")), "event without a command is pointed out");
        check(interview.warnings().stream().anyMatch(x -> x.contains("決定錄取") && x.contains("錄取")), "command split over two Aggregates (面試 side)");
        check(offer.warnings().stream().anyMatch(x -> x.contains("決定錄取") && x.contains("面試")), "command split over two Aggregates (錄取 side)");

        System.out.println("\n=== 2. entering the canvas step: the bot drafts four canvases (real LLM) ===");
        long t0 = System.currentTimeMillis();
        System.out.println("next → " + Bench.next(storm, s, "fac") + " (" + (System.currentTimeMillis() - t0) + " ms)");
        s = store.byId(s.id).get();
        List<AggregateCanvas> drafts = s.canvases;
        check(drafts.size() == 4 && drafts.stream().allMatch(c -> "PROPOSED".equals(c.status)), "four canvases proposed");
        System.out.println("LLM calls: " + client.calls.size());
        for (int i = 0; i < client.calls.size(); i++) {
            String[] c = client.calls.get(i);
            Files.writeString(out.resolve("input-" + (i + 1) + ".txt"), c[1]);
            Files.writeString(out.resolve("output-" + (i + 1) + ".json"), new JSONObject(c[2]).toString(1));
            System.out.println("  call " + (i + 1) + ": " + c[3] + " ms, input " + c[1].length() + " chars");
        }
        Set<String> onBoard = textOf.keySet();
        for (AggregateCanvas c : drafts) {
            AggregateCanvases.Wall w = walls.get(c.name);
            Set<String> mine = new HashSet<>();
            w.events().forEach(x -> mine.add(x.id));
            w.commands().forEach(x -> mine.add(x.id));
            w.context().forEach(x -> mine.add(x.id));
            System.out.println("\n「" + c.name + "」 " + String.join(" → ", c.states));
            c.transitions.forEach(t -> System.out.println("   " + (t.from.isEmpty() ? "開始" : t.from) + " → " + t.to + "  by " + textOf.getOrDefault(t.by, t.by)));
            for (CanvasRule r : c.rules)
                System.out.println("   rule" + (r.ask ? " (ask)" : "") + ": " + r.text + (r.ask ? "" : "  ← " + r.evidenceIds.stream().map(textOf::get).toList() + " / " + r.basis));
            for (CanvasRule r : c.policies) System.out.println("   policy: " + r.text + "  ← " + r.evidenceIds.stream().map(textOf::get).toList());
            System.out.println("   throughput: " + c.throughput.a + " | " + c.throughput.b + " | " + c.throughput.level + " / " + c.throughput.why);
            System.out.println("   size: " + c.size.a + " | " + c.size.b + " | " + c.size.level + " / " + c.size.why);
            AggregateCanvases.warnings(c).forEach(x -> System.out.println("   ⚠ " + x));
            check(c.states.size() >= 2 && c.states.size() <= 9, c.name + ": 2–9 states");
            check(c.rules.stream().filter(r -> !r.ask).allMatch(r -> !r.evidenceIds.isEmpty() && mine.containsAll(r.evidenceIds)), c.name + ": every rule cites stickies of its own wall");
            check(c.policies.stream().allMatch(r -> !r.evidenceIds.isEmpty() && onBoard.containsAll(r.evidenceIds)), c.name + ": every policy cites stickies");
            check(c.commands.size() == w.pairs().size() && c.eventIds.size() == w.events().size(), c.name + ": commands and events are the board's");
            check(c.transitions.stream().allMatch(t -> t.by.isEmpty() || mine.contains(t.by)), c.name + ": transitions name its own commands or events");
            List<ActionRow> rows = AggregateCanvases.rows(s, c);
            check(rows.size() <= 5 && rows.stream().allMatch(r -> r.getComponents().size() <= 5), c.name + ": at most 5 rows of 5 buttons");
            check(rows.stream().flatMap(r -> r.getComponents().stream()).allMatch(x -> ((Button) x).getId().length() <= 100), c.name + ": button ids fit Discord");
            check(layoutOk(c), c.name + ": layout fits (cells don't overlap, text and notes inside their cells)");
        }
        Files.writeString(out.resolve("discord-1.txt"), msg.texts.get(0));
        System.out.println("\n--- what the thread shows for the first canvas ---\n" + msg.texts.get(0));

        System.out.println("\n=== 3. people decide ===");
        AggregateCanvas c0 = drafts.get(0);
        System.out.println("stranger → " + storm.onButton(s, "nobody", "路人", Bench.press(s, "cv", c0.id, "r", "0", "y")).ephemeral());
        ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult r = storm.onButton(s, "p1", "小明", Bench.press(s, "cv", c0.id, "r", "0", "y"));
        System.out.println("小明 rule 1 是 → " + r.ephemeral() + " / " + r.append() + " / clear all: " + r.clearButtons());
        int no = -1;
        for (int i = 1; i < c0.rules.size(); i++) if (!c0.rules.get(i).ask) no = i;
        if (no > 0) System.out.println("小明 rule " + (no + 1) + " 不是 → " + storm.onButton(s, "p1", "小明", Bench.press(s, "cv", c0.id, "r", String.valueOf(no), "n")).append());
        System.out.println("小明 流量 高 → " + storm.onButton(s, "p1", "小明", Bench.press(s, "cv", c0.id, "t", "HIGH")).append());
        System.out.println("小明 presses draw → " + storm.onButton(s, "p1", "小明", Bench.press(s, "cv", c0.id, "apply")).ephemeral());
        AggregateCanvas c3 = drafts.get(3);
        System.out.println("facilitator skips 「" + c3.name + "」 → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "cv", c3.id, "skip")).append());
        s = store.byId(s.id).get();
        c0 = s.canvases.get(0);
        check("YES".equals(c0.rules.get(0).answer) && "p1".equals(c0.rules.get(0).answeredBy), "rule answer stored with who");
        check(no < 0 || "NO".equals(c0.rules.get(no).answer), "a rule said no to is dropped");
        check("HIGH".equals(c0.throughput.levelNow()) && AggregateCanvases.warnings(c0).stream().anyMatch(x -> x.startsWith("流量高")), "picking 高 adds the conflict question");
        check("SKIPPED".equals(s.canvases.get(3).status), "skipped canvas");
        System.out.println("skipped again → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "cv", c3.id, "apply")).ephemeral());

        System.out.println("\n=== 4. draw two canvases ===");
        miro.calls.clear();
        r = storm.onButton(s, "fac", "主持人", Bench.press(s, "cv", c0.id, "apply"));
        System.out.println("draw 「" + c0.name + "」 → " + r.ephemeral() + " / " + r.append() + " / clear all: " + r.clearButtons());
        s = store.byId(s.id).get();
        c0 = s.canvases.get(0);
        String f0 = c0.frameId;
        miro.calls.stream().limit(4).forEach(x -> System.out.println("  miro " + x));
        miro.calls.stream().filter(x -> x.startsWith("createText")).limit(3).forEach(x -> System.out.println("  miro " + x.substring(0, Math.min(200, x.length()))));
        JSONObject frame0 = miro.items.get(f0);
        check(frame0 != null && frame0.getJSONObject("data").getString("title").equals("Aggregate Design Canvas：" + c0.name), "a frame of its own, titled for the canvas");
        check(frame0.getJSONObject("position").getDouble("y") - frame0.getJSONObject("geometry").getDouble("height") / 2 > wallH, "placed below the design wall");
        AggregateCanvases.Layout lay = AggregateCanvases.layout(c0);
        StringBuilder lj = new StringBuilder("{\"width\":" + lay.width() + ",\"height\":" + lay.height() + ",\"items\":[");
        for (AggregateCanvases.Item it : lay.items())
            lj.append(new JSONObject().put("kind", it.kind()).put("text", it.text()).put("color", it.color() == null ? "" : it.color())
                    .put("x", it.x()).put("y", it.y()).put("w", it.width()).put("h", it.height()).put("font", it.fontSize())).append(",");
        lj.setLength(lj.length() - 1);
        Files.writeString(out.resolve("layout-1.json"), lj.append("]}").toString());
        check(miro.in(f0).size() == lay.items().size(), "every layout item drawn (" + miro.in(f0).size() + ")");
        check(c0.noteIds.size() == c0.commands.size() + c0.eventIds.size(), "commands and events copied as stickies");
        insideFrame(miro, f0);
        String drawn = String.join("\n", miro.in(f0).stream().filter(o -> o.getString("type").equals("text")).map(o -> o.getJSONObject("data").getString("content")).toList());
        if (no > 0) check(!drawn.contains(esc(c0.rules.get(no).text)), "the rule said no to is not drawn");
        check(drawn.contains("衝突機會：高"), "the level people picked is drawn");
        check(drawn.contains("CC BY-SA 4.0"), "credit on the canvas");
        boolean anyAsk = c0.rules.stream().anyMatch(AggregateCanvases::pending);
        check(!anyAsk || drawn.contains("（待確認）"), "unanswered questions drawn as 待確認");
        check(reader.read(s).ofType(StickyType.EVENT).size() == boardEvents, "the copies on the canvas are not read as part of the wall");

        AggregateCanvas c1 = s.canvases.get(1);
        int beforeC1 = miro.items.size();
        r = storm.onButton(s, "fac", "主持人", Bench.press(s, "cv", c1.id, "apply"));
        s = store.byId(s.id).get();
        c1 = s.canvases.get(1);
        JSONObject frame1 = miro.items.get(c1.frameId);
        double right0 = frame0.getJSONObject("position").getDouble("x") + frame0.getJSONObject("geometry").getDouble("width") / 2;
        check(frame1.getJSONObject("position").getDouble("x") - frame1.getJSONObject("geometry").getDouble("width") / 2 >= right0 + 300, "second canvas to the right of the first");

        System.out.println("\n=== 5. undo the second ===");
        System.out.println(storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        check(!miro.items.containsKey(frame1.getString("id")) && miro.items.size() == beforeC1, "frame and everything in it gone");
        check("PROPOSED".equals(s.canvases.get(1).status), "the canvas is a proposal again");

        System.out.println("\n=== 6. [重新起草這個] on " + c0.name + ", and draw it: it replaces the old one in the same frame ===");
        Set<String> oldIds = new HashSet<>(c0.noteIds);
        oldIds.addAll(c0.itemIds);
        t0 = System.currentTimeMillis();
        System.out.println("小明 → " + storm.onButton(s, "p1", "小明", Bench.press(s, "agg", "canvas", c0.groupId)).ephemeral()
                + " (" + (System.currentTimeMillis() - t0) + " ms)");
        s = store.byId(s.id).get();
        AggregateCanvas redo = s.canvases.get(s.canvases.size() - 1);
        check(redo.groupId.equals(c0.groupId) && "PROPOSED".equals(redo.status), "a new draft for the same Aggregate");
        AggregateCanvas c0now = c0, redoNow = redo;
        check(redoNow.rules.stream().allMatch(x -> c0now.rules.stream().noneMatch(o -> o.text.equals(x.text) && o.answer != null) || x.answer != null)
                && "HIGH".equals(redoNow.throughput.levelNow()), "earlier answers carried over to the new draft");
        check(AggregateCanvases.rows(s, redoNow).stream().flatMap(x -> x.getComponents().stream())
                .noneMatch(x -> ((Button) x).getId().contains(":r:0:") && "YES".equals(redoNow.rules.get(0).answer)), "no buttons for rules already answered");
        r = storm.onButton(s, "fac", "主持人", Bench.press(s, "cv", redo.id, "apply"));
        s = store.byId(s.id).get();
        redo = s.canvases.get(s.canvases.size() - 1);
        check(f0.equals(redo.frameId), "drawn in the old frame");
        check(oldIds.stream().noneMatch(miro.items::containsKey), "old contents deleted");
        check("REPLACED".equals(s.canvases.get(0).status), "old canvas marked replaced");
        check(miro.in(f0).size() == AggregateCanvases.layout(redo).items().size(), "only the new contents in the frame");
        System.out.println("undo → " + storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        AggregateCanvas back = s.canvases.get(0);
        check("DRAWN".equals(back.status), "old canvas drawn again");
        List<String> backIds = new ArrayList<>(back.noteIds);
        backIds.addAll(back.itemIds);
        check(backIds.size() == oldIds.size() && backIds.stream().allMatch(miro.items::containsKey), "old contents re-created and the session points at them");
        check(miro.in(f0).size() == oldIds.size(), "frame holds the old contents only");

        System.out.println("\n=== 7. export: backlog with the kept rules (real LLM) ===");
        int callsBefore = client.calls.size();
        System.out.println(storm.exportBacklog(s));
        String[] backlogCall = client.calls.get(client.calls.size() - 1);
        check(client.calls.size() == callsBefore + 1 && backlogCall[1].contains("<rules>[{"), "the kept rules go to the backlog draft");
        Files.writeString(out.resolve("backlog-input.txt"), backlogCall[1]);
        Files.writeString(out.resolve("backlog-output.json"), new JSONObject(backlogCall[2]).toString(1));
        check(Files.exists(out.resolve("aggregate-canvases.md")), "canvases exported as Markdown");
        Map<String, List<String>> byCmd = AggregateCanvases.rulesByCommand(s.canvases);
        byCmd.forEach((cmd, rs) -> System.out.println("rules for " + textOf.get(cmd) + ": " + rs));
        check(byCmd.size() < s.canvases.stream().filter(x -> !"SKIPPED".equals(x.status)).mapToInt(x -> x.commands.size()).sum(), "rules go to the commands they are about, not to every command");
        JSONObject bo = new JSONObject(backlogCall[2]);
        for (int i = 0; i < bo.getJSONArray("stories").length(); i++) {
            JSONObject st = bo.getJSONArray("stories").getJSONObject(i);
            if (back.commands.stream().anyMatch(p -> p.commandId.equals(st.getString("commandId"))))
                System.out.println("  " + textOf.get(st.getString("commandId")) + ": " + st.getJSONArray("criteria"));
        }

        System.out.println("\n=== 8. close ===");
        System.out.println(storm.close(store.byId(s.id).get(), "fac"));
        Optional<Version> v = store.version("招募 Software Design v1");
        check(v.isPresent() && !v.get().canvases.isEmpty(), "the version keeps the canvases");
        if (v.isPresent()) {
            String md = StormExporter.markdown(v.get(), Map.of());
            int at = md.indexOf("## Aggregate 設計畫布");
            check(at >= 0, "version Markdown lists the canvases");
            if (at >= 0) System.out.println(md.substring(at, Math.min(md.length(), at + 600)));
        }
    }

    static String esc(String t) {
        return t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Cells don't overlap; each text and note sits inside a cell; everything inside the frame. */
    static boolean layoutOk(AggregateCanvas c) {
        AggregateCanvases.Layout l = AggregateCanvases.layout(c);
        List<AggregateCanvases.Item> boxes = l.items().stream().filter(i -> i.kind().equals("box")).toList();
        for (int i = 0; i < boxes.size(); i++)
            for (int j = i + 1; j < boxes.size(); j++) if (overlap(boxes.get(i), boxes.get(j))) return false;
        for (AggregateCanvases.Item it : l.items()) {
            if (it.x() - it.width() / 2 < 0 || it.x() + it.width() / 2 > l.width() || it.y() - it.height() / 2 < 0 || it.y() + it.height() / 2 > l.height())
                return false;
            if (it.kind().equals("box") || it.kind().equals("credit") || it.text().startsWith("Aggregate：")) continue;
            if (boxes.stream().noneMatch(b -> inside(it, b))) return false;
        }
        return true;
    }

    static boolean overlap(AggregateCanvases.Item a, AggregateCanvases.Item b) {
        return Math.abs(a.x() - b.x()) < (a.width() + b.width()) / 2 && Math.abs(a.y() - b.y()) < (a.height() + b.height()) / 2;
    }

    static boolean inside(AggregateCanvases.Item it, AggregateCanvases.Item b) {
        return it.x() - it.width() / 2 >= b.x() - b.width() / 2 && it.x() + it.width() / 2 <= b.x() + b.width() / 2
                && it.y() - it.height() / 2 >= b.y() - b.height() / 2 && it.y() + it.height() / 2 <= b.y() + b.height() / 2;
    }

    static void insideFrame(Miro miro, String frameId) {
        JSONObject geo = miro.items.get(frameId).getJSONObject("geometry");
        double w = geo.getDouble("width"), h = geo.getDouble("height");
        int outside = 0;
        for (JSONObject o : miro.in(frameId)) {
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

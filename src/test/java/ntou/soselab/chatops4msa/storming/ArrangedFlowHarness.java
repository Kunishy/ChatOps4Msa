package ntou.soselab.chatops4msa.storming;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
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
 * The flow diagram of a wall the bot arranged itself (arranged-wall.json: a real Big Picture wall after
 * /storming timeline arrange, with phase titles, a row of what has no place yet, and many events written twice).
 */
public class ArrangedFlowHarness {

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("arranged-flow");
        Path out = Bench.outDir();
        FlowChartHarness.out = out;
        StandardEnvironment env = Bench.env(dataDir);
        StormStore store = new StormStore(env);
        FlowChartHarness.Miro miro = new FlowChartHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        FlowChartHarness.Messenger msg = new FlowChartHarness.Messenger();
        RecordedLlm client = new RecordedLlm(env);
        StormLlm llm = new StormLlm(client, new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        JsonNode root = FlowHarness.OM.readTree(new File(Bench.board("arranged-wall.json")));
        for (JsonNode f : root.get("frames"))
            miro.addFrame(f.get("id").asText(), f.get("title").asText(), f.get("x").asDouble(), f.get("y").asDouble(),
                    f.get("width").asDouble(), f.get("height").asDouble());
        FlowHarness.OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        }).forEach(miro::addSticky);
        for (JsonNode t : root.get("texts"))
            miro.items.put(t.get("id").asText(), new JSONObject().put("id", t.get("id").asText()).put("type", "text")
                    .put("data", new JSONObject().put("content", t.get("content").asText()))
                    .put("position", new JSONObject().put("x", t.get("x").asDouble()).put("y", t.get("y").asDouble()))
                    .put("geometry", new JSONObject().put("width", t.get("width").asDouble()))
                    .put("parent", new JSONObject().put("id", t.get("parentFrameId").asText())));

        Session s = storm.start("g", "c", "t-arr", "fac", "主持人", "招募流程", "board-1", "hr招聘",
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        s = store.byId(s.id).get();
        s.workFrameId = "F0";
        s.scope = new Scope();
        s.scope.focus = "hr招聘";
        s.scope.start = "職缺需求已確認";
        s.scope.end = "錄取通知已寄出";
        s.scope.includes = new ArrayList<>(List.of("職缺發布", "履歷收集", "面試安排", "錄取決策"));
        s.scope.excludes = new ArrayList<>(List.of("新人報到", "員工培訓"));
        s.scope.status = "CONFIRMED";
        s.step = Step.PM_FLOW;
        store.save(s);

        System.out.println("=== 1. reading an arranged wall ===");
        FlowWall.Wall w = FlowWall.wall(reader.read(s), reader.texts(s));
        for (int c = 0; c < w.columns().size(); c++)
            System.out.println("  " + (c + 1) + " " + w.columns().get(c).stream().map(x -> x.id() + " " + x.event().text.replace("\n", " ")
                    + (x.actor() == null ? "" : "〔" + x.actor().text + "〕")).toList());
        System.out.println("  phases " + w.phases());
        w.warnings().forEach(x -> System.out.println("  ⚠ " + x));
        check(w.columns().size() == 51 && w.steps().size() == 62, "51 columns and 62 events on the timeline (" + w.columns().size() + ", " + w.steps().size() + ")");
        List<String> texts = w.steps().stream().map(x -> x.event().text).toList();
        check(texts.stream().noneMatch(x -> List.of("104", "Google Calendar", "客戶簽約", "系統要快", "流程很亂").contains(x)) && w.warnings().stream().anyMatch(x -> x.contains("13 張")),
                "the row under the timeline is not part of the process, and people are told");
        check(w.phases().size() == 5 && w.phases().get(0).name().startsWith("1.") && w.phases().get(4).last() == 50, "five phases from the titles on the board");
        check(w.people().stream().noneMatch(x -> x.text.contains("開會") || x.text.contains("已寄出")), "yellow stickies that name no one are not people");
        check(w.steps().get(0).actor() == null && w.steps().stream().filter(x -> x.event().text.startsWith("錄取已決定")).allMatch(x -> "用人主管".equals(x.actor().text)),
                "a person counts for the events of their own column only");
        FlowWall.Wall untitled = FlowWall.wall(reader.read(s));
        check(untitled.steps().size() == 75 && untitled.phases().isEmpty(), "a wall without phase titles is read whole");

        System.out.println("=== 1b. what may be the same thing ===");
        for (String[] p : new String[][]{{"預算核准了", "職缺預算已核准"}, {"履歷已收到", "收到履歷了"}, {"面試已安排", "已約好面試"}, {"發 offer", "Offer 已發出"}, {"建立職缺", "職缺已建立"}, {"付款成功", "付款已成功！"}})
            check(FlowPlan.alike(p[0], p[1]) && FlowPlan.alike(p[1], p[0]), p[0] + " / " + p[1] + ": may be");
        for (String[] p : new String[][]{{"面試邀請已發送", "面試提醒已發送"}, {"面試邀請已發送", "時段已確認"}, {"發票已開立", "商品已包裝"}})
            check(!FlowPlan.alike(p[0], p[1]), p[0] + " / " + p[1] + ": cannot be");

        System.out.println("=== 1c. without the LLM ===");
        FlowChart alone = FlowPaths.build(w, null, "招募").chart();
        FlowChartHarness.valid(alone, 62, "no LLM");
        FlowChartHarness.laidOut(alone, FlowDrawing.layout(alone), "no LLM");
        check(alone.nodes.stream().filter(x -> "ACTION".equals(x.kind) && !x.side).noneMatch(x -> PhaseChecks.branch(x.eventText)), "no LLM: no exception on the main line");

        System.out.println("=== 2. the draft (INPUT → OUTPUT) ===");
        client.calls.clear();
        System.out.println(storm.flowDraft(s, "fac", null));
        for (String[] call : client.calls) {
            System.out.println("--- INPUT (user part)\n" + call[1] + "\n--- OUTPUT (" + call[3] + " ms)\n" + new JSONObject(call[2]).toString());
        }
        s = store.byId(s.id).get();
        FlowChart c = s.flows.get(s.flows.size() - 1);
        System.out.println("checked: " + (client.calls.isEmpty() ? "" : FlowPaths.check(w, new JSONObject(client.calls.get(0)[2]), true)));
        System.out.println("--- Discord\n" + msg.texts.get(msg.texts.size() - 1));
        FlowDrawing.Layout l = FlowDrawing.layout(c);
        int events = (int) c.nodes.stream().filter(x -> "ACTION".equals(x.kind)).count();
        FlowChartHarness.valid(c, events, "draft");
        FlowChartHarness.laidOut(c, l, "draft");
        Map<String, FlowNode> by = new HashMap<>();
        c.nodes.stream().filter(x -> x.eventText != null).forEach(x -> by.put(x.eventText, x));
        List<String> main = c.nodes.stream().filter(x -> "ACTION".equals(x.kind) && !x.side).map(x -> x.eventText).toList();
        check(c.byLlm && main.stream().noneMatch(PhaseChecks::branch), "no exception on the main line");
        check(!by.containsKey("員工已報到") && !by.containsKey("試用期已開始") && by.containsKey("錄取通知已發出"), "only the confirmed range");
        check(by.containsKey("職缺預算已核准") != by.containsKey("預算核准了") && by.containsKey("履歷已收到") != by.containsKey("收到履歷了"), "the same thing written twice is one box");
        check(by.containsKey("面試邀請已發送") && by.containsKey("面試提醒已發送") && by.containsKey("時段已確認"), "different things in one column are not merged");
        check(FlowChartHarness.outOf(c, by.get("候選人已退件").id).equals(by.get("退件信寄出").id), "the rejection letter follows the rejection");
        check(c.phases.size() == 4 && l.boxes().stream().filter(x -> "phase".equals(x.kind())).count() == 4, "four phases drawn, one under the other: " + c.phases);
        check(l.width() < 7000, "narrow enough to read (" + Math.round(l.width()) + ", one row was 28900)");
        check(c.lanes.stream().allMatch(x -> List.of("人資", "系統", "用人主管", "Email", "IT 支援", "面試官", "新進員工").contains(x.name)), "lanes are people and systems: " + c.lanes.stream().map(x -> x.name).toList());
        check(by.values().stream().filter(x -> x.eventText.startsWith("面試官")).allMatch(x -> "面試官".equals(lane(c, x))), "面試官填完 Excel is done by 面試官");
        check("人資".equals(lane(c, by.get("背景調查已完成"))), "背景調查 is finished by who started it");

        System.out.println("=== 3. drawing it ===");
        var pressed = storm.onButton(s, "fac", "主持人", Bench.press(s, "fl", c.id, "apply"));
        System.out.println(pressed.ephemeral() + " / " + pressed.append());
        s = store.byId(s.id).get();
        FlowChartHarness.drawn(miro, s.flows.get(s.flows.size() - 1), l, "on the board");
        check(FlowWall.wall(reader.read(s), reader.texts(s)).phases().size() == 5, "the diagram's own titles are not read as phases of the wall");
        Files.writeString(out.resolve("layout.json"), dump(l));
        System.out.println("layout " + Math.round(l.width()) + "×" + Math.round(l.height()));
    }

    static String lane(FlowChart c, FlowNode n) {
        return c.lanes.stream().filter(x -> x.id.equals(n.lane)).map(x -> x.name).findFirst().orElse("");
    }

    /** The layout as a file, to look at it as a picture. */
    static String dump(FlowDrawing.Layout l) {
        JSONArray boxes = new JSONArray(), arrows = new JSONArray();
        for (FlowDrawing.Box x : l.boxes())
            boxes.put(new JSONObject().put("kind", x.kind()).put("key", x.key()).put("shape", String.valueOf(x.shape())).put("text", x.text())
                    .put("bold", x.bold()).put("fill", String.valueOf(x.fill())).put("border", String.valueOf(x.border())).put("fs", x.fontSize())
                    .put("x", x.x()).put("y", x.y()).put("w", x.width()).put("h", x.height()));
        for (FlowDrawing.Arrow x : l.arrows())
            arrows.put(new JSONObject().put("from", x.from()).put("to", x.to()).put("fs", x.fromSide()).put("ts", x.toSide())
                    .put("cap", x.caption() == null ? "" : x.caption()).put("at", x.captionAt()));
        return new JSONObject().put("w", l.width()).put("h", l.height()).put("boxes", boxes).put("arrows", arrows).toString();
    }
}

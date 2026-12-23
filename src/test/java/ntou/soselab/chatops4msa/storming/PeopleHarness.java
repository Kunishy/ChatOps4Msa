package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.PeoplePlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.bigpicture.TimelineLayout;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Proposals;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowRoles;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowWall;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.json.JSONObject;
import org.springframework.core.env.StandardEnvironment;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * The real StormingService and the real LLM, Discord and Miro faked: (A) 人員與外部系統 on the messy Big Picture
 * board laid out by a stored timeline: the AI's draft, a suggestion, [貼到白板], undo; (B) Process Modelling's range
 * card; (C) flow chart lanes from the people stickies on the PM wall. Prints every LLM input and output.
 * usage: PeopleHarness snapshot.json plan.json pmwall.json application.properties dataDir
 */
public class PeopleHarness {
    static final ObjectMapper OM = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** Prints like the other harnesses and keeps every post (text and button labels) to check. */
    static class Messenger extends FlowChartHarness.Messenger {
        final List<String> all = new ArrayList<>();

        List<String> posts() {
            return all;
        }

        @Override
        public void post(Session s, String text) {
            all.add(text);
            super.post(s, text);
        }

        @Override
        public void post(Session s, String text, List<net.dv8tion.jda.api.interactions.components.buttons.Button> bs) {
            StringBuilder sb = new StringBuilder(text);
            for (var b : bs) sb.append("［").append(b.getLabel()).append("］");
            all.add(sb.toString());
            super.post(s, text, bs);
        }

        @Override
        public void postRows(Session s, String text, List<net.dv8tion.jda.api.interactions.components.ActionRow> rs) {
            all.add(text);
            super.postRows(s, text, rs);
        }

        @Override
        public void dm(String id, String text) {
            System.out.println("  [dm " + id + "] " + text);
        }
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("people");
        String snapshot = Bench.board("bp-wall.json");
        String planFile = Bench.board("bp-plan.json");
        String pmwall = Bench.board("pm-wall.json");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        FlowChartHarness.Miro miro = new FlowChartHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        Messenger msg = new Messenger();
        RecordedLlm client = new RecordedLlm(env);
        StormLlm llm = new StormLlm(client, new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        // ---------------------------------------------------------------- A. Big Picture board, laid out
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
        double fw = lay.growsFrame() ? lay.newWidth() : 6600, fh = lay.growsFrame() ? lay.newHeight() : 1900;
        miro.addFrame(bpFrame, "Big Picture 牆", fw / 2, fh / 2, fw, fh);
        board.forEach(miro::addSticky);
        System.out.println("board: " + board.size() + " stickies, frame " + Math.round(fw) + "×" + Math.round(fh)
                + ", people already on it: " + board.stream().filter(x -> "yellow".equals(x.color)).map(x -> x.text).toList());

        System.out.println("\n=== A1. entering 人員與外部系統: the AI's draft ===");
        Session s = storm.start("g", "c", "t-bp", "fac", "主持人", "招募 Big Picture", "board-1", "招募：從提出用人需求到新人報到",
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        System.out.println(storm.join(s, "p1", "小明", null, null));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        s = store.byId(s.id).get();
        s.step = Step.BP_TIMELINE;
        s.timeline = TimelinePlan.withSeen(plan.toJson(), board);
        store.save(s);
        client.calls.clear();
        long t0 = System.currentTimeMillis();
        System.out.println("next → " + Bench.next(storm, s, "fac") + " (" + (System.currentTimeMillis() - t0) + " ms)");
        printCalls(client, "draft_people");
        Proposal p1 = openPeople(store, s);
        check(p1 != null, "a people draft is open");
        String draftPost = msg.posts().stream().filter(x -> x.contains("AI 先猜了")).reduce((x, y) -> y).orElse("");
        check(draftPost.contains("👤") && draftPost.contains("［貼到白板］") && draftPost.contains("［提出修改］") && draftPost.contains("［我們自己貼］"),
                "posted with 👤 and the three buttons");
        check(miro.items.values().stream().noneMatch(o -> o.getString("id").startsWith("N")), "nothing put on the board yet");
        PeoplePlan.Draft d1 = PeoplePlan.Draft.fromJson(p1.text);
        check(!d1.people().isEmpty() && d1.people().size() <= 6, "2–6 people in the draft (" + d1.people() + ")");
        check(d1.rows().stream().allMatch(r -> byId.containsKey(r.event())), "every row is an event on the board");

        System.out.println("\n=== A2. who may press what ===");
        System.out.println("小明 presses [貼到白板] → " + storm.onButton(s, "p1", "小明", Bench.press(s, "pp", p1.id, "apply")).ephemeral());
        check(openPeople(store, s) != null && openPeople(store, s).id.equals(p1.id), "a participant cannot put it on the board");
        System.out.println("stranger suggests → " + Bench.fill(storm, s, "nobody", "路人", Bench.press(s, "pp", p1.id, "edit"), "全部都是 HR"));

        System.out.println("\n=== A3. 小明 suggests a change ===");
        client.calls.clear();
        String suggestion = "面試是面試官安排和進行的，不是 HR；履歷是從 104 人力銀行進來的。";
        t0 = System.currentTimeMillis();
        String suggested = Bench.fill(storm, s, "p1", "小明", Bench.press(s, "pp", p1.id, "edit"), suggestion);
        check(suggested.equals("✅ 小明 提出修改，新的版本在下面"), "the message says who suggested");
        System.out.println("小明 → " + suggested
                + " (" + (System.currentTimeMillis() - t0) + " ms)");
        printCalls(client, "draft_people");
        Proposal p2 = openPeople(store, s);
        check(p2 != null && !p2.id.equals(p1.id), "a new draft replaces the old one");
        PeoplePlan.Draft d2 = PeoplePlan.Draft.fromJson(p2.text);
        List<String> interviews = d2.rows().stream().filter(r -> byId.get(r.event()).text.contains("面試")).map(r -> byId.get(r.event()).text + "→" + r.who()).toList();
        System.out.println("面試 events now: " + interviews);
        check(d2.systems().stream().anyMatch(x -> x.contains("人力銀行")), "人力銀行 is a system now (" + d2.systems() + ")");
        check(d2.systems().stream().noneMatch(x -> x.contains("資料庫") || x.contains("人才庫")), "the team's own database is not an outside system");
        check(store.byId(s.id).get().decisions.stream().anyMatch(x -> "PEOPLE_SUGGEST".equals(x.type)), "the suggestion is recorded");
        System.out.println("old draft's [貼到白板] → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "pp", p1.id, "apply")).ephemeral());

        System.out.println("\n=== A4. the facilitator puts it on the board ===");
        miro.calls.clear();
        ButtonResult applied = storm.onButton(s, "fac", "主持人", Bench.press(s, "pp", p2.id, "apply"));
        System.out.println("→ " + applied.ephemeral() + " / append: " + applied.append() + " / clear: " + applied.clearButtons());
        miro.calls.stream().limit(6).forEach(c -> System.out.println("  miro " + c));
        List<JSONObject> made = miro.items.values().stream().filter(o -> o.getString("id").startsWith("N")).toList();
        long yellow = made.stream().filter(o -> "yellow".equals(o.getJSONObject("style").getString("fillColor"))).count();
        long light = made.stream().filter(o -> "light_yellow".equals(o.getJSONObject("style").getString("fillColor"))).count();
        System.out.println("made: " + yellow + " people, " + light + " systems");
        PeoplePlan.Placement expected = PeoplePlan.place(d2, board, Map.of(bpFrame, new BoardReader.Frame(bpFrame, "", fw / 2, fh / 2, fw, fh)));
        check(made.size() == expected.stickies().size() && made.size() > 0, "every planned sticky made (" + made.size() + ")");
        check(openPeople(store, s) == null, "the draft is settled");
        JSONObject frame = miro.items.get(bpFrame);
        double nh = frame.getJSONObject("geometry").getDouble("height");
        boolean inside = true, below = true, apart = true;
        List<double[]> boxes = new ArrayList<>();
        for (JSONObject o : miro.items.values()) {
            if (!"sticky_note".equals(o.getString("type"))) continue;
            double x = o.getJSONObject("position").getDouble("x"), y = o.getJSONObject("position").getDouble("y");
            double w = o.getJSONObject("geometry").getDouble("width"), h = o.getJSONObject("geometry").optDouble("height", w * 1.15);
            boxes.add(new double[]{x - w / 2, y - h / 2, x + w / 2, y + h / 2, o.getString("id").startsWith("N") ? 1 : 0});
            if (o.getString("id").startsWith("N") && (y + h / 2 > nh || x - w / 2 < 0 || x + w / 2 > frame.getJSONObject("geometry").getDouble("width"))) inside = false;
        }
        for (PeoplePlan.New n : expected.stickies()) {
            Sticky e = byId.get(n.event());
            if (n.y() <= e.y || Math.abs(n.x() - e.x) > e.width / 2) below = false;
        }
        for (int i = 0; i < boxes.size(); i++)
            for (int j = i + 1; j < boxes.size(); j++) {
                double[] p = boxes.get(i), q = boxes.get(j);
                if ((p[4] == 1 || q[4] == 1) && p[0] < q[2] - 1 && q[0] < p[2] - 1 && p[1] < q[3] - 1 && q[1] < p[3] - 1) apart = false;
            }
        check(inside, "every new sticky inside the frame (frame now " + Math.round(nh) + " high)");
        check(below, "each under its own event");
        check(apart, "no new sticky covers another sticky");
        String history = storm.history(s);
        check(history.contains("把人員和外部系統貼到白板"), "history names it");

        System.out.println("\n=== A5. undo ===");
        System.out.println(storm.undo(s, "fac"));
        check(miro.items.values().stream().noneMatch(o -> o.getString("id").startsWith("N")), "the new stickies are gone");
        check(Math.round(miro.items.get(bpFrame).getJSONObject("geometry").getDouble("height")) == Math.round(fh), "frame back to its height");
        check(openPeople(store, s) != null, "the draft is open again");

        System.out.println("\n=== A6. a name the column already has is not made again ===");
        storm.onButton(s, "fac", "主持人", Bench.press(s, "pp", openPeople(store, s).id, "apply"));
        BoardReader.BoardSnapshot after = reader.read(store.byId(s.id).get());
        PeoplePlan.Placement again = PeoplePlan.place(d2, after.stickies(), after.frames());
        check(again.stickies().isEmpty(), "placing the same draft again makes nothing");
        PeoplePlan.Input in2 = PeoplePlan.input(after.stickies(), s.timeline);
        check(in2.people().containsAll(d2.people()), "the AI is told the people now on the board");

        System.out.println("\n=== A7. [我們自己貼] and closing ===");
        Session s2 = store.byId(s.id).get();
        s2.step = Step.BP_TIMELINE;
        store.save(s2);
        Bench.next(storm, s2, "fac");
        Proposal p3 = openPeople(store, s);
        if (p3 != null) {
            System.out.println("[我們自己貼] → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "pp", p3.id, "skip")).append());
            check(openPeople(store, s) == null, "skipped: settled without touching the board");
        } else System.out.println("(nothing left to draft: " + msg.posts().get(msg.posts().size() - 2) + ")");

        // ---------------------------------------------------------------- B. Process Modelling range
        System.out.println("\n=== B1. Process Modelling opens with a range card ===");
        client.calls.clear();
        Session pm = storm.start("g", "c", "t-pm", "fac", "主持人", "招募 面試", "board-2", "面試安排：從履歷通過初篩到發出錄取通知",
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        printCalls(client, "draft_scope");
        pm = store.byId(pm.id).get();
        check(pm.scope != null && !pm.scope.start.isBlank() && !pm.scope.end.isBlank(), "a range is drafted (" + (pm.scope == null ? "" : pm.scope.line()) + ")");
        String card = msg.posts().stream().filter(x -> x.contains("這次的範圍")).reduce((x, y) -> y).orElse("");
        check(card.contains("**起點**") && card.contains("**終點**") && card.contains("［範圍確認］") && card.contains("［提出修改］"), "the card has start, end and the buttons");
        String opening = msg.posts().stream().filter(x -> x.startsWith("**招募 面試**")).findFirst().orElse("");
        check(!opening.contains("**主軸**"), "the opening card leaves the 主軸 to the range card");
        System.out.println(storm.join(pm, "p1", "小明", null, null));

        System.out.println("\n=== B2. a suggestion, then the facilitator confirms ===");
        client.calls.clear();
        String wanted = Bench.fill(storm, pm, "p1", "小明", Bench.press(pm, "sc", "edit"), "背景調查也要談；終點改成「候選人已接受 offer」。");
        System.out.println("小明 → " + wanted);
        check(wanted.equals("✅ 小明 提出修改，新的版本在下面"), "the message says who suggested");
        printCalls(client, "draft_scope");
        pm = store.byId(pm.id).get();
        check(pm.scope.end.contains("offer") || pm.scope.end.contains("Offer"), "the end follows the suggestion (" + pm.scope.end + ")");
        check(!pm.scope.confirmed(), "still to be confirmed");
        System.out.println("小明 confirms → " + storm.onButton(pm, "p1", "小明", Bench.press(pm, "sc", "confirm")).ephemeral());
        ButtonResult ok = storm.onButton(pm, "fac", "主持人", Bench.press(pm, "sc", "confirm"));
        System.out.println("主持人 confirms → " + ok.append());
        pm = store.byId(pm.id).get();
        check(pm.scope.confirmed(), "confirmed");
        String focus = new StormContextBuilder().base(pm).get("focus");
        System.out.println("what the AI is told from now on: " + focus);
        check(focus.contains("從「") && focus.contains(pm.scope.end), "later questions get the range");
        storm.onButton(pm, "fac", "主持人", Bench.press(pm, "mode", "NOVICE"));
        Bench.next(storm, store.byId(pm.id).get(), "fac");
        String startText = "📌 只寫「" + pm.scope.start;
        check(msg.posts().stream().anyMatch(x -> x.startsWith(startText)), "收集事件 reminds everyone of the range");

        System.out.println("\n=== B3. no 主軸 given: [寫主軸] first ===");
        client.calls.clear();
        Session pm2 = storm.start("g", "c", "t-pm2", "fac", "主持人", "招募 面試 2", "board-3", null,
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        check(client.calls.isEmpty() && msg.posts().stream().anyMatch(x -> x.contains("還沒寫主軸")), "asks for a 主軸, no AI call");
        String wrote = Bench.fill(storm, pm2, "fac", "主持人", Bench.press(pm2, "sc", "write"), "面試安排");
        System.out.println("主持人 writes → " + wrote);
        check(wrote.equals("✅ 主持人 寫了主軸"), "the message says it was written");
        check(store.byId(pm2.id).get().scope != null && "面試安排".equals(store.byId(pm2.id).get().focus), "the 主軸 is set and a range drafted");

        // ---------------------------------------------------------------- C. lanes from the people stickies
        System.out.println("\n=== C. 流程圖: lanes from the people on the wall ===");
        JsonNode pmRoot = OM.readTree(new File(pmwall));
        for (JsonNode f : pmRoot.get("frames"))
            miro.addFrame(f.get("id").asText(), f.get("title").asText(), f.get("x").asDouble(), f.get("y").asDouble(),
                    f.get("width").asDouble(), f.get("height").asDouble());
        // only the PM wall on this board
        miro.items.values().removeIf(o -> !o.getString("type").equals("frame") && !o.getString("id").startsWith("x"));
        miro.items.keySet().removeIf(k -> k.equals(bpFrame));
        List<Sticky> wall = OM.convertValue(pmRoot.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        // two people stickies taken off: 送出評分 and 背景調查 have nobody written on the wall
        wall.removeIf(x -> x.id.equals("a7") || x.id.equals("a8"));
        wall.forEach(miro::addSticky);
        miro.connectors.clear();
        for (JsonNode l : pmRoot.get("links"))
            miro.connectors.add(new JSONObject().put("id", l.get("id").asText())
                    .put("startItem", new JSONObject().put("id", l.get("fromId").asText()))
                    .put("endItem", new JSONObject().put("id", l.get("toId").asText())));
        Session fl = storm.start("g", "c", "t-fl", "fac", "主持人", "招募 面試流程", "board-4", "招募：面試這一段",
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        storm.join(fl, "p1", "小明", null, null);
        storm.onButton(fl, "fac", "主持人", Bench.press(fl, "mode", "NOVICE"));
        fl = store.byId(fl.id).get();
        fl.workFrameId = "F0";
        fl.step = Step.PM_EXCEPTIONS;
        store.save(fl);
        BoardReader.BoardSnapshot snap = reader.read(fl);
        FlowWall.Wall w = FlowWall.wall(snap);
        List<String> roles = FlowRoles.boardRoles(snap.stickies(), w);
        System.out.println("people on the wall → roles: " + roles);
        check(roles != null && roles.containsAll(List.of("HR", "候選人", "面試官", "用人主管")), "the people stickies are the roles");
        client.calls.clear();
        System.out.println("next → " + Bench.next(storm, fl, "fac"));
        printCalls(client, "flow_roles");
        FlowChart c = store.byId(fl.id).get().flows.stream().reduce((x, y) -> y).orElse(null);
        check(c != null && c.rolesFromBoard, "the chart's lanes came from the board");
        List<String> lanes = c == null ? List.of() : c.lanes.stream().map(l -> l.name).toList();
        System.out.println("lanes: " + lanes);
        check(!lanes.contains("還沒寫誰"), "no 「還沒寫誰」 lane");
        check(lanes.stream().filter(x -> !x.contains("系統")).allMatch(roles::contains), "only people from the wall as lanes");
        Map<String, String> wantLane = Map.of("e1", "HR", "e3", "候選人", "e6", "面試官", "e10", "用人主管");
        if (c != null) for (FlowNode nd : c.nodes) {
            if (nd.eventId == null) continue;
            String lane = c.lanes.stream().filter(l -> l.id.equals(nd.lane)).map(l -> l.name).findFirst().orElse("?");
            if (wantLane.containsKey(nd.eventId)) check(lane.equals(wantLane.get(nd.eventId)), nd.eventText + " stays with " + wantLane.get(nd.eventId) + " (" + lane + ")");
            if (List.of("e7", "e8", "e9").contains(nd.eventId)) System.out.println("  AI put 「" + nd.eventText + "」 → " + lane);
        }
        String chartPost = msg.posts().stream().filter(x -> x.contains("流程圖草稿")).reduce((x, y) -> y).orElse("");
        check(chartPost.contains("橫條照白板上的人員"), "the draft says where the lanes came from");
    }

    static Proposal openPeople(StormStore store, Session s) {
        return store.byId(s.id).get().proposals.stream().filter(x -> Proposals.PEOPLE.equals(x.kind) && !x.resolved).reduce((x, y) -> y).orElse(null);
    }

    static void printCalls(RecordedLlm client, String task) {
        for (String[] c : client.calls) {
            if (!c[0].contains(task.equals("draft_people") ? "人員" : task.equals("draft_scope") ? "範圍" : "泳道")) continue;
            String user = c[1];
            System.out.println("  ---- LLM INPUT (" + task + ", user part) ----");
            System.out.println("  " + user.replace("\n", "\n  "));
            System.out.println("  ---- LLM OUTPUT (" + c[3] + " ms) ----");
            System.out.println("  " + c[2]);
        }
    }

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }
}

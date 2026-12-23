package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Proposals;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.ContextPlan;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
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
import java.util.*;

/**
 * The real StormingService and the real LLM, Discord and Miro faked, on the Software Design wall (cv/sdwall.json):
 * (A) [提出修改] under an Aggregate candidate: the AI redoes the group, the facilitator accepts, events move;
 * (B) 劃邊界: the AI's bounded contexts, a suggestion, [採用], /storming context add, undo, export.
 * usage: DesignHarness sdwall.json application.properties dataDir
 */
public class DesignHarness {
    static final ObjectMapper OM = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    static void run() throws Exception {
        String dataDir = Bench.dataDir("design");
        String fixture = Bench.board("sd-wall.json");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        FlowChartHarness.Miro miro = new FlowChartHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        PeopleHarness.Messenger msg = new PeopleHarness.Messenger();
        RecordedLlm client = new RecordedLlm(env);
        StormLlm llm = new StormLlm(client, new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        JsonNode root = OM.readTree(new File(fixture));
        JsonNode fr = root.get("frame");
        double wallW = fr.get("width").asDouble(), wallH = fr.get("height").asDouble();
        miro.addFrame(fr.get("id").asText(), fr.get("title").asText(), wallW / 2, wallH / 2, wallW, wallH);
        List<Sticky> board = OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        board.forEach(miro::addSticky);
        Map<String, String> textOf = new HashMap<>();
        board.forEach(x -> textOf.put(x.id, x.text));
        for (JsonNode l : root.get("links"))
            miro.connectors.add(new JSONObject().put("id", l.get("id").asText())
                    .put("startItem", new JSONObject().put("id", l.get("fromId").asText()))
                    .put("endItem", new JSONObject().put("id", l.get("toId").asText())));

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
            g.status = g.name.equals("錄取") ? "PROPOSED" : "ACCEPTED";
            s.groups.add(g);
        }
        s.step = Step.SD_AGGREGATES;
        store.save(s);

        // ---------------------------------------------------------------- A. [提出修改] under a group
        System.out.println("\n=== A1. who may ask for a change ===");
        System.out.println("stranger → " + Bench.fill(storm, s, "nobody", "路人", Bench.press(s, "grp", "g4", "modify"), "全部放一起"));
        System.out.println("小明 rejects → " + Bench.fill(storm, s, "p1", "小明", Bench.press(s, "grp", "g4", "reject"), "不要"));
        check(group(store, s, "g4").status.equals("PROPOSED"), "nothing changed");
        System.out.println("小明 accepts → " + storm.onButton(s, "p1", "小明", Bench.press(s, "grp", "g4", "accept")).ephemeral());

        System.out.println("\n=== A2. 小明 asks the AI to take an event from 面試 and rename ===");
        client.calls.clear();
        String suggestion = "「面試結果已通知」其實是通知錄取結果，應該放進這一群；名稱改成「錄取與 offer」。";
        long t0 = System.currentTimeMillis();
        String r = Bench.fill(storm, s, "p1", "小明", Bench.press(s, "grp", "g4", "modify"), suggestion);
        System.out.println("小明 → " + r + " (" + (System.currentTimeMillis() - t0) + " ms)");
        printCalls(client, "revise_group");
        s = store.byId(s.id).get();
        check(r.equals("✅ 小明 提出修改，新的版本在下面"), "the message says who suggested");
        check(group(store, s, "g4").status.equals("REVISED"), "the old version is replaced");
        Group n = s.groups.stream().filter(g -> "g4".equals(g.revisedFrom)).findFirst().orElse(null);
        check(n != null && "PROPOSED".equals(n.status), "a new version waits for the facilitator");
        check(n != null && n.stickyIds.contains("s52"), "it took 面試結果已通知");
        check(n != null && n.name.contains("offer"), "renamed (" + (n == null ? "" : n.name) + ")");
        String post = msg.posts().stream().filter(x -> x.contains("AI 改好的版本")).reduce((x, y) -> y).orElse("");
        check(post.contains("從「面試」移過來") && post.contains("［接受］") && post.contains("［提出修改］") && post.contains("［拒絕］"),
                "the post says where the event comes from, with the three buttons");
        check(group(store, s, "g3").stickyIds.contains("s52"), "面試 still has it until the new version is accepted");
        System.out.println("old [接受] → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "grp", "g4", "accept")).ephemeral());
        System.out.println("history:\n" + storm.history(s));

        System.out.println("\n=== A3. undo the suggestion, ask again, accept ===");
        System.out.println(storm.undo(s, "p1"));
        check(group(store, s, "g4").status.equals("PROPOSED") && store.byId(s.id).get().groups.stream().noneMatch(g -> "g4".equals(g.revisedFrom)),
                "undo brings the old version back");
        Bench.fill(storm, s, "p1", "小明", Bench.press(s, "grp", "g4", "modify"), suggestion);
        Group n2 = store.byId(s.id).get().groups.stream().filter(g -> "g4".equals(g.revisedFrom) && "PROPOSED".equals(g.status)).findFirst().orElse(null);
        check(n2 != null, "asked again");
        ButtonResult acc = storm.onButton(s, "fac", "主持人", Bench.press(s, "grp", n2.id, "accept"));
        System.out.println("主持人 accepts → " + acc.append());
        s = store.byId(s.id).get();
        check(!group(store, s, "g3").stickyIds.contains("s52"), "面試結果已通知 left 面試");
        check(msg.posts().stream().anyMatch(x -> x.contains("事件跟著移過來")), "the thread says it moved");
        check(msg.posts().stream().anyMatch(x -> x.startsWith("規則檢查：")), "all decided: the rule check runs");

        // ---------------------------------------------------------------- B. bounded contexts
        System.out.println("\n=== B0. how the Aggregates lead into each other (no LLM) ===");
        List<Group> accepted = s.groups.stream().filter(g -> "ACCEPTED".equals(g.status)).toList();
        List<ContextPlan.Flow> flows = ContextPlan.flows(accepted, reader.read(s));
        flows.forEach(f -> System.out.println("  " + f));
        check(flows.stream().anyMatch(f -> f.from().equals("應徵") && f.to().equals("面試") && f.command().equals("安排面試")), "應徵 → 面試 through 通過初篩就安排面試");
        check(flows.stream().anyMatch(f -> f.to().equals("職缺") && f.command().equals("下架職缺")), "錄取 → 職缺 through 名額已滿就下架職缺");
        check(flows.stream().noneMatch(f -> f.from().equals(f.to())), "no flow inside one Aggregate");

        System.out.println("\n=== B1. entering 劃邊界: the AI's draft ===");
        s.step = Step.SD_CANVAS;
        store.save(s);
        client.calls.clear();
        t0 = System.currentTimeMillis();
        System.out.println("next → " + Bench.next(storm, s, "fac") + " (" + (System.currentTimeMillis() - t0) + " ms)");
        printCalls(client, "draft_contexts");
        Proposal p1 = open(store, s);
        check(p1 != null, "a context draft is open");
        ContextPlan.Draft d1 = p1 == null ? null : ContextPlan.Draft.fromJson(p1.text);
        Set<String> names = new HashSet<>(accepted.stream().map(g -> g.name).toList());
        check(d1 != null && placedOnce(d1, names), "every accepted Aggregate in exactly one context");
        String card = msg.posts().stream().filter(x -> x.contains("Bounded Context 草稿")).reduce((x, y) -> y).orElse("");
        check(card.contains("［採用］") && card.contains("［提出修改］"), "posted with [採用] and [提出修改]");
        check(store.byId(s.id).get().contexts.isEmpty(), "nothing set yet");

        System.out.println("\n=== B2. 小明 suggests, the AI redraws ===");
        client.calls.clear();
        String sug = "應徵和面試放一起，都是 HR 在跑的甄選流程；其他維持。";
        String suggested = Bench.fill(storm, s, "p1", "小明", Bench.press(s, "bc", p1.id, "edit"), sug);
        System.out.println("小明 → " + suggested);
        check(suggested.equals("✅ 小明 提出修改，新的版本在下面"), "the message says who suggested");
        printCalls(client, "draft_contexts");
        Proposal p2 = open(store, s);
        check(p2 != null && !p2.id.equals(p1.id), "a new draft replaces the old one");
        ContextPlan.Draft d2 = ContextPlan.Draft.fromJson(p2.text);
        Map<String, String> ctx2 = d2.contextOf();
        check(Objects.equals(ctx2.get("應徵"), ctx2.get("面試")), "應徵 and 面試 are together now (" + ctx2 + ")");
        check(placedOnce(d2, names), "still each Aggregate once");
        System.out.println("old [採用] → " + storm.onButton(s, "fac", "主持人", Bench.press(s, "bc", p1.id, "apply")).ephemeral());

        System.out.println("\n=== B3. [採用] ===");
        System.out.println("小明 → " + storm.onButton(s, "p1", "小明", Bench.press(s, "bc", p2.id, "apply")).ephemeral());
        check(store.byId(s.id).get().contexts.isEmpty(), "a participant cannot take it");
        ButtonResult took = storm.onButton(s, "fac", "主持人", Bench.press(s, "bc", p2.id, "apply"));
        System.out.println("主持人 → " + took.ephemeral() + " / " + took.append() + " / clear: " + took.clearButtons());
        s = store.byId(s.id).get();
        check(s.contexts.size() == d2.contexts().size(), "the contexts are set (" + s.contexts.size() + ")");
        check(s.decisions.stream().filter(x -> "CONTEXT".equals(x.type)).count() == d2.contexts().size(), "one CONTEXT decision each");
        String report = msg.posts().stream().filter(x -> x.startsWith("已採用")).reduce((x, y) -> y).orElse("");
        check(report.contains("```mermaid"), "the context map is posted");
        boolean apart = !Objects.equals(ctx2.get("錄取與 offer"), ctx2.get("職缺"));
        check(!apart || report.contains("「offer 已接受」讓「下架職缺」執行"), "the 錄取 → 職缺 crossing is named when they are apart");
        check(!report.contains("「履歷已通過初篩」讓"), "no crossing inside one context (應徵 and 面試 together)");
        check(open(store, s) == null, "the draft is settled");

        System.out.println("\n=== B4. /storming context add by hand ===");
        System.out.println("unknown → " + storm.contextAdd(s, "fac", "通知", "通知"));
        System.out.println("小明 → " + storm.contextAdd(s, "p1", "面試與評分", "面試"));
        String byHand = storm.contextAdd(s, "fac", "面試與評分", "面試");
        System.out.println("主持人 → " + byHand);
        s = store.byId(s.id).get();
        long holding = s.contexts.stream().filter(c -> c.groupNames.contains("面試")).count();
        check(holding == 1 && s.contexts.stream().anyMatch(c -> c.name.equals("面試與評分")), "面試 moved into its own context, in one place only");
        check(s.contexts.stream().noneMatch(c -> c.groupNames.isEmpty()), "no empty context left");

        System.out.println("\n=== B5. undo, export ===");
        System.out.println(storm.undo(s, "fac"));
        s = store.byId(s.id).get();
        check(s.contexts.stream().noneMatch(c -> c.name.equals("面試與評分")) && s.contexts.size() == d2.contexts().size(), "undo takes the hand-made one back");
        String md = ntou.soselab.chatops4msa.Service.EventStormingService.session.StormExporter.markdown(versionOf(s), Map.of());
        int i = md.indexOf("Bounded Context");
        System.out.println(i < 0 ? "(no contexts in the export)" : md.substring(i, Math.min(md.length(), i + 400)));
        check(i >= 0 && !md.contains("（REVISED）"), "the export lists the contexts, not the replaced group");
    }

    static Version versionOf(Session s) {
        Version v = new Version();
        v.id = s.name + " v1";
        v.sessionName = s.name;
        v.stage = s.stage;
        v.stickies = new ArrayList<>();
        v.groups = s.groups;
        v.contexts = s.contexts;
        v.canvases = s.canvases;
        return v;
    }

    static boolean placedOnce(ContextPlan.Draft d, Set<String> names) {
        List<String> all = d.contexts().stream().flatMap(c -> c.aggregates().stream()).toList();
        return all.size() == names.size() && new HashSet<>(all).equals(names);
    }

    static Group group(StormStore store, Session s, String id) {
        return store.byId(s.id).get().groups.stream().filter(g -> g.id.equals(id)).findFirst().orElseThrow();
    }

    static Proposal open(StormStore store, Session s) {
        return store.byId(s.id).get().proposals.stream().filter(x -> Proposals.CONTEXTS.equals(x.kind) && !x.resolved).reduce((x, y) -> y).orElse(null);
    }

    static void printCalls(RecordedLlm client, String task) {
        for (String[] c : client.calls) {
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

package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowPaths;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowRoles;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowText;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.FlowWall;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroTokenStore;
import org.json.JSONArray;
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
import java.util.function.Function;

/**
 * /storming uml roles:N — the facilitator says how many people take part, the LLM puts the steps in that many
 * roles (lanes). Part A checks the code around it without an LLM; part B ("llm") calls the real model and prints
 * every INPUT and OUTPUT.
 * usage: RolesHarness pmwall.json application.properties dataDir [llm]
 */
public class RolesHarness {
    static int llmMiss = 0, llmChecks = 0;

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    static void llmCheck(boolean ok, String what) {
        llmChecks++;
        if (!ok) llmMiss++;
        System.out.println((ok ? "  ok   " : "  MISS ") + what);
    }

    /** What the [填參與角色] form starts with. */
    static String prefill(StormingService storm, Session s, String flowId) {
        return storm.form(s, "fac", Bench.press(s, "fl", flowId, "roles")).value();
    }

    /** No paths from the LLM (the columns alone), roles as set. */
    static class FakeLlm extends StormLlm {
        JSONObject roles;
        final List<Integer> asked = new ArrayList<>();
        final List<List<String>> askedNames = new ArrayList<>();

        FakeLlm(Environment env, StormStore store) {
            super(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
        }

        @Override
        public JSONObject draft(Session s, String task, Map<String, String> values, Function<JSONObject, String> check) {
            return "flow".equals(task) ? null : super.draft(s, task, values, check);
        }

        @Override
        public JSONObject draftFlowRoles(Session s, int n, List<String> names, String columns, String assign, boolean unwrittenOnly, Function<JSONObject, String> check) {
            synchronized (asked) {
                asked.add(n);
                askedNames.add(names);
            }
            return roles == null || check.apply(roles) == null ? null : roles;
        }
    }

    static JSONObject roles(Object... nameThenSteps) {
        JSONArray rs = new JSONArray();
        for (int i = 0; i < nameThenSteps.length; i += 2)
            rs.put(new JSONObject().put("name", nameThenSteps[i]).put("steps", new JSONArray((List<?>) nameThenSteps[i + 1])));
        return new JSONObject().put("roles", rs);
    }

    static String laneOf(FlowChart c, String node) {
        FlowNode n = c.nodes.stream().filter(x -> x.id.equals(node)).findFirst().orElseThrow();
        return c.lanes.stream().filter(l -> l.id.equals(n.lane)).map(l -> l.name).findFirst().orElse("?");
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("roles");
        String fixture = Bench.board("pm-wall.json");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        FlowChartHarness.Miro miro = new FlowChartHarness.Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        FlowChartHarness.Messenger msg = new FlowChartHarness.Messenger();
        FakeLlm fake = new FakeLlm(env, store);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), fake, msg, miro,
                new StormDesignService(store, reader, fake, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, fake, msg, new MiroEditor(miro)), null);

        JsonNode root = FlowHarness.OM.readTree(new File(fixture));
        for (JsonNode f : root.get("frames"))
            miro.addFrame(f.get("id").asText(), f.get("title").asText(), f.get("x").asDouble(), f.get("y").asDouble(),
                    f.get("width").asDouble(), f.get("height").asDouble());
        List<Sticky> board = FlowHarness.OM.convertValue(root.get("stickies"), new TypeReference<List<Sticky>>() {
        });
        board.forEach(miro::addSticky);
        for (JsonNode l : root.get("links"))
            miro.connectors.add(new JSONObject().put("id", l.get("id").asText())
                    .put("startItem", new JSONObject().put("id", l.get("fromId").asText()))
                    .put("endItem", new JSONObject().put("id", l.get("toId").asText())));

        Session s = storm.start("g", "c", "t-pm", "fac", "主持人", "招募 面試流程", "board-1", "招募：面試這一段",
                Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        storm.join(s, "p1", "小明", null, null);
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        s = store.byId(s.id).get();
        s.workFrameId = "F0";
        s.step = Step.PM_EXCEPTIONS;
        store.save(s);

        FlowWall.Wall w = FlowWall.wall(reader.read(s));
        FlowChart plain = FlowPaths.build(w, null, "面試").chart();
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= w.steps().size(); i++) ids.add("e" + i);
        JSONArray assignArr = new JSONArray(FlowRoles.llmAssign(w));
        List<String> assign = new ArrayList<>();
        for (int i = 0; i < assignArr.length(); i++) assign.add(assignArr.getString(i));

        System.out.println("=== A1. the wall and who the board says does each step ===");
        for (int i = 0; i < ids.size(); i++)
            System.out.println("  " + ids.get(i) + " " + (assign.contains(ids.get(i)) ? "assign " : "keep   ")
                    + "〔" + laneOf(plain, ids.get(i)) + "〕 " + w.steps().get(i).event().text.replace("\n", " "));
        System.out.println("  lanes from the board: " + plain.lanes.stream().map(l -> l.name).toList());
        List<String> keep = ids.stream().filter(x -> !assign.contains(x)).toList();
        check(!assign.isEmpty() && assign.size() < ids.size(), assign.size() + " steps to assign, " + keep.size() + " kept (policy / external)");
        check(keep.stream().allMatch(x -> List.of("系統（自動）").contains(laneOf(plain, x))
                        || plain.lanes.stream().anyMatch(l -> l.name.equals(laneOf(plain, x)) && "EXTERNAL".equals(l.kind))),
                "the kept ones are the system or external lanes");

        System.out.println("=== A2. checking the LLM's roles ===");
        List<String> half1 = assign.subList(0, assign.size() / 2), half2 = assign.subList(assign.size() / 2, assign.size());
        FlowRoles.Roles good = FlowRoles.roles(w, roles("人資", half1, "面試官", half2), 3);
        check(good != null && good.names().equals(List.of("人資", "面試官")) && good.roleOf().size() == assign.size() && good.fixes().isEmpty(),
                "two roles covering every step, nothing fixed");
        FlowRoles.Roles tooMany = FlowRoles.roles(w, roles("A", List.of(assign.get(0)), "B", List.of(assign.get(1)), "C", assign.subList(2, assign.size())), 2);
        check(tooMany == null, "three roles when 2 were asked: not usable (its steps would land with the wrong people)");
        String sys = keep.isEmpty() ? "e999" : keep.get(0);
        FlowRoles.Roles messy = FlowRoles.roles(w, roles("人資", List.of(assign.get(0), sys, "e999", assign.get(1)),
                "面試官", List.of(assign.get(1), assign.get(2)), "", List.of(assign.get(3)), "系統（自動）", List.of(assign.get(4))), 4);
        check(messy.roleOf().get(assign.get(1)).equals("人資") && !messy.roleOf().containsKey(sys)
                        && messy.fixes().stream().anyMatch(f -> f.contains("in two roles")) && messy.fixes().stream().anyMatch(f -> f.contains("not a step to assign"))
                        && messy.fixes().stream().anyMatch(f -> f.contains("no usable name")),
                "a step in two roles keeps the first; unknown and system steps and nameless roles are dropped");
        check(messy.roleOf().keySet().containsAll(assign) && messy.roleOf().get(assign.get(3)).equals("面試官"),
                "steps left out go with the step before them");
        FlowRoles.Roles lead = FlowRoles.roles(w, roles("候選人", List.of(assign.get(assign.size() - 1))), 3);
        check(lead.roleOf().get(assign.get(0)).equals("候選人") && lead.names().equals(List.of("候選人")),
                "steps before any assigned one go with the first role");
        FlowRoles.Roles empty = FlowRoles.roles(w, roles("人資", List.of(assign.get(0)), "閒人", List.of()), 3);
        check(empty.names().equals(List.of("人資")), "a role with no step is left out");
        FlowRoles.Roles padded = FlowRoles.roles(w, roles("人資", half1, "空的", List.of(), "面試官", half2, "也空", List.of("e999")), 2);
        check(padded != null && padded.names().equals(List.of("人資", "面試官")), "empty padding roles do not count toward the number");
        check(FlowRoles.roles(w, null, 3) == null && FlowRoles.roles(w, new JSONObject(), 3) == null
                && FlowRoles.roles(w, roles("人資", List.of("e999")), 3) == null, "nothing usable → null");
        check(FlowRoles.checkRoles(w, roles("人資", half1, "面試官", half2), 3).startsWith("2 roles for " + assign.size()), "call-log summary");

        System.out.println("=== A3. the diagram with roles ===");
        FlowChart withRoles = FlowPaths.build(w, null, false, "面試", good).chart();
        check(assign.stream().allMatch(x -> laneOf(withRoles, x).equals(good.roleOf().get(x))), "every assigned step is in its role's lane");
        check(keep.stream().allMatch(x -> laneOf(withRoles, x).equals(laneOf(plain, x))), "system and external steps keep their lanes");
        String text = FlowText.text(withRoles);
        check(text.contains("主持人說這個流程有 3 個人參與") && !FlowText.text(plain).contains("主持人說"), "the text says the roles are the AI's split, only when used");
        check(FlowText.mermaid(withRoles).contains("人資") && FlowText.mermaid(withRoles).contains("面試官"), "the Mermaid copy has the role lanes");

        System.out.println("=== A4. /storming uml roles:N ===");
        String notFac = storm.flowDraft(s, "p1", "3");
        check(notFac.contains("只有主持人") && store.byId(s.id).get().flowRoles == null && fake.asked.isEmpty(), "only the facilitator sets the number: " + notFac);
        fake.roles = roles("人資", half1, "面試官", half2);
        String r1 = storm.flowDraft(s, "fac", "3");
        Session live1 = store.byId(s.id).get();
        FlowChart f1 = live1.flows.get(live1.flows.size() - 1);
        check(r1.startsWith("已起草") && live1.flowRoles == 3 && f1.roles == 3 && fake.asked.equals(List.of(3)), "facilitator: roles:3 drafts with 3 and remembers it");
        check(msg.texts.get(msg.texts.size() - 1).contains("主持人說這個流程有 3 個人參與")
                        && f1.lanes.stream().map(l -> l.name).toList().containsAll(List.of("人資", "面試官")), "the posted draft shows the AI's roles");
        storm.flowDraft(s, "p1", null);
        check(fake.asked.equals(List.of(3, 3)) && store.byId(s.id).get().flows.get(store.byId(s.id).get().flows.size() - 1).roles == 3,
                "a later /storming uml without the number keeps 3 (anyone can redraft)");
        int asked50 = fake.asked.size();
        String r50 = storm.flowDraft(s, "fac", "50");
        check(r50.contains("1 到 10") && fake.asked.size() == asked50 && store.byId(s.id).get().flowRoles == 3, "roles:50 is refused, 3 kept: " + r50);
        storm.flowDraft(s, "fac", "10");
        check(fake.asked.get(fake.asked.size() - 1) == assign.size(), "more people than steps: asks for at most one role per step");
        fake.roles = null;
        storm.flowDraft(s, "fac", "4");
        Session live2 = store.byId(s.id).get();
        FlowChart f2 = live2.flows.get(live2.flows.size() - 1);
        check(f2.roles == null && f2.warnings.stream().anyMatch(x -> x.contains("沒辦法依 4 個人分配")) && f2.lanes.size() == plain.lanes.size(),
                "LLM gave nothing: board lanes and a warning");
        int before = fake.asked.size();
        storm.flowDraft(s, "fac", "0");
        Session live3 = store.byId(s.id).get();
        check(live3.flowRoles == null && fake.asked.size() == before && live3.flows.get(live3.flows.size() - 1).roles == null,
                "roles:0 goes back to the board's lanes, no roles call");
        String u = storm.undo(s, "fac");
        check(u.startsWith("已還原") && store.byId(s.id).get().flowRoles == 4, "undo puts the number back: " + u);

        namedRoles(storm, store, fake, msg, w, s, plain, assign, half1, half2);

        liveRoles(env, store, w, s, assign, plain);

        System.out.println("LLM expectations met: " + (llmChecks - llmMiss) + "/" + llmChecks);
    }

    static void namedRoles(StormingService storm, StormStore store, FakeLlm fake, FlowChartHarness.Messenger msg, FlowWall.Wall w,
                           Session s, FlowChart plain, List<String> assign, List<String> half1, List<String> half2) {
        System.out.println("=== A5. the facilitator writes who takes part ===");
        FlowRoles.RoleInput in = FlowRoles.parseRoles("HR、候選人、面試官");
        check(in.names().equals(List.of("HR", "候選人", "面試官")) && in.count() == null && in.error() == null, "頓號: " + in.names());
        check(FlowRoles.parseRoles("HR, 候選人\n面試官；用人主管").names().equals(List.of("HR", "候選人", "面試官", "用人主管")), "commas, new lines, 分號");
        check(FlowRoles.parseRoles("- HR\n- 候選人\n1. 面試官").names().equals(List.of("HR", "候選人", "面試官")), "list marks are dropped");
        check(FlowRoles.parseRoles("HR、hr、H R").names().equals(List.of("HR")), "the same name twice (case, spaces) is kept once");
        check(FlowRoles.parseRoles(" 3 ").count() == 3 && FlowRoles.parseRoles("3").names() == null, "a number is how many");
        FlowRoles.RoleInput clear = FlowRoles.parseRoles(""), zero = FlowRoles.parseRoles("0"), commas = FlowRoles.parseRoles("、,，");
        check(clear.count() == null && clear.names() == null && clear.error() == null && zero.count() == null && zero.names() == null
                && commas.names() == null && commas.error() == null, "blank, 0 or only commas: back to the board");
        check(FlowRoles.parseRoles("11").error() != null && FlowRoles.parseRoles("99999999999").error() != null, "more than 10 people is refused");
        check(FlowRoles.parseRoles("一二三四五六七八九十一二三").error() != null, "a name longer than 12 is refused");
        check(FlowRoles.parseRoles("a,b,c,d,e,f,g,h,i,j,k").error() != null, "more than 10 names is refused");

        List<String> given = List.of("人資", "面試官", "候選人");
        FlowRoles.Roles exact = FlowRoles.roles(w, roles("面試官", half2, "人資", half1), 3, given);
        check(exact != null && exact.names().equals(List.of("人資", "面試官")) && exact.fixes().isEmpty(),
                "names in the facilitator's order; an unused one is not a lane: " + (exact == null ? null : exact.names()));
        FlowRoles.Roles near = FlowRoles.roles(w, roles("人資專員", half1, "面 試 官", half2), 3, given);
        check(near != null && near.roleOf().get(half1.get(0)).equals("人資") && near.roleOf().get(half2.get(0)).equals("面試官"),
                "「人資專員」 counts as 人資, 「面 試 官」 as 面試官");
        FlowRoles.Roles off = FlowRoles.roles(w, roles("人資", half1, "老闆", List.of(half2.get(0)), "面試官", half2.subList(1, half2.size())), 3, given);
        check(off != null && off.roleOf().get(half2.get(0)).equals("人資") && off.fixes().stream().anyMatch(x -> x.contains("老闆: not one of the given roles"))
                        && !off.names().contains("老闆"),
                "a role the facilitator did not write is dropped; its step goes with the one before");
        check(FlowRoles.roles(w, roles("老闆", assign), 3, given) == null, "only roles that were not written: nothing usable");
        FlowRoles.Roles amb = FlowRoles.roles(w, roles("主管", assign), 2, List.of("用人主管", "部門主管"));
        check(amb == null, "「主管」 could be either of two given roles: not guessed");
        check(FlowRoles.checkRoles(w, roles("人資", half1, "面試官", half2), 3, given).startsWith("2 roles for "), "call-log summary with names");

        FlowChart named = FlowPaths.build(w, null, false, "面試", exact).chart();
        named.roles = 3;
        named.roleNames = given;
        check(FlowText.text(named).contains("主持人寫了參與的角色：人資、面試官、候選人") && !FlowText.text(named).contains("主持人說這個流程有"),
                "the text names the facilitator's roles");
        boolean noLane = plain.lanes.stream().anyMatch(l -> "還沒寫誰".equals(l.name));
        check(FlowText.text(plain).contains("［填參與角色］") == noLane, "without roles, the text points at [填參與角色] only when a step has no one (" + noLane + ")");
        List<net.dv8tion.jda.api.interactions.components.ActionRow> rows = FlowText.rows(s, named);
        check(rows.get(rows.size() - 1).getButtons().stream().anyMatch(b -> b.getId().endsWith(":roles") && b.getLabel().equals("填參與角色")),
                "the chart has a [填參與角色] button");

        System.out.println("=== A6. /storming uml roles:names and the [填參與角色] form ===");
        String notFac = storm.flowDraft(s, "p1", "人資、面試官");
        check(notFac.contains("只有主持人"), "only the facilitator writes the roles: " + notFac);
        fake.roles = roles("人資", half1, "面試官", half2);
        String r = storm.flowDraft(s, "fac", "人資、面試官、候選人");
        Session live = store.byId(s.id).get();
        FlowChart f = live.flows.get(live.flows.size() - 1);
        check(r.startsWith("已起草") && live.flowRoleNames.equals(given) && live.flowRoles == null
                        && fake.askedNames.get(fake.askedNames.size() - 1).equals(given) && fake.asked.get(fake.asked.size() - 1) == 3,
                "names are kept and sent to the LLM with their number");
        check(given.equals(f.roleNames) && f.roles == 3 && assign.stream().allMatch(x -> given.contains(laneOf(f, x))), "every assigned step is in a written role");
        check(f.warnings.stream().anyMatch(x -> x.contains("「候選人」 這次沒有分到步驟")), "a written role with no step is pointed out: " + f.warnings);
        String posted = msg.texts.get(msg.texts.size() - 1);
        check(posted.contains("主持人寫了參與的角色：人資、面試官、候選人"), "the posted draft says so");
        check(prefill(storm, s, f.id).equals("人資、面試官、候選人"), "the form starts with the names written before");
        storm.flowDraft(s, "p1", null);
        check(fake.askedNames.get(fake.askedNames.size() - 1).equals(given), "a later redraw by anyone keeps the names");
        Press parts = Bench.press(s, "fl", f.id, "roles");
        String viaForm = Bench.fill(storm, s, "fac", "主持人", parts, "人資\n面試官");
        check(viaForm.contains("填了參與角色") && store.byId(s.id).get().flowRoleNames.equals(List.of("人資", "面試官")), "the form redraws with what was written: " + viaForm);
        check(storm.history(s).contains("填參與角色"), "history says the roles were written");
        String bad = Bench.fill(storm, s, "fac", "主持人", parts, "11");
        check(bad.contains("1 到 10") && store.byId(s.id).get().flowRoleNames.equals(List.of("人資", "面試官")), "a wrong entry changes nothing: " + bad);
        storm.flowDraft(s, "fac", "3");
        Session byCount = store.byId(s.id).get();
        check(byCount.flowRoles == 3 && byCount.flowRoleNames == null && fake.askedNames.get(fake.askedNames.size() - 1) == null, "a number replaces the names");
        check(prefill(storm, s, "f-none").equals("3"), "the form starts with the number given");
        int before = fake.asked.size();
        Bench.fill(storm, s, "fac", "主持人", parts, "");
        Session cleared = store.byId(s.id).get();
        check(cleared.flowRoles == null && cleared.flowRoleNames == null && fake.asked.size() == before, "an empty form goes back to the board, no roles call");
        FlowChart last = cleared.flows.get(cleared.flows.size() - 1);
        check(prefill(storm, s, last.id).equals(String.join("、", last.lanes.stream().filter(l -> "ACTOR".equals(l.kind)).map(l -> l.name).toList())),
                "with nothing given, the form starts with the people on the board: " + prefill(storm, s, last.id));
        String u = storm.undo(s, "fac");
        check(u.startsWith("已還原") && store.byId(s.id).get().flowRoles == 3, "undo puts the earlier setting back: " + u);
    }

    static void liveRoles(Environment env, StormStore store, FlowWall.Wall w, Session s, List<String> assign, FlowChart plain) {
        System.out.println("=== B. the real LLM puts the steps in N roles (INPUT → OUTPUT) ===");
        RecordedLlm client = new RecordedLlm(env);
        StormLlm llm = new StormLlm(client, new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
        String columns = FlowWall.llmColumns(w), assignJson = FlowRoles.llmAssign(w);
        for (int n : new int[]{2, 3, 4, 6}) {
            int ask = Math.min(n, assign.size());
            client.calls.clear();
            JSONObject out = llm.draftFlowRoles(s, ask, null, columns, assignJson, false, json -> FlowRoles.checkRoles(w, json, ask));
            System.out.println("--- roles:" + n);
            if (n == 2 && !client.calls.isEmpty()) System.out.println("INPUT (user part):\n" + client.calls.get(0)[1]);
            for (int k = 0; k < client.calls.size(); k++) {
                if (k > 0) System.out.println("RETRY note: " + client.calls.get(k)[1].substring(client.calls.get(k)[1].indexOf("</assign>") + 9).trim().replace("\n", " "));
                System.out.println("OUTPUT" + (client.calls.size() > 1 ? " " + (k + 1) : "") + ": " + client.calls.get(k)[2]);
            }
            FlowRoles.Roles r = FlowRoles.roles(w, out, ask);
            check(r != null, "usable roles for " + n);
            if (r == null) continue;
            FlowChart c = FlowPaths.build(w, null, false, "面試", r).chart();
            for (String id : assign) {
                int i = Integer.parseInt(id.substring(1)) - 1;
                System.out.println("    " + id + " 〔" + r.roleOf().get(id) + "〕 " + w.steps().get(i).event().text.replace("\n", " "));
            }
            System.out.println("  lanes: " + c.lanes.stream().map(l -> l.name).toList() + (r.fixes().isEmpty() ? "" : "  fixed: " + r.fixes()));
            llmCheck(r.names().size() == ask, "exactly " + ask + " roles: " + r.names());
            llmCheck(r.fixes().isEmpty(), "every step placed once by the LLM itself");
            llmCheck(r.names().stream().noneMatch(x -> x.contains("系統") || x.contains("服務") || x.contains("小")), "no system or person names as roles");
        }
        System.out.println("=== C. the real LLM puts the steps in the roles the facilitator wrote ===");
        Map<String, String> boardWho = new LinkedHashMap<>();
        for (String id : assign)
            for (FlowLane l : plain.lanes)
                if ("ACTOR".equals(l.kind) && l.name.equals(laneOf(plain, id))) boardWho.put(id, l.name);
        System.out.println("  the board says: " + boardWho);
        Object[][] cases = {
                {"same as the board", List.of("HR", "候選人", "面試官", "用人主管"),
                        Map.of("HR", "HR", "候選人", "候選人", "面試官", "面試官", "用人主管", "用人主管")},
                {"other words", List.of("招募專員", "應徵者", "面試官", "部門主管"),
                        Map.of("HR", "招募專員", "候選人", "應徵者", "面試官", "面試官", "用人主管", "部門主管")},
                {"one too many", List.of("HR", "候選人", "面試官", "用人主管", "財務"),
                        Map.of("HR", "HR", "候選人", "候選人", "面試官", "面試官", "用人主管", "用人主管")},
                {"fewer than the board", List.of("公司", "候選人"),
                        Map.of("HR", "公司", "候選人", "候選人", "面試官", "公司", "用人主管", "公司")}};
        for (Object[] c : cases) {
            @SuppressWarnings("unchecked") List<String> names = (List<String>) c[1];
            @SuppressWarnings("unchecked") Map<String, String> expect = (Map<String, String>) c[2];
            client.calls.clear();
            JSONObject out = llm.draftFlowRoles(s, names.size(), names, columns, assignJson, false, json -> FlowRoles.checkRoles(w, json, names.size(), names));
            System.out.println("--- " + c[0] + ": " + names);
            if (c[0].equals("other words") && !client.calls.isEmpty()) {
                String in = client.calls.get(0)[1];
                System.out.println("INPUT (user part, from <names>):\n" + in.substring(in.indexOf("<names>")));
            }
            for (int k = 0; k < client.calls.size(); k++) {
                if (k > 0) System.out.println("RETRY note: " + client.calls.get(k)[1].substring(client.calls.get(k)[1].indexOf("</assign>") + 9).trim().replace("\n", " "));
                System.out.println("OUTPUT" + (client.calls.size() > 1 ? " " + (k + 1) : "") + ": " + client.calls.get(k)[2]);
            }
            FlowRoles.Roles r = FlowRoles.roles(w, out, names.size(), names);
            check(r != null, "usable roles for " + names);
            if (r == null) continue;
            for (String id : assign) {
                int i = Integer.parseInt(id.substring(1)) - 1;
                System.out.println("    " + id + " 〔" + r.roleOf().get(id) + "〕 board:" + boardWho.getOrDefault(id, "-") + "  " + w.steps().get(i).event().text.replace("\n", " "));
            }
            System.out.println("  lanes: " + r.names() + (r.fixes().isEmpty() ? "" : "  fixed: " + r.fixes()));
            llmCheck(r.fixes().isEmpty(), "only written roles, every step placed once");
            List<String> wrong = new ArrayList<>();
            boardWho.forEach((id, who) -> {
                if (expect.containsKey(who) && !expect.get(who).equals(r.roleOf().get(id))) wrong.add(id + " " + who + "→" + r.roleOf().get(id));
            });
            llmCheck(wrong.isEmpty(), "steps the board says who does go to the matching role" + (wrong.isEmpty() ? "" : ": " + wrong));
            if (c[0].equals("one too many")) llmCheck(!r.names().contains("財務"), "財務 has nothing to do here: " + r.names());
        }
    }
}

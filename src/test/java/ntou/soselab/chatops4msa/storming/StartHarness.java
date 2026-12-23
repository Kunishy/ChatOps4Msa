package ntou.soselab.chatops4msa.storming;

import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;
import net.dv8tion.jda.api.utils.FileUpload;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormCommands;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormOpening;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * /storming start takes source (Software Design only) instead of a separate /storming design start; the
 * Aggregate, Context and backlog commands only run in Software Design.
 * Run: StartHarness <data dir>
 */
public class StartHarness {

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    static class Messenger extends JoinHarness.Messenger {
        @Override
        public void postFiles(Session s, String text, List<FileUpload> files) {
            posts.add(text);
        }
    }

    static Version version(StormStore store, String session, int n, Stage stage, long at, String focus) {
        Version v = new Version();
        v.sessionName = session;
        v.number = n;
        v.id = session + " v" + n;
        v.stage = stage;
        v.lockedAt = at;
        v.focus = focus;
        store.save(v);
        return v;
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("start");
        StandardEnvironment env = Bench.env(dataDir);

        System.out.println("=== 1. the command definitions ===");
        SlashCommandData slash = (SlashCommandData) StormCommands.definitions().get(0);
        check(slash.getSubcommandGroups().stream().noneMatch(g -> g.getName().equals("design")), "no /storming design group any more");
        SubcommandData start = slash.getSubcommands().stream().filter(c -> c.getName().equals("start")).findFirst().orElseThrow();
        OptionData source = start.getOptions().stream().filter(o -> o.getName().equals("source")).findFirst().orElse(null);
        check(source != null && !source.isRequired() && source.isAutoComplete(), "/storming start has an optional source with suggestions");
        List<String> order = start.getOptions().stream().map(OptionData::getName).toList();
        check(order.equals(List.of("name", "board", "type", "template", "focus", "source")), "options in order, required first: " + order);
        boolean shortEnough = true;
        for (CommandData c : StormCommands.definitions()) {
            SlashCommandData sc = (SlashCommandData) c;
            List<SubcommandData> subs = new ArrayList<>(sc.getSubcommands());
            for (SubcommandGroupData g : sc.getSubcommandGroups()) subs.addAll(g.getSubcommands());
            for (SubcommandData sub : subs) {
                shortEnough &= sub.getDescription().length() <= 100;
                for (OptionData o : sub.getOptions()) shortEnough &= o.getDescription().length() <= 100;
            }
        }
        check(shortEnough, "every description fits Discord's 100 characters");

        System.out.println("=== 2. what source accepts ===");
        StormStore store = new StormStore(env);
        Messenger msg = new Messenger();
        StormingService storm = IntroHarness.storm(store, msg, env);
        check(storm.sourceError(Stage.DESIGN, null) == null && storm.sourceError(Stage.DESIGN, "  ") == null, "no source is fine");
        String none = storm.sourceError(Stage.DESIGN, "面試流程 v1");
        check(none != null && none.contains("找不到") && none.contains("還沒有鎖定的 Process Modelling"), "nothing locked yet: " + none);
        version(store, "招募 Big Picture", 1, Stage.BIG_PICTURE, 1_000L, null);
        version(store, "面試流程", 1, Stage.PROCESS, 2_000L, "面試安排");
        version(store, "面試流程", 2, Stage.PROCESS, 3_000L, "面試安排");
        version(store, "錄取流程", 1, Stage.PROCESS, 4_000L, null);
        check(storm.sourceError(Stage.DESIGN, "面試流程 v1") == null, "a locked Process version is fine");
        check(storm.sourceError(Stage.DESIGN, "面試流程") == null, "a session name means its newest version");
        String typo = storm.sourceError(Stage.DESIGN, "面視流程 v1");
        check(typo != null && typo.startsWith("找不到「面視流程 v1」") && typo.indexOf("錄取流程 v1") < typo.indexOf("面試流程 v2"),
                "a typo is refused and the choices are listed newest first: " + typo);
        String bp = storm.sourceError(Stage.DESIGN, "招募 Big Picture v1");
        check(bp != null && bp.contains("是 Big Picture 的版本") && !bp.contains("可以接的：「招募"), "a Big Picture version is refused: " + bp);
        String notDesign = storm.sourceError(Stage.BIG_PICTURE, "面試流程 v1");
        check(notDesign != null && notDesign.contains("只有 Software Design"), "source with another type is refused: " + notDesign);
        check(storm.sourceError(Stage.PROCESS, "面試流程 v1") != null, "and with Process Modelling too");

        System.out.println("=== 3. suggestions ===");
        List<String[]> all = StormOpening.sourceChoices("", storm.processVersions());
        check(all.size() == 3 && all.get(0)[1].equals("錄取流程 v1") && all.get(2)[1].equals("面試流程 v1"), "only Process versions, newest first: "
                + all.stream().map(c -> c[1]).toList());
        check(all.stream().allMatch(c -> c[0].length() <= 100 && c[1].length() <= 100), "names and values fit 100 characters");
        check(all.get(1)[0].contains("面試安排"), "the shown name carries the focus: " + all.get(1)[0]);
        List<String[]> typed = StormOpening.sourceChoices("面試", storm.processVersions());
        check(typed.size() == 2 && typed.stream().allMatch(c -> c[1].startsWith("面試流程")), "typing narrows the list");
        check(StormOpening.sourceChoices("安排", storm.processVersions()).size() == 2, "the focus is searched too");

        System.out.println("=== 4. starting Software Design from a version ===");
        Version v2 = store.version("面試流程 v2").get();
        OpenItem open = new OpenItem();
        open.id = "o1";
        open.kind = "HOTSPOT";
        open.text = "面試官臨時請假怎麼辦";
        v2.openItems.add(open);
        v2.deferredQuestions.add("通知用 Email 還是簡訊");
        store.save(v2);
        msg.posts.clear();
        Session sd = storm.start("g", "c", "t-sd", "fac", "主持人", "面試系統設計", "board-1", null, Stage.DESIGN, StormTemplate.main(Stage.DESIGN), "面試流程 v2");
        check("面試流程 v2".equals(sd.sourceVersionId), "the session remembers its source");
        check("面試安排".equals(sd.focus), "no focus given: it continues the source's");
        String opening = String.join("\n", msg.posts);
        check(opening.contains("上一場是「面試流程 v2」") && opening.contains("面試官臨時請假怎麼辦") && opening.contains("待查：通知用 Email 還是簡訊"),
                "the opening lists what the last session left open");
        msg.posts.clear();
        Session fresh = storm.start("g", "c", "t-sd2", "fac", "主持人", "沒有上一場", "board-1", "只看白板", Stage.DESIGN, StormTemplate.main(Stage.DESIGN), null);
        check(fresh.sourceVersionId == null && "只看白板".equals(fresh.focus) && msg.posts.stream().noneMatch(p -> p.startsWith("上一場是")),
                "without source it starts from the board");

        System.out.println("=== 5. closing a Process Modelling session names the new command ===");
        Session pm = storm.start("g", "c", "t-pm", "fac", "主持人", "出貨流程", "board-1", null, Stage.PROCESS, StormTemplate.main(Stage.PROCESS), null);
        storm.onButton(pm, "fac", "主持人", Bench.press(pm, "mode", "FAMILIAR"));
        msg.posts.clear();
        String closed = storm.close(store.byId(pm.id).get(), "fac");
        String locked = msg.posts.stream().filter(p -> p.startsWith("已鎖定為")).findFirst().orElse("");
        check(closed.startsWith("已結束"), "the Process session closes: " + closed);
        check(locked.contains("`/storming start type:Software Design source:出貨流程 v1`") && !locked.contains("design start"),
                "the lock message names /storming start with source: " + locked);
        check(storm.sourceError(Stage.DESIGN, "出貨流程 v1") == null, "and that version is accepted right away");

        System.out.println("=== 6. Aggregate work is part of the flow, not commands ===");
        check(slash.getSubcommandGroups().stream().noneMatch(g -> g.getName().equals("agg")), "no /storming agg commands any more");
        Session big = storm.start("g", "c", "t-bp", "fac", "主持人", "招募 BP", "board-1", null, Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        String inBig = storm.onButton(big, "fac", "主持人", Bench.press(big, "agg", "propose")).ephemeral();
        check(inBig.startsWith("這是 Software Design 的指令"), "an old [重新分群] pressed in Big Picture points to Software Design: " + inBig);
        for (String r : List.of(storm.contextAdd(big, "fac", "招募", "職缺"), storm.exportBacklog(big)))
            check(r.startsWith("這是 Software Design 的指令"), "context add / export backlog stay in Software Design");
        check(!storm.checkRules(big).startsWith("這是 Software Design 的指令"), "/storming check rules still works anywhere");

        Session d = store.byId(sd.id).get();
        storm.onButton(d, "fac", "主持人", Bench.press(d, "mode", "FAMILIAR"));
        msg.posts.clear();
        msg.buttons.clear();
        Bench.next(storm, store.byId(d.id).get(), "fac");                       // 回顧事件牆 → Aggregate 候選
        int at = -1;
        for (int i = 0; i < msg.posts.size(); i++) if (msg.posts.get(i).startsWith("做完這一步，主持人按：")) at = i;
        List<String> labels = at < 0 ? List.of() : msg.buttons.get(at).stream().map(x -> x.getLabel()).toList();
        check(labels.equals(List.of("下一步：檢查兩條規則", "重新分群")),
                "the Aggregate step offers [重新分群] next to [下一步]: " + labels);
        String again = storm.onButton(store.byId(d.id).get(), "fac", "主持人", Bench.press(d, "agg", "propose")).ephemeral();
        check("讀不到白板。".equals(again) || "白板上沒有事件。".equals(again), "[重新分群] runs the grouping again (it went to read the board): " + again);
        String outsider = storm.onButton(store.byId(d.id).get(), "nobody", "路人", Bench.press(d, "agg", "propose")).ephemeral();
        check(outsider.contains("/storming join"), "someone who has not joined is asked to join first: " + outsider);

        msg.posts.clear();
        msg.buttons.clear();
        Bench.next(storm, store.byId(d.id).get(), "fac");                       // → 檢查兩條規則
        Bench.next(storm, store.byId(d.id).get(), "fac");                       // → Aggregate 設計畫布
        at = -1;
        for (int i = 0; i < msg.posts.size(); i++) if (msg.posts.get(i).startsWith("做完這一步，主持人按：")) at = i;
        labels = at < 0 ? List.of() : msg.buttons.get(at).stream().map(x -> x.getLabel()).toList();
        check(labels.equals(List.of("下一步：劃邊界", "重新起草全部畫布")), "the canvas step offers [重新起草全部畫布]: " + labels);
        String allCanvas = storm.onButton(store.byId(d.id).get(), "fac", "主持人", Bench.press(d, "agg", "canvas")).ephemeral();
        check(allCanvas.startsWith("還沒有接受的 Aggregate") && allCanvas.contains("［重新分群］") && !allCanvas.contains("/storming agg"), "nothing accepted yet: " + allCanvas);
        String gone = storm.onButton(store.byId(d.id).get(), "fac", "主持人", Bench.press(d, "agg", "canvas", "nope")).ephemeral();
        check(gone.startsWith("找不到這個 Aggregate"), "[重新起草這個] for a group that is gone: " + gone);
        Group g = new Group();
        g.id = "g1";
        g.name = "面試";
        AggregateCanvas c = new AggregateCanvas();
        c.id = "c1";
        c.groupId = g.id;
        c.name = g.name;
        List<String> rowLabels = new ArrayList<>();
        ntou.soselab.chatops4msa.Service.EventStormingService.design.AggregateCanvases.rows(d, c)
                .forEach(r -> r.getComponents().forEach(x -> rowLabels.add(((net.dv8tion.jda.api.interactions.components.buttons.Button) x).getLabel()
                        + "=" + ((net.dv8tion.jda.api.interactions.components.buttons.Button) x).getId())));
        check(rowLabels.stream().anyMatch(x -> x.equals("重新起草這個=st:" + d.id + ":agg:canvas:g1")), "every canvas has [重新起草這個] for its own Aggregate");
        check(ntou.soselab.chatops4msa.Service.EventStormingService.design.AggregateCanvases.rows(d, c).size() <= 5, "still at most 5 rows");

        System.out.println();
    }
}

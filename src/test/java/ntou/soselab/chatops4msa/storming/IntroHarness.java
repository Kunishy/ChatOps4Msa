package ntou.soselab.chatops4msa.storming;

import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.SimilarityService;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormCommands;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Step intros: every step opens with what people do, what the bot does and the commands that help, the same in
 * novice and familiar mode; every command named exists; the opening shows step 1's intro.
 * Run: IntroHarness <data dir> [print]
 */
public class IntroHarness {

    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }

    /** "storming join", "storming timeline arrange", … from the real definitions. */
    static Set<String> commandNames() {
        Set<String> names = new HashSet<>();
        for (CommandData c : StormCommands.definitions()) {
            SlashCommandData slash = (SlashCommandData) c;
            for (SubcommandData sub : slash.getSubcommands()) names.add(slash.getName() + " " + sub.getName());
            for (SubcommandGroupData g : slash.getSubcommandGroups())
                for (SubcommandData sub : g.getSubcommands()) names.add(slash.getName() + " " + g.getName() + " " + sub.getName());
        }
        return names;
    }

    static final Pattern COMMAND = Pattern.compile("/storming ([a-z]+)(?: ([a-z]+))?");

    /** Commands named in the text that do not exist. */
    static List<String> unknownCommands(String text, Set<String> names) {
        List<String> bad = new ArrayList<>();
        Matcher m = COMMAND.matcher(text);
        while (m.find()) {
            String one = "storming " + m.group(1);
            String two = m.group(2) == null ? null : one + " " + m.group(2);
            if (!(names.contains(one) || (two != null && names.contains(two)))) bad.add(m.group());
        }
        return bad;
    }

    static StormingService storm(StormStore store, JoinHarness.Messenger msg, StandardEnvironment env) {
        TimelineFlowHarness.Miro miro = new TimelineFlowHarness.Miro();
        BoardReader reader = new BoardReader(miro, new MiroTokenStore());
        StormLlm llm = new StormLlm(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store),
                new OutputValidator(), env);
        return new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("intro");
        boolean print = false;
        StandardEnvironment env = Bench.env(dataDir);
        Set<String> names = commandNames();

        System.out.println("=== 1. every step's intro ===");
        int longest = 0;
        for (Step step : Step.values()) {
            if (step == Step.CLOSED) continue;
            List<Step> steps = Step.stepsOf(step.stage);
            String on = StepGuide.intro(step, true), off = StepGuide.intro(step, false);
            if (print) System.out.println("\n----- " + step + " -----\n" + on + "\n");
            longest = Math.max(longest, on.length());
            String head = step.label + "**（第 " + (steps.indexOf(step) + 1) + "／" + steps.size() + " 步）";
            check(on.startsWith("**▶ ") && on.split("\n")[0].endsWith(head) && on.contains("\n你們：" + StepGuide.whatToDo(step)), step + ": number, name and what people do");
            String bot = StepGuide.botDoes(step);
            check((bot == null || on.contains("\nbot：" + bot)) && !off.contains("\nbot："), step + ": the bot's part only on a board it reads");
            List<String> cmds = StepGuide.commands(step);
            check(cmds.isEmpty() ? !on.contains("指令：") : cmds.size() == 1 ? on.contains("\n指令：" + cmds.get(0))
                    : cmds.stream().allMatch(c -> on.contains("\n- " + c)), step + ": its commands are listed (none: no 指令 line)");
            check(!on.contains("隨時可用："), step + ": the anytime line is on the opening card, not repeated");
            int hotspot = on.split("/storming hotspot add", -1).length - 1;
            check(hotspot <= 1, step + ": /storming hotspot add named at most once (" + hotspot + ")");
            List<String> bad = unknownCommands(on + "\n" + StepGuide.whatToDo(step), names);
            check(bad.isEmpty(), step + ": every command named exists " + (bad.isEmpty() ? "" : bad));
            check(on.length() < 400, step + ": short (" + on.length() + " chars)");
        }
        System.out.println("  longest intro: " + longest + " chars");
        check(StepGuide.commands(Step.BP_TIMELINE).stream().anyMatch(c -> c.contains("/storming timeline arrange")), "the timeline step names /storming timeline arrange");
        check(StepGuide.commands(Step.PM_FLOW).stream().anyMatch(c -> c.contains("/storming uml") && c.contains("roles:")), "the flow step names /storming uml roles:");
        check(StepGuide.commands(Step.BP_SETUP).stream().anyMatch(c -> c.contains("/storming join")), "the first step names /storming join");
        check(StepGuide.whatToDo(Step.BP_VOTING).contains("3 票"), "voting says 3 votes");

        System.out.println("=== 2. the opening shows step 1 ===");
        StormStore store = new StormStore(env);
        JoinHarness.Messenger msg = new JoinHarness.Messenger();
        StormingService storm = storm(store, msg, env);
        Session nov = storm.start("g", "c", "t-nov", "fac", "主持人", "新手場", "board-1", null,
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        int intro = -1, vote = -1;
        for (int i = 0; i < msg.posts.size(); i++) {
            if (msg.posts.get(i).equals(StepGuide.intro(Step.BP_SETUP, true))) intro = i;
            if (msg.posts.get(i).startsWith("選模式（多數決")) vote = i;
        }
        check(intro >= 0, "the opening posts step 1's intro");
        check(intro >= 0 && vote > intro, "the intro comes before the mode vote");
        check(msg.posts.get(0).contains("每步做完主持人按［下一步］") && msg.posts.get(0).contains(StepGuide.ANYTIME), "the card says how steps move on and what works any time");
        check(String.join("\n", msg.posts).contains("主持人從伺服器選"), "the opening still tells the facilitator to add people");
        for (Stage stage : Stage.values()) {
            JoinHarness.Messenger m2 = new JoinHarness.Messenger();
            StormingService st = storm(store, m2, env);
            Session x = st.start("g", "c", "t-" + stage, "fac", "主持人", "場-" + stage, "board-1", null, stage, StormTemplate.main(stage), null);
            check(m2.posts.contains(StepGuide.intro(Step.firstOf(stage), true)), stage + ": the opening shows " + Step.firstOf(stage));
        }

        System.out.println("=== 3. same intro in novice and familiar mode ===");
        storm.onButton(nov, "fac", "主持人", Bench.press(nov, "mode", "NOVICE"));
        JoinHarness.Messenger msg2 = new JoinHarness.Messenger();
        StormingService storm2 = storm(store, msg2, env);
        Session fam = storm2.start("g", "c", "t-fam", "fac", "主持人", "熟悉場", "board-1", null,
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        storm2.onButton(fam, "fac", "主持人", Bench.press(fam, "mode", "FAMILIAR"));
        msg.posts.clear();
        msg2.posts.clear();
        String r1 = Bench.next(storm, store.byId(nov.id).get(), "fac");
        String r2 = Bench.next(storm2, store.byId(fam.id).get(), "fac");
        check(r1.contains("主持人進入") && r2.contains("主持人進入"), "both move on: " + r1 + " / " + r2);
        check(store.byId(nov.id).get().mode == Mode.NOVICE && store.byId(fam.id).get().mode == Mode.FAMILIAR, "one novice, one familiar");
        String want = StepGuide.intro(Step.BP_BRAINSTORM, true);
        check(msg.posts.contains(want), "novice: 各自發想 opens with its intro");
        check(msg2.posts.contains(want), "familiar: the very same intro");
        int at = msg.posts.indexOf(want), next = -1;
        for (int i = 0; i < msg.posts.size(); i++) if (msg.posts.get(i).startsWith("做完這一步，主持人按：")) next = i;
        check(at >= 0 && next > at, "the intro comes before the [下一步] button");
        check(msg.posts.stream().noneMatch(p -> p.equals("▶ 第 2 步：各自發想")), "the old one-line header is gone");

        System.out.println("=== 4. a demo board: no bot part ===");
        StormTemplate demo = StormTemplate.of(Stage.BIG_PICTURE).stream().filter(t -> !t.readsBoard).findFirst().orElse(null);
        check(demo != null, "Big Picture has a demo board: " + (demo == null ? "none" : demo.label));
        if (demo != null) {
            JoinHarness.Messenger m3 = new JoinHarness.Messenger();
            StormingService st = storm(store, m3, env);
            Session d = st.start("g", "c", "t-demo", "fac", "主持人", "範例場", "board-1", null, Stage.BIG_PICTURE, demo, null);
            st.onButton(d, "fac", "主持人", Bench.press(d, "mode", "NOVICE"));
            m3.posts.clear();
            Bench.next(st, store.byId(d.id).get(), "fac");
            check(m3.posts.contains(StepGuide.intro(Step.BP_BRAINSTORM, false)), "the demo board's intro leaves the bot's part out");
            check(m3.posts.stream().anyMatch(p -> p.contains("不讀白板")), "and the bot still says it won't read the board");
        }

        System.out.println("=== 5. private status shows the same ===");
        storm.join(store.byId(nov.id).get(), "p1", "小明", null, null);
        String status = storm.privateStatus("p1");
        if (print) System.out.println(status);
        check(status.contains("這一步要做的：" + StepGuide.whatToDo(Step.BP_BRAINSTORM)) && status.contains("bot 會做的："), "the DM status has what people and the bot do");

        System.out.println();
    }
}

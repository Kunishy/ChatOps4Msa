package ntou.soselab.chatops4msa.storming;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.design.StormDesignService;
import ntou.soselab.chatops4msa.Service.EventStormingService.process.StormFlowService;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormExporter;
import ntou.soselab.chatops4msa.Service.EventStormingService.session.StormingService;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.ItemComponent;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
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

import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * 整理重複與雜訊 with questions about a person's own sticky sent to them privately. Discord, Miro and the
 * sticky classifier are faked (fixed labels), so this checks the routing, not the LLM.
 * usage: PrivateAskHarness application.properties dataDir
 */
public class PrivateAskHarness {

    record Dm(String to, String text, List<String> buttonIds, List<String> buttonLabels) {
    }

    static class Messenger extends FlowHarness.FakeMessenger {
        final List<String> thread = new ArrayList<>();
        final List<Dm> dms = new ArrayList<>();
        final Set<String> closedDms = new HashSet<>();

        @Override
        public void post(Session s, String text) {
            thread.add(text);
            super.post(s, text);
        }

        @Override
        public void postRows(Session s, String text, List<ActionRow> rows) {
            thread.add(text);
            super.post(s, text);
        }

        @Override
        public void post(Session s, String text, List<Button> bs) {
            thread.add(text);
            super.post(s, text, bs);
        }

        @Override
        public boolean dmNow(String to, String text, List<ActionRow> rows) {
            List<String> ids = new ArrayList<>(), labels = new ArrayList<>();
            StringBuilder sb = new StringBuilder();
            for (ActionRow row : rows) {
                for (ItemComponent c : row.getComponents())
                    if (c instanceof Button b) {
                        ids.add(b.getId());
                        labels.add(b.getLabel());
                        sb.append("［").append(b.getLabel()).append("］");
                    }
                sb.append(" | ");
            }
            if (closedDms.contains(to)) {
                System.out.println("  [DM to " + to + " FAILED: DMs closed]");
                return false;
            }
            dms.add(new Dm(to, text, ids, labels));
            System.out.println("  [DM to " + to + "] " + text.replace("\n", "\n                 ") + "\n                 rows: " + sb);
            return true;
        }

        @Override
        public void dm(String to, String text) {
            System.out.println("  [dm to " + to + "] " + text);
        }
    }

    /** The fake board also answers the sticky reads and color changes that delete and recolor use. */
    static class Miro extends TimelineFlowHarness.Miro {
        @Override
        public JSONObject getSticky(String token, String boardId, String itemId) {
            return getItem(token, boardId, itemId);
        }

        @Override
        public void updateSticky(String token, String boardId, String itemId, String content, String fillColor) {
            if (fillColor != null) items.get(itemId).getJSONObject("style").put("fillColor", fillColor);
        }
    }

    /** The classifier gives fixed labels, so the test does not depend on the LLM. */
    static class FixedLlm extends StormLlm {
        final Map<String, List<String>> labels;

        FixedLlm(StandardEnvironment env, StormStore store, Map<String, List<String>> labels) {
            super(new RecordedLlm(env), new PromptRegistry(env), new StormContextBuilder(), new LlmCallLog(store), new OutputValidator(), env);
            this.labels = labels;
        }

        @Override
        public List<Label> classifyStickies(Session session, List<Sticky> stickies) {
            List<Label> out = new ArrayList<>();
            for (Sticky st : stickies)
                if (labels.containsKey(st.id)) out.add(new Label(st.id, labels.get(st.id), 0.9, "寫得太簡略，看不出是誰、發生了什麼"));
            return out;
        }
    }

    static void run() throws Exception {
        String dataDir = Bench.dataDir("private-ask");
        StandardEnvironment env = Bench.env(dataDir);

        StormStore store = new StormStore(env);
        Miro miro = new Miro();
        MiroTokenStore tokens = new MiroTokenStore();
        tokens.save("fac", "fake-token");
        BoardReader reader = new BoardReader(miro, tokens);
        Messenger msg = new Messenger();
        msg.closedDms.add("p3");

        Map<String, List<String>> labels = new HashMap<>();
        labels.put("e2", List.of("unclear"));          // 小明 → private
        labels.put("e3", List.of("too_technical"));    // 小明 → private (same DM)
        labels.put("e4", List.of("not_event"));        // 小華 → private
        labels.put("e5", List.of("too_coarse"));       // 小美: DMs closed → back to the thread
        labels.put("e6", List.of("out_of_scope"));     // scope: the group decides → thread
        labels.put("e7", List.of("unclear"));          // written by an observer → thread
        labels.put("e8", List.of("color_mismatch"));   // no known author → thread
        StormLlm llm = new FixedLlm(env, store, labels);
        StormingService storm = new StormingService(store, reader, new SimilarityService(env), llm, msg, miro,
                new StormDesignService(store, reader, llm, msg, new MiroEditor(miro)), new MiroEditor(miro),
                new StormFlowService(store, reader, llm, msg, new MiroEditor(miro)), null);

        miro.addFrame("F0", "Big Picture 牆", 2000, 500, 4000, 1000);
        String[][] board = {
                {"e1", "訂單已建立", "orange", "m1"},
                {"e2", "處理一下", "orange", "m1"},
                {"e3", "Redis 快取已更新", "orange", "m1"},
                {"e4", "希望付款可以更快", "orange", "m2"},
                {"e5", "售後服務完成", "orange", "m3"},
                {"e6", "員工旅遊已報名", "orange", "m2"},
                {"e7", "東西好了", "orange", "m4"},
                {"e8", "發票已開立", "light_blue", null},
        };
        for (int i = 0; i < board.length; i++) {
            Sticky st = new Sticky();
            st.id = board[i][0];
            st.text = board[i][1];
            st.color = board[i][2];
            st.x = 200 + i * 300;
            st.y = 400;
            st.width = 200;
            st.height = 228;
            st.parentFrameId = "F0";
            miro.addSticky(st);
            if (board[i][3] != null) miro.items.get(st.id).put("createdBy", new JSONObject().put("id", board[i][3]));
        }

        System.out.println("=== 1. novice session at 整理並排時間軸 (its cleanup half) ===");
        Session s = storm.start("g", "c", "t-pa", "fac", "主持人", "私下提問測試", "board-1", "線上購物：從下單到收貨",
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        storm.join(s, "p1", "小明", "m1", "小明");
        storm.join(s, "p2", "小華", "m2", "小華");
        storm.join(s, "p3", "小美", "m3", "小美");
        storm.join(s, "o1", "小王", "m4", "小王");
        storm.role(s, "fac", "o1", "小王", Role.OBSERVER);
        storm.onButton(s, "fac", "主持人", Bench.press(s, "mode", "NOVICE"));
        storm.onButton(s, "fac", "主持人", Bench.press(s, "modeend"));
        s = store.byId(s.id).get();
        s.step = Step.BP_GAPS;
        store.save(s);
        msg.thread.clear();
        System.out.println("next → " + Bench.next(storm, s, "fac"));
        s = store.byId(s.id).get();
        String sid = s.id;

        System.out.println("\n--- checks ---");
        List<Dm> toP1 = msg.dms.stream().filter(d -> d.to.equals("p1")).toList();
        List<Dm> toP2 = msg.dms.stream().filter(d -> d.to.equals("p2")).toList();
        check(toP1.size() == 1 && toP1.get(0).text.contains("處理一下") && toP1.get(0).text.contains("Redis 快取已更新"),
                "小明 gets one private message with both of their stickies");
        check(toP2.size() == 1 && toP2.get(0).text.contains("希望付款可以更快"), "小華 gets their sticky privately");
        check(msg.dms.stream().noneMatch(d -> d.to.equals("p3") || d.to.equals("o1") || d.to.equals("fac")),
                "nobody else got a private message (小美's could not be delivered)");
        check(toP1.get(0).text.contains("只有你看得到"), "the private message says only they can see it");
        check(toP1.get(0).buttonLabels.containsAll(List.of("①我改好了", "①刪掉這張", "①保留原樣")), "the author can say they rewrote it, delete it or keep it");
        String all = String.join("\n", msg.thread);
        check(!all.contains("處理一下") && !all.contains("Redis") && !all.contains("希望付款"), "the thread never shows the privately asked stickies");
        check(!all.contains("售後服務完成"), "小美's question waits for the next thread batch");
        check(all.contains("員工旅遊已報名") && all.contains("東西好了") && all.contains("發票已開立"),
                "scope, observer-written and author-unknown questions stay in the thread");
        check(all.contains("另外 3 張跟寫法有關的，我私訊問了作者（2 位）"), "the thread only says how many were asked privately");
        check(s.proposals.stream().filter(p -> p.stickyIds.contains("e5")).allMatch(p -> p.privateTo == null && p.batch > 0),
                "the undelivered question is a normal thread question now");

        System.out.println("\n=== 2. answers ===");
        Proposal pe2 = s.proposals.stream().filter(p -> p.stickyIds.contains("e2") && "LABEL".equals(p.kind)).findFirst().get();
        Proposal pe3 = s.proposals.stream().filter(p -> p.stickyIds.contains("e3") && "LABEL".equals(p.kind)).findFirst().get();
        ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult r = storm.onButton(s, "p2", "小華", Bench.press(s, "p", pe2.id, "fixed"));
        System.out.println("小華 presses 小明's button → " + r.ephemeral());
        check(r.ephemeral() != null && r.ephemeral().contains("私下問作者"), "only the author can answer a private question");
        check(!store.byId(sid).get().proposals.stream().filter(p -> p.id.equals(pe2.id)).findFirst().get().resolved, "still open after 小華 tried");

        int threadBefore = msg.thread.size();
        r = storm.onButton(s, "p1", "小明", Bench.press(s, "p", pe2.id, "fixed"));
        System.out.println("小明 → " + r.ephemeral() + " / append: " + r.append());
        Session after = store.byId(sid).get();
        Decision dFixed = after.decisions.stream().filter(d -> "REWORDED".equals(d.type)).findFirst().orElse(null);
        check(dFixed != null && dFixed.privately && dFixed.reason == null && "p1".equals(dFixed.byDiscordId),
                "the rewrite is recorded as a private decision by 小明");
        check(msg.thread.size() == threadBefore, "a private answer posts nothing in the thread (no early next batch)");

        r = storm.onButton(s, "p1", "小明", Bench.press(s, "p", pe3.id, "delete"));
        System.out.println("小明 deletes → " + r.append());
        after = store.byId(sid).get();
        check(!miro.items.containsKey("e3"), "the deleted sticky is gone from the board");
        Decision dDel = after.decisions.stream().filter(d -> "DELETE".equals(d.type)).findFirst().orElse(null);
        check(dDel != null && dDel.privately && dDel.reason == null, "the delete keeps no reason in the record");

        System.out.println("\n--- the facilitator answers the thread batch ---");
        for (Proposal p : after.proposals)
            if ("LABEL".equals(p.kind) && p.batch == 1 && !p.resolved)
                System.out.println(storm.onButton(after, "fac", "主持人", Bench.press(after, "p", p.id, "unclear".equals(p.label) ? "skip" : "keep")).append());
        check(msg.thread.stream().anyMatch(x -> x.contains("第 2 批") && x.contains("售後服務完成")),
                "then 小美's question (DMs closed) is asked in the thread, as before");
        after = store.byId(sid).get();

        String history = storm.history(after);
        System.out.println("history → " + history.replace("\n", " / "));
        check(history.contains("回覆私下的便利貼問題") && !history.contains("處理一下") && !history.contains("Redis"),
                "undo history names no sticky for private answers");

        System.out.println("\n=== 3. the export ===");
        Version v = new Version();
        v.id = "私下提問測試 v1";
        v.decisions = after.decisions;
        String md = StormExporter.markdown(v, Map.of());
        String log = md.substring(md.indexOf("## 決策紀錄"));
        System.out.println(log);
        check(log.contains("REWORDED 作者改寫（作者私下決定）") && !log.contains("<@p1>"), "the export says 作者私下決定 and not who");

        List<String> events = Files.readAllLines(Path.of(dataDir, "actions.jsonl")).stream().filter(x -> x.contains(sid)).toList();
        String logText = String.join("\n", events);
        check(logText.contains("private_question") && logText.contains("private_question_failed") && logText.contains("private_answer"),
                "the session log keeps sent, failed and answered private questions (" + events.size() + " lines)");

        System.out.println("\n=== 4. familiar mode: reminders, then 展開 ===");
        msg.dms.clear();
        msg.thread.clear();
        labels.clear();
        labels.put("e1", List.of("too_technical"));   // 小明, not itemized in familiar mode
        labels.put("e6", List.of("color_mismatch"));  // 小華
        miro.items.get("e6").getJSONObject("style").put("fillColor", "light_blue");
        Session f = storm.start("g", "c", "t-pa2", "fac", "主持人", "熟悉模式測試", "board-1", "線上購物：從下單到收貨",
                Stage.BIG_PICTURE, StormTemplate.main(Stage.BIG_PICTURE), null);
        storm.join(f, "p1", "小明", "m1", "小明");
        storm.join(f, "p2", "小華", "m2", "小華");
        storm.onButton(f, "fac", "主持人", Bench.press(f, "mode", "FAMILIAR"));
        storm.onButton(f, "fac", "主持人", Bench.press(f, "modeend"));
        f = store.byId(f.id).get();
        f.step = Step.BP_GAPS;
        store.save(f);
        msg.thread.clear();
        System.out.println("next → " + Bench.next(storm, f, "fac"));
        check(msg.dms.isEmpty(), "familiar mode: reminders are not sent to anyone yet");
        check(msg.thread.stream().anyMatch(t -> t.contains("要看按［展開］")), "the thread shows the count with ［展開］");
        r = storm.onButton(f, "p2", "小華", Bench.press(f, "expand"));
        System.out.println("展開 → " + r.append());
        check(msg.dms.stream().anyMatch(d -> d.to.equals("p1") && d.text.contains("訂單已建立"))
                        && msg.dms.stream().anyMatch(d -> d.to.equals("p2") && d.text.contains("員工旅遊已報名")),
                "after ［展開］ each author gets their own sticky privately");
        // the timeline proposal (cut right away: familiar mode only counted the questions) lists every event; it asks nothing
        check(msg.thread.stream().filter(t -> !t.startsWith("我把流程切成")).noneMatch(t -> t.contains("訂單已建立") || t.contains("員工旅遊已報名")),
                "and no question in the thread names them");
    }


    static void check(boolean ok, String what) {
        Bench.check(ok, what);
    }
}

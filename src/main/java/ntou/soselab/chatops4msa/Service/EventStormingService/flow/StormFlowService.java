package ntou.soselab.chatops4msa.Service.EventStormingService.flow;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader;
import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.store.StormStore;
import ntou.soselab.chatops4msa.Service.MiroService.MiroClient;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * The Process Modelling flow diagram: the bot drafts a UML activity diagram from the wall (the timeline the
 * wall was laid out in, plus the commands, people and policies added since), people answer where unclear
 * paths go, and the facilitator draws it on the board in a frame of its own. Everything can be undone.
 */
@Service
public class StormFlowService {

    private final StormStore store;
    private final BoardReader board;
    private final StormLlm llm;
    private final StormMessenger msg;
    private final MiroEditor editor;

    public StormFlowService(StormStore store, BoardReader board, StormLlm llm, StormMessenger msg, MiroEditor editor) {
        this.store = store;
        this.board = board;
        this.llm = llm;
        this.msg = msg;
        this.editor = editor;
    }

    static final String NOVICE = "UML 活動圖怎麼看：每個方塊是一個人或系統做的一件事（指令 → 它產生的事件），"
            + "菱形是分岔，箭頭上寫走那條路的條件；黑色粗條是同時進行；一條橫條是一個角色。"
            + "順序照事件牆由左到右，我不會改（要改請用 /storming timeline arrange）；分岔後接到哪裡不確定的會問大家，最後由主持人決定要不要畫到白板。";

    /** /storming uml, or entering 流程圖 (actor null). */
    public String draft(Session s, String actor) {
        if (actor == null && !SpeechGate.allow(s, SpeechGate.Kind.FLOW_PROPOSAL)) return "";
        if (s.stage != Stage.PROCESS) return "流程圖在 Process Modelling 畫。";
        if (actor != null && (s.roleOf(actor) == null || s.roleOf(actor) == Role.OBSERVER)) return "請先 /storming join 再起草流程圖。";
        BoardSnapshot snap = read(s);
        if (snap == null) return "讀不到白板。";
        FlowCharts.Wall w = FlowCharts.wall(snap);
        if (w.steps().size() < 2) {
            String r = "事件牆上的事件不到兩張，還畫不出流程圖。";
            if (actor == null) msg.post(s, r);
            return r;
        }
        if (actor == null)
            msg.post(s, "我先把事件牆整理成流程圖（UML 活動圖），大約需要半分鐘。" + (s.mode == Mode.NOVICE ? "\n" + NOVICE : ""));
        JSONObject out = llm.draftFlow(s, FlowCharts.llmColumns(w), FlowCharts.llmNotes(w), json -> FlowCharts.check(w, json));
        FlowChart c = FlowCharts.build(w, out, name(s, snap)).chart();
        c.id = "f" + (s.flows.size() + 1);
        FlowChart earlier = s.flows.stream().filter(x -> !"SKIPPED".equals(x.status)).reduce((a, b) -> b).orElse(null);
        int carried = FlowCharts.carryOver(earlier, c);
        s.flows.stream().filter(x -> "PROPOSED".equals(x.status)).forEach(x -> x.status = "REPLACED");
        s.flows.add(c);
        store.save(s);
        msg.postRows(s, FlowCharts.text(c), FlowCharts.rows(s, c));
        store.log(s.id, actor == null ? "bot" : actor, "flow_proposal", Map.of("flow", c.id, "nodes", c.nodes.size(),
                "edges", c.edges.size(), "questions", c.questions.size(), "byLlm", c.byLlm, "carried", carried));
        return "已起草流程圖，請大家看一下。";
    }

    /** Buttons st:{session}:fl:{flow}:q:{i}:{k} | apply | skip. */
    public StormingService.ButtonResult onButton(Session s, String actor, String actorName, String[] parts) {
        FlowChart c = parts.length > 4 ? s.flows.stream().filter(x -> x.id.equals(parts[3])).findFirst().orElse(null) : null;
        if (c == null || !"PROPOSED".equals(c.status)) return StormingService.ButtonResult.reply("這張流程圖已經處理過了（或有更新的版本）。");
        switch (parts[4]) {
            case "q" -> {
                int i, k;
                try {
                    i = Integer.parseInt(parts[5]);
                    k = Integer.parseInt(parts[6]);
                } catch (RuntimeException e) {
                    return StormingService.ButtonResult.reply("這個按鈕已失效。");
                }
                if (i < 0 || i >= c.questions.size() || k < 0 || k >= c.questions.get(i).options.size())
                    return StormingService.ButtonResult.reply("這個按鈕已失效。");
                if (c.questions.get(i).answer != null) return StormingService.ButtonResult.reply("這一題已經有人回答了。");
                String what = FlowCharts.answer(c, i, k, actor);
                decide(s, "FLOW_PATH", List.of(), "流程圖「" + c.name + "」：" + what, null, actor);
                return new StormingService.ButtonResult("已記錄。", "→ " + actorName + "：" + what, false, null);
            }
            case "apply" -> {
                if (!s.isFacilitator(actor)) return StormingService.ButtonResult.reply("由主持人決定要不要畫到白板。");
                String r = draw(s, c, actor);
                boolean ok = "DRAWN".equals(c.status);
                return new StormingService.ButtonResult(r, ok ? "→ 主持人畫到白板了" : null, ok, null);
            }
            case "skip" -> {
                if (!s.isFacilitator(actor)) return StormingService.ButtonResult.reply("由主持人決定要不要畫到白板。");
                c.status = "SKIPPED";
                decide(s, "FLOW_SKIP", List.of(), c.name, null, actor);
                return StormingService.ButtonResult.done("→ 主持人決定流程圖先不畫");
            }
            default -> {
                return StormingService.ButtonResult.reply("這個按鈕已失效。");
            }
        }
    }

    /**
     * Draws the diagram in a frame of its own under the wall. Drawn again, it replaces the earlier diagram in
     * the same frame (arrows first, then the shapes they join), so undo can put the old one back.
     */
    private String draw(Session s, FlowChart c, String actor) {
        String token = board.token(s);
        if (token == null) return "主持人還沒有連線 Miro，請先跑 /miro_connect。";
        BoardSnapshot snap = read(s);
        if (snap == null) return "讀不到白板。";
        FlowCharts.Layout layout = FlowCharts.layout(c);
        FlowChart previous = s.flows.stream().filter(x -> x != c && "DRAWN".equals(x.status)).reduce((a, b) -> b).orElse(null);
        String frameId;
        try {
            if (previous != null && previous.frameId != null && snap.frames().containsKey(previous.frameId)) {
                frameId = previous.frameId;
                for (String id : previous.connectorIds) try {
                    editor.deleteConnector(token, s.boardId, id);
                } catch (MiroClient.MiroApiException e) {
                    // someone deleted it already
                }
                for (String id : previous.itemIds) try {
                    editor.deleteLabel(token, s.boardId, id);
                } catch (MiroClient.MiroApiException e) {
                    // someone deleted it already
                }
                editor.resizeFrame(token, s.boardId, snap.frames().get(frameId), layout.width(), layout.height());
            } else {
                double[] at = FlowCharts.placement(snap, s.workFrameId, layout);
                frameId = editor.createFrame(token, s.boardId, FlowCharts.FRAME_PREFIX + c.name, at[0], at[1], layout.width(), layout.height());
            }
        } catch (MiroClient.MiroApiException e) {
            return "白板框開不起來：" + e.toUserMessage();
        }
        if (frameId == null) return "白板框開不起來。";
        if (previous != null) previous.status = "REPLACED";
        c.itemIds.clear();
        c.connectorIds.clear();
        Map<String, String> idOf = new HashMap<>();
        int failed = 0, arrowsFailed = 0;
        for (FlowCharts.Box b : layout.boxes()) {
            try {
                String id = switch (b.kind()) {
                    case "legend", "title" -> editor.createText(token, s.boardId, frameId, b.text(), b.x(), b.y(), b.width(), b.fontSize(), b.bold());
                    default -> editor.createNode(token, s.boardId, frameId, b.shape(), b.text(), b.bold(), b.fill(), b.border(),
                            b.fontSize(), b.x(), b.y(), b.width(), b.height());
                };
                if (id == null) failed++;
                else {
                    c.itemIds.add(id);
                    idOf.put(b.key(), id);
                }
            } catch (MiroClient.MiroApiException e) {
                failed++;
            }
        }
        for (FlowCharts.Arrow a : layout.arrows()) {
            String from = idOf.get(a.from()), to = idOf.get(a.to());
            if (from == null || to == null) {
                arrowsFailed++;
                continue;
            }
            try {
                String id = editor.createConnector(token, s.boardId, from, to, a.fromSide(), a.toSide(), a.caption());
                if (id == null) arrowsFailed++;
                else c.connectorIds.add(id);
            } catch (MiroClient.MiroApiException e) {
                arrowsFailed++;
            }
        }
        c.frameId = frameId;
        c.status = "DRAWN";
        long actions = c.nodes.stream().filter(n -> "ACTION".equals(n.kind)).count();
        long diamonds = c.nodes.stream().filter(n -> "DECISION".equals(n.kind)).count();
        long open = c.questions.stream().filter(q -> q.answer == null).count();
        decide(s, "FLOW_DRAW", List.of(), c.name, actions + " 步、" + diamonds + " 個分岔、" + open + " 條路徑待確認", actor);
        String text = "已把流程圖畫到白板（框「" + FlowCharts.FRAME_PREFIX + c.name + "」）：" + actions + " 個步驟、"
                + diamonds + " 個分岔、" + c.lanes.size() + " 條橫條。"
                + (open > 0 ? "還有 " + open + " 條路徑沒人確認，先照草稿畫。" : "")
                + (previous != null ? "之前畫的流程圖已換掉。" : "")
                + (failed + arrowsFailed > 0 ? "\n有 " + failed + " 個方塊、" + arrowsFailed + " 條箭頭沒畫上去（Miro 回錯誤），可以 /storming undo 後再試一次。" : "")
                + "\n附上 Mermaid 版本，可以貼到 GitHub、Notion 等支援 Mermaid 的地方。要還原可以 /storming undo。";
        msg.postFiles(s, text, List.of(StormMessenger.file("flow-" + c.id + ".md", FlowCharts.markdown(c))));
        return "已畫到白板。";
    }

    /** The wall frame's segment name (「流程牆：面試」 → 面試), else the session name. */
    private static String name(Session s, BoardSnapshot snap) {
        BoardReader.Frame f = s.workFrameId == null ? null : snap.frames().get(s.workFrameId);
        if (f != null && !f.title().isBlank()) {
            String t = f.title().trim();
            int colon = t.indexOf('：');
            return colon >= 0 && colon + 1 < t.length() ? t.substring(colon + 1).trim() : t;
        }
        return s.name;
    }

    private BoardSnapshot read(Session s) {
        try {
            return board.read(s);
        } catch (IllegalStateException e) {
            msg.post(s, e.getMessage());
        } catch (MiroClient.MiroApiException e) {
            msg.post(s, "讀不到 Miro 白板：" + e.toUserMessage());
        }
        return null;
    }

    private void decide(Session s, String type, List<String> subjects, String choice, String reason, String by) {
        Decision d = new Decision();
        d.id = UUID.randomUUID().toString().substring(0, 8);
        d.type = type;
        d.subjects = new ArrayList<>(subjects);
        d.choice = choice;
        d.reason = reason;
        d.byDiscordId = by;
        d.at = System.currentTimeMillis();
        s.decisions.add(d);
        store.save(s);
        store.log(s.id, by, "decision", Map.of("type", type, "choice", choice == null ? "" : choice));
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.MiroEditor;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormMessenger;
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
    private final StormKit kit;

    public StormFlowService(StormStore store, BoardReader board, StormLlm llm, StormMessenger msg, MiroEditor editor) {
        this.store = store;
        this.board = board;
        this.llm = llm;
        this.msg = msg;
        this.editor = editor;
        this.kit = new StormKit(store, board, msg);
    }

    static final String NOVICE = "（怎麼看：方塊＝誰做的一件事（指令 → 事件）、菱形＝分岔、黑粗條＝同時進行、一條橫條＝一個角色；順序照事件牆。）";

    private static String quotedNames(List<String> names) {
        return String.join("、", names.stream().map(x -> "「" + x + "」").toList());
    }

    public void buttons(ButtonTable t) {
        t.on("fl", this::onButton, (s, b) -> "q".equals(b.arg(1)) ? "回答流程圖的路徑"
                        : "apply".equals(b.arg(1)) ? "把流程圖畫到白板" : "流程圖先不畫")
                .form("roles", this::rolesForm,
                        (s, actor, name, b, text) -> draft(s, actor, text).press(ButtonResult.done(name + " 填了參與角色，新的流程圖在下面")),
                        StormFlowService::rolesLabel);
    }

    /** What /storming history calls drawing with these roles; null: none were given this time. */
    public static String rolesLabel(String roles) {
        return roles == null ? "起草流程圖" : "填參與角色（" + StormKit.truncate(roles.isBlank() ? "照白板" : roles, 20) + "）並重畫流程圖";
    }

    /** [填參與角色]: who takes part, then the AI puts every step in one of them. */
    private Form rolesForm(Session s, String actor, Press b) {
        if (!s.isFacilitator(actor)) return Form.refused("參與角色由主持人填。");
        // the session may be busy and a form cannot wait for it, so this reads a copy of the list
        FlowChart c = new ArrayList<>(s.flows).stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null);
        return Form.paragraph("參與角色", "這個流程有哪些人參與？", "例如：HR、候選人、面試官（用頓號、逗號或換行分開）。只寫數字就讓 AI 自己取名；清空改回照白板。")
                .optional(FlowRoles.rolesPrefill(s, c), 300);
    }

    /** Entering 流程圖. */
    public void propose(Session s) {
        if (SpeechGate.allow(s, SpeechGate.Kind.FLOW_PROPOSAL)) draft(s, null, null);
    }

    /**
     * /storming uml, or entering 流程圖 (actor null).
     * roles: what the facilitator wrote for who takes part (/storming uml roles:, or the [填參與角色] form): role
     * names ("HR、候選人、面試官"), and the LLM puts every step a person does in one of them; or only how many
     * there are, and the LLM makes up that many roles. Kept for later drafts; blank or 0 goes back to the lanes
     * written on the board. null: not given this time.
     */
    public Answer draft(Session s, String actor, String roles) {
        if (StormKit.demoOnly(s) != null) return Answer.no(StormKit.demoOnly(s));
        if (s.stage != Stage.PROCESS)
            return Answer.no("流程圖在 Process Modelling 畫；Big Picture 請用 /storming timeline arrange 排時間軸。");
        if (actor != null && !StormKit.takesPart(s, actor)) return Answer.no("請先 /storming join 再起草流程圖。");
        if (roles != null) {
            if (actor == null || !s.isFacilitator(actor)) return Answer.no("只有主持人可以設定這個流程有哪些人參與。");
            FlowRoles.RoleInput in = FlowRoles.parseRoles(roles);
            if (in.error() != null) return Answer.no(in.error());
            s.flowRoles = in.count();
            s.flowRoleNames = in.names();
        }
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        FlowWall.Wall w = FlowWall.wall(snap, board.texts(s));
        if (w.steps().size() < 2) {
            String r = "事件牆上的事件不到兩張，還畫不出流程圖。";
            if (actor == null) msg.post(s, r);
            return Answer.no(r);
        }
        if (actor == null)
            msg.post(s, "畫流程圖（UML 活動圖）中（約半分鐘）…" + (s.mode == Mode.NOVICE ? "\n" + NOVICE : ""));
        boolean scoped = s.scope != null && s.scope.confirmed();
        JSONObject out = llm.draft(s, "flow", Map.of("columns", FlowWall.llmColumns(w), "exceptions", FlowWall.llmExceptions(w),
                "notes", FlowWall.llmNotes(w)), json -> FlowPaths.check(w, json, scoped));
        FlowPlan plan = FlowPlan.of(w, out, scoped);
        FlowWall.Wall drawn = plan.wall(w);   // who does what is only asked for what is on the diagram
        List<String> written = s.flowRoleNames == null || s.flowRoleNames.isEmpty() ? null : s.flowRoleNames;
        // nobody wrote who takes part: the people stickies on the board are the roles, for the steps nobody wrote a person for
        List<String> given = written == null && s.flowRoles == null ? FlowRoles.boardRoles(snap.stickies(), drawn) : written;
        boolean fromBoard = written == null && given != null;
        Integer people = given != null ? Integer.valueOf(given.size()) : s.flowRoles;
        int toAssign = FlowRoles.assignable(drawn).size();
        int n = people == null ? 0 : given != null ? people : Math.min(people, toAssign);
        // roles from the board: the LLM only gives out the steps nobody wrote a person for
        JSONObject roleDraft = people == null || toAssign == 0 ? null : llm.draftFlowRoles(s, n, given, FlowWall.llmColumns(drawn),
                fromBoard ? FlowRoles.llmAssignUnwritten(drawn, given) : FlowRoles.llmAssign(drawn), fromBoard,
                json -> fromBoard ? FlowRoles.checkBoard(drawn, json, given) : FlowRoles.checkRoles(drawn, json, n, given));
        FlowRoles.Roles assigned = roleDraft == null ? null
                : fromBoard ? FlowRoles.fromBoard(drawn, roleDraft, given) : FlowRoles.roles(drawn, roleDraft, n, given);
        FlowChart c = FlowPaths.build(w, plan, name(s, snap), assigned).chart();
        if (assigned != null) {
            c.roles = people;
            c.roleNames = given;
            c.rolesFromBoard = fromBoard;
        }
        String by = fromBoard ? "依白板上的人員" : given != null ? "依主持人寫的角色" : "依 " + people + " 個人";
        if (people != null && toAssign == 0)
            c.warnings.add("這段流程的步驟都是系統自動或外部系統做的，沒有要分給人的步驟，所以沒有" + by + "分配。");
        else if (people != null && assigned == null)
            c.warnings.add("這次沒辦法" + by + "分配，先照白板上寫的「誰」畫；可以再按［填參與角色］或打 /storming uml 再試一次。");
        else if (assigned != null && given != null && assigned.names().size() < given.size() && !fromBoard)
            c.warnings.add(quotedNames(given.stream().filter(x -> !assigned.names().contains(x)).toList())
                    + " 這次沒有分到步驟（AI 覺得事件牆上沒有他做的事）。如果不對，可以在白板補上他下的指令（藍色）再重畫。");
        else if (assigned != null && !fromBoard && assigned.names().size() < people)
            c.warnings.add("主持人說有 " + people + " 個人，但要分給人的步驟只分出 " + assigned.names().size() + " 個角色。");
        c.id = "f" + (s.flows.size() + 1);
        FlowChart earlier = s.flows.stream().filter(x -> !"SKIPPED".equals(x.status)).reduce((a, b) -> b).orElse(null);
        int carried = FlowPaths.carryOver(earlier, c);
        s.flows.stream().filter(x -> "PROPOSED".equals(x.status)).forEach(x -> x.status = "REPLACED");
        s.flows.add(c);
        store.save(s);
        msg.postRows(s, FlowText.text(c), FlowText.rows(s, c));
        store.log(s.id, actor == null ? "bot" : actor, "flow_proposal", Map.of("flow", c.id, "nodes", c.nodes.size(),
                "edges", c.edges.size(), "questions", c.questions.size(), "byLlm", c.byLlm, "carried", carried,
                "roles", people == null ? 0 : people, "named", given != null, "fromBoard", fromBoard, "lanes", c.lanes.size()));
        return Answer.done("已起草流程圖，請大家看一下。");
    }

    /** Buttons st:{session}:fl:{flow}:q:{i}:{k} | apply | skip. */
    private ButtonResult onButton(Session s, String actor, String actorName, Press b) {
        FlowChart c = b.args().size() > 1 ? s.flows.stream().filter(x -> x.id.equals(b.arg(0))).findFirst().orElse(null) : null;
        if (c == null || !"PROPOSED".equals(c.status)) return ButtonResult.reply("這張流程圖已經處理過了（或有更新的版本）。");
        switch (b.arg(1)) {
            case "q" -> {
                int i = b.intArg(2, -1), k = b.intArg(3, -1);
                if (i < 0 || i >= c.questions.size() || k < 0 || k >= c.questions.get(i).options.size())
                    return ButtonResult.reply("這個按鈕已失效。");
                if (c.questions.get(i).answer != null) return ButtonResult.reply("這一題已經有人回答了。");
                String what = FlowPaths.answer(c, i, k, actor);
                kit.decide(s, "FLOW_PATH", List.of(), "流程圖「" + c.name + "」：" + what, null, actor);
                return ButtonResult.answered(actorName + "：" + what);
            }
            case "apply" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要畫到白板。");
                return draw(s, c, actor).press(ButtonResult.done("主持人畫到白板了"));
            }
            case "skip" -> {
                if (!s.isFacilitator(actor)) return ButtonResult.reply("由主持人決定要不要畫到白板。");
                c.status = "SKIPPED";
                kit.decide(s, "FLOW_SKIP", List.of(), c.name, null, actor);
                return ButtonResult.done("主持人決定流程圖先不畫");
            }
            default -> {
                return ButtonResult.reply("這個按鈕已失效。");
            }
        }
    }

    /**
     * Draws the diagram in a frame of its own under the wall. Drawn again, it replaces the earlier diagram in
     * the same frame (arrows first, then the shapes they join), so undo can put the old one back.
     */
    private Answer draw(Session s, FlowChart c, String actor) {
        String token = board.token(s);
        if (token == null) return Answer.no("主持人還沒有連線 Miro，請先跑 /miro_connect。");
        BoardSnapshot snap = kit.read(s);
        if (snap == null) return Answer.no("讀不到白板。");
        FlowDrawing.Layout layout = FlowDrawing.layout(c);
        FlowChart previous = s.flows.stream().filter(x -> x != c && "DRAWN".equals(x.status)).reduce((a, b) -> b).orElse(null);
        String frameId;
        try {
            frameId = editor.frameFor(token, s.boardId, snap.frames(),
                    previous == null ? null : new MiroEditor.Drawn(previous.frameId, previous.connectorIds, List.of(), previous.itemIds),
                    FlowWall.FRAME_PREFIX + c.name, () -> FlowDrawing.placement(snap, s.workFrameId, layout), layout.width(), layout.height());
        } catch (MiroClient.MiroApiException e) {
            return Answer.no("白板框開不起來：" + e.toUserMessage());
        }
        if (frameId == null) return Answer.no("白板框開不起來。");
        if (previous != null) previous.status = "REPLACED";
        c.itemIds.clear();
        c.connectorIds.clear();
        Map<String, String> idOf = new HashMap<>();
        int failed = 0, arrowsFailed = 0;
        for (FlowDrawing.Box b : layout.boxes()) {
            String id = MiroEditor.tried(() -> switch (b.kind()) {
                case "legend", "phase", "title" -> editor.createText(token, s.boardId, frameId, b.text(), b.x(), b.y(), b.width(), b.fontSize(), b.bold());
                default -> editor.createNode(token, s.boardId, frameId, b.shape(), b.text(), b.bold(), b.fill(), b.border(),
                        b.fontSize(), b.x(), b.y(), b.width(), b.height());
            });
            if (id == null) {
                failed++;
                continue;
            }
            c.itemIds.add(id);
            idOf.put(b.key(), id);
        }
        for (FlowDrawing.Arrow a : layout.arrows()) {
            String from = idOf.get(a.from()), to = idOf.get(a.to());
            String id = from == null || to == null ? null
                    : MiroEditor.tried(() -> editor.createConnector(token, s.boardId, from, to, a.fromSide(), a.toSide(), a.caption(), a.captionAt()));
            if (id == null) arrowsFailed++;
            else c.connectorIds.add(id);
        }
        c.frameId = frameId;
        c.status = "DRAWN";
        long actions = c.nodes.stream().filter(n -> "ACTION".equals(n.kind)).count();
        long diamonds = c.nodes.stream().filter(n -> "DECISION".equals(n.kind)).count();
        long open = c.questions.stream().filter(q -> q.answer == null).count();
        kit.decide(s, "FLOW_DRAW", List.of(), c.name, actions + " 步、" + diamonds + " 個分岔、" + open + " 條路徑待確認", actor);
        String text = "已把流程圖畫到白板（框「" + FlowWall.FRAME_PREFIX + c.name + "」）：" + actions + " 個步驟、"
                + diamonds + " 個分岔、" + c.lanes.size() + " 條橫條。"
                + (open > 0 ? "還有 " + open + " 條路徑沒人確認，先照草稿畫。" : "")
                + (previous != null ? "之前畫的流程圖已換掉。" : "")
                + (failed + arrowsFailed > 0 ? "\n有 " + failed + " 個方塊、" + arrowsFailed + " 條箭頭沒畫上去（Miro 回錯誤），可以 /storming undo 後再試一次。" : "")
                + "\n附上 Mermaid 版本，可以貼到 GitHub、Notion 等支援 Mermaid 的地方。要還原可以 /storming undo。";
        msg.postFiles(s, text, List.of(StormMessenger.file("flow-" + c.id + ".md", FlowText.markdown(c))));
        return Answer.done("已畫到白板。");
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
}

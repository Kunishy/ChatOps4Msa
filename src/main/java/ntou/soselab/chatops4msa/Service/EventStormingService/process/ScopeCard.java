package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Answer;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonTable;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Form;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Press;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormIds;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Suggestion;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts;
import ntou.soselab.chatops4msa.Service.EventStormingService.llm.StormLlm;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.*;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormTemplate;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;

/**
 * Process Modelling's 框定範圍: the AI drafts the range of the process from the 主軸 (where it starts and ends,
 * what is in and what is not), people suggest changes ([提出修改]) and the facilitator confirms it ([範圍確認]).
 * The confirmed range goes with the 主軸 into every later question the AI is asked.
 */
public class ScopeCard {

    static final int MAX_POINT = 20, MAX_ITEM = 12, MAX_FOCUS = 40, MAX_ITEMS = 5, MAX_EVENTS = 60;

    /** Of the 主軸, here and in SegmentPicker. */
    static final String FACILITATOR_WRITES = "主軸由主持人寫。";

    private final StormKit kit;
    private final StormLlm llm;

    public ScopeCard(StormKit kit, StormLlm llm) {
        this.kit = kit;
        this.llm = llm;
    }

    public void buttons(ButtonTable t) {
        t.on("sc", (s, actor, name, b) -> confirm(s, actor), "確認範圍")
                .form("edit", (s, actor, b) -> Suggestion.form(s, actor, "例如：起點改成「履歷已投遞」；背景調查也要談。"),
                        this::onSuggestion, "給 AI 的範圍修改建議")
                .form("write", (s, actor, b) -> s.isFacilitator(actor)
                                ? Form.line("這場的主軸", "一句話寫這次要拉近哪一段流程", "例如：面試安排") : Form.refused(FACILITATOR_WRITES),
                        this::onFocus, "寫主軸");
    }

    /** At the opening of a Process Modelling session. */
    public void post(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.SCOPE_DRAFT)) return;
        if (s.focus == null || s.focus.isBlank()) {
            kit.msg.post(s, "📌 **這次的範圍**：還沒寫主軸。主持人按［寫主軸］，一句話寫要拉近哪一段流程，我再起草起點、終點和不談的部分。",
                    List.of(Button.primary(StormIds.button(s, "sc", "write"), "寫主軸")));
            return;
        }
        Answer r = draft(s, null, null, null);
        if (!r.done()) kit.msg.post(s, r.text());
    }

    /** Posts a new draft from the 主軸. current and suggestion: null the first time. header: its first line, or null. */
    private Answer draft(Session s, Scope current, Suggestion suggestion, String header) {
        String focus = s.focus;
        JSONObject out = llm.draft(s, "draft_scope", Map.of("focus", focus, "events", events(s),
                "current", current == null ? "" : toJson(current).toString(),
                "suggestion", Suggestion.textOf(suggestion)), json -> check(json, focus));
        Scope sc = read(out, focus);
        if (sc == null)
            return Answer.no("AI 這次沒有起草出範圍。主軸是「" + focus + "」；開始前請大家口頭說好從哪裡開始、到哪裡結束。");
        s.scope = sc;
        kit.store.save(s);
        kit.msg.post(s, (header == null ? "" : header + "\n") + text(sc), buttons(s));
        kit.store.log(s.id, "bot", "scope_draft", Map.of("suggested", suggestion != null));
        return Answer.done("範圍的草稿在討論串。");
    }

    private static List<Button> buttons(Session s) {
        return List.of(Button.success(StormIds.button(s, "sc", "confirm"), "範圍確認"),
                Button.secondary(StormIds.button(s, "sc", "edit"), "提出修改"));
    }

    /** Event texts already on the board (empty when the board is a demo one or has none). */
    private String events(Session s) {
        if (!StormTemplate.of(s).readsBoard) return "";
        BoardSnapshot snap = kit.readQuiet(s);
        if (snap == null) return "";
        List<String> texts = StormRules.byX(snap.ofType(StickyType.EVENT)).stream().map(x -> Texts.oneLine(x.text)).filter(t -> !t.isEmpty())
                .limit(MAX_EVENTS).toList();
        return texts.isEmpty() ? "" : new JSONArray(texts).toString();
    }

    /** st:{session}:sc:confirm. */
    private ButtonResult confirm(Session s, String actor) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("範圍由主持人確認；想改的話按［提出修改］。");
        if (s.scope == null) return ButtonResult.reply("還沒有範圍可以確認。");
        if (s.scope.confirmed()) return ButtonResult.expired("範圍已經確認過了。");
        s.scope.status = "CONFIRMED";
        s.scope.confirmedBy = actor;
        kit.decide(s, "SCOPE_CONFIRM", List.of(), s.scope.line(), null, actor);
        return ButtonResult.done("主持人確認了範圍");
    }

    private ButtonResult onSuggestion(Session s, String actor, String actorName, Press b, String text) {
        return Suggestion.take(s, actor, actorName, text, s.scope != null, suggestion -> {
            kit.decide(s, "SCOPE_SUGGEST", List.of(), suggestion.kept(), null, actor);
            return draft(s, s.scope, suggestion, suggestion.header(""));
        });
    }

    /** [寫主軸], shown when the 主軸 was left empty at the start. */
    private ButtonResult onFocus(Session s, String actor, String actorName, Press b, String text) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply(FACILITATOR_WRITES);
        if (text.isEmpty()) return ButtonResult.reply("沒有寫內容。");
        s.focus = StormKit.truncate(text, 200);
        kit.decide(s, "FOCUS", List.of(), s.focus, null, actor);
        return draft(s, null, null, "→ 主持人寫了主軸：「" + s.focus + "」。").press(ButtonResult.done(actorName + " 寫了主軸"));
    }

    // =====================================================================
    // pure parts
    // =====================================================================

    /** The AI's answer as a range, or null without a start and an end. A missing 主軸 stays the one given. */
    public static Scope read(JSONObject out, String focus) {
        if (out == null) return null;
        String start = Texts.oneLine(out.optString("start")), end = Texts.oneLine(out.optString("end"));
        if (start.isEmpty() || end.isEmpty()) return null;
        Scope sc = new Scope();
        String f = Texts.oneLine(out.optString("focus"));
        sc.focus = f.isEmpty() || f.length() > MAX_FOCUS ? focus : f;
        sc.start = StormKit.truncate(start, MAX_POINT);
        sc.end = StormKit.truncate(end, MAX_POINT);
        sc.includes = items(out.optJSONArray("includes"));
        sc.excludes = items(out.optJSONArray("excludes"));
        return sc;
    }

    /** For the call log: null when the answer cannot be used. */
    public static String check(JSONObject out, String focus) {
        Scope sc = read(out, focus);
        return sc == null ? null : sc.includes.size() + " in, " + sc.excludes.size() + " out";
    }

    private static List<String> items(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length() && out.size() < MAX_ITEMS; i++) {
            String t = Texts.oneLine(arr.optString(i));
            if (!t.isEmpty() && !out.contains(t)) out.add(StormKit.truncate(t, MAX_ITEM));
        }
        return out;
    }

    /** The range card as posted. */
    public static String text(Scope sc) {
        StringBuilder sb = new StringBuilder("📌 **這次的範圍**（AI 依主軸起草，請大家看一下）");
        sb.append("\n> **主軸**　").append(sc.focus);
        sb.append("\n> **起點**　").append(sc.start);
        sb.append("\n> **終點**　").append(sc.end);
        if (!sc.includes.isEmpty()) sb.append("\n> **包含**　").append(String.join("、", sc.includes));
        if (!sc.excludes.isEmpty()) sb.append("\n> **不談**　").append(String.join("、", sc.excludes));
        sb.append("\n沒問題主持人按［範圍確認］；要改按［提出修改］告訴 AI。");
        return sb.toString();
    }

    static JSONObject toJson(Scope sc) {
        return new JSONObject().put("focus", sc.focus).put("start", sc.start).put("end", sc.end)
                .put("includes", new JSONArray(sc.includes)).put("excludes", new JSONArray(sc.excludes));
    }
}

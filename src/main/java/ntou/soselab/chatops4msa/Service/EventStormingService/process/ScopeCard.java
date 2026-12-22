package ntou.soselab.chatops4msa.Service.EventStormingService.process;

import ntou.soselab.chatops4msa.Service.EventStormingService.board.BoardReader.BoardSnapshot;
import ntou.soselab.chatops4msa.Service.EventStormingService.check.StormRules;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.ButtonResult;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.SpeechGate;
import ntou.soselab.chatops4msa.Service.EventStormingService.core.StormKit;
import ntou.soselab.chatops4msa.Service.EventStormingService.discord.StormIds;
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

    private final StormKit kit;
    private final StormLlm llm;

    public ScopeCard(StormKit kit, StormLlm llm) {
        this.kit = kit;
        this.llm = llm;
    }

    /** At the opening of a Process Modelling session. */
    public void post(Session s) {
        if (!SpeechGate.allow(s, SpeechGate.Kind.SCOPE_DRAFT)) return;
        if (s.focus == null || s.focus.isBlank()) {
            kit.msg.post(s, "📌 **這次的範圍**：還沒寫主軸。主持人按［寫主軸］，一句話寫要拉近哪一段流程，我再起草起點、終點和不談的部分。",
                    List.of(Button.primary(StormIds.button(s, "sc", "write"), "寫主軸")));
            return;
        }
        String r = draft(s, s.focus, null, null, null);
        if (r != null) kit.msg.post(s, r);
    }

    /** Posts a new draft; null when posted, else what to say instead. */
    private String draft(Session s, String focus, Scope current, String suggestion, String header) {
        JSONObject out = llm.draftScope(s, focus, events(s), current == null ? "" : toJson(current).toString(),
                suggestion == null ? "" : suggestion, json -> check(json, focus));
        Scope sc = read(out, focus);
        if (sc == null) return "AI 這次沒有起草出範圍。主軸是「" + focus + "」；開始前請大家口頭說好從哪裡開始、到哪裡結束。";
        s.scope = sc;
        kit.store.save(s);
        kit.msg.post(s, (header == null ? "" : header + "\n") + text(sc), buttons(s));
        kit.store.log(s.id, "bot", "scope_draft", Map.of("suggested", suggestion != null));
        return null;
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
        List<String> texts = StormRules.byX(snap.ofType(StickyType.EVENT)).stream().map(x -> clean(x.text)).filter(t -> !t.isEmpty())
                .limit(MAX_EVENTS).toList();
        return texts.isEmpty() ? "" : new JSONArray(texts).toString();
    }

    /** st:{session}:sc:confirm ([提出修改] and [寫主軸] open a form first). */
    public ButtonResult onButton(Session s, String actor) {
        if (!s.isFacilitator(actor)) return ButtonResult.reply("範圍由主持人確認；想改的話按［提出修改］。");
        if (s.scope == null) return ButtonResult.reply("還沒有範圍可以確認。");
        if (s.scope.confirmed()) return new ButtonResult("範圍已經確認過了。", null, true);
        s.scope.status = "CONFIRMED";
        s.scope.confirmedBy = actor;
        kit.decide(s, "SCOPE_CONFIRM", List.of(), s.scope.line(), null, actor);
        return ButtonResult.done("→ 主持人確認了範圍");
    }

    /** The [提出修改] form (anyone who joined), or [寫主軸] when the 主軸 was left empty (the facilitator). */
    public String onForm(Session s, String actor, String actorName, String what, String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return "沒有寫內容。";
        if ("write".equals(what)) {
            if (!s.isFacilitator(actor)) return "主軸由主持人寫。";
            s.focus = StormKit.truncate(t, 200);
            kit.decide(s, "FOCUS", List.of(), s.focus, null, actor);
            String r = draft(s, s.focus, null, null, "→ 主持人寫了主軸：「" + s.focus + "」。");
            return r == null ? "已寫好主軸，範圍草稿在討論串。" : r;
        }
        if (!StormKit.takesPart(s, actor)) return "請先 /storming join 再提出修改。";
        if (s.scope == null) return "還沒有範圍可以改。";
        kit.decide(s, "SCOPE_SUGGEST", List.of(), StormKit.truncate(t, 200), null, actor);
        String r = draft(s, s.focus, s.scope, t, "→ " + actorName + " 建議：「" + StormKit.truncate(t, 100) + "」。AI 改好的版本：");
        return r == null ? "已照你的建議改好，新的版本在討論串（要再由主持人確認）。" : r;
    }

    // =====================================================================
    // pure parts
    // =====================================================================

    /** The AI's answer as a range, or null without a start and an end. A missing 主軸 stays the one given. */
    public static Scope read(JSONObject out, String focus) {
        if (out == null) return null;
        String start = clean(out.optString("start")), end = clean(out.optString("end"));
        if (start.isEmpty() || end.isEmpty()) return null;
        Scope sc = new Scope();
        String f = clean(out.optString("focus"));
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
            String t = clean(arr.optString(i));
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

    private static String clean(String s) {
        return s == null ? "" : s.replace("\n", " ").trim();
    }
}

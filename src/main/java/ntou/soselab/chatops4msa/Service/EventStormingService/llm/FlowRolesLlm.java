package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.llm.LlmRunner.Raw;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.*;
import java.util.function.Function;

import static ntou.soselab.chatops4msa.Service.EventStormingService.core.Texts.objects;

/**
 * The lanes of the flow diagram: puts each step a person does in one role. One more try when the answer has too many
 * or too few roles, or names a role nobody gave.
 */
final class FlowRolesLlm {

    private final LlmRunner runner;
    private final StormContextBuilder ctx;

    FlowRolesLlm(LlmRunner runner, StormContextBuilder ctx) {
        this.runner = runner;
        this.ctx = ctx;
    }

    /** See {@link StormLlm#draftFlowRoles}. */
    JSONObject draft(Session session, int roles, List<String> names, String columns, String assign, boolean unwrittenOnly,
                     Function<JSONObject, String> check) {
        boolean named = names != null && !names.isEmpty();
        Map<String, String> values = ctx.base(session);
        values.put("roles", String.valueOf(roles));
        values.put("names", named ? String.join("、", names) : "");
        values.put("columns", columns);
        values.put("assign", assign);
        values.put("note", "");
        values.put("rule", unwrittenOnly
                ? "角色只能用 <names> 裡的名稱（白板上貼的人員），一字不差。<assign> 只有白板上還沒寫誰的步驟：每一步看 command 是誰下的指令、event 是誰讓它發生的，分給最可能的人；每一步都要分，真的看不出來才跟前一步同一個人。不用每個角色都分到，沒有他的事就不要寫他。"
                : named ? "角色只能用 <names> 裡的名稱，一字不差。" : "角色要剛好 " + roles + " 個。");
        JSONObject fallback = null;   // usable but not quite what was asked: kept in case the second try is worse
        int fallbackScore = Integer.MIN_VALUE;
        for (int attempt = 1; ; attempt++) {
            Raw raw = runner.call(session.id, "flow_roles", values);
            if (raw == null) return fallback;
            String summary = check.apply(raw.json);
            List<String> given = filled(raw.json);
            int filled = given.size();
            List<String> off = named ? notGiven(given, names) : List.of();
            boolean tooMany = !named && summary == null && filled > roles;
            boolean tooFew = !named && summary != null && filled < roles;
            boolean offNames = summary != null && !off.isEmpty();
            boolean again = attempt == 1 && (tooMany || tooFew || offNames);
            raw.log((summary == null ? "unusable: " + (tooMany ? filled + " roles for " + roles : "no roles")
                    : (tooFew ? "short: " + filled + " of " + roles + " roles, "
                    : offNames ? "not given: " + String.join(", ", off) + ", " : "ok: ") + summary) + (again ? ", asking again" : ""));
            if (summary != null && !tooFew && !offNames) return raw.json;
            int score = named ? -off.size() : filled;
            if (summary != null && score > fallbackScore) {
                fallback = raw.json;
                fallbackScore = score;
            }
            if (!again) return fallback;
            // one more try; merging, splitting or renaming roles in code would put steps with the wrong people
            values.put("note", offNames
                    ? "（你上一次用了主持人沒寫的角色：" + String.join("、", off) + "。只能用 <names> 裡的角色，名稱一字不差。）"
                    : tooMany
                    ? "（你上一次分出了 " + filled + " 個角色，比 " + roles + " 個多。請把職責相近的合併。）"
                    : "（你上一次只分出 " + filled + " 個有事件的角色，比 " + roles + " 個少。請把事情最多的角色依工作拆開，每個角色至少一個事件。）");
        }
    }

    /** Names of the roles in the answer that got at least one step. */
    private static List<String> filled(JSONObject out) {
        List<String> names = new ArrayList<>();
        for (JSONObject r : objects(out == null ? null : out.optJSONArray("roles"))) {
            JSONArray steps = r.optJSONArray("steps");
            if (steps != null && !steps.isEmpty()) names.add(r.optString("name").trim());
        }
        return names;
    }

    /** Those that are not one of the names given (ignoring case and spaces). */
    private static List<String> notGiven(List<String> filled, List<String> names) {
        Set<String> given = new HashSet<>();
        names.forEach(n -> given.add(key(n)));
        return filled.stream().filter(n -> !n.isEmpty() && !given.contains(key(n))).toList();
    }

    private static String key(String name) {
        return name.replaceAll("\\s+", "").toLowerCase();
    }
}

package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Decision;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Mode;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Builds the context of one LLM call from the store, never from chat history:
 * rules live in the prompt file; this adds the focus line (with the confirmed range in Process Modelling), the mode, the human decisions about these
 * stickies (so the LLM does not re-raise them) and the stickies themselves as data.
 */
@Component
public class StormContextBuilder {

    public Map<String, String> base(Session session) {
        Map<String, String> values = new LinkedHashMap<>();
        // a confirmed Process Modelling range says where the process starts and ends, and what is left out
        values.put("focus", session.scope != null && session.scope.confirmed() ? session.scope.line()
                : session.focus == null || session.focus.isBlank() ? "（未提供）" : session.focus);
        values.put("mode", session.mode == Mode.NOVICE ? "新手" : "熟悉");
        return values;
    }

    public String stickies(List<Sticky> stickies) {
        JSONArray arr = new JSONArray();
        for (Sticky s : stickies) {
            arr.put(new JSONObject().put("id", s.id).put("text", s.text).put("color", s.color)
                    .put("x", Math.round(s.x)).put("y", Math.round(s.y)));
        }
        return arr.toString();
    }

    /** Decisions that involve any of these stickies, so the LLM leaves them alone. */
    public String decided(Session session, Collection<Sticky> stickies) {
        Set<String> ids = new HashSet<>();
        for (Sticky s : stickies) ids.add(s.id);
        JSONArray arr = new JSONArray();
        for (Decision d : session.decisions) {
            if (d.subjects.stream().anyMatch(ids::contains)) {
                arr.put(new JSONObject().put("stickies", new JSONArray(d.subjects)).put("decision", d.type)
                        .put("choice", d.choice == null ? "" : d.choice));
            }
        }
        return arr.toString();
    }

    public String lines(List<String> lines) {
        return new JSONArray(lines).toString();
    }
}

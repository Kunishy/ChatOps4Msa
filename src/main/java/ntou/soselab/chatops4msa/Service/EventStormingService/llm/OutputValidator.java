package ntou.soselab.chatops4msa.Service.EventStormingService.llm;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Checks LLM output before anything reaches Discord: only known labels, only sticky ids that exist,
 * evidence required, nothing that edits the board. Invalid items are dropped, not repaired.
 */
@Component
public class OutputValidator {

    public static final Set<String> LABELS = Set.of(
            "out_of_scope", "unsure_scope", "too_technical", "too_coarse", "question",
            "not_event", "external_system", "unclear", "color_mismatch");

    public record Checked<T>(List<T> items, List<String> problems) {
        public String summary() {
            return problems.isEmpty() ? "ok" : String.join("; ", problems);
        }
    }

    public Checked<JSONObject> labels(JSONObject out, Set<String> knownIds) {
        List<JSONObject> kept = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        JSONArray items = out == null ? null : out.optJSONArray("items");
        if (items == null) return new Checked<>(kept, List.of("no items array"));
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null || !knownIds.contains(it.optString("id"))) {
                problems.add("unknown id at " + i);
                continue;
            }
            JSONArray labels = it.optJSONArray("labels");
            JSONArray clean = new JSONArray();
            if (labels != null) for (int k = 0; k < labels.length(); k++) {
                String l = labels.optString(k);
                if (LABELS.contains(l)) clean.put(l);
                else problems.add("unknown label " + l);
            }
            double c = it.optDouble("confidence", -1);
            if (clean.length() > 0 && (c < 0 || c > 1)) {
                problems.add("bad confidence for " + it.optString("id"));
                continue;
            }
            if (clean.length() > 0 && it.optString("evidence", "").isBlank()) {
                problems.add("no evidence for " + it.optString("id"));
                continue;
            }
            it.put("labels", clean);
            kept.add(it);
        }
        return new Checked<>(kept, problems);
    }

    /** Questions only: each item needs a non-empty question, and any referenced id must exist. */
    public Checked<JSONObject> questions(JSONObject out, String arrayKey, Set<String> knownIds, int max) {
        List<JSONObject> kept = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        JSONArray items = out == null ? null : out.optJSONArray(arrayKey);
        if (items == null) return new Checked<>(kept, List.of("no " + arrayKey + " array"));
        for (int i = 0; i < items.length() && kept.size() < max; i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null || it.optString("question", "").isBlank()) {
                problems.add("empty question at " + i);
                continue;
            }
            String ref = it.optString("stickyId", it.optString("afterStickyId", ""));
            if (!ref.isBlank() && !knownIds.contains(ref)) {
                problems.add("unknown id " + ref);
                continue;
            }
            kept.add(it);
        }
        return new Checked<>(kept, problems);
    }

    /**
     * A full order of the events: known ids only, each once; ids the LLM left out keep their current
     * relative order at the end. Returns null items when there is no order array at all.
     */
    public Checked<String> order(JSONObject out, List<String> currentOrder) {
        List<String> problems = new ArrayList<>();
        JSONArray arr = out == null ? null : out.optJSONArray("order");
        if (arr == null) return new Checked<>(null, List.of("no order array"));
        Set<String> known = new HashSet<>(currentOrder);
        List<String> kept = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String id = arr.optString(i);
            if (known.contains(id) && !kept.contains(id)) kept.add(id);
            else problems.add("dropped " + id);
        }
        for (String id : currentOrder) {
            if (!kept.contains(id)) {
                kept.add(id);
                problems.add("missing " + id);
            }
        }
        return new Checked<>(kept, problems);
    }

    /** Groups: known ids only, each sticky in at most one group, a reason for every group. */
    public Checked<JSONObject> groups(JSONObject out, Set<String> knownIds) {
        List<JSONObject> kept = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        Set<String> used = new HashSet<>();
        JSONArray items = out == null ? null : out.optJSONArray("groups");
        if (items == null) return new Checked<>(kept, List.of("no groups array"));
        for (int i = 0; i < items.length(); i++) {
            JSONObject g = items.optJSONObject(i);
            if (g == null || g.optString("reason", "").isBlank() || g.optString("name", "").isBlank()) {
                problems.add("group without name or reason at " + i);
                continue;
            }
            JSONArray ids = g.optJSONArray("stickyIds");
            JSONArray clean = new JSONArray();
            if (ids != null) for (int k = 0; k < ids.length(); k++) {
                String id = ids.optString(k);
                if (knownIds.contains(id) && used.add(id)) clean.put(id);
                else problems.add("dropped id " + id);
            }
            if (clean.length() == 0) continue;
            g.put("stickyIds", clean);
            kept.add(g);
        }
        return new Checked<>(kept, problems);
    }
}

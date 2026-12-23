package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Small text and JSON helpers used by every stage. */
public final class Texts {

    private Texts() {
    }

    /** Without line breaks or repeated spaces; "" for null. */
    public static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    /** The same, cut to max characters. */
    public static String oneLine(String text, int max) {
        String t = oneLine(text);
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }

    /** Every two characters next to each other: what texts are compared by. */
    public static Set<String> bigrams(String text) {
        Set<String> out = new HashSet<>();
        if (text.length() == 1) out.add(text);
        for (int i = 0; i + 1 < text.length(); i++) out.add(text.substring(i, i + 2));
        return out;
    }

    /** The texts of an array in the LLM's answer, blank ones left out; empty when there is no array. */
    public static List<String> strings(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }

    /** The objects of an array in the LLM's answer, anything else in it left out; empty when there is no array. */
    public static List<JSONObject> objects(JSONArray arr) {
        List<JSONObject> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }
}

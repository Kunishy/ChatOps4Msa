package ntou.soselab.chatops4msa.Service.EventStormingService.check;

import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Sticky;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.*;

/**
 * Finds groups of possibly duplicated stickies.
 * With storming.sbert.url set, it calls a small SBERT service: POST {url}/embed {"sentences":[...]}
 * returning {"embeddings":[[...], ...]}, and uses cosine similarity.
 * Without it, it falls back to character-bigram Jaccard (weaker, but needs nothing).
 */
@Component
public class SimilarityService {

    private final String sbertUrl;
    private final double sbertThreshold;
    private final double lexicalThreshold;
    private final RestTemplate rest = new RestTemplate();

    public SimilarityService(Environment env) {
        this.sbertUrl = env.getProperty("storming.sbert.url", "");
        this.sbertThreshold = Double.parseDouble(env.getProperty("storming.similarity.sbert-threshold", "0.8"));
        this.lexicalThreshold = Double.parseDouble(env.getProperty("storming.similarity.lexical-threshold", "0.35"));
    }

    public List<List<Sticky>> duplicateGroups(List<Sticky> stickies, Set<String> keptApartPairs) {
        if (stickies.size() < 2) return List.of();
        if (!sbertUrl.isBlank()) {
            try {
                Map<String, double[]> vectors = embed(stickies);
                return StormRules.similarGroups(stickies,
                        (a, b) -> cosine(vectors.get(a.id), vectors.get(b.id)), sbertThreshold, keptApartPairs);
            } catch (Exception e) {
                System.out.println("[Storm] SBERT unavailable, falling back to lexical similarity: " + e.getClass().getSimpleName());
            }
        }
        return StormRules.similarGroups(stickies,
                (a, b) -> StormRules.bigramJaccard(a.text, b.text), lexicalThreshold, keptApartPairs);
    }

    public String method() {
        return sbertUrl.isBlank() ? "lexical" : "sbert";
    }

    private Map<String, double[]> embed(List<Sticky> stickies) {
        JSONArray sentences = new JSONArray();
        for (Sticky s : stickies) sentences.put(s.text);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String body = rest.postForObject(sbertUrl + "/embed",
                new HttpEntity<>(new JSONObject().put("sentences", sentences).toString(), headers), String.class);
        JSONArray embeddings = new JSONObject(body).getJSONArray("embeddings");
        Map<String, double[]> out = new HashMap<>();
        for (int i = 0; i < stickies.size(); i++) {
            JSONArray v = embeddings.getJSONArray(i);
            double[] arr = new double[v.length()];
            for (int k = 0; k < v.length(); k++) arr[k] = v.getDouble(k);
            out.put(stickies.get(i).id, arr);
        }
        return out;
    }

    private static double cosine(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length) return 0;
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}

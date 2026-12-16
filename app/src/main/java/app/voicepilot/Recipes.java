package app.voicepilot;

import android.content.Context;
import android.content.SharedPreferences;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.Map;

/**
 * The cache: a request that worked once is saved as its exact steps, and replayed on the phone next time with no
 * call to Claude. Steps name elements by their text ("Anna"), not their number, so they survive layout changes;
 * if a step can't be matched, the replay stops and Claude takes over from there.
 */
final class Recipes {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Map<String, Object>>> STEPS = new TypeReference<>() {};
    private static final String FILLER = "\\b(pilot|please|can you|could you|would you|for me|now|bitte|kannst du|mal|jetzt)\\b";

    /** Same words, ignoring case, punctuation and politeness: "Pilot, open WhatsApp please." = "open whatsapp". */
    static String key(String request) {
        return request.toLowerCase().replaceAll("[^\\p{L}\\p{N} ]", " ").replaceAll(FILLER, " ").replaceAll("\\s+", " ").trim();
    }

    static List<Map<String, Object>> get(Context ctx, String request) {
        String saved = prefs(ctx).getString(key(request), null);
        if (saved == null) return null;
        try { return JSON.readValue(saved, STEPS); } catch (Exception e) { return null; }
    }

    static void put(Context ctx, String request, List<Map<String, Object>> steps) {
        try { prefs(ctx).edit().putString(key(request), JSON.writeValueAsString(steps)).apply(); } catch (Exception ignored) {}
    }

    static void forget(Context ctx, String request) { prefs(ctx).edit().remove(key(request)).apply(); }

    static Map<String, Object> parse(String json) {
        try {
            return json.isBlank() ? Map.of() : JSON.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static SharedPreferences prefs(Context ctx) { return ctx.getSharedPreferences("recipes", Context.MODE_PRIVATE); }

    private Recipes() {}
}

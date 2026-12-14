package io.freemytv;

import java.util.ArrayList;
import java.util.List;

/** Decide when to give the speaker more time or ask for a correction. Never infer noise from volume alone. */
final class VoicePolicy {
    static final int MAX_MS = 15_000;
    private VoicePolicy() {}

    static boolean earlyMiss(long elapsed, boolean retried) {
        return !retried && elapsed >= 0 && elapsed < 3500;
    }

    static List<String> suggestions(List<String> hypotheses) {
        List<String> words = new ArrayList<>(), seen = new ArrayList<>();
        if (hypotheses == null) return words;
        for (String text : hypotheses) {
            if (text == null) continue;
            String key = SearchSpec.fold(text);
            if (key.length() == 0 || seen.contains(key)) continue;
            seen.add(key);
            words.add(text.trim());
            if (words.size() == 3) break;
        }
        return words;
    }

    static boolean confirm(float[] scores, int alternatives, long elapsed) {
        float first = scores == null || scores.length == 0 ? -1 : scores[0];
        if (elapsed >= 0 && elapsed < 1150) return true;
        if (first < 0 || first > 1 || Float.isNaN(first)) return false;
        if (first < .58f) return true;
        return alternatives > 1 && scores.length > 1 && scores[1] >= 0 &&
                first < .88f && Math.abs(first - scores[1]) < .10f;
    }
}

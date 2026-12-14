package io.freemytv;

import java.util.regex.Pattern;

/** Shared bounds for the remote, the catalogue and its background workers. */
final class CatalogPolicy {
    static final int PAGE = 10, MAX = 50;
    static final long HOUR = 3600_000L;
    static final long RATED = 24 * HOUR, UNRATED = 6 * HOUR;
    static final int DAILY_BUDGET = 450;
    private static final Pattern IMDB = Pattern.compile("tt[0-9]{5,12}");
    private static final Pattern SCORE = Pattern.compile("(?:[1-9](?:\\.[0-9])?|10(?:\\.0)?)");

    private CatalogPolicy() {}

    static int pages(int requested, int batch) {
        return Math.max(1, Math.min(requested, (MAX + batch - 1) / batch));
    }

    static int limit(int requested, int batch) {
        return Math.min(MAX, pages(requested, batch) * batch);
    }

    static String id(String external, String root) {
        if (external != null && IMDB.matcher(external).matches()) return external;
        return root != null && IMDB.matcher(root).matches() ? root : "";
    }

    static String rating(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        if (value.endsWith("/10")) value = value.substring(0, value.length() - 3).trim();
        return SCORE.matcher(value).matches() ? value : "";
    }

    static boolean freshRating(long now, long at, String value) {
        return ServicePolicy.fresh(now, at, value.isEmpty() ? UNRATED : RATED);
    }

    // A rolling reserve for other clients using the same key. A clock correction must not lock it forever.
    static boolean canQuery(long now, long retryAt, long window, int used) {
        if (retryAt > now && retryAt - now <= 24 * HOUR) return false;
        return used < DAILY_BUDGET || !ServicePolicy.fresh(now, window, 24 * HOUR);
    }

    static int nextBatch(int size, int available, int batch) {
        return Math.max(0, Math.min(Math.min(MAX, available) - size, batch));
    }
}

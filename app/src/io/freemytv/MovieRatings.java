package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One serial worker per home process. It rechecks the cache after queuing so two copies cost one lookup. */
final class MovieRatings {
    private final SharedPreferences scores, legacy;
    private final File index;
    private final Map<String, String> local = new HashMap<>();
    private volatile long checkedAt;
    private static final long DAY = 24 * CatalogPolicy.HOUR;
    private static final String URL_RATINGS = "https://datasets.imdbws.com/title.ratings.tsv.gz";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<Recs.Pick> asking = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> retry = new HashMap<>();

    MovieRatings(Context c, SharedPreferences legacy) {
        scores = c.getSharedPreferences("ratings-v2", Context.MODE_PRIVATE);
        index = new File(c.getCacheDir(), "imdb-scores.v1");
        this.legacy = legacy;
    }

    /** Only the home process schedules this. Reserve the daily attempt on disk before contacting IMDb. */
    void ensureDataset() {
        long now = System.currentTimeMillis();
        if (!Config.IMDB_DATASET || ServicePolicy.fresh(now, checkedAt, 60_000L)) return;
        checkedAt = now;
        worker.execute(() -> {
            if (ServicePolicy.fresh(now, scores.getLong("datasetAttempt", 0), DAY)
                    || ServicePolicy.fresh(now, index.lastModified(), DAY)) return;
            if (index.getParentFile().getUsableSpace() < 64L * 1024 * 1024) return;
            if (!scores.edit().putLong("datasetAttempt", now).commit()) return;
            int priority = android.os.Process.getThreadPriority(android.os.Process.myTid());
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                HttpURLConnection c = (HttpURLConnection) new URL(URL_RATINGS).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(10000);
                c.setReadTimeout(20000);
                c.setRequestProperty("Accept-Encoding", "identity");
                try {
                    int status = c.getResponseCode();
                    if (status != 200 || c.getContentLengthLong() > 32L * 1024 * 1024) {
                        AppLog.w("catalog: IMDb dataset HTTP " + status);
                        return;
                    }
                    int count;
                    try (java.io.InputStream in = c.getInputStream()) {
                        count = ImdbIndex.update(index, in, 1_000_000);
                    }
                    local.clear();
                    AppLog.w("catalog: IMDb rows=" + count + " bytes=" + index.length()
                            + " elapsed_ms=" + (System.currentTimeMillis() - now));
                } finally {
                    c.disconnect();
                }
            } catch (Exception | OutOfMemoryError e) {
                AppLog.w("catalog: IMDb dataset " + e.getClass().getSimpleName());
            } finally {
                // Keep the worker at background priority when the firmware disallows priority changes.
                try { android.os.Process.setThreadPriority(priority); } catch (RuntimeException ignored) {}
            }
        });
    }

    private String official(String id, long now) {
        if (!Config.IMDB_DATASET || !ServicePolicy.fresh(now, index.lastModified(), 7 * DAY)) return "";
        if (local.size() >= 512) local.clear();
        return local.computeIfAbsent(id, key -> ImdbIndex.lookup(index, key));
    }

    private static final class Score {
        long at;
        String value = "";
    }

    private Score saved(String id) {
        Score score = new Score();
        if (id.isEmpty()) return score;
        String row = scores.getString(id, null);
        if (row == null) row = legacy.getString("imdb:" + id, "");
        int bar = row.indexOf('|');
        if (bar > 0) try {
            score.at = Long.parseLong(row.substring(0, bar));
            score.value = CatalogPolicy.rating(row.substring(bar + 1));
        } catch (NumberFormatException ignored) {}
        return score;
    }

    // Runs off the UI thread. Never fan out OMDb requests when filtering an entire page.
    boolean indexed() {
        return Config.IMDB_DATASET && ServicePolicy.fresh(System.currentTimeMillis(), index.lastModified(), 7 * DAY);
    }

    void loadForSearch(Recs.Pick p) {
        if (p.imdbId.isEmpty()) return;
        String value = indexed() ? ImdbIndex.lookup(index, p.imdbId) : "";
        if (value.isEmpty()) {
            Score score = saved(p.imdbId);
            if (CatalogPolicy.freshRating(System.currentTimeMillis(), score.at, score.value)) value = score.value;
        }
        apply(p, value);
    }

    void restore(Recs.Pick p) { apply(p, saved(p.imdbId).value); }

    private static boolean apply(Recs.Pick p, String value) {
        if (value.isEmpty()) return false;
        String label = "IMDb " + value.replace('.', java.text.DecimalFormatSymbols.getInstance(Ui.locale()).getDecimalSeparator());
        if (label.equals(p.rating)) return false;
        p.rating = label;
        return true;
    }

    void refresh(Recs.Pick p, Runnable changed) {
        String id = p.imdbId;
        if (id.isEmpty() || (!Config.IMDB_DATASET && Config.OMDB_KEY.trim().isEmpty()) || !asking.add(p)) return;
        worker.execute(() -> {
            try {
                long now = System.currentTimeMillis();
                String value = official(id, now);
                if (value.isEmpty()) {
                    Score score = saved(id);
                    value = score.value;
                    if (!Config.OMDB_KEY.trim().isEmpty() && !CatalogPolicy.freshRating(now, score.at, value)
                            && now >= retry.getOrDefault(id, 0L)) {
                        String current = query(id, now, value);
                        if (!current.isEmpty()) value = current;
                    }
                }
                if (apply(p, value)) changed.run();
            } finally {
                asking.remove(p);
            }
        });
    }

    private String lastReport;
    void report(java.util.List<Recs.Pick> picks) {
        worker.execute(() -> {
            int rated = 0, direct = 0, other = 0, ids = 0, distinct = 0;
            for (Recs.Pick p : picks) {
                if (!p.imdbId.isEmpty()) ids++;
                if (!local.getOrDefault(p.imdbId, "").isEmpty()) direct++;
                String label = p.rating;
                if (label != null && label.startsWith("IMDb")) rated++;
                else if (label != null) other++;
                if (p.tile != null && !p.tile.equals("@" + p.backdrop)) distinct++;
            }
            String report = "catalog: titles=" + picks.size() + " ids=" + ids + " imdb=" + rated + " official=" + direct
                    + " other=" + other + " alternateArt=" + distinct + " omdbWindow=" + scores.getInt("used", 0);
            if (!report.equals(lastReport)) AppLog.w(report);
            lastReport = report;
        });
    }

    private void prune(long now) {
        retry.clear();
        SharedPreferences.Editor editor = scores.edit();
        for (Map.Entry<String, ?> item : scores.getAll().entrySet()) {
            if (!item.getKey().startsWith("tt")) continue;
            String raw = String.valueOf(item.getValue());
            try {
                if (ServicePolicy.fresh(now, Long.parseLong(raw.substring(0, raw.indexOf('|'))), 14 * 24 * CatalogPolicy.HOUR)) continue;
            } catch (RuntimeException ignored) {}
            editor.remove(item.getKey());
        }
        editor.apply();
    }

    private String query(String id, long now, String previous) {
        long window = scores.getLong("window", 0);
        int used = scores.getInt("used", 0);
        if (!CatalogPolicy.canQuery(now, scores.getLong("retryAt", 0), window, used)) return "";
        if (!ServicePolicy.fresh(now, window, 24 * CatalogPolicy.HOUR)) {
            used = 0;
            window = now;
            prune(now);
        }
        scores.edit().putLong("window", window).putInt("used", used + 1).apply();
        long pause = 0;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://www.omdbapi.com/?i=" + id
                    + "&apikey=" + URLEncoder.encode(Config.OMDB_KEY.trim(), "UTF-8")).openConnection();
            c.setConnectTimeout(4500);
            c.setReadTimeout(5500);
            try {
                int code = c.getResponseCode();
                if (code == 401 || code == 403 || code == 429) {
                    pause = Math.min(24 * CatalogPolicy.HOUR, ServicePolicy.retryDelay(c.getHeaderField("Retry-After"), 6 * CatalogPolicy.HOUR));
                }
                if (code != 200) throw new IOException();
                JSONObject o = new JSONObject(Recs.read(c.getInputStream()));
                String problem = o.optString("Error").toLowerCase(Locale.ROOT);
                if (problem.contains("limit") || problem.contains("api key")) pause = 6 * CatalogPolicy.HOUR;
                boolean missing = problem.contains("not found");
                if (!missing && (!o.optBoolean("Response", true) || !problem.isEmpty() || !id.equals(o.optString("imdbID")))) {
                    throw new IOException();
                }
                String value = missing ? "" : value(o);
                // A transient gap must not overwrite a known IMDb rating with a TMDB score.
                if (value.isEmpty() && !previous.isEmpty()) {
                    retry.put(id, now + CatalogPolicy.UNRATED);
                    return "";
                }
                scores.edit().putString(id, now + "|" + value).apply();
                retry.remove(id);
                return value;
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            retry.put(id, now + 15 * 60_000L);
            scores.edit().putLong("retryAt", now + (pause > 0 ? pause : 60_000L)).apply();
            AppLog.w(pause > 0 ? "omdb: quota/auth cooldown" : "omdb: temporary failure");
            return "";
        }
    }

    private static String value(JSONObject o) {
        String value = CatalogPolicy.rating(o.optString("imdbRating"));
        JSONArray sources = o.optJSONArray("Ratings");
        for (int i = 0; value.isEmpty() && sources != null && i < sources.length(); i++) {
            JSONObject source = sources.optJSONObject(i);
            if (source != null && "Internet Movie Database".equalsIgnoreCase(source.optString("Source"))) {
                value = CatalogPolicy.rating(source.optString("Value"));
            }
        }
        return value;
    }
}

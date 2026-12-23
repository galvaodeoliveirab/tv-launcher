package io.freemytv;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** One cursor per submitted search. All requests and IMDb index reads happen off the UI thread. */
final class Discovery {
    static final class Person {
        final int id;
        final String name, known;
        Person(JSONObject o) {
            id = o.optInt("id");
            name = o.optString("name");
            JSONArray credits = o.optJSONArray("known_for");
            List<String> titles = new ArrayList<>();
            for (int i = 0; credits != null && i < credits.length() && titles.size() < 2; i++) {
                JSONObject title = credits.optJSONObject(i);
                if (title == null || title.optBoolean("adult")) continue;
                String s = title.optString("title", title.optString("name"));
                if (!s.isEmpty()) titles.add(s);
            }
            known = String.join("  ·  ", titles);
        }
    }

    /** Short-lived memory only. Reuse name/title results when changing filters in the same search screen. */
    static final class Session {
        private final Recs recs;
        private static final class Hit {
            final long at = android.os.SystemClock.elapsedRealtime();
            final JSONObject data;
            Hit(JSONObject data) { this.data = data; }
        }
        private final android.util.LruCache<String, Hit> recent = new android.util.LruCache<>(12);
        Session(Recs recs) { this.recs = recs; }
        JSONObject get(String path) throws Exception {
            if (!path.startsWith("/search/")) return recs.searchGet(path);
            String key = Ui.language + path;
            Hit hit = recent.get(key);
            if (hit != null && android.os.SystemClock.elapsedRealtime() - hit.at < 180_000L) return hit.data;
            JSONObject data = recs.searchGet(path);
            recent.put(key, new Hit(data));
            return data;
        }
    }

    static List<Person> people(Session session, String name) throws Exception {
        JSONArray rows = session.get("/search/person?include_adult=false&query=" +
                URLEncoder.encode(name, "UTF-8")).getJSONArray("results");
        List<Person> people = new ArrayList<>();
        for (int i = 0; i < rows.length() && people.size() < 10; i++) {
            JSONObject o = rows.getJSONObject(i);
            if (!o.optBoolean("adult") && o.optInt("id") > 0 && !o.optString("name").isEmpty())
                people.add(new Person(o));
        }
        return people;
    }

    static final class Page {
        final List<Recs.Pick> results = new ArrayList<>();
        boolean more, indexed;
        int checked, unknown, errors;
    }

    private static final ExecutorService IDS = Executors.newFixedThreadPool(2);
    private final Session session;
    final SearchSpec spec;
    private final TitleQuery titles;
    private final Set<String> seen = new HashSet<>();
    private final List<Recs.Pick> awaiting = new ArrayList<>();
    private int page = 1;
    private boolean end, movieDone, tvDone;

    Discovery(Session session, SearchSpec query) {
        this.session = session;
        spec = new SearchSpec(query);
        titles = new TitleQuery(query.text);
    }

    private void collect(Map<String, Recs.Pick> into, JSONArray rows, String source, boolean directing) throws Exception {
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.getJSONObject(i);
            if (o.optBoolean("adult") || o.optInt("id") <= 0) continue;
            if (directing && !"Director".equals(o.optString("job"))) continue;
            String kind = o.optString("media_type", source);
            boolean tv = "tv".equals(kind);
            if ((!tv && !"movie".equals(kind)) || !spec.acceptsType(tv)) continue;
            String date = o.optString(tv ? "first_air_date" : "release_date", "");
            if (!spec.acceptsDate(date)) continue;
            int genre = spec.genreId(tv);
            if (genre > 0) {
                JSONArray genres = o.optJSONArray("genre_ids");
                boolean found = false;
                for (int j = 0; genres != null && j < genres.length(); j++) found |= genres.optInt(j) == genre;
                if (!found) continue;
            }
            String title = o.optString(tv ? "name" : "title", "");
            String original = o.optString(tv ? "original_name" : "original_title", "");
            if (title.isEmpty()) title = original;
            if (title.isEmpty()) continue;
            if (spec.person() && !titles.matches(title) && !titles.matches(original)) continue;
            Recs.Pick p = new Recs.Pick();
            p.id = o.optInt("id");
            p.kind = kind;
            p.title = title;
            if (titles.expanded() && spec.order == 0) {
                p.titleRank = Math.min(titles.relevance(title), titles.relevance(original));
            }
            p.release = date;
            if (date.length() >= 4) p.year = date.substring(0, 4);
            p.poster = o.optString("poster_path", "");
            p.backdrop = o.isNull("backdrop_path") ? null : o.optString("backdrop_path");
            p.overview = o.optString("overview", "");
            p.popularity = o.optDouble("popularity", 0);
            p.rating = Recs.tmdbScore(o);
            into.putIfAbsent(Recs.key(p), p);
        }
    }

    private Map<String, Recs.Pick> filmography(int id, boolean directing) throws Exception {
        Map<String, Recs.Pick> rows = new LinkedHashMap<>();
        JSONArray items = session.get("/person/" + id + "/combined_credits").getJSONArray(directing ? "crew" : "cast");
        collect(rows, items, "", directing);
        return rows;
    }

    private boolean addPage(Map<String, Recs.Pick> into, String path, String kind, int number) throws Exception {
        JSONObject data = session.get(path);
        collect(into, data.getJSONArray("results"), kind, false);
        return number >= Math.min(500, data.optInt("total_pages", 1));
    }

    private boolean titlePage(Map<String, Recs.Pick> out, String kind, String term, int number) throws Exception {
        String path = "/search/" + kind + "?include_adult=false&query=" +
                URLEncoder.encode(term, "UTF-8") + "&page=" + number;
        if (number != 1 || !titles.expanded() || spec.order != 0)
            return addPage(out, path, kind, number);

        Map<String, Recs.Pick> hits = new LinkedHashMap<>();
        boolean last = addPage(hits, path, kind, number);
        boolean promoted = false;
        for (Map.Entry<String, Recs.Pick> entry : hits.entrySet()) {
            Recs.Pick item = entry.getValue();
            if (!promoted) {
                item.titleRank = titles.leadRank(term, item.titleRank);
                promoted = item.titleRank < 0;
            }
            Recs.Pick existing = out.putIfAbsent(entry.getKey(), item);
            if (existing != null) existing.titleRank = Math.min(existing.titleRank, item.titleRank);
        }
        return last;
    }

    private void fetch(BooleanSupplier current) throws Exception {
        Map<String, Recs.Pick> out = new LinkedHashMap<>();
        if (spec.person()) {
            if (spec.actor != 0) out = filmography(spec.actor, false);
            if (!current.getAsBoolean()) return;
            if (spec.director != 0) {
                Map<String, Recs.Pick> directed = filmography(spec.director, true);
                if (spec.actor != 0) out.keySet().retainAll(directed.keySet());
                else out = directed;
            }
            end = true;
        } else if (!spec.text.isEmpty()) {
            String kind = spec.type == 1 ? "movie" : spec.type == 2 ? "tv" : "multi";
            Map<String, Recs.Pick> merged = out;
            end = !titles.readMore(current, (term, number) -> titlePage(merged, kind, term, number));
        } else {
            boolean movies = movieDone || !spec.acceptsType(false) ||
                    addPage(out, spec.discover(false, page), "movie", page);
            if (!current.getAsBoolean()) return;
            tvDone = tvDone || !spec.acceptsType(true) || addPage(out, spec.discover(true, page), "tv", page);
            movieDone = movies;
            end = movieDone && tvDone;
        }
        for (Recs.Pick p : out.values()) if (seen.add(Recs.key(p))) awaiting.add(p);
        sort(awaiting, spec.order == 4 ? 1 : spec.order);
        page++;
    }

    void sort(List<Recs.Pick> items, int order) {
        if (order == 4) items.sort((a,b) -> Integer.compare(SearchSpec.tenths(b.rating), SearchSpec.tenths(a.rating)));
        else if (order == 2 || order == 3) items.sort((a,b) -> {
            if (a.release.isEmpty() != b.release.isEmpty()) return a.release.isEmpty() ? 1 : -1;
            return order == 2 ? b.release.compareTo(a.release) : a.release.compareTo(b.release);
        });
        else if (order == 0 && titles.expanded())
            items.sort((a,b) -> Integer.compare(a.titleRank, b.titleRank));
        else if (order == 1 || spec.person() || spec.text.isEmpty())
            items.sort((a,b) -> Double.compare(b.popularity, a.popularity));
    }

    // A selective filter can reject an entire page. Bound the work per press, especially for IMDb filters.
    Page nextMatches(BooleanSupplier current) throws Exception {
        Page result = next(current);
        for (int i = 1; i < 3 && result.more && result.results.isEmpty() && current.getAsBoolean(); i++) {
            Page part = next(current);
            result.results.addAll(part.results);
            result.checked += part.checked;
            result.unknown += part.unknown;
            result.errors += part.errors;
            result.indexed |= part.indexed;
            result.more = part.more;
        }
        return result;
    }

    Page next(BooleanSupplier current) throws Exception {
        Page chunk = new Page();
        if (!current.getAsBoolean()) return chunk;
        if (awaiting.isEmpty() && !end) fetch(current);
        if (!current.getAsBoolean()) return chunk;
        int count = Math.min(awaiting.size(), spec.scored() ? 20 : 40);
        chunk.checked = count;
        List<Recs.Pick> batch = awaiting.subList(0, count);
        if (spec.scored()) {
            // Each page is explicit. Two concurrent lookups maximum, and no OMDb quota consumed here.
            chunk.indexed = session.recs.hasScoreIndex();
            List<Future<?>> tasks = new ArrayList<>();
            for (Recs.Pick p : batch) tasks.add(IDS.submit(() -> {
                if (current.getAsBoolean()) session.recs.scoreForSearch(p);
                return null;
            }));
            for (Future<?> task : tasks) {
                if (!current.getAsBoolean()) return chunk;
                try { task.get(); } catch (ExecutionException ex) { chunk.errors++; }
            }
            if (spec.minimum > 0 && count > 0 && chunk.errors == count) throw new java.io.IOException("No external IDs available");
            for (Recs.Pick p : batch) {
                int score = SearchSpec.tenths(p.rating);
                if (score == 0) chunk.unknown++;
                if (spec.acceptsScore(score)) chunk.results.add(p);
            }
            AppLog.w("search: index=" + chunk.indexed + " checked=" + count +
                    " unknown=" + chunk.unknown + " errors=" + chunk.errors);
        } else chunk.results.addAll(batch);
        batch.clear();
        chunk.more = !awaiting.isEmpty() || !end;
        return chunk;
    }
}

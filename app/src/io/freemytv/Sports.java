package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Personal: the Sports tab. The next 30 games of the Brazilian Série A clubs, whatever the competition, and of the NBA
 * (every game), in start order, with a live label while they play; OK shows where to watch.
 * - NBA: the same ESPN scoreboard (basketball/nba); the Brazilian channels per game from 365scores (Prime Video, ESPN,
 *   Disney+…), plus the League Pass and NBA Brasil's YouTube on every game.
 *
 * - ESPN's open scoreboard (site.api.espn.com, no key): the Série A clubs, each competition's games this month and
 *   next, kick-off, live state, score and minute, and the clubs' logos (500 px) and colours.
 * - ge.globo's schedule page (the data it embeds): where each game is shown (Globo, Premiere, Prime Video, CazéTV…),
 *   only for two days back to two days ahead; games further off say "Transmissão a definir" until then.
 *
 * The cards' pictures (both logos on the clubs' colours) are drawn here, once per pairing, into Recs's image folder.
 */
final class Sports {
    static final String KIND = "sport";
    static final int MAX = 30;

    /** One place to watch a game. */
    static final class Watch {
        static final int LIVE_TV = 0, APP = 1, NONE = 2;
        int type;
        boolean extra;   // on every game (League Pass, NBA Brasil): listed after the channels that show this one
        boolean prime;   // opens in Prime Video: OK looks up the game's own page there (primeLink)
        String name, pkg, url, note = "";
    }

    private static final String ESPN = "https://site.api.espn.com/apis/site/v2/sports/";
    /** 365scores: the NBA games' Brazilian channels (Prime Video, ESPN, Disney+…), game by game (country 21 = Brazil). */
    private static final String S365 = "https://webws.365scores.com/web/";
    private static final String S365_ASK = "appTypeId=5&langId=31&timezoneName=America/Sao_Paulo&userCountryId=21";
    static final String NBA = "nba";
    private static final String GE = "https://ge.globo.com/agenda/";
    /** Every channel of today's and tomorrow's games (ge lists only the Globo group's). */
    private static final String[] FNT = {"https://www.futebolnatv.com.br/jogos-hoje", "https://www.futebolnatv.com.br/jogos-amanha"};
    private static final String UA = "Mozilla/5.0 (Linux; Android 14; Smart TV) AppleWebKit/537.36 Chrome/124 Safari/537.36";
    /** ESPN's competitions a Série A club can play in, and the short name shown. */
    private static final String[][] LEAGUES = {
        {"bra.1", "Brasileirão"},
        {"conmebol.libertadores", "Libertadores"},
        {"conmebol.sudamericana", "Sul-Americana"},
        {"bra.copa_do_brazil", "Copa do Brasil"},
        {"conmebol.recopa", "Recopa"},
        {"fifa.cwc", "Mundial de Clubes"},
        {"fifa.intercontinental_cup", "Intercontinental"},
        {"bra.camp.paulista", "Paulistão"},
        {"bra.camp.carioca", "Carioca"},
        {"bra.camp.mineiro", "Mineiro"},
        {"bra.camp.gaucho", "Gauchão"},
        {"bra.copa_do_nordeste", "Copa do Nordeste"},
        {NBA, "NBA"},   // every game, not only some clubs'
    };
    private static final long TEAMS_EVERY = 24 * 3600_000L, SCHEDULE_EVERY = 3 * 3600_000L, GE_EVERY = 15 * 60_000L;
    private static final long LIVE_EVERY = 45_000L, FAIL_WAIT = 5 * 60_000L;
    private static final TimeZone BRT = TimeZone.getTimeZone("America/Sao_Paulo");
    private static final TimeZone ET = TimeZone.getTimeZone("America/New_York");   // ESPN's days
    /** Bump when the pictures change: their names carry it, so new ones are drawn. */
    private static final String IMAGE_VERSION = "s3";

    private static final class Team {
        String id, name, full, logo, abbr = "";
        int color;
    }

    private static final class Event {
        String id, league, note = "", state = "pre", status = "", clock = "", homeScore = "", awayScore = "";
        long start, verifiedAt;
        int period;
        Team home, away;
    }

    /** A game on futebolnatv: kick-off (ms), the two names, its channels. */
    private static final class FntMatch {
        long start;
        String home, away;
        List<Watch> watch = new ArrayList<>();
    }

    private static final class GeMatch {
        String date, home, away;
        int round;
        List<Watch> watch = new ArrayList<>();
    }

    private final Context context;
    private final Runnable changed;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Map<String, Event> events = new HashMap<>();          // io thread only
    private final List<GeMatch> geMatches = new ArrayList<>();          // io thread only
    private final List<FntMatch> fntMatches = new ArrayList<>();        // io thread only
    private final List<FntMatch> nbaMatches = new ArrayList<>();        // io thread only: 365scores' NBA games
    private final CatalogCache broadcasts;
    private final Map<String, Team[]> art = Collections.synchronizedMap(new HashMap<>());   // image name → its two clubs
    private volatile List<Recs.Pick> list = new ArrayList<>();
    private volatile Set<String> serieA = new HashSet<>();
    private volatile boolean busy;
    private boolean restored;
    private final ExecutorService scheduleWorkers = Executors.newFixedThreadPool(2);
    private volatile long teamsAt, scheduleAt, geAt, liveAt, failedAt, crunchAt;
    /** NBA Brasil is live on YouTube now: its CrunchTime goes through every game on; another live shows the games its
     *  title names (crunchTitle, lower case); a classic game or the WNBA shows none of tonight's. */
    private volatile boolean crunchLive, crunchAll;
    private volatile String crunchTitle = "";
    private static final long CRUNCH_EVERY = 5 * 60_000L;

    Sports(Context c, Runnable changed) {
        context = c;
        broadcasts = new CatalogCache(new File(c.getCacheDir(), "broadcasts"));
        this.changed = changed;
        prefs = c.getSharedPreferences("sports", Context.MODE_PRIVATE);
        serieA = new HashSet<>(prefs.getStringSet("serieA", new HashSet<>()));
        teamsAt = prefs.getLong("teamsAt", 0);
    }

    /** The cards (main thread). */
    List<Recs.Pick> list() {
        return list;
    }

    /** Called every 15 s while the home screen shows: fetches whatever is due, in the background. */
    void refreshIfStale() {
        if (busy) return;
        long now = System.currentTimeMillis();
        boolean retry = ServicePolicy.fresh(now, failedAt, FAIL_WAIT);
        if (retry && (!liveDue(now) || ServicePolicy.fresh(now, liveAt, LIVE_EVERY))) return;
        boolean teams = serieA.isEmpty() || now - teamsAt > TEAMS_EVERY || now < teamsAt;
        boolean schedule = !retry && (teams || !ServicePolicy.fresh(now, scheduleAt, SCHEDULE_EVERY));
        boolean ge = now - geAt > GE_EVERY || now < geAt;
        boolean live = liveDue(now) && (now - liveAt > LIVE_EVERY || now < liveAt);
        boolean crunch = nbaOn(now) && (now - crunchAt > CRUNCH_EVERY || now < crunchAt);
        if (!crunch && crunchLive && !nbaOn(now)) crunchLive = false;
        if (!teams && !schedule && !ge && !live && !crunch) return;
        busy = true;
        io.execute(() -> {
            try {
                if (!restored) {
                    restored = true;
                    restoreSchedule();
                }
                if (teams && !retry) {
                    try {
                        fetchTeams();
                    } catch (Exception e) {
                        if (serieA.isEmpty()) throw e;
                        // The clubs change once a year: the saved ones do, rather than no games at all.
                        teamsAt = System.currentTimeMillis() - TEAMS_EVERY + SCHEDULE_EVERY;
                        AppLog.w("sports: clubs: " + e.getMessage());
                    }
                }
                boolean refresh = schedule && (teams || !ServicePolicy.fresh(now, scheduleAt, SCHEDULE_EVERY));
                if (live || livePending(now)) {
                    long started = android.os.SystemClock.elapsedRealtime();
                    fetchLive();
                    publish();
                    AppLog.w("sports live ms=" + (android.os.SystemClock.elapsedRealtime() - started));
                }
                if (refresh) {
                    fetchSchedule();
                    publish();
                    saveSchedule();
                }
                if (crunch) fetchCrunch();
                if (ge) {
                    fetchGe();
                    fetchFnt();
                    publish();
                    fetchNbaTv();
                }
                if (!retry) failedAt = 0;
            } catch (Exception e) {
                failedAt = System.currentTimeMillis();
                AppLog.w("sports: " + e.getMessage());
            } finally {
                try { publish(); } finally { busy = false; }
            }
        });
    }

    /** A game on now, or starting within 5 minutes, or that started less than 4 hours ago and isn't over. */
    private boolean liveDue(long now) {
        for (Recs.Pick p : list) if (p.live) return true;
        for (Recs.Pick p : list) {
            long start = p.startMs;
            if (ServicePolicy.nearGame(now, start)) return true;
        }
        return false;
    }

    /** An NBA game on now. */
    private boolean nbaOn(long now) {
        for (Recs.Pick p : list) if (p.live && p.nba) return true;
        return false;
    }

    /** Whether NBA Brasil's channel is live now (its /live page says so; an upcoming one says false). */
    private void fetchCrunch() {
        try {
            String page = getUntil("https://www.youtube.com/@NBABrasil/live", "\"isLiveNow\"");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<meta name=\"title\" content=\"([^\"]*)\"").matcher(page);
            String title = m.find() ? android.text.Html.fromHtml(m.group(1)).toString() : "";
            String t = Normalizer.normalize(title, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
            boolean on = page.contains("\"isLiveNow\":true");
            // "(1995) | JOGOS CLÁSSICOS", "WNBA 2026: …": not tonight's games.
            if (t.contains("classico") || t.contains("wnba") || t.matches(".*\\((19|20)\\d\\d\\).*")) on = false;
            crunchAll = t.contains("crunchtime") || t.contains("crunch time");
            crunchTitle = " " + t.replaceAll("[^a-z0-9]+", " ") + " ";
            crunchLive = on;
            AppLog.w("sports: NBA Brasil " + (on ? "live: " + title : "not live"));
        } catch (Exception e) {
            crunchLive = false;
            AppLog.w("sports: NBA Brasil: " + e.getMessage());
        }
        crunchAt = System.currentTimeMillis();
    }

    // MARK: - ESPN

    private void fetchTeams() throws Exception {
        JSONObject j = new JSONObject(get(ESPN + path("bra.1") + "/teams"));
        JSONArray teams = j.getJSONArray("sports").getJSONObject(0).getJSONArray("leagues").getJSONObject(0).getJSONArray("teams");
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < teams.length(); i++) ids.add(teams.getJSONObject(i).getJSONObject("team").getString("id"));
        if (ids.size() < 16) throw new IOException("ESPN: only " + ids.size() + " Série A clubs");
        serieA = ids;
        teamsAt = System.currentTimeMillis();
        prefs.edit().putStringSet("serieA", ids).putLong("teamsAt", teamsAt).apply();
    }

    /** Every competition's games this month and next (ESPN takes "dates=YYYYMM"). */
    private void fetchSchedule() throws Exception {
        Calendar cal = Calendar.getInstance(BRT);
        String thisMonth = new SimpleDateFormat("yyyyMM", Locale.ROOT) {{ setTimeZone(BRT); }}.format(cal.getTime());
        cal.add(Calendar.MONTH, 1);
        String nextMonth = new SimpleDateFormat("yyyyMM", Locale.ROOT) {{ setTimeZone(BRT); }}.format(cal.getTime());
        Map<String, Event> found = new HashMap<>();
        int ok = 0;
        // The NBA day by day, yesterday to 3 days ahead (ESPN's days): a whole month of it is 4 MB of JSON.
        SimpleDateFormat etDay = new SimpleDateFormat("yyyyMMdd", Locale.ROOT);
        etDay.setTimeZone(ET);
        String[] nbaDays = new String[5];
        for (int d = 0; d < nbaDays.length; d++) nbaDays[d] = etDay.format(System.currentTimeMillis() + (d - 1) * 24 * 3600_000L);
        long started = android.os.SystemClock.elapsedRealtime();
        List<java.util.concurrent.Future<Map<String, Event>>> pages = new ArrayList<>();
        for (String[] league : LEAGUES) {
            for (String month : NBA.equals(league[0]) ? nbaDays : new String[] {thisMonth, nextMonth}) {
                pages.add(scheduleWorkers.submit(() -> {
                    Map<String, Event> page = new HashMap<>();
                    parseScoreboard(get(ESPN + path(league[0]) + "/scoreboard?limit=500&dates=" + month), league[0], page);
                    return page;
                }));
            }
        }
        for (java.util.concurrent.Future<Map<String, Event>> page : pages) {
            try {
                found.putAll(page.get());
                ok++;
            } catch (java.util.concurrent.ExecutionException e) {
                AppLog.w("sports schedule: " + e.getCause().getClass().getSimpleName());
            }
        }
        if (ok == 0) throw new IOException("ESPN unreachable");
        long now = System.currentTimeMillis();
        if (ok == pages.size()) events.clear();
        else events.values().removeIf(e -> e.start < now - 4 * 3600_000L);
        events.putAll(found);
        scheduleAt = ok == pages.size() ? now : now - SCHEDULE_EVERY + FAIL_WAIT;
        if (ok == pages.size()) liveAt = now;
        AppLog.w("sports schedule pages=" + ok + "/" + pages.size() + " ms=" + (android.os.SystemClock.elapsedRealtime() - started));
    }

    // Only fixtures survive process death. No live flags, scores, clocks or broadcast links are serialized.
    private android.util.AtomicFile scheduleFile() {
        return new android.util.AtomicFile(new File(context.getCacheDir(), "fixtures-v1.json"));
    }

    private static JSONArray teamData(Team t) {
        return new JSONArray().put(t.id).put(t.name).put(t.full).put(t.abbr).put(t.color).put(t.logo == null ? "" : t.logo);
    }

    private static Team readTeam(JSONArray data) throws org.json.JSONException {
        Team t = new Team();
        t.id = data.getString(0);
        t.name = data.getString(1);
        t.full = data.getString(2);
        t.abbr = data.getString(3);
        t.color = data.getInt(4);
        t.logo = data.getString(5);
        return t;
    }

    private void saveSchedule() {
        android.util.AtomicFile file = scheduleFile();
        FileOutputStream out = null;
        try {
            long now = System.currentTimeMillis();
            JSONArray rows = new JSONArray();
            for (Event e : events.values()) {
                if ("post".equals(e.state) || e.start < now - 4 * 3600_000L) continue;
                rows.put(new JSONArray().put(e.id).put(e.league).put(e.start).put(e.note).put(teamData(e.home)).put(teamData(e.away)));
            }
            if (rows.length() == 0) return;
            byte[] data = new JSONArray().put(scheduleAt).put(rows).toString().getBytes("UTF-8");
            if (data.length > 1024 * 1024) return;
            out = file.startWrite();
            out.write(data);
            file.finishWrite(out);
        } catch (IOException e) {
            if (out != null) file.failWrite(out);
            AppLog.w("sports: unable to cache schedule");
        }
    }

    private void restoreSchedule() {
        android.util.AtomicFile file = scheduleFile();
        if (!file.getBaseFile().exists() || file.getBaseFile().length() > 1024 * 1024) return;
        try {
            long now = System.currentTimeMillis();
            JSONArray data = new JSONArray(new String(file.readFully(), "UTF-8"));
            long at = data.getLong(0);
            if (!ServicePolicy.fresh(now, at, SCHEDULE_EVERY)) return;
            JSONArray rows = data.getJSONArray(1);
            Map<String, Event> saved = new HashMap<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONArray row = rows.getJSONArray(i);
                Event e = new Event();
                e.id = row.getString(0);
                e.league = row.getString(1);
                e.start = row.getLong(2);
                e.note = row.getString(3);
                e.home = readTeam(row.getJSONArray(4));
                e.away = readTeam(row.getJSONArray(5));
                if (e.start >= now - 4 * 3600_000L) saved.put(e.id, e);
            }
            if (saved.isEmpty()) return;
            events.putAll(saved);
            scheduleAt = at;
            publish();
            AppLog.w("sports schedule disk games=" + saved.size() + " ms=" + (System.currentTimeMillis() - now));
        } catch (Exception e) {
            AppLog.w("sports: unreadable schedule");
        }
    }

    private boolean livePending(long now) {
        if (liveAt != 0) return false;
        for (Event e : events.values()) if (ServicePolicy.nearGame(now, e.start)) return true;
        return false;
    }

    /** Today's scoreboard of each competition with a game on now (score and minute). */
    private void fetchLive() throws Exception {
        long now = System.currentTimeMillis();
        Set<String> asks = new HashSet<>();
        SimpleDateFormat day = new SimpleDateFormat("yyyyMMdd", Locale.ROOT);
        day.setTimeZone(ET);
        for (Event e : events.values()) {
            boolean on = "in".equals(e.state) || (!"post".equals(e.state) && ServicePolicy.nearGame(now, e.start));
            if (on) asks.add(e.league + "|" + day.format(e.start));
        }
        Map<String, Event> found = new HashMap<>();
        for (String ask : asks) {
            String[] parts = ask.split("\\|");
            try {
                parseScoreboard(get(ESPN + path(parts[0]) + "/scoreboard?dates=" + parts[1]), parts[0], found);
            } catch (Exception e) {
                AppLog.w("sports live: " + parts[0] + " " + e.getClass().getSimpleName());
            }
        }
        events.putAll(found);
        liveAt = System.currentTimeMillis();
    }

    private static String path(String league) {
        return NBA.equals(league) ? "basketball/nba" : "soccer/" + league;
    }

    private void parseScoreboard(String body, String league, Map<String, Event> out) throws Exception {
        boolean nba = NBA.equals(league);
        JSONArray list = new JSONObject(body).optJSONArray("events");
        if (list == null) return;
        Set<String> clubs = serieA;
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        for (int i = 0; i < list.length(); i++) {
            JSONObject ev = list.getJSONObject(i);
            JSONObject comp = ev.getJSONArray("competitions").getJSONObject(0);
            JSONArray cs = comp.getJSONArray("competitors");
            if (cs.length() != 2) continue;
            Event e = new Event();
            e.verifiedAt = System.currentTimeMillis();
            for (int c = 0; c < 2; c++) {
                JSONObject side = cs.getJSONObject(c);
                JSONObject t = side.getJSONObject("team");
                Team team = new Team();
                team.id = (nba ? "nba" : "") + t.optString("id");   // ESPN's ids repeat across sports
                team.name = shortName(t.optString("shortDisplayName", t.optString("displayName")));
                team.full = t.optString("displayName", team.name);
                team.abbr = t.optString("abbreviation", "");
                team.logo = t.optString("logo", null);
                // The NBA's logos made for dark backgrounds (ours are the club's colour, vignetted): the Jazz's dark
                // purple note, the Nets' black, become white instead of vanishing.
                if (nba && team.logo != null) team.logo = team.logo.replace("/nba/500/", "/nba/500-dark/");
                team.color = color(t.optString("color"), t.optString("alternateColor"));
                boolean home = "home".equals(side.optString("homeAway"));
                if (home) { e.home = team; e.homeScore = side.optString("score"); }
                else { e.away = team; e.awayScore = side.optString("score"); }
            }
            if (e.home == null || e.away == null) continue;
            if (!nba && !clubs.contains(e.home.id) && !clubs.contains(e.away.id)) continue;
            e.id = (nba ? "nba" : "") + ev.optString("id");
            e.league = league;
            String date = ev.optString("date");
            try {
                e.start = iso.parse(date.length() >= 16 ? date.substring(0, 16) : date).getTime();
            } catch (Exception ex) {
                continue;
            }
            JSONObject status = ev.optJSONObject("status");
            if (status != null) {
                JSONObject type = status.optJSONObject("type");
                if (type != null) {
                    e.state = type.optString("state", "pre");
                    e.status = type.optString("name", "");
                }
                e.clock = status.optString("displayClock", "");
                e.period = status.optInt("period", 0);
            }
            JSONArray notes = comp.optJSONArray("notes");
            if (notes != null && notes.length() > 0) e.note = notes.getJSONObject(0).optString("headline", "");
            out.put(e.id, e);
        }
    }

    // MARK: - ge.globo (where to watch)

    private void fetchGe() {
        try {
            String html = get(GE);
            int at = html.indexOf("window.dataSportsSchedule");
            if (at < 0) throw new IOException("no schedule on the page");
            int open = html.indexOf('{', html.indexOf("sport:", at));
            JSONObject days = (JSONObject) new JSONTokener(html.substring(open)).nextValue();
            List<GeMatch> found = new ArrayList<>();
            for (java.util.Iterator<String> it = days.keys(); it.hasNext(); ) {
                JSONObject day = days.optJSONObject(it.next());
                JSONArray champs = day == null ? null : day.optJSONArray("championshipsAgenda");
                for (int i = 0; champs != null && i < champs.length(); i++) {
                    JSONObject ch = champs.getJSONObject(i);
                    for (String moment : new String[] {"past", "now", "future"}) {
                        JSONArray items = ch.optJSONArray(moment);
                        for (int m = 0; items != null && m < items.length(); m++) {
                            JSONObject match = items.getJSONObject(m).optJSONObject("match");
                            if (match == null) continue;
                            GeMatch g = new GeMatch();
                            g.date = match.optString("startDate");
                            g.home = popular(match.optJSONObject("firstContestant"));
                            g.away = popular(match.optJSONObject("secondContestant"));
                            g.round = match.optInt("round", 0);
                            JSONArray sources = match.optJSONArray("liveWatchSources");
                            for (int s = 0; sources != null && s < sources.length(); s++) {
                                JSONObject src = sources.getJSONObject(s);
                                Watch w = watch(pretty(src.optString("name")), src.optString("url"));
                                if (w != null && !hasWatch(g.watch, w)) g.watch.add(w);
                            }
                            if (!g.home.isEmpty() && !g.away.isEmpty()) found.add(g);
                        }
                    }
                }
            }
            geMatches.clear();
            geMatches.addAll(found);
            geAt = System.currentTimeMillis();
        } catch (Exception e) {
            geAt = System.currentTimeMillis() - GE_EVERY + FAIL_WAIT;   // try again in 5 minutes
            AppLog.w("sports: ge: " + e.getMessage());
        }
    }

    private static final java.util.regex.Pattern FNT_TS = java.util.regex.Pattern.compile("data-ts=\"(\\d+)\""),
            FNT_LABEL = java.util.regex.Pattern.compile("class=\"m-link\" aria-label=\"([^\"]+)\""),
            FNT_CHANNEL = java.util.regex.Pattern.compile("<b>([^<]+)</b>");

    private void fetchFnt() {
        List<FntMatch> found = new ArrayList<>();
        for (String url : FNT) {
            try {
                String html = get(url);
                String[] articles = html.split("<article class=\"match\"");
                for (int i = 1; i < articles.length; i++) {
                    String a = articles[i];
                    int end = a.indexOf("</article>");
                    if (end > 0) a = a.substring(0, end);
                    java.util.regex.Matcher ts = FNT_TS.matcher(a), label = FNT_LABEL.matcher(a);
                    if (!ts.find() || !label.find()) continue;
                    String[] names = android.text.Html.fromHtml(label.group(1)).toString().split(" x ", 2);
                    if (names.length != 2) continue;
                    FntMatch m = new FntMatch();
                    m.start = Long.parseLong(ts.group(1)) * 1000;
                    m.home = names[0].trim();
                    m.away = names[1].trim();
                    int ch = a.indexOf("m-channels");
                    if (ch > 0) {
                        java.util.regex.Matcher c = FNT_CHANNEL.matcher(a.substring(ch));
                        while (c.find()) {
                            Watch w = watch(pretty(android.text.Html.fromHtml(c.group(1)).toString()), null);
                            if (w != null && !hasWatch(m.watch, w)) m.watch.add(w);
                        }
                    }
                    found.add(m);
                }
            } catch (Exception e) {
                AppLog.w("sports: futebolnatv: " + e.getMessage());
            }
        }
        if (found.isEmpty()) return;   // keep the last ones
        fntMatches.clear();
        fntMatches.addAll(found);
    }

    /** The NBA games from yesterday to three days ahead on 365scores, and the Brazilian channels of each that has any. */
    private void fetchNbaTv() {
        try {
            SimpleDateFormat day = new SimpleDateFormat("dd/MM/yyyy", Locale.ROOT);
            day.setTimeZone(BRT);
            long now = System.currentTimeMillis();
            String from = day.format(now - 24 * 3600_000L), to = day.format(now + 3 * 24 * 3600_000L);
            JSONObject j = new JSONObject(get(S365 + "games/?" + S365_ASK + "&competitions=103&startDate=" + from + "&endDate=" + to));
            JSONArray games = j.optJSONArray("games");
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT);
            List<FntMatch> found = new ArrayList<>();
            for (int i = 0; games != null && i < games.length(); i++) {
                JSONObject g = games.getJSONObject(i);
                FntMatch m = new FntMatch();
                try {
                    m.start = iso.parse(g.optString("startTime")).getTime();
                } catch (Exception ex) {
                    continue;
                }
                m.home = g.optJSONObject("homeCompetitor") == null ? "" : g.getJSONObject("homeCompetitor").optString("name");
                m.away = g.optJSONObject("awayCompetitor") == null ? "" : g.getJSONObject("awayCompetitor").optString("name");
                int id = g.optInt("id");
                if (g.optBoolean("hasTVNetworks") && m.start > now - 4 * 3600_000L) {
                    try {
                        String data = broadcasts.get("nba-br-" + id, 3600_000L, () -> {
                            JSONObject game = new JSONObject(get(S365 + "game/?" + S365_ASK + "&gameId=" + id)).getJSONObject("game");
                            JSONArray tv = game.optJSONArray("tvNetworks");
                            JSONArray names = new JSONArray();
                            for (int t = 0; tv != null && t < tv.length(); t++) {
                                JSONObject n = tv.getJSONObject(t);
                                if (n.optInt("countryId", 21) == 21) names.put(n.optString("name"));
                            }
                            return names.toString();
                        });
                        JSONArray names = new JSONArray(data);
                        for (int t = 0; t < names.length(); t++) {
                            String name = names.getString(t);
                            Watch w = watch(norm(name).contains("youtube") ? "NBA Brasil" : pretty(name), null);
                            if (w != null && !hasWatch(m.watch, w)) m.watch.add(w);
                        }
                    } catch (Exception ex) {
                        AppLog.w("sports: 365 game " + id + ": " + ex.getClass().getSimpleName());
                    }
                }
                if (!m.home.isEmpty() && !m.away.isEmpty()) found.add(m);
            }
            nbaMatches.clear();
            nbaMatches.addAll(found);
        } catch (Exception e) {
            AppLog.w("sports: 365: " + e.getMessage());
        }
    }

    private FntMatch nbaFor(Event e) {
        String h = norm(e.home.full), a = norm(e.away.full);
        for (FntMatch m : nbaMatches) {
            if (Math.abs(m.start - e.start) > 30 * 60_000L) continue;
            String mh = norm(m.home), ma = norm(m.away);
            if (same(h, mh) || same(a, ma) || same(h, ma) || same(a, mh)) return m;
        }
        return null;
    }

    private FntMatch fntFor(Event e) {
        String h = norm(e.home.name), a = norm(e.away.name);
        for (FntMatch m : fntMatches) {
            if (Math.abs(m.start - e.start) > 30 * 60_000L) continue;
            String mh = norm(m.home), ma = norm(m.away);
            if (same(h, mh) || same(a, ma) || same(h, ma) || same(a, mh)) return m;
        }
        return null;
    }

    /** futebolnatv writes channels in capitals, one per feed ("PREMIERE 2"): the name people know, once. */
    private static String pretty(String raw) {
        String n = norm(raw);
        if (n.startsWith("premiere")) return "Premiere";
        if (n.startsWith("sportv")) return "sportv";
        if (n.startsWith("espn")) {   // ESPN, ESPN 2, ESPN 4…: different channels
            String num = n.substring(4).replaceAll("[^0-9]", "");
            return num.isEmpty() ? "ESPN" : "ESPN " + num;
        }
        if (n.startsWith("caze")) return "CazéTV";
        if (n.startsWith("tnt")) return "TNT Sports";
        if (n.equals("globo") || n.equals("tvglobo") || n.equals("redeglobo")) return "Globo";
        if (n.equals("globoplay")) return "globoplay";
        if (n.equals("record") || n.equals("recordtv")) return "Record";
        if (n.equals("band")) return "Band";
        if (n.equals("sbt")) return "SBT";
        if (n.startsWith("disney")) return "Disney+";
        if (n.startsWith("prime") || n.startsWith("amazon")) return "Prime Video";
        if (n.startsWith("paramount")) return "Paramount+";
        if (n.equals("max") || n.startsWith("hbo")) return "Max";
        if (n.equals("getv")) return "ge tv";
        if (n.startsWith("youtube")) return "YouTube";
        StringBuilder out = new StringBuilder();
        for (String w : raw.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (w.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return out.toString();
    }

    private static String popular(JSONObject team) {
        return team == null ? "" : team.optString("popularName", team.optString("name", ""));
    }

    private static boolean hasWatch(List<Watch> list, Watch w) {
        for (Watch x : list) if (x.name.equalsIgnoreCase(w.name)) return true;
        return false;
    }

    private GeMatch geFor(Event e) {
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        day.setTimeZone(BRT);
        String date = day.format(e.start);
        String h = norm(e.home.name), a = norm(e.away.name);
        for (GeMatch g : geMatches) {
            if (!g.date.equals(date)) continue;
            String gh = norm(g.home), ga = norm(g.away);
            if (same(h, gh) || same(a, ga) || same(h, ga) || same(a, gh)) return g;
        }
        return null;
    }

    private static boolean same(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        return Math.min(a.length(), b.length()) >= 4 && (a.startsWith(b) || b.startsWith(a));
    }

    private static String norm(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        n = n.replace("red bull", "").replace("da gama", "");
        n = n.replaceAll("[^a-z0-9]", "");
        if (n.startsWith("rb") && n.length() > 5) n = n.substring(2);   // "RB Bragantino"
        return n;
    }

    /** ESPN's names as Brazilians say them. */
    private static String shortName(String s) {
        if (s == null) return "";
        switch (s) {
            case "Red Bull Bragantino": return "Bragantino";
            case "Vasco da Gama": return "Vasco";
            case "Athletico Paranaense": return "Athletico-PR";
            default: return s;
        }
    }

    // MARK: - Where to watch → what opens on the TV

    private static final String YOUTUBE = "com.google.android.youtube.tv";
    private static final String PRIME = "com.amazon.amazonvideo.livingroom";

    // MARK: - Prime Video: the game's own page

    private static final java.util.regex.Pattern PRIME_TITLE =
            java.util.regex.Pattern.compile("\"title\":\"([^\"]+)\",\"titleID\":\"(amzn1\\.dv\\.gti\\.[0-9a-f-]+)\""),
            PRIME_STATUS = java.util.regex.Pattern.compile("\"liveInfo\":\\{\"status\":\"([A-Z]+)\"");
    private final Map<String, String> primeLinks = Collections.synchronizedMap(new HashMap<>());   // card title → link

    /**
     * The game's page in Prime Video's app (app.primevideo.com/detail?gti=…), from Prime's own search: the event
     * whose title names both sides, on now first, then the next one. Null when it isn't there (the app's home then).
     * Runs off the main thread, only when OK picks Prime: nothing is fetched in the background for it.
     */
    String primeLink(Recs.Pick p) {
        if (p == null || p.title == null) return null;
        String cached = primeLinks.get(p.title);
        if (cached != null) return cached;
        String[] sides = p.title.split(" x ", 2);
        if (sides.length != 2) return null;
        try {
            String html = get("https://www.primevideo.com/-/pt/search/ref=atv_nb_sr?phrase=" + android.net.Uri.encode(p.title));
            java.util.regex.Matcher m = PRIME_TITLE.matcher(html);
            String a = norm(sides[0]), b = norm(sides[1]), live = null, next = null;
            int last = 0;
            while (m.find()) {
                String between = html.substring(last, m.start());
                last = m.end();
                String t = norm(m.group(1));
                if (!t.contains(a) || !t.contains(b) || m.group(1).contains("Summer League")) continue;
                java.util.regex.Matcher st = PRIME_STATUS.matcher(between);
                String status = null;
                while (st.find()) status = st.group(1);
                if ("LIVE".equals(status) && live == null) live = m.group(2);
                else if ("UPCOMING".equals(status) && next == null) next = m.group(2);
            }
            String gti = p.live && live != null ? live : next != null ? next : live;
            if (gti == null) return null;
            String link = "https://app.primevideo.com/detail?gti=" + gti;
            primeLinks.put(p.title, link);
            return link;
        } catch (Exception e) {
            AppLog.w("sports: prime: " + e.getMessage());
            return null;
        }
    }

    /**
     * Personal: a movie's or series' page in Prime Video's app, from the same search: the same title, kind and (movies)
     * year, as remakes share names. Null when it isn't there. Off the main thread, only when OK picks Prime.
     */
    String primeTitleLink(Recs.Pick p) {
        if (p == null || p.title == null) return null;
        boolean movie = "movie".equals(p.kind);
        String key = p.kind + p.id, cached = primeLinks.get(key), want = norm(p.title);
        if (cached != null) return cached;
        if (want.isEmpty()) return null;
        try {
            String html = get("https://www.primevideo.com/-/pt/search/ref=atv_nb_sr?phrase=" + android.net.Uri.encode(p.title));
            java.util.regex.Matcher m = PRIME_TITLE.matcher(html);
            int last = 0;
            while (m.find()) {
                String before = html.substring(last, m.start());
                last = m.end();
                String year = lastOf(PRIME_YEAR, before), type = lastOf(PRIME_TYPE, before), t = norm(m.group(1));
                if (type != null && type.equals("Movie") != movie) continue;
                if (movie ? !t.equals(want) : !t.equals(want) && !m.group(1).startsWith(p.title + " - ")) continue;
                if (movie) {
                    if (year == null || p.year == null || p.year.length() != 4) continue;
                    if (Math.abs(Integer.parseInt(year) - Integer.parseInt(p.year)) > 1) continue;
                }
                String link = "https://app.primevideo.com/detail?gti=" + m.group(2);
                primeLinks.put(key, link);
                return link;
            }
        } catch (Exception e) {
            AppLog.w("prime: " + e.getMessage());
        }
        return null;
    }

    private static final java.util.regex.Pattern PRIME_YEAR = java.util.regex.Pattern.compile("\"releaseYear\":\"?(\\d{4})"),
            PRIME_TYPE = java.util.regex.Pattern.compile("\"entityType\":\"([^\"]+)\"");

    private static String lastOf(java.util.regex.Pattern what, String in) {
        java.util.regex.Matcher m = what.matcher(in);
        String found = null;
        while (m.find()) found = m.group(1);
        return found;
    }

    private Watch watch(String name, String url) {
        if (name == null || name.trim().isEmpty()) return null;
        String n = norm(name);
        if (n.contains("cartola")) return null;   // the fantasy game, not a broadcast
        Watch w = new Watch();
        w.name = name.trim();
        w.type = Watch.APP;
        if (n.startsWith("caze")) {   // the channel's live page: YouTube opens the stream on now
            return youtube(w, "https://www.youtube.com/@CazeTV/live");
        }
        if (n.startsWith("nbabrasil")) {   // NBA Brasil's channel: its free games and CrunchTime, when on
            return youtube(w, "https://www.youtube.com/@NBABrasil/live");
        }

        if (n.equals("getv")) return youtube(w, "https://www.youtube.com/results?search_query=" + android.net.Uri.encode("ge tv ao vivo"));
        if (n.contains("youtube") || n.contains("sportynet")) {
            String u = url != null && url.contains("youtu") ? url
                    : "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(w.name + " ao vivo");
            return youtube(w, u);
        }
        String[] pkgs;
        String note = "";
        boolean openTv = false;   // without the app, the antenna's live TV
        if (n.equals("globo")) {
            pkgs = new String[] {"com.globo.globotv"};
            note = "TV aberta · Globoplay";
            openTv = true;
        } else if (n.contains("globoplay") || n.contains("premiere") || n.contains("sportv") || n.contains("combate")) {
            pkgs = new String[] {"com.globo.globotv"};
            note = n.contains("globoplay") ? "" : "Globoplay";
        } else if (n.equals("sbt")) {
            pkgs = new String[] {"br.com.sbt.mais"};
            note = "TV aberta · SBT+";
            openTv = true;
        } else if (n.equals("record") || n.equals("band") || n.equals("tvbrasil") || n.equals("redetv") || n.contains("cultura")) {
            pkgs = n.equals("record") ? new String[] {"com.mobilus.recordplay.tv", "com.mobilus.recordplay"}
                    : n.equals("band") ? new String[] {"br.com.band.bandplay"} : new String[0];
            note = n.equals("record") ? "TV aberta · RecordPlus" : "TV aberta";
            openTv = true;
        } else if (n.contains("disney") || n.contains("espn")) {   // ESPN's Brazilian channels stream on Disney+
            pkgs = new String[] {"com.disney.disneyplus"};
            note = n.contains("disney") ? "" : "Disney+";
        } else if (n.contains("prime") || n.contains("amazon")) {
            pkgs = new String[] {"com.amazon.amazonvideo.livingroom", "com.amazon.avod", "com.amazon.firebat"};
            w.prime = true;
        } else if (n.contains("paramount")) {
            pkgs = new String[] {"com.cbs.ott", "com.cbs.ca"};
        } else if (n.equals("max") || n.contains("hbo") || n.startsWith("tnt")) {
            pkgs = new String[] {"com.wbd.stream", "com.hbo.hbonow"};
            note = n.startsWith("tnt") ? "Max" : "";
        } else if (n.contains("appletv")) {
            pkgs = new String[] {"com.apple.atve.androidtv.appletv"};
        } else if (n.contains("netflix")) {
            pkgs = new String[] {"com.netflix.ninja"};
        } else if (n.contains("leaguepass")) {   // the NBA app: every game
            pkgs = new String[] {"com.nbaimd.gametime.nba2011", "com.nbaimd.gametime.nba2011.tv"};
            note = "NBA app · todos os jogos";
        } else {
            pkgs = new String[0];
        }
        w.note = note;
        for (String p : pkgs) {
            w.pkg = installed(p);
            if (w.pkg != null) break;
        }
        if (w.pkg == null && n.contains("leaguepass")) {   // without the NBA app: Prime Video sells the League Pass as a channel
            w.pkg = installed(PRIME);
            if (w.pkg != null) {
                w.prime = true;
                w.note = "canal no Prime Video";
            }
        }
        if (w.pkg == null) {
            if (openTv) {
                w.type = Watch.LIVE_TV;
                w.note = "TV aberta · antena";
            } else {
                w.type = Watch.NONE;
                w.note = "sem app na TV";
            }
        }
        return w;
    }

    private Watch youtube(Watch w, String url) {
        w.pkg = installed(YOUTUBE);
        w.url = url;
        w.note = "YouTube · grátis";
        if (w.pkg == null) {
            w.type = Watch.NONE;
            w.note = "sem app na TV";
        }
        return w;
    }

    private String installed(String pkg) {
        try {
            PackageManager pm = context.getPackageManager();
            pm.getPackageInfo(pkg, 0);
            return pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null ? pkg : null;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    // MARK: - The cards

    /** Publish a complete snapshot so a score change cannot race the artwork workers. */
    private void publish() {
        long now = System.currentTimeMillis();
        List<Event> next = new ArrayList<>();
        for (Event e : events.values()) {
            if ("post".equals(e.state)) continue;
            if (e.start <= now - 4 * 3600_000L) continue;   // stale: never marked as over
            next.add(e);
        }
        Collections.sort(next, (a, b) -> a.start != b.start ? Long.compare(a.start, b.start) : a.id.compareTo(b.id));
        if (next.size() > MAX) next = new ArrayList<>(next.subList(0, MAX));
        List<Recs.Pick> values = new ArrayList<>();
        for (Event e : next) values.add(card(e, NBA.equals(e.league) ? null : geFor(e), now));
        main.post(() -> {
            list = values;
            changed.run();
        });
    }

    private Recs.Pick card(Event e, GeMatch g, long now) {
        String home = e.home.name, away = e.away.name;
        if (g != null) {   // ge's names when it knows the game: as Brazilians write them
            boolean straight = same(norm(e.home.name), norm(g.home)) || same(norm(e.away.name), norm(g.away));
            home = straight ? g.home : g.away;
            away = straight ? g.away : g.home;
        }
        String title = home + " x " + away;
        boolean nba = NBA.equals(e.league);
        boolean live = ServicePolicy.liveScore(now, e.verifiedAt, e.state, e.status);
        String when = whenText(e.start, now);
        String pill, shorter = null, shortest = null;   // the label, then what a narrow card shows when it doesn't fit
        if (live && nba) {
            String score = e.homeScore + "–" + e.awayScore;
            String q = e.period > 4 ? "Prorr." : e.period + "º Q";
            if (e.status.contains("HALFTIME")) {
                pill = "INTERVALO  " + score;
                shorter = shortest = "Int. " + score;
            } else if (e.status.contains("END_PERIOD")) {
                pill = "AO VIVO  " + score + " · fim do " + q;
                shorter = score + " · fim do " + q;
                shortest = score + " · " + q;
            } else {
                String at = e.period > 0 ? " · " + q : "";
                pill = "AO VIVO  " + score + at + (e.period > 0 && !e.clock.isEmpty() ? " " + e.clock : "");
                shorter = pill.substring("AO VIVO  ".length());
                shortest = score + at;
            }
        } else if (live) {
            String score = e.homeScore + "–" + e.awayScore;
            if (e.status.contains("HALFTIME")) {
                pill = "INTERVALO  " + score;
                shorter = shortest = "Int. " + score;
            } else {
                String at = e.clock.isEmpty() || e.clock.equals("0'") ? "" : " · " + e.clock;
                pill = "AO VIVO  " + score + at;
                shorter = score + at;
                shortest = score;
            }
        } else if (now >= e.start && ServicePolicy.nearGame(now, e.start)) {
            pill = "A confirmar";
        } else {
            pill = when;
        }
        StringBuilder meta = new StringBuilder(leagueName(e.league));
        if (!e.note.isEmpty()) meta.append(" · ").append(e.note);
        else if (g != null && g.round > 0 && "bra.1".equals(e.league)) meta.append(" · Rodada ").append(g.round);
        // futebolnatv's channels (all of them, today and tomorrow), then whatever ge adds.
        List<Watch> watch = new ArrayList<>();
        FntMatch f = nba ? nbaFor(e) : fntFor(e);
        if (f != null) watch.addAll(f.watch);
        if (g != null) for (Watch w : g.watch) if (!hasWatch(watch, w)) watch.add(w);
        // ESPN's channels stream on Disney+: one way in is enough.
        boolean espn = false;
        for (Watch w : watch) if (w.name.startsWith("ESPN")) espn = true;
        if (espn) for (int i = watch.size() - 1; i >= 0; i--) if (watch.get(i).name.equals("Disney+")) watch.remove(i);
        int channels = watch.size();
        if (nba) {   // every NBA game: the League Pass; NBA Brasil's CrunchTime only while it's live and so is the game
            boolean crunch = crunchLive && live && (crunchAll || named(e.home) || named(e.away));
            for (String name : crunch ? new String[] {"NBA Brasil", "NBA League Pass"} : new String[] {"NBA League Pass"}) {
                Watch w = watch(name, null);
                if (w == null || hasWatch(watch, w)) continue;
                w.extra = true;
                if (name.equals("NBA Brasil")) w.note = crunchAll ? "CrunchTime ao vivo" : "ao vivo · grátis";
                watch.add(w);
            }
        }
        // Free first (open TV, YouTube), then the subscriptions, then what this TV can't open.
        Collections.sort(watch, (x, y) -> Integer.compare(rank(x), rank(y)));
        if (channels == 0) {
            meta.append(nba ? " · Só no League Pass" : " · Transmissão a definir");
        } else {
            meta.append(" · ");
            int n = 0;
            for (Watch w : watch) if (!w.extra) meta.append(n++ == 0 ? "" : ", ").append(w.name);
        }
        String image = IMAGE_VERSION + "_" + e.home.id + "_" + e.away.id + ".png";
        art.put(image, new Team[] {e.home, e.away});
        Recs.Pick p = new Recs.Pick();
        p.kind = KIND;
        p.sport = p.detailed = true;
        try { p.id = Integer.parseInt(e.id); } catch (NumberFormatException ex) { p.id = e.id.hashCode(); }
        p.title = title;
        p.rating = pill;
        p.meta = meta.toString();
        p.live = live;
        p.watch = watch;
        p.backdrop = p.poster = image;
        p.startMs = e.start;
        p.when = leagueName(e.league) + " · " + when;
        p.nba = nba;
        p.ratingShort = shorter == null ? pill : shorter;
        p.ratingTiny = shortest == null ? pill : shortest;
        return p;
    }

    /** Nicknames people write in NBA Brasil's titles, besides ESPN's ("Cavaliers" → "Cavs"). */
    private static final String[][] NBA_ALIASES = {
        {"cavaliers", "cavs"}, {"mavericks", "mavs"}, {"timberwolves", "wolves"}, {"76ers", "sixers"},
        {"trail blazers", "blazers"}, {"pelicans", "pels"}, {"thunder", "okc"}, {"warriors", "dubs"},
    };

    /** The live NBA Brasil title names this club (its nickname, its last word, ESPN's 3-letter code or an alias). */
    private boolean named(Team t) {
        String title = crunchTitle, nick = t.name == null ? "" : t.name.toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>();
        names.add(nick);
        names.add(nick.substring(nick.lastIndexOf(' ') + 1));
        if (t.abbr.length() >= 3) names.add(t.abbr.toLowerCase(Locale.ROOT));
        for (String[] a : NBA_ALIASES) if (nick.equals(a[0])) names.add(a[1]);
        for (String n : names) if (!n.isEmpty() && title.contains(" " + n.replaceAll("[^a-z0-9]+", " ").trim() + " ")) return true;
        return false;
    }

    private static int rank(Watch w) {
        if (w.extra) return w.type == Watch.NONE ? 5 : 4;
        if (w.type == Watch.NONE) return 3;
        if (w.note.startsWith("TV aberta") || w.note.startsWith("YouTube")) return 0;
        return 1;
    }

    private static String leagueName(String slug) {
        for (String[] l : LEAGUES) if (l[0].equals(slug)) return l[1];
        return "Futebol";
    }

    private static final String[] DAYS = {"Dom", "Seg", "Ter", "Qua", "Qui", "Sex", "Sáb"};

    /** "Hoje 16:00", "Amanhã 21:30", "Sáb 28/11 19:00" (Brasília time). */
    private static String whenText(long start, long now) {
        Calendar s = Calendar.getInstance(BRT), n = Calendar.getInstance(BRT);
        s.setTimeInMillis(start);
        n.setTimeInMillis(now);
        String time = String.format(Locale.ROOT, "%02d:%02d", s.get(Calendar.HOUR_OF_DAY), s.get(Calendar.MINUTE));
        int days = dayNumber(s) - dayNumber(n);
        if (days == 0) return "Hoje " + time;
        if (days == 1) return "Amanhã " + time;
        return DAYS[s.get(Calendar.DAY_OF_WEEK) - 1] + " " + String.format(Locale.ROOT, "%02d/%02d", s.get(Calendar.DAY_OF_MONTH),
                s.get(Calendar.MONTH) + 1) + " " + time;
    }

    private static int dayNumber(Calendar c) {
        return c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR);
    }

    // MARK: - Pictures

    /** Draws the card's pictures (on Recs's builder threads): the wide 1920 × 1080 one and the 500 × 750 poster. */
    void render(Recs.Pick p, File wide, File poster) throws IOException {
        Team[] teams = art.get(p.backdrop);
        if (teams == null) throw new IOException("no clubs for " + p.backdrop);
        if (wide.exists() && (poster == null || poster.exists())) return;
        Bitmap homeLogo = logo(teams[0]), awayLogo = logo(teams[1]);
        if (!wide.exists()) save(drawWide(teams, homeLogo, awayLogo), wide);
        if (poster != null && !poster.exists()) save(drawPoster(teams, homeLogo, awayLogo), poster);
        if (homeLogo != null) homeLogo.recycle();
        if (awayLogo != null) awayLogo.recycle();
    }

    // Cinema needs only a centred strip. Avoid encoding a full screen PNG just to decode and crop it.
    Bitmap gameStrip(Recs.Pick p, int width, int height) throws IOException {
        Team[] teams = art.get(p.backdrop);
        if (teams == null) throw new IOException("Unknown game");
        Bitmap home = logo(teams[0]), away = logo(teams[1]);
        try {
            Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            float scale = width / 1920f;
            canvas.translate(0, (height - 1080 * scale) / 2);
            canvas.scale(scale, scale);
            paintWide(canvas, teams, home, away);
            return out;
        } finally {
            if (home != null) home.recycle();
            if (away != null) away.recycle();
        }
    }

    private Bitmap drawWide(Team[] t, Bitmap a, Bitmap b) {
        Bitmap out = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        paintWide(new Canvas(out), t, a, b);
        return out;
    }

    private void paintWide(Canvas c, Team[] t, Bitmap a, Bitmap b) {
        int w = 1920, h = 1080;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        // The two colours meet on a slanted line; darker towards the edges.
        p.setShader(new LinearGradient(0, 0, w, 0, new int[] {shade(t[0].color, 0.55f), t[0].color, t[0].color,
                t[1].color, t[1].color, shade(t[1].color, 0.55f)}, new float[] {0, 0.3f, 0.47f, 0.53f, 0.7f, 1}, Shader.TileMode.CLAMP));
        c.save();
        c.skew(-0.12f, 0);
        c.translate(65, 0);
        c.drawRect(-200, 0, w + 200, h, p);
        c.restore();
        vignette(c, w, h);
        // The wide card shows the middle 2.35:1 band (y 132 to 948): the logos sit in it.
        float size = 400, cy = h / 2f;
        drawLogo(c, a, t[0], w * 0.30f, cy, size);
        drawLogo(c, b, t[1], w * 0.70f, cy, size);
        versus(c, w / 2f, cy, 110);
    }

    private Bitmap drawPoster(Team[] t, Bitmap a, Bitmap b) {
        int w = 500, h = 750;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        // The narrow card keeps the top 690 px: the two logos stack in it.
        p.setShader(new LinearGradient(0, 0, 0, 690, new int[] {shade(t[0].color, 0.6f), t[0].color, t[1].color,
                shade(t[1].color, 0.6f)}, new float[] {0, 0.42f, 0.58f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        vignette(c, w, 690);
        // Below the time label at the top left.
        float size = 215;
        drawLogo(c, a, t[0], w / 2f, 220, size);
        drawLogo(c, b, t[1], w / 2f, 530, size);
        versus(c, w / 2f, 375, 60);
        return out;
    }

    private static void vignette(Canvas c, int w, int h) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(w, h) * 0.75f, 0x00000000, 0x73000000, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
    }

    /** The logo on a soft dark halo (white logos show on light colours too); without one, the club's initials. */
    private static void drawLogo(Canvas c, Bitmap logo, Team t, float cx, float cy, float size) {
        Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        halo.setShader(new RadialGradient(cx, cy, size * 0.8f, 0x59000000, 0x00000000, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, size * 0.8f, halo);
        if (logo != null) {
            float s = size / Math.max(logo.getWidth(), logo.getHeight());
            float lw = logo.getWidth() * s, lh = logo.getHeight() * s;
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(logo, null, new RectF(cx - lw / 2, cy - lh / 2, cx + lw / 2, cy + lh / 2), p);
            return;
        }
        Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        disc.setColor(0xF2FFFFFF);
        c.drawCircle(cx, cy, size * 0.42f, disc);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(shade(t.color, 0.8f));
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(size * 0.3f);
        String initials = t.name.length() <= 3 ? t.name : t.name.substring(0, 3).toUpperCase(Locale.ROOT);
        c.drawText(initials, cx, cy + size * 0.105f, text);
    }

    private static void versus(Canvas c, float cx, float cy, float size) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xE6FFFFFF);
        p.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(size);
        p.setShadowLayer(size * 0.15f, 0, size * 0.04f, 0x66000000);
        c.drawText("×", cx, cy + size * 0.33f, p);
    }

    private final ImageTransfers logoTransfers = new ImageTransfers();

    /** One download per crest, even when the featured card and the row arrive together. */
    private Bitmap logo(Team t) {
        if (t.logo == null || t.logo.isEmpty()) return null;
        File dir = new File(context.getCacheDir(), "sportlogos");
        File f = new File(dir, t.id + (t.logo.contains("-dark/") ? "_dark" : "") + ".png");
        try {
            logoTransfers.fetch(f, () -> {
                if (f.isFile()) return;
                dir.mkdirs();
                byte[] bytes = getBytes(t.logo);
                File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
                try (FileOutputStream out = new FileOutputStream(part)) {
                    out.write(bytes);
                }
                if (!part.renameTo(f)) part.delete();
            });
            Bitmap result = BitmapFactory.decodeFile(f.getPath());
            if (result == null) f.delete();
            return result;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            AppLog.w("sports: logo " + t.name + ": " + e.getMessage());
            return null;
        }
    }

    private static void save(Bitmap b, File f) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        } finally {
            b.recycle();
        }
        if (!part.renameTo(f)) throw new IOException("couldn't save the picture");
    }

    /** ESPN's hex colour, the alternate when it's nearly white or black (the logos need some colour behind). */
    private static int color(String main, String alt) {
        int c = parse(main), a = parse(alt);
        if (c == 0) c = a;
        if (c == 0) return 0xFF3A3A3C;
        float l = luma(c);
        if ((l > 0.86f || l < 0.06f) && a != 0 && luma(a) <= 0.86f && luma(a) >= 0.06f) c = a;
        l = luma(c);
        if (l > 0.86f) c = 0xFF8E8E93;        // white kit: a mid grey
        else if (l < 0.06f) c = 0xFF2C2C2E;   // black kit: a soft black
        return c;
    }

    private static int parse(String hex) {
        try {
            return hex == null || hex.length() != 6 ? 0 : 0xFF000000 | Integer.parseInt(hex, 16);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static float luma(int c) {
        return (0.2126f * Color.red(c) + 0.7152f * Color.green(c) + 0.0722f * Color.blue(c)) / 255f;
    }

    private static int shade(int c, float k) {
        return Color.rgb(Math.round(Color.red(c) * k), Math.round(Color.green(c) * k), Math.round(Color.blue(c) * k));
    }

    // MARK: - HTTP

    private static String get(String url) throws IOException {
        return new String(getBytes(url), "UTF-8");
    }

    /** The page up to a little past the first `stop` (the rest of a 1.3 MB YouTube page isn't needed). */
    private static String getUntil(String url, String stop) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Language", "pt-BR");
        try {
            if (c.getResponseCode() != 200) throw new IOException(new URL(url).getHost() + " returned HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384], key = stop.getBytes("UTF-8");
                int n, found = -1;
                while ((n = in.read(buf)) > 0) {
                    int from = Math.max(0, out.size() - key.length);
                    out.write(buf, 0, n);
                    if (found < 0 && indexOf(out.toByteArray(), key, from) >= 0) found = out.size();
                    if (found >= 0 && out.size() > found + 256) break;
                }
                return new String(out.toByteArray(), "UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    private static int indexOf(byte[] hay, byte[] key, int from) {
        outer:
        for (int i = from; i <= hay.length - key.length; i++) {
            for (int k = 0; k < key.length; k++) if (hay[i + k] != key[k]) continue outer;
            return i;
        }
        return -1;
    }

    private static byte[] getBytes(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", UA);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException(new URL(url).getHost() + " returned HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() + n > 8 * 1024 * 1024) throw new IOException("Oversized response");
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }
}

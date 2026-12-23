package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Shader;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Home screen picks ("This morning / afternoon / tonight"): what's trending this week plus recent releases, only from
 * the streaming apps installed on the TV (Netflix, Prime Video, Disney+, Max, Apple TV, Okko, Hulu, Paramount+, Peacock,
 * Globoplay...), via TMDB (an open movie database that knows what streams where in each country). Batches are configured in Home Settings.
 * "Watch" opens the service's app.
 *
 * Each person uses their own free TMDB key: given on the TV (Home Settings > TMDB key, which the APK on GitHub's
 * releases needs), else config.properties' "tmdb_key", built into the app. It never goes to the log.
 */
final class Recs {
    static final class Pick {
        int id;
        String kind;            // "movie", "tv" or Sports.KIND
        String title, backdrop, poster, meta = "", app, pkg;   // poster: the portrait image of the narrow cards
        String imdbId = "";
        String release = "";
        double popularity;
        int titleRank;  // Computed once when merging article variants for a title search.
        String tile;           // secondary landscape, kept in the original on-disk format
        private String cinemaCard, cinemaScene;

        // Resolve both sizes once, including for catalogues saved before the artwork swap.
        void setCinemaArt(String alternate) {
            String scene = alternate != null && alternate.startsWith("/") ? alternate : backdrop;
            tile = scene == null ? null : "@" + scene;
            cinemaCard = backdrop == null ? tile : "@" + backdrop;
            cinemaScene = scene;
        }
        volatile String rating;          // personal: "IMDb 7,8" or "TMDB 7,4", or null; drawn beside the title
        String overview, year;  // experiment: synopsis & release year for the quick details + trailer sheet

        /** The details line with the rating first, for places that show no rating beside the title. */
        String metaWithRating() {
            if (rating == null) return meta;
            return meta == null || meta.isEmpty() ? rating : rating + " · " + meta;
        }
        String link;            // opens the title in its app (looked up with Watchmode), or null: the app's home
        /** Personal: where to watch it in the region (search screen): {name, how ("Assinatura", "Alugar"…), package or "", link or ""}. */
        volatile List<String[]> where;
        volatile long whereAt;
        String trailerKey;      // personal: the YouTube id of its trailer (TMDB), "" = none found, null = not asked yet
        volatile boolean detailed;
        boolean rental;         // personal: from the Rentals tab (to rent or buy), not a streaming pick
        boolean sport, live;    // personal: a game on the Sports tab (Sports), and whether it's on now
        boolean nba;            // personal: an NBA game (Sports)
        String ratingShort, ratingTiny;   // personal: a game's label shortened for a narrow card (no "AO VIVO", then no clock)
        List<Sports.Watch> watch;   // personal: where the game is shown
        long startMs;           // personal: the game's kick-off
        String when;            // personal: "Brasileirão · Hoje 16:00", the Sports menu's subtitle
        java.io.File photo;     // one of your own photos (Photos): no title, no caption
    }

    interface Listener {
        void onRecs();
        default void onImages() { onRecs(); }
    }

    // TMDB's own mirror of api.themoviedb.org, on the images' domain: some ISPs block the other name (Jio, #327)
    private static final String API = "https://api.tmdb.org/3";
    static final int MAX_CARDS = 6;   // Classic
    static final int MAX_SHOWN = CatalogPolicy.MAX;
    /** Personal: the Rentals tab's kind (new movies to rent or buy in the region). */
    static final String RENT = "rent";
    static final String SAVED = "saved";
    // User choices outlive the disposable recommendation cache. Owned by the UI thread in :home.
    private final SharedPreferences savedStore;
    private List<Pick> savedPicks = new ArrayList<>();

    /** The backdrops: w1280 is already wider than WIDE_W (1092) and cuts decode RAM & download size dramatically. */
    private static final String IMAGES = "https://image.tmdb.org/t/p/w1280";
    private static final String POSTERS = "https://image.tmdb.org/t/p/w500";
    /** TMDB's Animation genre (movies and shows: cartoons and anime), left out with hide_animation=true. */
    private static final int ANIMATION = 16;
    /** Personal: every hour, so the cards follow TMDB's popularity a little at a time (see steady()). */
    private static final long LIST_EVERY = 3600_000L;
    /** Personal: at most this many cards per tab give way to more popular titles at each new list. */
    private static final int SWAPS_PER_LIST = 2;
    private final CatalogCache catalog;
    private final MovieRatings ratings;
    private static volatile long tmdbRetryAt;
    private static final int CATALOG_FORMAT = 2;
    /** Bump when what is saved for each title changes (the saved list is discarded and fetched again). */
    private static final int CACHE_VERSION = 11;
    private static final int MANHA = 0, TARDE = 1, NOITE = 2;
    /** Service name on TMDB (part of the name, lowercase) → TV app (HomeApps key, package). */
    private static final String[][] SERVICES = {
        {"netflix", "netflix", "com.netflix.ninja"},
        {"prime video", "prime", "com.amazon.amazonvideo.livingroom"},
        {"prime video", "prime", "com.amazon.firebat"},
        {"prime video", "prime", "com.amazon.avod"},
        {"disney", "disney", "com.disney.disneyplus"},
        {"hulu", "hulu", "com.hulu.livingroomplus"},
        {"hulu", "hulu", "com.hulu.plus"},
        {"paramount", "paramount", "com.cbs.ott"},
        {"paramount", "paramount", "com.cbs.ca"},      // Paramount+ outside the US (a Sony in the UK; Canada)
        {"peacock", "peacock", "com.peacocktv.peacockandroid"},
        {"peacock", "peacock", "com.peacock.peacockfiretv"},
        {"globoplay", "globoplay", "com.globo.globotv"},
        {"max", "max", "com.wbd.stream"},
        {"max", "max", "com.hbo.hbonow"},
        {"apple tv", "appletv", "com.apple.atve.androidtv.appletv"},
        {"apple tv", "appletv", "com.apple.atve.sony.appletv"},   // Sony's own build
        {"apple tv", "appletv", "com.apple.atve.amazon.appletv"},
        {"hotstar", "hotstar", "in.startv.hotstar"},   // TMDB: "JioHotstar" (earlier "Disney Plus Hotstar")
        {"crunchyroll", "crunchyroll", "com.crunchyroll.crunchyroid"},
        {"now tv", "now", "com.bskyb.nowtv.beta"},     // UK: Sky's NOW (TMDB: "Now TV", "Now TV Cinema")
        {"oneplay", "oneplay", "net.cme.voyo.cz.tvapp"},    // Czechia: Voyo and O2 TV became Oneplay, same app
        // Germany (TMDB's watch providers for DE)
        {"ard mediathek", "ard", "de.swr.avp.ard.tv"},
        {"zdf", "zdf", "com.zdf.android.mediathek"},
        {"arte", "arte", "tv.arte.plus7"},
        {"joyn", "joyn", "de.prosiebensat1digital.seventv"},   // TMDB: "Joyn" and "Joyn Plus", same app
        {"rtl+", "rtl", "de.rtli.tvnow"},
        {"wow", "wow", "de.sky.online"},                       // Sky's WOW (was Sky Ticket)
        {"magenta", "magenta", "de.telekom.magentatv.tv"},     // TMDB: "MagentaTV" and "Magenta TV+"
        // Russia (TMDB's watch providers for RU)
        {"okko", "okko", "ru.more.play"},
        {"kinopoisk", "kinopoisk", "ru.kinopoisk.tv"},
        {"premier", "premier", "gpm.tnt_premier"},
        {"amediateka", "amediateka", "ru.amediateka"},
        {"more tv", "wink", "ru.rt.video.app.tv"},   // TMDB: "More TV" (more.tv is part of Rostelecom's Wink now)
    };
    /** Services matched by their whole name, where a part would catch another: "WOW Presents Plus", "Belas Artes à La Carte". */
    private static final Set<String> WHOLE_NAME = new HashSet<>(Arrays.asList("wow", "arte"));
    private static final Map<String, String> SERVICE_NAME = new HashMap<>();
    static {
        SERVICE_NAME.put("netflix", "Netflix");
        SERVICE_NAME.put("prime", "Prime Video");
        SERVICE_NAME.put("disney", "Disney+");
        SERVICE_NAME.put("hulu", "Hulu");
        SERVICE_NAME.put("paramount", "Paramount+");
        SERVICE_NAME.put("peacock", "Peacock");
        SERVICE_NAME.put("globoplay", "Globoplay");
        SERVICE_NAME.put("max", "Max");
        SERVICE_NAME.put("appletv", "Apple TV");
        SERVICE_NAME.put("hotstar", "JioHotstar");
        SERVICE_NAME.put("okko", "Okko");
        SERVICE_NAME.put("crunchyroll", "Crunchyroll");
        SERVICE_NAME.put("now", "NOW");
        SERVICE_NAME.put("oneplay", "Oneplay");
        SERVICE_NAME.put("ard", "ARD Mediathek");
        SERVICE_NAME.put("zdf", "ZDF");
        SERVICE_NAME.put("arte", "ARTE");
        SERVICE_NAME.put("joyn", "Joyn");
        SERVICE_NAME.put("rtl", "RTL+");
        SERVICE_NAME.put("wow", "WOW");
        SERVICE_NAME.put("magenta", "MagentaTV");
        SERVICE_NAME.put("kinopoisk", "Кинопоиск");
        SERVICE_NAME.put("premier", "Premier");
        SERVICE_NAME.put("amediateka", "Амедиатека");
        SERVICE_NAME.put("wink", "Wink");
        SERVICE_NAME.put("plex", "Plex");
    }
    /** Country for "what streams where" (config.properties "tmdb_region", e.g. US, GB, BR). */
    static final String REGION = Place.region();
    /** The errors the settings say in words: TMDB lists none of the TV's apps in REGION, or the TV has none we know. */
    static final String NO_APPS = "none of the TV's streaming services are on TMDB";
    static final String NO_KNOWN_APPS = "none of the TV's streaming apps can give picks";

    private static Recs instance;

    static synchronized Recs get(Context c) {
        if (instance == null) instance = new Recs(c.getApplicationContext());
        return instance;
    }

    /** A narrow card's portrait and its shader: the shader holds the bitmap, so they leave together. */
    static final class Poster {
        final Bitmap bitmap;
        final BitmapShader shader;

        Poster(Bitmap bitmap) {
            this.bitmap = bitmap;
            shader = new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        }
    }

    private final Context context;
    private final SharedPreferences cache;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /** Personal: the next page's details and images, two at a time, ahead of → past the last card. */
    private final ExecutorService ahead = Executors.newFixedThreadPool(2);
    // A press on OK or a search should never wait behind speculative downloads.
    private final ExecutorService interactive = Executors.newFixedThreadPool(2);
    private final java.util.Set<String> aheadKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Personal: cards are built (decoded and blurred, about a second each on a TV) two at a time, apart from the fetches. */
    private final ExecutorService build = Executors.newFixedThreadPool(2);
    /** Personal: what is already on disk ready to show (saved cards, posters): milliseconds each, never behind a build. */
    private final ExecutorService quick = Executors.newFixedThreadPool(2);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    /** Personal: the Sports tab's games. */
    final Sports sports;
    /** Personal: the narrow cards' portraits by poster name, more of them than backdrops: a tab shows posters only. */
    private final Map<String, Poster> posters = new LinkedHashMap<>(16, 0.75f, true);
    private final Set<String> loadingPosters = new HashSet<>();
    private final Map<String, Long> posterAsked = new LinkedHashMap<>();   // failed lookups only
    private final Map<String, Backdrop> images = new LinkedHashMap<>(16, 0.75f, true);   // this hour's, built and ready to draw
    private final java.util.Set<String> pending = new java.util.HashSet<>();
    private volatile List<Pick> picks = new ArrayList<>();
    private volatile List<Pick> rentals = new ArrayList<>();   // personal: the Rentals tab, in TMDB's popularity order
    /** Personal: pages shown per tab ("all", "movie", "tv", RENT), set by the home screen; 1 when not there. */
    private final Map<String, Integer> pages = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile int period = -1;
    private volatile long listAt;
    private volatile boolean fetching;
    private volatile Map<String, Boolean> launchable;
    private volatile int appChanges;
    private int appsVersion = -1;
    private int scannedChanges = -1;
    private long scannedAt;
    private volatile String error = "";
    private volatile boolean cinemaTiles;
    private volatile boolean light;     // light design: builds only the cards (all three tabs' cards fit in memory)
    private volatile long failedAt, keyStamp, failedStamp, linkRetryAt;
    private volatile String listLanguage = "";   // language used for the saved titles, genres and texts

    private Recs(Context c) {
        context = c;
        catalog = new CatalogCache(new File(c.getCacheDir(), "catalog-v2"));
        sports = new Sports(c, this::notifyListenersNow);
        savedStore = c.getSharedPreferences("my-list", Context.MODE_PRIVATE);
        try {
            savedPicks = parse(new JSONArray(savedStore.getString("titles", "[]")));
        } catch (org.json.JSONException e) {
            AppLog.w("saved list: unreadable JSON");
        }
        cache = c.getSharedPreferences("recs", Context.MODE_PRIVATE);
        ratings = new MovieRatings(c, cache);
        linkRetryAt = cache.getLong("watchRetry", 0);
        if (cache.getInt("version", 0) != CACHE_VERSION) cache.edit().clear().putInt("version", CACHE_VERSION).apply();
        try {
            String saved = cache.getString("picks", null);
            if (saved != null) {
                List<Pick> all = parse(new JSONArray(saved)), streaming = new ArrayList<>(), rent = new ArrayList<>();
                for (Pick p : all) (p.rental ? rent : streaming).add(p);
                picks = streaming;
                rentals = rent;
            }
            period = cache.getInt("period", -1);
            listAt = cache.getInt("catalogFormat", 0) == CATALOG_FORMAT ? cache.getLong("listAt", 0) : 0;
            listLanguage = cache.getString("language", cache.getBoolean("english", false) ? "en" : "pt");
            keyStamp = cache.getLong("keyStamp", 0);
        } catch (Exception ignored) {
        }
        // Right after the TV starts, the first fetch runs before the Wi-Fi is up and fails, which would hold the old
        // picks for the 10 minutes after a failure: as soon as the network comes, try again.
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm != null) cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    if (failedAt == 0) return;
                    failedAt = 0;   // the next screen to show fetches at once
                    main.postDelayed(() -> {
                        if (listeners.isEmpty()) return;   // nothing showing: no downloads under another app
                        AppLog.w("recommendations: network up, fetching again");
                        refreshIfStale();
                    }, 2000);   // the routes and DNS settle just after
                }
            });
        } catch (RuntimeException e) {
            AppLog.w("recommendations: no network callback: " + e.getMessage());
        }
    }

    void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
        visible = true;
    }
    void removeListener(Listener l) {
        listeners.remove(l);
        visible = !listeners.isEmpty();
    }

    static boolean hasKey(Context c) {
        return !key().isEmpty();
    }

    private static volatile String cachedKey = "";
    private static volatile int keyVersion = -1;

    /**
     * The key given on the TV, else the one built in from config.properties ("" for neither). The home screen asks
     * while drawing: read again only when a setting changed (Prefs.version).
     */
    static String key() {
        int version = Prefs.version;
        if (version != keyVersion) {
            String given = Prefs.tmdbKey();
            cachedKey = given.isEmpty() ? Config.TMDB_KEY.trim() : given;
            keyVersion = version;
        }
        return cachedKey;
    }

    /**
     * A key as pasted (spaces, line breaks taken out), or "" when it can't be one: an API key (32 hex digits) or an API
     * Read Access Token (a JWT, "eyJ…").
     */
    static String cleanKey(String pasted) {
        String key = pasted == null ? "" : pasted.replaceAll("\\s+", "");
        return key.matches("[A-Za-z0-9._-]{16,1024}") ? key : "";
    }

    /** Asks TMDB whether a key works, before it's saved: null if it does, else why not, for the screen. Never logged. */
    static String checkKey(String key) {
        try {
            request("/configuration", key);
            return null;
        } catch (IOException e) {
            if (REJECTED.equals(e.getMessage())) return Ui.tr("TMDB refused this key.");
            return Ui.trf("Couldn't reach TMDB: {error}", "error", serviceError(e));
        } catch (org.json.JSONException e) {
            return Ui.trf("Couldn't reach TMDB: {error}", "error", serviceError(e));
        } catch (RuntimeException e) {   // never out of KeyPage's thread (the watchdog counts it); the name only: no header value
            return Ui.trf("Couldn't reach TMDB: {error}", "error", e.getClass().getSimpleName());
        }
    }

    /** Last fetch, for the settings screen: {count, error, at}. Written by the home screen (another process). */
    static JSONObject status(Context c) {
        File f = new File(c.getFilesDir(), "recs-status.json");
        if (!f.exists() || !hasKey(c)) return new JSONObject();
        try (FileInputStream in = new FileInputStream(f)) {
            return new JSONObject(read(in));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void writeStatus() {
        try (FileOutputStream out = new FileOutputStream(new File(context.getFilesDir(), "recs-status.json"))) {
            out.write(new JSONObject().put("count", picks.size()).put("error", error).put("at", System.currentTimeMillis())
                    .toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    String error() { return error; }

    static String periodLabel() {
        int p = period(System.currentTimeMillis());
        return p == MANHA ? Ui.tr("THIS MORNING") : p == TARDE ? Ui.tr("THIS AFTERNOON") : Ui.tr("TONIGHT");
    }

    private static int period(long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return hour >= 5 && hour < 12 ? MANHA : hour >= 12 && hour < 18 ? TARDE : NOITE;
    }

    /** This hour's picks (the first is the featured one; the arrows switch to the others). */
    /** Scan the resident catalogue, not just the first page. Prefer an included title. */
    Pick bannerMovie(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        Pick paid = null;
        for (int i=0; i<2; i++) {
            for (Pick p : i==0 ? picks : rentals) {
                if (!p.detailed || !"movie".equals(p.kind) || p.backdrop == null ||
                        p.title == null || p.title.trim().isEmpty()) continue;
                String offer = BannerPolicy.match(pkg,p.pkg,p.where);
                if (offer == null) continue;
                if (offer.isEmpty()) return p;
                if (paid == null) paid = p;
            }
        }
        return paid;
    }

    List<Pick> now() {
        return now(null);
    }

    /** This hour's picks, movies only ("movie"), shows only ("tv"), RENT, or null = both (the home screen tabs). */
    List<Pick> now(String kind) {
        return now(kind, pages(kind));
    }

    /** Personal: how many pages the tab shows. */
    int pages(String kind) {
        Integer n = pages.get(tabKey(kind));
        return n == null ? 1 : n;
    }

    /** Personal: the home screen shows `n` pages of the tab (back to 1 when it opens again); their images come now. */
    boolean resetPages() {
        if (pages.isEmpty()) return false;
        pages.clear();
        return true;
    }

    void setPages(String kind, int n) {
        pages.put(tabKey(kind), CatalogPolicy.pages(n, Prefs.cards()));
        refreshIfStale();
    }

    /**
     * Personal: near the end of a tab's cards, fetches the next page's details and images (to disk) in the background,
     * so the page shows at once when it's asked for. Building the backdrops stays for when they show.
     */
    void prefetch(String kind) {
        if (!hasKey(context) || Sports.KIND.equals(kind) || SAVED.equals(kind)
                || CatalogPolicy.limit(pages(kind), Prefs.cards()) == MAX_SHOWN) return;
        List<Pick> next = now(kind, pages(kind) + 1);
        int start = CatalogPolicy.limit(pages(kind), Prefs.cards());
        for (int i = start; i < next.size(); i++) {
            Pick p = next.get(i);
            String k = key(p);
            if (!aheadKeys.add(k)) continue;
            boolean near = i < start + 2;
            ahead.execute(() -> {
                try {
                    if (!p.detailed) fetchDetails(p);
                    if (p.pkg != null || p.rental) {
                        poster(p);
                        if (near) backdrop(p);
                    }
                } catch (Exception e) {
                    AppLog.w("prefetch: " + e.getClass().getSimpleName());
                } finally {
                    aheadKeys.remove(k);
                    if (detailsPending.compareAndSet(false, true)) main.postDelayed(detailsReady, 250);
                }
            });
        }
    }

    /** Evaluate on catalogue updates, never while painting or moving between cards. */
    int nextCount(String kind, int shown) {
        if (Sports.KIND.equals(kind) || SAVED.equals(kind) || shown >= MAX_SHOWN) return 0;
        int batch = Prefs.cards();
        if (shown < CatalogPolicy.limit(pages(kind), batch)) return 0;
        return CatalogPolicy.nextBatch(shown, now(kind, pages(kind) + 1).size(), batch);
    }

    private static String tabKey(String kind) {
        return kind == null ? "all" : kind;
    }

    private List<Pick> now(String kind, int pageCount) {
        if (SAVED.equals(kind)) return savedPicks;
        if (Sports.KIND.equals(kind)) return sports.list();
        List<Pick> list = new ArrayList<>();
        if (!hasKey(context)) return list;    // no TMDB key: no recommendations
        Map<String, Boolean> apps = launchable;   // use the saved catalogue until the first scan
        boolean rent = RENT.equals(kind);
        for (Pick p : rent ? rentals : picks) {
            if ((kind == null || rent || kind.equals(p.kind))
                    && (!p.detailed || p.rental || (p.pkg != null && (apps == null || Boolean.TRUE.equals(apps.get(p.pkg)))))) list.add(p);   // app missing or switched off: skip
        }
        if (list.isEmpty()) return list;
        // The most popular Prefs.cards() (the list is in TMDB's order), never two from the same franchise ("Law & Order"
        // and "Law & Order: Special…").
        List<Pick> top = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        int cards = Prefs.cards();
        boolean plex = false;
        for (int i = 0; i < list.size() && top.size() < cards; i++) {
            Pick p = list.get(i);
            if (p.id < 0 && plex) continue;   // a Plex title is the surprise: one per tab, not the movie and the show together
            if (seen.add(franchise(p.title))) {
                top.add(p);
                plex |= p.id < 0;
            }
        }
        List<Pick> shown = steady(tabKey(kind), list, top, cards);
        // Extra pages: the next most popular titles after the steady first page.
        java.util.Set<String> used = new java.util.HashSet<>();
        for (Pick s : shown) used.add(franchise(s.title));
        for (Pick p : list) {
            if (shown.size() >= CatalogPolicy.limit(pageCount, cards)) break;
            if (!shown.contains(p) && p.id >= 0 && used.add(franchise(p.title))) shown.add(p);
        }
        return shown;
    }

    /**
     * Personal: the cards change slowly. A title that left the list (or whose app is gone) goes right away; otherwise,
     * at each new list, at most SWAPS_PER_LIST of the least popular cards give way to more popular titles.
     */
    private List<Pick> steady(String tab, List<Pick> list, List<Pick> top, int cards) {
        Map<String, Integer> rank = new HashMap<>();
        Map<String, Pick> byKey = new HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            rank.putIfAbsent(key(list.get(i)), i);
            byKey.putIfAbsent(key(list.get(i)), list.get(i));
        }
        List<Pick> shown = new ArrayList<>();
        java.util.Set<String> franchises = new java.util.HashSet<>();
        for (String k : cache.getString("shown:" + tab, "").split(",")) {
            Pick p = byKey.get(k);
            if (p != null && shown.size() < cards && franchises.add(franchise(p.title))) shown.add(p);
        }
        boolean newList = cache.getLong("shownList:" + tab, -1) != listAt;
        int swaps = newList ? SWAPS_PER_LIST : 0;
        boolean changed = false;
        for (Pick p : top) {
            if (shown.contains(p)) continue;
            if (shown.size() < cards) {   // an empty place is filled at once
                if (franchises.add(franchise(p.title))) {
                    shown.add(p);
                    changed = true;
                }
                continue;
            }
            if (swaps == 0) break;
            Pick worst = shown.get(0);
            for (Pick s : shown) if (rank.get(key(s)) > rank.get(key(worst))) worst = s;
            if (rank.get(key(worst)) <= rank.get(key(p))) break;   // `top` is in order: nothing after p is more popular
            franchises.remove(franchise(worst.title));
            if (!franchises.add(franchise(p.title))) {
                franchises.add(franchise(worst.title));
                continue;
            }
            shown.set(shown.indexOf(worst), p);
            swaps--;
            changed = true;
        }
        shown.sort((a, b) -> rank.get(key(a)) - rank.get(key(b)));   // the most popular is the featured one
        if (changed || newList) {
            StringBuilder keys = new StringBuilder();
            for (Pick p : shown) keys.append(keys.length() == 0 ? "" : ",").append(key(p));
            cache.edit().putString("shown:" + tab, keys.toString()).putLong("shownList:" + tab, listAt).apply();
        }
        return shown;
    }

    /** "Law & Order: Special Victims Unit" → "law & order" (what comes before ":" or " - "). */
    private static String franchise(String title) {
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
        int cut = t.indexOf(':');
        if (cut < 0) cut = t.indexOf(" - ");
        return (cut > 0 ? t.substring(0, cut) : t).trim();
    }

    /** Name of the service the pick is on ("Netflix"), or empty. */
    static String serviceName(Pick p) {
        if (p != null && p.rental) {
            for (String[] s : STORES) if (s[2].equals(p.pkg)) return s[1];
            return "";
        }
        return p == null || p.app == null ? "" : SERVICE_NAME.get(p.app);
    }

    // Drawing never queues work or touches storage.
    Backdrop peekBackdrop(Pick p) {
        if (p == null || p.backdrop == null) return null;
        synchronized (images) { return images.get(backdropName(p)); }
    }

    private String posterName(Pick p) {
        if (cinemaTiles && p.sport) return "strip-" + p.backdrop;
        return cinemaTiles && p.cinemaCard != null ? p.cinemaCard : p.poster;
    }

    private String backdropName(Pick p) {
        return cinemaTiles && p.cinemaScene != null ? p.cinemaScene : p.backdrop;
    }

    Poster peekPoster(Pick p) {
        if (p == null) return null;
        synchronized (images) { return posters.get(posterName(p)); }
    }

    /** The pick's ready backdrop (or null: builds it in the background and notifies when it's ready). */
    Backdrop backdrop(Pick p) {
        if (p == null || p.backdrop == null) return null;
        final String key = backdropName(p);    // the details may swap the image midway
        synchronized (images) {
            Backdrop b = images.get(key);
            if (b != null) return b;
            if (!pending.add(key)) return null;
        }
        quick.execute(() -> {
            boolean shown = false;
            try {
                shown = light && !(cinemaTiles && p.sport) && loadSaved(p, key);
            } finally {
                if (shown) {
                    synchronized (images) { pending.remove(key); }
                } else {
                    build.execute(() -> {
                        try {
                            loadImage(p);
                        } finally {
                            synchronized (images) { pending.remove(key); }
                        }
                    });
                }
            }
        });
        return null;
    }

    /** Personal: the card built before and kept on disk (Backdrop.load); false when there's none. */
    private boolean loadSaved(Pick p, String key) {
        File f = sceneFile(key, cinemaTiles && p.sport);
        try {
            long t0 = android.os.SystemClock.uptimeMillis();
            Backdrop b = Backdrop.load(f);
            if (b == null) return false;
            AppLog.w("saved card \u201c" + p.title + "\u201d in " + (android.os.SystemClock.uptimeMillis() - t0) + " ms");
            touch(f);
            touch(new File(new File(context.getCacheDir(), "recs"), key.replace("/", "")));   // both age together
            put(key, b, true);
            return true;
        } catch (OutOfMemoryError e) {
            return false;
        }
    }

    // Only derived game cards need a fresh crop. Reuse the full images on disk.
    private File sceneFile(String key, boolean centered) {
        return savedFile(centered ? "center-" + key : key);
    }

    private File savedFile(String name) {
        return new File(new File(context.getCacheDir(), "cards"), name.replace("/", ""));
    }

    /** In use: prune() deletes the ones unused the longest, not the ones downloaded first. */
    private static void touch(File f) {
        //noinspection ResultOfMethodCallIgnored
        f.setLastModified(System.currentTimeMillis());
    }

    private void put(String key, Backdrop b, boolean forLight) {
        synchronized (images) {
            images.put(key, b);
            while (images.size() > (forLight ? keep() : 4)) images.remove(images.keySet().iterator().next());
        }
        notifyImages();
    }

    /** Several images in a row (a tab's posters): one notice for all of them. */
    private final java.util.concurrent.atomic.AtomicBoolean imageNotice = new java.util.concurrent.atomic.AtomicBoolean();
    private final Runnable imagesReady = () -> {
        imageNotice.set(false);
        for (Listener l : new ArrayList<>(listeners)) l.onImages();
    };

    private void notifyImages() {
        if (imageNotice.compareAndSet(false, true)) main.postDelayed(imagesReady, 16);
    }

    private boolean hasImage(Pick p) {
        return p.backdrop != null && imageFile(p).exists();
    }

    private File imageFile(Pick p) {
        return imageFile(backdropName(p));
    }

    private File imageFile(String name) {
        return new File(new File(context.getCacheDir(), "recs"), name.replace("/", ""));
    }

    /** With a key: fetches the list if stale or the time of day (morning/afternoon/night) changed; then the details. */
    void refreshIfStale() {
        if (!listeners.isEmpty()) {
            if (!sportsStarted) {
                sportsStarted = true;
                main.postDelayed(() -> {
                    if (visible) sports.refreshIfStale();
                }, 1200);
            } else sports.refreshIfStale();
            if (!HomeApps.lowRam(context) && !ServicePolicy.fresh(System.currentTimeMillis(), searchWarmAt, 6 * CatalogPolicy.HOUR))
                main.postDelayed(this::warmSearch, 5000);
        }
        if (!hasKey(context) || fetching) return;
        if (light && !listeners.isEmpty()) ratings.ensureDataset();
        fetching = true;
        io.execute(() -> {
            boolean checking = true;
            long stamp = keyStamp;
            try {
                long now = System.currentTimeMillis();
                stamp = sourceStamp();
                boolean newKey = stamp != keyStamp;
                long sinceFail = now - failedAt;
                if (stamp == failedStamp && failedAt != 0 && sinceFail >= 0 && sinceFail < 10 * 60_000L) return;
                int p = period(now);
                boolean stale = newKey || p != period || now - listAt > LIST_EVERY || now < listAt || picks.isEmpty()
                        || !listLanguage.equals(Ui.language);
                if (!stale) {
                    boolean missing = false;
                    List<Pick> current = wanted();
                    for (Pick pick : current) {
                        if (!pick.detailed || (!Prefs.cinema() && !hasImage(pick))) { missing = true; break; }
                        updateRating(pick);
                    }
                    if (!missing) {
                        ratings.report(current);
                        return;
                    }
                }
                checking = false;
                if (stale) {
                    fetchList(p);
                    keyStamp = stamp;   // only mark this source current after the list actually arrives
                    notifyListeners();   // artwork can start while details are still being resolved
                }
                // One failing title doesn't stop the others; whatever has no app on the TV is not downloaded.
                int failures = 0, tried = 0;
                String last = "";
                List<Pick> current = wanted();
                for (Pick pick : current) {
                    tried++;
                    try {
                        if (!pick.detailed) {
                            fetchDetails(pick);
                            if (detailsPending.compareAndSet(false, true)) main.postDelayed(detailsReady, 200);
                        }
                        if (pick.pkg != null || pick.rental) {
                            updateRating(pick);
                            if (!Prefs.cinema()) download(pick);
                        }
                    } catch (Exception e) {
                        failures++;
                        last = serviceError(e);
                    }
                    findLink(pick);
                }
                ratings.report(current);
                save();
                if (tried > 0 && failures == tried) throw new IOException(last);
                error = "";
                failedAt = 0;
            } catch (Exception e) {
                checking = false;
                error = serviceError(e);
                failedStamp = stamp;
                failedAt = System.currentTimeMillis();
                AppLog.w("recommendations: " + error);
            } finally {
                fetching = false;
                if (!checking) {
                    writeStatus();
                    notifyListeners();
                }
            }
        });
    }

    /** Home screen design: the ready images are rebuilt for it (the light design uses cards, not the whole photo). */
    void setLight(boolean value) {
        boolean cinema = value && Prefs.cinema();
        if (value == light && cinema == cinemaTiles) return;
        cinemaTiles = cinema;
        light = value;
        synchronized (images) {
            images.clear();
            posters.clear();
            posterAsked.clear();
        }
    }

    /**
     * Screensaver: the picks with an app on the TV and an image already on disk, starting with this hour's (the
     * featured one first), never two from the same franchise.
     */
    List<Pick> showcase() {
        List<Pick> out = new ArrayList<>();
        if (!hasKey(context)) return out;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Pick p : wanted()) if (hasImage(p) && seen.add(franchise(p.title))) out.add(p);
        Map<String, Boolean> apps = launchable;
        for (Pick p : picks) {
            if (p.detailed && p.pkg != null && (apps == null || Boolean.TRUE.equals(apps.get(p.pkg))) && hasImage(p)
                    && seen.add(franchise(p.title))) out.add(p);
        }
        return out;
    }

    /** The pick's original image if it's already on disk (the screensaver loads it in its own way), or null. */
    File readyImage(Pick p) {
        return hasImage(p) ? imageFile(p) : null;
    }

    /**
     * While the screensaver is showing: details and image for every pick in the list (not just this hour's), one at a
     * time in the background, so it has more photos. Not used otherwise.
     */
    void prefetchAll() {
        if (!hasKey(context) || prefetchQueued) return;
        prefetchQueued = true;
        // A freshness check may already be on this serial executor.
        io.execute(() -> {
            try {
                long sinceFail = System.currentTimeMillis() - failedAt;
                if (failedAt != 0 && sinceFail >= 0 && sinceFail < 10 * 60_000L) return;
                List<Pick> todo = new ArrayList<>();
                // A larger catalogue must not make the screensaver download all 100 titles.
                for (String type : new String[]{"movie", "tv"}) {
                    for (Pick p : now(type, 1)) if (!p.detailed || (p.pkg != null && !hasImage(p))) todo.add(p);
                }
                if (todo.isEmpty()) return;
                prefetchPicks(todo);
            } finally {
                prefetchQueued = false;
            }
        });
    }

    private volatile boolean prefetchQueued;

    private void prefetchPicks(List<Pick> todo) {
        int failures = 0;
        String last = "";
        try {
            // One failing title (gone from TMDB, an image that won't download) doesn't stop the others.
            for (Pick p : todo) {
                try {
                    if (!p.detailed) fetchDetails(p);
                    if (p.pkg != null || p.rental) download(p);
                } catch (Exception e) {
                    failures++;
                    last = serviceError(e);
                }
            }
            save();
            if (failures == todo.size()) {
                error = last;
                failedStamp = keyStamp;
                failedAt = System.currentTimeMillis();
                AppLog.w("recommendations (screensaver): " + last);
            }
        } finally {
            notifyListeners();
        }
    }

    /** This hour's streaming and rental picks, without repeats. */
    List<Pick> wanted() {
        List<Pick> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String kind : new String[] {null, "movie", "tv", RENT}) {
            for (Pick p : now(kind)) if (seen.add(key(p))) out.add(p);
        }
        return out;
    }

    /** Movies and shows are numbered separately on TMDB: a pick is identified by type + number. */
    static String key(Pick p) {
        return (p.rental ? "rent:" : p.kind + ":") + p.id;
    }

    /** Personal: on the main thread already (Sports). */
    private void notifyListenersNow() {
        for (Listener l : new ArrayList<>(listeners)) l.onRecs();
    }

    // Let the focused title update while the rest of the row is still loading. Batch fast responses.
    private final java.util.concurrent.atomic.AtomicBoolean detailsPending = new java.util.concurrent.atomic.AtomicBoolean();
    private final Runnable detailsReady = () -> {
        detailsPending.set(false);
        notifyListenersNow();
    };

    private void notifyListeners() {
        main.post(() -> {
            main.removeCallbacks(detailsReady);
            detailsReady.run();
        });
    }

    // MARK: - TMDB

    private void fetchList(int p) throws Exception {
        // None of the services we know is on the TV (or hide_services hides them all): no region would change that.
        boolean any = false;
        for (String[] s : SERVICES) any |= Boolean.TRUE.equals(launchable.get(s[2]));
        if (!any) throw new IOException(NO_KNOWN_APPS);
        // The services the TV has, by their TMDB ids in your region.
        Map<Integer, String[]> services = new HashMap<>();
        JSONArray providers = cached("/watch/providers/movie?language=" + lang() + "&watch_region=" + REGION,
                24 * CatalogPolicy.HOUR).getJSONArray("results");
        for (int i = 0; i < providers.length(); i++) {
            JSONObject o = providers.getJSONObject(i);
            String[] s = service(o.optString("provider_name"), o.optInt("provider_id"));
            if (s != null && installed(s[2])) services.put(o.getInt("provider_id"), s);
        }
        if (services.isEmpty()) throw new IOException(NO_APPS);
        StringBuilder ids = new StringBuilder();
        for (int id : services.keySet()) ids.append(ids.length() == 0 ? "" : "|").append(id);
        String common = "&language=" + lang() + "&watch_region=" + REGION + "&with_watch_monetization_types=flatrate&include_adult=false"
                + "&sort_by=popularity.desc&with_watch_providers=" + URLEncoder.encode(ids.toString(), "UTF-8")
                + (Config.HIDE_ANIMATION ? "&without_genres=" + ANIMATION : "");
        // The pool contains names and paths only. Images, detailed lookups and ratings follow the visible pages.
        List<Pick> newMovies = pool("movie", "/discover/movie?vote_count.gte=30&primary_release_date.gte=" + day(-365)
                + "&primary_release_date.lte=" + day(0) + common);
        List<Pick> newShows = pool("tv", "/discover/tv?vote_count.gte=20&air_date.gte=" + day(-90)
                + "&air_date.lte=" + day(0) + common);
        List<Pick> hotMovies = trending("movie", newMovies), hotShows = trending("tv", newShows);
        // One title of your Plex library per kind (one of the newest 8, another each time the list is made) among the
        // trending ones: a surprise, not half the row. Its images come now, so a server that sleeps later leaves no gray card.
        if (plexOn()) {
            try {
                long turn = System.currentTimeMillis() / 3600_000L;
                hotMovies = interleave(hotMovies, withImages(oneOf(plexPicks("movie"), (int) turn)));
                hotShows = interleave(hotShows, withImages(oneOf(plexPicks("tv"), (int) turn)));
            } catch (Exception e) {
                AppLog.w("plex: " + e.getClass().getSimpleName());
            }
        } else if (!Config.PLEX_URL.trim().isEmpty()) {
            AppLog.w("plex: plex_url must be an https://….plex.direct address (and plex_token set): ignored");
        }
        // Trending first, then the new releases; movies and shows alternating, without repeats, up to MAX_SHOWN.
        List<Pick> list = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        alternate(list, seen, hotMovies, hotShows, Integer.MAX_VALUE);
        alternate(list, seen, newMovies, newShows, Integer.MAX_VALUE);
        if (list.isEmpty()) throw new IOException("TMDB returned no recommendations");
        // Personal: the Rentals tab, movies that came out to rent or buy in the region (its digital release date) in
        // the last 4 months, the most popular first; with too few of those, movies of the past 6 months as before.
        // A failure here leaves the streaming picks alone.
        try {
            String rentCommon = "&language=" + lang() + "&watch_region=" + REGION + "&with_watch_monetization_types=rent%7Cbuy"
                    + "&include_adult=false&sort_by=popularity.desc" + (Config.HIDE_ANIMATION ? "&without_genres=" + ANIMATION : "");
            List<Pick> rent = pool("movie", "/discover/movie?region=" + REGION + "&with_release_type=4&release_date.gte=" + day(-120)
                    + "&release_date.lte=" + day(0) + rentCommon);
            if (rent.size() < MAX_SHOWN) {
                Set<String> have = new HashSet<>();
                for (Pick r : rent) have.add(key(r));
                for (Pick r : pool("movie", "/discover/movie?primary_release_date.gte=" + day(-180)
                        + "&primary_release_date.lte=" + day(0) + rentCommon)) {
                    if (have.add(key(r))) rent.add(r);
                    if (rent.size() >= MAX_SHOWN + 6) break;
                }
            }
            for (Pick r : rent) r.rental = true;
            if (!rent.isEmpty()) rentals = rent;
        } catch (Exception e) {
            AppLog.w("rentals: " + e.getClass().getSimpleName());
        }
        picks = list;
        period = p;
        listAt = System.currentTimeMillis();
        listLanguage = Ui.language;
    }

    private JSONObject cached(String path, long ttl) throws Exception {
        return new JSONObject(catalog.get(path, ttl, () -> get(path).toString()));
    }

    /** Keep a small reserve for duplicate franchises and unavailable services. Bound even a sparse feed. */
    private List<Pick> pool(String kind, String query) throws Exception {
        List<Pick> out = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        Set<Integer> ids = new HashSet<>();
        for (int page = 1; page <= 5 && unique.size() < MAX_SHOWN + 6; page++) {
            try {
                JSONObject result = cached(query + "&page=" + page, 3 * CatalogPolicy.HOUR);
                JSONArray rows = result.getJSONArray("results");
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject item = rows.getJSONObject(i);
                    if (!ids.add(item.optInt("id"))) continue;
                    int before = out.size();
                    add(out, item, kind);
                    if (out.size() != before) unique.add(franchise(out.get(before).title));
                }
                if (rows.length() == 0 || page >= result.optInt("total_pages", page)) break;
            } catch (Exception e) {
                if (out.isEmpty()) throw e;
                break;  // keep a working first page when a later request times out
            }
        }
        return out;
    }

    /** Rank available titles by the weekly chart, checking only a few extras outside Discover's date window. */
    private List<Pick> trending(String kind, List<Pick> pool) {
        List<Pick> hot = new ArrayList<>();
        Map<Integer, Pick> available = new HashMap<>();
        for (Pick p : pool) available.put(p.id, p);
        try {
            JSONArray rows = cached("/trending/" + kind + "/week?language=" + lang(), LIST_EVERY).getJSONArray("results");
            int extras = 0;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                Pick match = available.get(row.optInt("id"));
                if (match != null) {
                    hot.add(match);
                } else if (extras < 5 && !row.optBoolean("adult")) {
                    List<Pick> one = new ArrayList<>();
                    add(one, row, kind);
                    if (one.isEmpty()) continue;
                    extras++;
                    Pick candidate = one.get(0);
                    try {
                        fetchDetails(candidate);
                        if (candidate.pkg != null) hot.add(candidate);
                    } catch (Exception ignored) { /* discovery still works */ }
                }
            }
        } catch (Exception e) {
            AppLog.w("trending: " + serviceError(e));
        }
        return hot;
    }

    /** Language of titles and genres (TMDB's "fr-FR", "zh-CN"…); the services come from the region. */
    private static String lang() {
        String lang = Ui.language;
        if (lang.equals("en")) return "en-US";
        if (lang.equals("pt")) return "pt-BR";
        if (lang.equals("es")) return "ES".equals(java.util.Locale.getDefault().getCountry()) ? "es-ES" : "es-MX";
        if (lang.equals("de")) return "de-DE";   // TMDB's de-AT and de-CH have few translations of their own
        if (lang.indexOf('-') > 0) return lang;
        return lang + "-" + Ui.locale().getCountry();
    }

    /** A list of just one of `list`, the one this hour's period points at (empty for an empty list). */
    private static List<Pick> oneOf(List<Pick> list, int period) {
        List<Pick> out = new ArrayList<>();
        if (!list.isEmpty()) out.add(list.get(Math.floorMod(period, list.size())));
        return out;
    }

    /** The picks whose backdrop could be downloaded (the poster is a bonus: without it the card crops the backdrop). */
    private List<Pick> withImages(List<Pick> list) {
        List<Pick> out = new ArrayList<>();
        for (Pick pick : list) {
            try {
                download(pick);
                out.add(pick);
            } catch (IOException e) {
                AppLog.w("plex image: " + serviceError(e));
            }
        }
        return out;
    }

    private static List<Pick> interleave(List<Pick> a, List<Pick> b) {
        List<Pick> out = new ArrayList<>();
        for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
            if (i < a.size()) out.add(a.get(i));
            if (i < b.size()) out.add(b.get(i));
        }
        return out;
    }

    private static void alternate(List<Pick> out, java.util.Set<String> seen, List<Pick> a, List<Pick> b, int max) {
        for (int i = 0; i < Math.max(a.size(), b.size()) && out.size() < max; i++) {
            if (i < a.size() && seen.add(key(a.get(i)))) out.add(a.get(i));
            if (i < b.size() && out.size() < max && seen.add(key(b.get(i)))) out.add(b.get(i));
        }
    }

    /** The date `offset` days from today, as "2026-10-19" (negative = in the past). */
    private static String day(int offset) {
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, offset);
        return String.format(Locale.US, "%04d-%02d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
    }

    private static void add(List<Pick> list, JSONObject o, String kind) {
        String backdrop = o.optString("backdrop_path", "");
        if (backdrop.isEmpty() || "null".equals(backdrop)) return;
        if (Config.HIDE_ANIMATION && animated(o)) return;
        Pick p = new Pick();
        p.id = o.optInt("id");
        p.kind = kind;
        p.title = o.optString(kind.equals("movie") ? "title" : "name");
        p.backdrop = backdrop;
        p.setCinemaArt(null);   // provisional landscape while the gallery is still loading
        p.overview = o.isNull("overview") ? "" : o.optString("overview");
        String date = o.optString(kind.equals("movie") ? "release_date" : "first_air_date");
        if (date.length() >= 4 && !"null".equals(date)) p.year = date.substring(0, 4);
        p.rating = tmdbScore(o);
        p.poster = o.isNull("poster_path") ? "" : o.optString("poster_path");
        list.add(p);
    }

    private static boolean animated(JSONObject o) {
        JSONArray genres = o.optJSONArray("genre_ids");
        for (int i = 0; genres != null && i < genres.length(); i++) if (genres.optInt(i) == ANIMATION) return true;
        return false;
    }

    private static String runtime(int minutes) {
        if (minutes <= 0) return null;
        return minutes >= 60 ? Ui.trf("{h}h {m}m", "h", minutes / 60, "m", minutes % 60) : Ui.trf("{m}m", "m", minutes);
    }

    private static String seasons(int n) {
        return n <= 0 ? null : Ui.plural("plural|one:{n} season|other:{n} seasons", n);
    }

    /** Genre, runtime (or seasons) and the service it's on, among the ones the TV has. */
    private void fetchDetails(Pick p) throws Exception {
        synchronized (p) {
            if (!p.detailed) readDetails(p);
        }
    }

    static String tmdbScore(JSONObject o) {
        double vote = o.optDouble("vote_average", 0);
        return vote > 0 && vote <= 10 && o.optInt("vote_count") >= 50
                ? "TMDB " + String.format(Ui.locale(), "%.1f", vote) : null;
    }

    private void readDetails(Pick p) throws Exception {
        String path = "/" + p.kind + "/" + p.id
                + "?language=" + lang() + "&append_to_response=watch/providers,images,external_ids&include_image_language=null," + Ui.language.replaceAll("-.*", "") + ",en";
        JSONObject o = new JSONObject(catalog.get(REGION + path, 6 * CatalogPolicy.HOUR, () -> {
            JSONObject response = get(path);
            JSONObject gallery = response.optJSONObject("images");
            String hero = bestBackdrop(gallery, null);
            if (hero == null) hero = response.optString("backdrop_path", "");
            String tile = bestBackdrop(gallery, hero);
            response.remove("images");
            response.put("hero", hero).put("tile", tile);
            JSONObject wp = response.optJSONObject("watch/providers");
            JSONObject regions = wp == null ? null : wp.optJSONObject("results");
            if (regions != null) wp.put("results", new JSONObject().put(REGION, regions.optJSONObject(REGION)));
            return response.toString();
        }));
        p.title = title(p, o);
        String ov = o.optString("overview", "").trim();
        if (!ov.isEmpty() && !"null".equals(ov)) p.overview = ov;
        String rd = o.optString(p.kind.equals("movie") ? "release_date" : "first_air_date", "");
        if (rd.length() >= 4) p.year = rd.substring(0, 4);
        String poster = o.optString("poster_path", "");
        if (!poster.isEmpty() && !"null".equals(poster)) p.poster = poster;
        String best = o.optString("hero");
        if (best.startsWith("/")) p.backdrop = best;
        p.setCinemaArt(o.optString("tile"));
        List<String> parts = new ArrayList<>();
        JSONObject ids = o.optJSONObject("external_ids");
        p.imdbId = CatalogPolicy.id(ids == null ? null : ids.optString("imdb_id"), o.optString("imdb_id"));
        if (!p.imdbId.isEmpty()) searchIds.put(key(p), p.imdbId);
        if (SearchSpec.tenths(p.rating) == 0) {
            p.rating = tmdbScore(o);
            ratings.restore(p);
        }
        JSONArray genres = o.optJSONArray("genres");
        if (p.kind.equals("tv")) parts.add(Ui.tr("Series"));
        if (genres != null && genres.length() > 0) {
            String name = genres.getJSONObject(0).optString("name");
            parts.add(genre(name));
        }
        String length = p.kind.equals("movie") ? runtime(o.optInt("runtime")) : seasons(o.optInt("number_of_seasons"));
        if (length != null) parts.add(length);
        JSONObject wp = o.optJSONObject("watch/providers");
        JSONObject br = wp == null ? null : wp.optJSONObject("results") == null ? null : wp.optJSONObject("results").optJSONObject(REGION);
        JSONArray flat = br == null ? null : br.optJSONArray("flatrate");
        for (int i = 0; flat != null && i < flat.length() && p.app == null; i++) {
            String[] s = service(flat.getJSONObject(i).optString("provider_name"), flat.getJSONObject(i).optInt("provider_id"));
            if (s != null && installed(s[2])) {
                p.app = s[1];
                p.pkg = s[2];
            }
        }
        if (p.rental) {
            p.app = null;
            p.pkg = null;
            p.link = null;
            List<String> stores = rentalStores(br, p);
            if (!stores.isEmpty()) parts.add(Ui.tr("Rent or buy") + ": " + String.join(", ", stores));
        }
        if (p.app != null) parts.add(SERVICE_NAME.get(p.app));
        p.where = whereToWatch(br, p);
        p.whereAt = System.currentTimeMillis();
        p.meta = String.join(" · ", parts);
        p.detailed = true;
    }

    // MARK: - Search (personal: SearchActivity)

    private static final String SEARCH_POSTERS = "https://image.tmdb.org/t/p/w342";

    // Never persist typed titles, spoken queries or names. Cache only public catalogue paths.
    JSONObject searchGet(String path) throws Exception {
        String localized = path + (path.contains("?") ? "&" : "?") + "language=" + lang();
        return path.startsWith("/search/") ? get(localized) : cached(localized, 6 * CatalogPolicy.HOUR);
    }

    private final android.util.LruCache<String, String> searchIds = new android.util.LruCache<>(750);

    // Only network misses are paced. The two workers can still run local lookups in parallel.
    private final Object idGate = new Object();
    private long nextIdAt;
    private String loadExternalIds(String path) throws Exception {
        synchronized (idGate) {
            long wait = nextIdAt - android.os.SystemClock.elapsedRealtime();
            if (wait > 0) Thread.sleep(wait);
            nextIdAt = android.os.SystemClock.elapsedRealtime() + 100;
        }
        return get(path).toString();
    }

    boolean throttled() { return System.currentTimeMillis() < tmdbRetryAt; }

    void scoreForSearch(Pick p) throws Exception {
        String id = searchIds.get(key(p));
        if (id == null) {
            String path = "/" + p.kind + "/" + p.id + "/external_ids";
            JSONObject ids = new JSONObject(catalog.get(path, 7 * 24 * CatalogPolicy.HOUR, () -> loadExternalIds(path)));
            id = CatalogPolicy.id(ids.optString("imdb_id"), null);
            if (!id.isEmpty()) searchIds.put(key(p), id);
        }
        p.imdbId = id;
        ratings.loadForSearch(p);
    }

    boolean hasScoreIndex() { return ratings.indexed(); }


    /** The title's details (rating, genre, length, where to watch); `done` on the main thread. */
    void details(Pick p, Runnable done, Runnable scoreChanged) {
        if (p.detailed) {
            ratings.refresh(p, () -> main.post(scoreChanged));
            done.run();
            return;
        }
        interactive.execute(() -> {
            try {
                fetchDetails(p);
                ratings.refresh(p, () -> main.post(scoreChanged));
            } catch (Exception e) {
                AppLog.w("search details: " + e.getClass().getSimpleName());
                p.detailed = true;   // null where: show a retry action, not "unavailable"
            }
            main.post(done);
        });
    }

    static String searchPoster(Pick p) {
        return p.poster == null || p.poster.isEmpty() ? null : SEARCH_POSTERS + p.poster;
    }

    // Public TMDB file paths are content-specific. Keep the search thumbnails separate from full scenes.
    Bitmap searchArt(String url, boolean preload) throws IOException {
        if (!url.startsWith(SEARCH_POSTERS + "/")) throw new IOException("Invalid poster");
        String name = url.substring(SEARCH_POSTERS.length());
        File large = posterFile(name);
        File file = new File(new File(context.getCacheDir(), "search-art"), "p" + name.replace("/", ""));
        long start = android.os.SystemClock.elapsedRealtime();
        for (int pass = 0; pass < 2; pass++) {
            File source = file.isFile() ? file : large.isFile() ? large : file;
            boolean disk = source.isFile();
            if (!disk) transfers.fetch(file, () -> {
                if (!file.isFile()) fetchFile(file, (HttpURLConnection) new URL(url).openConnection());
            });
            if (preload) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            if (source.equals(large)) opts.inSampleSize = 2;
            Bitmap b = BitmapFactory.decodeFile(source.getPath(), opts);
            if (b != null) {
                touch(source);
                AppLog.w("search art " + (disk ? "disk" : "network") + " ms=" + (android.os.SystemClock.elapsedRealtime() - start));
                return b;
            }
            source.delete();
        }
        throw new IOException("Unreadable poster");
    }

    private volatile boolean visible;
    private boolean sportsStarted;
    private volatile long searchWarmAt;

    private void warmSearch() {
        long now = System.currentTimeMillis();
        if (!visible || !hasKey(context) || ServicePolicy.fresh(now, searchWarmAt, 6 * CatalogPolicy.HOUR)) return;
        searchWarmAt = now;
        ahead.execute(() -> {
            try {
                Discovery.Page page = new Discovery(new Discovery.Session(this), new SearchSpec()).next(() -> visible);
                int count = 0;
                for (Pick p : page.results) {
                    if (!visible || count == 8) break;
                    String url = searchPoster(p);
                    if (url == null) continue;
                    searchArt(url, true);
                    count++;
                }
                if (count < 8) searchWarmAt = 0;
                AppLog.w("search ready: " + count);
            } catch (Exception e) {
                searchWarmAt = System.currentTimeMillis() - 6 * CatalogPolicy.HOUR + 5 * 60_000L;
                AppLog.w("search preload: " + e.getClass().getSimpleName());
            }
        });
    }

    /** Streaming first (the app on the TV, else just the name), then free with ads, then rent and buy (the stores). */
    private List<String[]> whereToWatch(JSONObject region, Pick p) throws org.json.JSONException {
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String[][] kinds = {{"flatrate", "Assinatura"}, {"free", "Grátis"}, {"ads", "Grátis com anúncios"}, {"rent", "Alugar"}, {"buy", "Comprar"}};
        for (String[] kind : kinds) {
            JSONArray list = region == null ? null : region.optJSONArray(kind[0]);
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                String name = o.optString("provider_name");
                String shown = name, pkg = "", link = "";
                boolean store = kind[0].equals("rent") || kind[0].equals("buy");
                if (store) {
                    for (String[] st : STORES) {
                        if (!st[0].equalsIgnoreCase(name)) continue;
                        shown = st[1];
                        if (installed(st[2])) pkg = st[2];
                    }
                    if (shown.equals("YouTube")) link = youtubeSearch(p);
                } else {
                    if (name.toLowerCase(Locale.ROOT).contains(" channel")) continue;   // sold inside another app
                    String[] sv = service(name, o.optInt("provider_id"));
                    if (sv != null) {
                        shown = SERVICE_NAME.get(sv[1]);
                        if (installed(sv[2])) pkg = sv[2];
                    } else if (name.toLowerCase(Locale.ROOT).contains("pluto")) {
                        pkg = HomeApps.launchIntent(context.getPackageManager(), "tv.pluto.android") != null ? "tv.pluto.android" : "";
                    }
                }
                if (!seen.add(shown + "|" + kind[1])) continue;
                out.add(new String[] {shown, kind[1], pkg, link});
            }
        }
        return out;
    }

    /** Personal: TV apps that sell or rent movies, in the order OK opens them (TMDB's store name → package). */
    private static final String[][] STORES = {
        {"Amazon Video", "Prime Video", "com.amazon.amazonvideo.livingroom"},
        {"YouTube", "YouTube", "com.google.android.youtube.tv"},
        {"Claro video", "Claro", "br.com.claro.now.smarttvclient"},
        {"Apple TV", "Apple TV", "com.apple.atve.androidtv.appletv"},
        {"Apple iTunes", "Apple TV", "com.apple.atve.androidtv.appletv"},
        {"Apple TV Store", "Apple TV", "com.apple.atve.androidtv.appletv"},
        {"Google Play Movies", "Google", "com.google.android.apps.tv.launcherx"},
    };

    /**
     * Personal: the stores a rental is in (short names, for the details line), and the first one with its app on the
     * TV becomes the card's app (YouTube opens on a search for the title). Google's store lives in Google TV's own home
     * screen, which TV Launcher mode turns off.
     */
    private List<String> rentalStores(JSONObject region, Pick p) throws org.json.JSONException {
        List<String> names = new ArrayList<>();
        java.util.Set<String> offered = new java.util.HashSet<>();
        for (String type : new String[] {"rent", "buy"}) {
            JSONArray offers = region == null ? null : region.optJSONArray(type);
            for (int i = 0; offers != null && i < offers.length(); i++) {
                String name = offers.getJSONObject(i).optString("provider_name");
                String shortName = name;
                for (String[] s : STORES) if (s[0].equalsIgnoreCase(name)) shortName = s[1];
                if (!names.contains(shortName)) names.add(shortName);
                offered.add(name.toLowerCase(Locale.ROOT));
            }
        }
        for (String[] s : STORES) {
            if (!offered.contains(s[0].toLowerCase(Locale.ROOT)) || !installed(s[2])) continue;
            p.pkg = s[2];
            if (s[1].equals("YouTube")) {
                try {
                    p.link = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(p.title, "UTF-8");
                } catch (java.io.UnsupportedEncodingException ignored) {
                }
            }
            break;
        }
        return names;
    }

    /**
     * Without a title in the TV's language TMDB answers with the original one, so a Korean series on a German TV reads
     * "닥터X: 하얀 마피아의 시대". Then the English title, when TMDB has one (one more request, only for those).
     */
    private String title(Pick p, JSONObject o) {
        String field = p.kind.equals("movie") ? "title" : "name";
        String own = o.optString(field, p.title);
        String original = o.optString("original_language");
        String lang = Ui.language.replaceAll("-.*", "");   // TMDB's original_language has no country: "zh", not "zh-CN"
        if (lang.equals("en") || own.isEmpty() || !own.equals(o.optString("original_" + field))
                || lang.equals(original) || "en".equals(original)) return own;
        try {
            String english = cached("/" + p.kind + "/" + p.id + "?language=en-US", 24 * CatalogPolicy.HOUR).optString(field);
            return english.isEmpty() ? own : english;
        } catch (Exception e) {
            return own;
        }
    }

    /** TV genres that TMDB returns in English even in other languages (pt-BR, es, de…). */
    private static String genre(String name) {
        switch (name) {
            case "Action & Adventure": return Ui.tr("genre|Action & Adventure");
            case "Sci-Fi & Fantasy": return Ui.tr("genre|Sci-Fi & Fantasy");
            case "War & Politics": return Ui.tr("genre|War & Politics");
            case "Kids": return Ui.tr("genre|Kids");
            case "News": return Ui.tr("genre|News");
            case "Soap": return Ui.tr("genre|Soap");
            case "Talk": return Ui.tr("genre|Talk");
            default: return name;
        }
    }

    /**
     * The title's best backdrop: no text written over it (our own text goes on top of it), the closest to 1920 wide
     * (larger only costs download, disk and decoding) and, on a tie, the highest rated.
     */
    private static String bestBackdrop(JSONObject images, String exclude) {
        JSONArray list = images == null ? null : images.optJSONArray("backdrops");
        String best = null;
        double bestScore = -1;
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject b = list.optJSONObject(i);
            if (b == null || b.optString("file_path", "").isEmpty()) continue;
            boolean textless = b.isNull("iso_639_1");
            int width = b.optInt("width");
            if (exclude != null && (!textless || width < 500 || exclude.equals(b.optString("file_path")))) continue;
            double score = (textless ? 1e7 : 0) + Math.min(width, 1920) * 100 - Math.max(0, width - 1920) + b.optDouble("vote_average", 0);
            if (score > bestScore) {
                bestScore = score;
                best = b.optString("file_path");
            }
        }
        return best;
    }

    /** The SERVICES row for a TMDB name: the installed one first, when a service has more than one package. */
    private String[] service(String name, int providerId) {
        String n = name.toLowerCase(Locale.ROOT);
        String[] first = null;
        // "HBO Max Amazon Channel", "Apple TV Amazon Channel"...: a subscription sold inside another app, not this one.
        if (n.contains(" channel")) return null;
        for (String[] s : SERVICES) {
            // Apple TV: only the streaming service (TMDB provider 350); provider 2 is the Apple TV Store (rent or buy).
            if (s[1].equals("appletv") && providerId != 350) continue;
            if (!(s[0].equals("max") ? n.matches(".*\\bmax\\b.*") : WHOLE_NAME.contains(s[0]) ? n.equals(s[0]) : n.contains(s[0]))) continue;
            if (installed(s[2])) return s;
            if (first == null) first = s;
        }
        return first;
    }

    /** The streaming services whose app is on this TV, as {key, name}, for Home Settings (Picks from). */
    static List<String[]> installedServices(Context c) {
        List<String[]> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String[] s : SERVICES) {
            if (HomeApps.launchIntent(c.getPackageManager(), s[2]) != null && seen.add(s[1])) out.add(new String[] {s[1], SERVICE_NAME.get(s[1])});
        }
        return out;
    }

    /**
     * The service's app is on the TV, and the person hasn't switched the service off (Home Settings > Picks from; the
     * hide_services line of config.properties is where those switches start: an app the TV ships without a subscription).
     */
    private boolean installed(String pkg) {
        for (String[] s : SERVICES) if (s[2].equals(pkg) && Prefs.serviceOff(s[1])) return false;
        return HomeApps.launchIntent(context.getPackageManager(), pkg) != null;
    }

    void invalidateApps() { appChanges++; }

    /** Only the serial worker queries PackageManager for the catalogue. */
    private long sourceStamp() {
        long now = android.os.SystemClock.elapsedRealtime();
        int version = Prefs.version, changes = appChanges;
        if (launchable == null || version != appsVersion || scannedChanges != changes || now - scannedAt >= 300_000) {
            Map<String, Boolean> apps = new HashMap<>();
            for (String[] service : SERVICES) apps.computeIfAbsent(service[2], this::installed);
            if (plexOn()) apps.put("com.plexapp.android", installed("com.plexapp.android"));
            boolean changed = !apps.equals(launchable);
            launchable = apps;
            appsVersion = version;
            scannedChanges = changes;
            scannedAt = now;
            if (changed) notifyListeners();
        }
        long stamp = ((key().hashCode() * 31L + REGION.hashCode()) * 31L + (Config.HIDE_ANIMATION ? 1 : 0)) * 31L + Config.PLEX_URL.hashCode();
        for (String[] service : SERVICES) stamp = stamp * 31L + (Boolean.TRUE.equals(launchable.get(service[2])) ? service[2].hashCode() : 0);
        return stamp;
    }

    // MARK: - Watchmode (the title's own page in its app; the free plan's web addresses are what the apps open)

    private static String linkKey(Pick p) {
        return "wm2:" + p.kind + p.id + p.app;   // wm2: links found before the channel check are looked up again
    }

    /**
     * Personal: sets p.link from what was looked up before. Nothing is asked here any more: a lookup for every title shown
     * used up the monthly quota. Only viewing options should spend credits.
     */
    private void findLink(Pick p) {
        if (p.id < 0 || p.pkg == null || p.link != null) return;
        String saved = cache.getString(linkKey(p), null);
        if (saved != null && !saved.isEmpty()) p.link = saved;
    }

    // MARK: - Rentals' offers (personal: Watchmode, config.properties "watchmode_key")

    static String youtubeSearch(Pick p) {
        String year = p.year == null || p.year.isEmpty() ? "" : " " + p.year;
        return "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(p.title + year);
    }

    // Resolve only the selected service. Never substitute a different store or a paid offer for a subscription.
    void titleLink(Pick p, Offer selected, boolean enriched, java.util.function.Consumer<String> done) {
        interactive.execute(() -> {
            String url = selected.url;
            if (!enriched && offersOn()) {
                try {
                    List<Offer> one = new ArrayList<>();
                    one.add(selected);
                    addSources(one, offerSources(p));
                    url = selected.url;
                } catch (Exception e) {
                    AppLog.w("title lookup: " + serviceError(e));
                }
            }
            if (selected.pkg.startsWith("com.amazon.") && !TitleLinks.primeDetail(url)) {
                String prime = sports.primeTitleLink(p);
                if (prime != null) url = prime;
            }
            if (!accepts(selected.pkg, url)) url = null;
            if (url == null && "com.google.android.youtube.tv".equals(selected.pkg)) url = youtubeSearch(p);
            String result = url;
            main.post(() -> done.accept(result));
        });
    }

    private boolean accepts(String pkg, String url) {
        if (url == null || !url.startsWith("https://")) return false;
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addCategory(android.content.Intent.CATEGORY_BROWSABLE).setPackage(pkg);
        return intent.resolveActivity(context.getPackageManager()) != null;
    }

    /** Personal: one way to get a rental: a store, to rent or to buy, its qualities and prices, and the page that sells it. */
    static final class Offer {
        String store, pkg, url;
        String how = "";       // whereToWatch's "Assinatura", "Grátis", "Alugar"…
        boolean buy;
        String prices = "";   // "SD, HD, 4K · R$ 9,90", or "SD R$ 6,90 · HD R$ 9,90" when they differ
        double lowest = Double.MAX_VALUE;
    }

    /** Watchmode's store names (lowercase, no spaces, start) → the name shown and the TV app that sells there. */
    private static final String[][] OFFER_STORES = {
        {"amazon", "Prime Video", "com.amazon.amazonvideo.livingroom"},
        {"appletv", "Apple TV", "com.apple.atve.androidtv.appletv"},
        {"itunes", "Apple TV", "com.apple.atve.androidtv.appletv"},
        {"clarovideo", "Claro", "br.com.claro.now.smarttvclient"},
        {"youtube", "YouTube", "com.google.android.youtube.tv"},
        {"googleplay", "Google", "com.google.android.apps.tv.launcherx"},
    };
    private static final String[] FORMATS = {"SD", "HD", "4K"};


    static boolean offersOn() {
        return !Config.WATCHMODE_KEY.trim().isEmpty();
    }

    /**
     * Personal: everywhere the title is (TMDB's own API, no monthly limit): subscriptions, free, to rent, to buy, the apps
     * on the TV first in each. Watchmode, while it has calls left (or from what it said before), adds the prices and the
     * title's page in each app. `done` runs on the main thread; null when nothing answered.
     */
    void options(Pick p, java.util.function.Consumer<List<Offer>> done) {
        interactive.execute(() -> {
            List<String[]> where = p.where;
            if (where == null || !ServicePolicy.fresh(System.currentTimeMillis(), p.whereAt, 30 * 60_000L)) {
                try {
                    JSONObject o = cached("/" + p.kind + "/" + p.id + "?language=" + lang() + "&append_to_response=watch/providers", 30 * 60_000L);
                    String date = o.optString(p.kind.equals("movie") ? "release_date" : "first_air_date", "");
                    if (date.length() >= 4) p.year = date.substring(0, 4);
                    JSONObject wp = o.optJSONObject("watch/providers"), all = wp == null ? null : wp.optJSONObject("results");
                    where = whereToWatch(all == null ? null : all.optJSONObject(REGION), p);
                    p.where = where;
                    p.whereAt = System.currentTimeMillis();
                } catch (Exception e) {
                    AppLog.w("options: " + serviceError(e));
                }
            }
            List<Offer> out = new ArrayList<>();
            for (int i = 0; where != null && i < where.size(); i++) {
                String[] w = where.get(i);
                Offer o = new Offer();
                o.store = w[0];
                o.how = w[1];
                o.buy = w[1].equals("Comprar");
                o.pkg = w[2].isEmpty() ? null : w[2];
                o.url = w[3].isEmpty() ? null : w[3];
                if (o.how.equals("Assinatura") && p.app != null && p.link != null && o.store.equals(SERVICE_NAME.get(p.app))) o.url = p.link;
                out.add(o);
            }
            boolean failed = where == null;
            try {
                if (offersOn()) addSources(out, offerSources(p));
                if (!out.isEmpty()) failed = false;
            } catch (Exception e) {
                AppLog.w("offers: " + serviceError(e));
            }
            List<String> order = Arrays.asList("Assinatura", "Grátis", "Grátis com anúncios", "Alugar", "Comprar");
            out.sort((a, b) -> {
                if (!a.how.equals(b.how)) return order.indexOf(a.how) - order.indexOf(b.how);
                if ((a.pkg == null) != (b.pkg == null)) return a.pkg == null ? 1 : -1;
                return Double.compare(a.lowest, b.lowest);
            });
            List<Offer> result = failed ? null : out;
            main.post(() -> done.accept(result));
        });
    }

    /** Watchmode's prices and pages, onto TMDB's list (and the rentals and sales only Watchmode knows). */
    private void addSources(List<Offer> out, JSONArray sources) throws org.json.JSONException {
        for (Offer w : parseOffers(sources)) {
            w.how = w.buy ? "Comprar" : "Alugar";
            Offer same = null;
            for (Offer o : out) if (o.how.equals(w.how) && o.store.equals(w.store)) same = o;
            if (same == null) {
                if (w.pkg != null && !installed(w.pkg)) w.pkg = null;
                out.add(w);
                continue;
            }
            same.prices = w.prices;
            same.lowest = w.lowest;
            if (w.url != null) same.url = w.url;
        }
        for (int i = 0; i < sources.length(); i++) {
            JSONObject s = sources.getJSONObject(i);
            String type = s.optString("type"), name = s.optString("name"), url = s.optString("web_url");
            if (!type.equals("sub") && !type.equals("free") || !url.startsWith("https://")) continue;
            String low = name.toLowerCase(Locale.ROOT);
            if (low.contains("channel") || low.contains("(via")) continue;
            boolean pluto = low.startsWith("pluto");
            String[] sv = service(TitleLinks.serviceName(low), low.startsWith("apple") ? 350 : 0);
            if (!pluto && sv == null) continue;
            String store = pluto ? "Pluto TV" : SERVICE_NAME.get(sv[1]);
            String pkg = pluto ? "tv.pluto.android" : sv[2];
            String how = type.equals("sub") ? "Assinatura" : "Grátis";
            Offer match = null;
            for (Offer o : out) {
                if (o.how.startsWith(how) && (store.equals(o.store) || pkg.equals(o.pkg))) {
                    match = o;
                    break;
                }
            }
            if (match == null) {
                match = new Offer();
                match.store = store;
                match.pkg = installed(pkg) ? pkg : null;
                match.how = how;
                out.add(match);
            }
            match.url = url;
        }
    }

    /** Upper bound for reusing a subscription link. */
    private static final long PAGES_EVERY = 7 * 24 * 3600_000L;

    private final Object offersLock = new Object();

    private JSONArray offerSources(Pick p) throws IOException, org.json.JSONException {
        synchronized (offersLock) { return readOffers(p); }
    }

    private JSONArray readOffers(Pick p) throws IOException, org.json.JSONException {
        if (!offersOn() || p.id < 0) return new JSONArray();
        String key = "wmr:" + REGION + ":" + p.kind + p.id, saved = cache.getString(key, null);
        int bar = saved == null ? -1 : saved.indexOf('|');
        JSONArray old = null;
        long now = System.currentTimeMillis();
        if (bar > 0) try {
            long savedAt = Long.parseLong(saved.substring(0, bar));
            old = new JSONArray(saved.substring(bar + 1));
            boolean paid = p.rental;
            for (int i = 0; !paid && i < old.length(); i++) {
                String type = old.getJSONObject(i).optString("type");
                paid = type.equals("rent") || type.equals("buy");
            }
            if (ServicePolicy.fresh(now, savedAt, ServicePolicy.offerLifetime(paid, old.length() == 0))) return old;
            // On network failure keep recent links, never quote expired prices.
            if (!ServicePolicy.fresh(now, savedAt, PAGES_EVERY)) old = null;
            else for (int i = 0; i < old.length(); i++) old.getJSONObject(i).remove("price");
        } catch (NumberFormatException | org.json.JSONException ignored) {
            old = null;
            cache.edit().remove(key).apply();
        }
        if (now < linkRetryAt && linkRetryAt - now <= 24 * CatalogPolicy.HOUR) return old == null ? new JSONArray() : old;
        JSONArray sources;
        try {
            sources = new JSONArray(watchmode("/title/" + p.kind + "-" + p.id + "/sources/?regions=" + REGION));
        } catch (IOException e) {
            if (!"Watchmode returned HTTP 404".equals(e.getMessage())) {
                boolean quota = "Watchmode returned HTTP 429".equals(e.getMessage());
                linkRetryAt = now + (quota ? 6 * 3600_000L : 10 * 60_000L);   // the month's calls are over, or the network
                cache.edit().putLong("watchRetry", linkRetryAt).apply();
                AppLog.w("watchmode: " + serviceError(e));
                if (old != null) return old;
                return new JSONArray();
            }
            sources = new JSONArray();
        }
        cache.edit().putString(key, now + "|" + sources).apply();
        return sources;
    }

    private static List<Offer> parseOffers(JSONArray sources) throws org.json.JSONException {
        Map<String, Offer> offers = new LinkedHashMap<>();
        Map<String, Map<String, Double>> formats = new HashMap<>();
        for (int i = 0; i < sources.length(); i++) {
            JSONObject s = sources.getJSONObject(i);
            String type = s.optString("type");
            if (!type.equals("rent") && !type.equals("buy")) continue;
            String name = s.optString("name"), id = name.toLowerCase(Locale.ROOT).replace(" ", "");
            if (id.contains("(via") || id.contains("channel")) continue;   // a channel inside another app
            String shown = name, pkg = null;
            for (String[] st : OFFER_STORES) {
                if (id.startsWith(st[0])) {
                    shown = st[1];
                    pkg = st[2];
                    break;
                }
            }
            String k = shown + "|" + type;
            Offer o = offers.get(k);
            if (o == null) {
                o = new Offer();
                o.store = shown;
                o.pkg = pkg;
                o.buy = type.equals("buy");
                offers.put(k, o);
                formats.put(k, new HashMap<>());
            }
            String url = s.optString("web_url");
            if (o.url == null && url.startsWith("https://")) o.url = url;
            double price = s.isNull("price") ? Double.NaN : s.optDouble("price", Double.NaN);
            String format = s.optString("format").toUpperCase(Locale.ROOT);
            if (!format.isEmpty() && !formats.get(k).containsKey(format)) formats.get(k).put(format, price);
            if (!Double.isNaN(price)) o.lowest = Math.min(o.lowest, price);
        }
        java.text.NumberFormat money = java.text.NumberFormat.getCurrencyInstance(Ui.locale());
        try {
            money.setCurrency(java.util.Currency.getInstance(new Locale("", REGION)));
        } catch (IllegalArgumentException ignored) {
        }
        List<Offer> out = new ArrayList<>();
        for (Map.Entry<String, Offer> en : offers.entrySet()) {
            Offer o = en.getValue();
            Map<String, Double> f = formats.get(en.getKey());
            List<String> order = new ArrayList<>();
            for (String q : FORMATS) if (f.containsKey(q)) order.add(q);
            for (String q : f.keySet()) if (!order.contains(q)) order.add(q);
            java.util.Set<Double> distinct = new java.util.HashSet<>(f.values());
            List<String> parts = new ArrayList<>();
            if (distinct.size() <= 1) {
                Double price = distinct.isEmpty() ? Double.NaN : distinct.iterator().next();
                if (!order.isEmpty()) parts.add(String.join(", ", order));
                if (!price.isNaN()) parts.add(money.format(price));
            } else {
                for (String q : order) parts.add(f.get(q).isNaN() ? q : q + " " + money.format(f.get(q)));
            }
            o.prices = String.join(" · ", parts);
            out.add(o);
        }
        out.sort((a, b) -> a.buy != b.buy ? (a.buy ? 1 : -1) : Double.compare(a.lowest, b.lowest));
        return out;
    }

    private static String watchmode(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.watchmode.com/v1" + path + (path.contains("?") ? "&" : "?")
                + "apiKey=" + URLEncoder.encode(Config.WATCHMODE_KEY.trim(), "UTF-8")).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Watchmode returned HTTP " + code);
            return read(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    void focused(Pick p) {
        if (p.sport || p.id <= 0) return;
        if (p.detailed && !p.imdbId.isEmpty()) {
            updateRating(p);
            return;
        }
        // Fast page jumps and titles saved before the IMDb identifier was cached.
        if (p.detailed && p.tile != null) return;
        String token = "focus:" + key(p);
        if (!aheadKeys.add(token)) return;
        interactive.execute(() -> {
            try {
                synchronized (p) {
                    if (!p.detailed || (p.imdbId.isEmpty() && p.tile == null)) readDetails(p);
                }
                updateRating(p);
                if (detailsPending.compareAndSet(false, true)) main.postDelayed(detailsReady, 100);
            } catch (Exception e) {
                AppLog.w("focus: " + serviceError(e));
            } finally {
                aheadKeys.remove(token);
            }
        });
    }

    private void updateRating(Pick p) {
        ratings.refresh(p, () -> {
            if (detailsPending.compareAndSet(false, true)) main.postDelayed(detailsReady, 250);
        });
    }

    private JSONObject get(String path) throws IOException, org.json.JSONException {
        String key = key();
        if (key.isEmpty()) throw new IOException("no TMDB key");
        if (System.currentTimeMillis() < tmdbRetryAt) throw new IOException("TMDB returned HTTP 429");
        return request(path, key);
    }

    // Exceptions from networking libraries can contain the full URL including a key.
    private static String serviceError(Throwable e) {
        String message = e.getMessage();
        if (message != null && (REJECTED.equals(message) || NO_APPS.equals(message) || NO_KNOWN_APPS.equals(message)
                || message.matches("(TMDB|Watchmode) returned HTTP [0-9]{3}"))) return message;
        return e.getClass().getSimpleName();
    }

    private static final String REJECTED = "TMDB rejected the key";

    private static JSONObject request(String path, String key) throws IOException, org.json.JSONException {
        boolean bearer = key.startsWith("eyJ");   // read access token (v4) or API key (v3)
        String url = API + path + (bearer ? "" : (path.contains("?") ? "&" : "?") + "api_key=" + URLEncoder.encode(key, "UTF-8"));
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Accept", "application/json");
        if (bearer) c.setRequestProperty("Authorization", "Bearer " + key);
        try {
            int code = c.getResponseCode();
            if (code == 401) throw new IOException(REJECTED);
            if (code == 429) tmdbRetryAt = System.currentTimeMillis()
                    + Math.min(CatalogPolicy.HOUR, ServicePolicy.retryDelay(c.getHeaderField("Retry-After"), 60_000));
            if (code != 200) throw new IOException("TMDB returned HTTP " + code);
            return new JSONObject(read(c.getInputStream()));
        } finally {
            c.disconnect();
        }
    }

    // MARK: - Plex (your own library: config.properties "plex_url" and "plex_token")

    /** Only Plex's own https://….plex.direct address (it has a valid certificate): a typo never gets the account token. */
    private static boolean plexOn() {
        String url = Config.PLEX_URL.trim();
        if (Config.PLEX_TOKEN.trim().isEmpty() || !url.startsWith("https://")) return false;
        try {
            String host = new java.net.URI(url).getHost();
            return host != null && host.endsWith(".plex.direct");
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    /** The connection to the server, with the usual certificate checks: plex_url is Plex's own https://...plex.direct address. */
    private static HttpURLConnection plexOpen(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(Config.PLEX_URL.trim().replaceAll("/+$", "") + path).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(false);   // HttpURLConnection keeps custom headers across hosts: the token must not follow a redirect
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("X-Plex-Token", Config.PLEX_TOKEN.trim());
        return c;
    }

    private static JSONObject plexGet(String path) throws Exception {
        HttpURLConnection c = plexOpen(path);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Plex returned HTTP " + code);
            return new JSONObject(read(c.getInputStream())).getJSONObject("MediaContainer");
        } finally {
            c.disconnect();
        }
    }

    /** The newest movies ("movie") or shows ("tv") in the Plex libraries, up to 8. Negative id: apart from TMDB's. */
    private List<Pick> plexPicks(String kind) throws Exception {
        List<Pick> out = new ArrayList<>();
        String server = plexGet("/identity").getString("machineIdentifier");
        JSONArray sections = plexGet("/library/sections").getJSONArray("Directory");
        for (int i = 0; i < sections.length(); i++) {
            JSONObject sec = sections.getJSONObject(i);
            if (!sec.optString("type").equals(kind.equals("movie") ? "movie" : "show")) continue;
            JSONArray items = plexGet("/library/sections/" + sec.getString("key")
                    + "/all?sort=addedAt:desc&X-Plex-Container-Start=0&X-Plex-Container-Size=8").optJSONArray("Metadata");
            for (int j = 0; items != null && j < items.length(); j++) {
                JSONObject m = items.getJSONObject(j);
                if (m.optString("art").isEmpty()) continue;
                Pick p = new Pick();
                p.id = -m.getInt("ratingKey");
                p.kind = kind;
                p.title = m.optString("title");
                p.backdrop = m.getString("art");     // the path carries a version: a new image is a new file
                p.poster = m.optString("thumb");
                // Plex's own route to the title page (a movie's info, a show's seasons); the slug only decorates it.
                p.link = "plex://libraries/" + server + "/" + (kind.equals("movie") ? "movie" : "show") + "/"
                        + p.title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-") + "/" + m.getInt("ratingKey");
                p.app = "plex";
                p.pkg = "com.plexapp.android";
                List<String> parts = new ArrayList<>();
                if (kind.equals("tv")) parts.add(Ui.tr("Series"));
                JSONArray genres = m.optJSONArray("Genre");
                if (genres != null && genres.length() > 0) {
                    String name = genres.getJSONObject(0).optString("tag");
                    parts.add(genre(name));
                }
                String length = kind.equals("movie") ? runtime(m.optInt("duration") / 60000) : seasons(m.optInt("childCount"));
                if (length != null) parts.add(length);
                parts.add("Plex");
                p.meta = String.join(" · ", parts);
                p.detailed = true;
                out.add(p);
            }
        }
        return out.size() > 8 ? out.subList(0, 8) : out;
    }

    // MARK: - Images (TMDB originals on disk, up to 24 so the whole list fits; this hour's kept ready in memory)

    private final ImageTransfers transfers = new ImageTransfers();

    private void renderGame(Pick p) throws IOException {
        File wide = imageFile(p);
        transfers.fetch(wide, () -> {
            sports.render(p, wide, posterFile(p));
            prune(wide.getParentFile());
        });
    }

    private void download(Pick p) throws IOException {
        if (p.sport) {   // personal: drawn here, not downloaded
            renderGame(p);
            return;
        }
        // In Cinema the thumbnail has its own worker. Never wait for it to show the large image.
        if (cinemaTiles) poster(p);
        else try {
            fetchPoster(p);
        } catch (IOException e) {
            AppLog.w("poster: " + serviceError(e));
        }
        String name = backdropName(p);
        File f = imageFile(name);
        if (!f.exists()) transfers.fetch(f, () -> {
            if (!f.exists()) fetchFile(f, p.id < 0
                    ? plexOpen("/photo/:/transcode?width=1920&height=1080&minSize=1&url=" + URLEncoder.encode(name, "UTF-8"))
                    : (HttpURLConnection) new URL(IMAGES + name).openConnection());
        });
    }

    /**
     * Personal: the poster file, if it's not on disk (a game's is drawn here). A card read back from disk skips
     * download(), so a poster pruned meanwhile came back only through here: without it a game's narrow card showed the
     * wide picture cut at the middle, the clubs' logos half off its edges.
     */
    private void fetchPoster(Pick p) throws IOException {
        String name = posterName(p);
        if (name == null || name.isEmpty()) return;
        File poster = posterFile(name);
        if (poster.exists()) return;
        if (p.sport) {
            renderGame(p);
            return;
        }
        transfers.fetch(poster, () -> {
            if (!poster.exists()) fetchFile(poster, p.id < 0
                    ? plexOpen("/photo/:/transcode?width=500&height=750&minSize=1&url=" + URLEncoder.encode(name, "UTF-8"))
                    : (HttpURLConnection) new URL(POSTERS + (name.startsWith("@/") ? name.substring(1) : name)).openConnection());
        });
    }

    private File posterFile(Pick p) {
        return p.poster == null || p.poster.isEmpty() ? null : posterFile(p.poster);
    }

    private File posterFile(String name) {
        return new File(new File(context.getCacheDir(), "recs"), "p" + name.replace("/", ""));
    }

    private void fetchFile(File f, HttpURLConnection c) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        // Personal: one part file per thread, as a prefetch and a card being built may fetch the same image.
        File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
            byte[] buffer = new byte[16384];
            int n;
            int size = 0;
            while ((n = in.read(buffer)) > 0) {
                size += n;
                if (size > 16 * 1024 * 1024) throw new IOException("Oversized image");
                out.write(buffer, 0, n);
            }
            if (size == 0) throw new IOException("Empty image");
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            throw e;
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(f)) {
            part.delete();
            throw new IOException("couldn't save the image");
        }
        prune(f.getParentFile());
    }

    /** Reads the photo (≥ the UI's width) and builds the backdrop (Backdrop: cards plus frosted and glass versions). */
    private void loadImage(Pick p) {
        synchronized (images) {
            if (images.containsKey(backdropName(p))) return;
        }
        final String key = backdropName(p);   // personal: the details may swap it while this one is being built
        File f = imageFile(key);
        try {
            if (cinemaTiles && p.sport) {
                long start = android.os.SystemClock.elapsedRealtime();
                Backdrop game = Backdrop.gameStrip(sports.gameStrip(p, Backdrop.WIDE_W, Backdrop.WIDE_H));
                if (cinemaTiles) put(key, game, true);
                AppLog.w("sports art ms=" + (android.os.SystemClock.elapsedRealtime() - start));
                return;
            }
            download(p);
            if (!key.equals(backdropName(p))) return;
            long t0 = android.os.SystemClock.uptimeMillis();
            touch(f);
            synchronized (images) { posterAsked.remove(posterName(p)); }
            poster(p);   // personal: on disk by now; shows before the backdrop is built
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), bounds);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 1;
            while (bounds.outWidth / (opts.inSampleSize * 2) >= Backdrop.W) opts.inSampleSize *= 2;
            Bitmap b = BitmapFactory.decodeFile(f.getPath(), opts);
            if (b == null) {
                f.delete();   // refetch only corrupt input, not a good file after a memory error
                throw new IOException("unreadable image");
            }
            boolean forLight = light;
            boolean centerGame = cinemaTiles && p.sport;
            File saved = forLight ? sceneFile(key, centerGame) : null;
            Backdrop backdrop = Backdrop.make(b, forLight, false, saved, centerGame);
            if (saved != null) prune(saved.getParentFile());
            if (forLight != light || centerGame != (cinemaTiles && p.sport)) return;
            put(key, backdrop, forLight);
            AppLog.w("backdrop \u201c" + p.title + "\u201d: " + bounds.outWidth + "×" + bounds.outHeight + " built in "
                    + (android.os.SystemClock.uptimeMillis() - t0) + " ms");
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            AppLog.w("recommendation image: " + serviceError(e));
        }
    }

    /**
     * Personal: the title's trailer on YouTube (TMDB's videos: dubbed or subtitled in Portuguese first, then English),
     * asked once per title; `done` runs on the main thread with the video id, or null.
     */
    void trailer(Pick p, java.util.function.Consumer<String> done) {
        if (p.trailerKey != null) {
            done.accept(p.trailerKey.isEmpty() ? null : p.trailerKey);
            return;
        }
        if (p.id <= 0 || p.kind == null || p.sport) {
            done.accept(null);
            return;
        }
        interactive.execute(() -> {
            String key = null;
            try {
                key = bestTrailer(p, "pt-BR");
                if (key == null) key = bestTrailer(p, "en-US");
            } catch (Exception e) {
                AppLog.w("trailer: " + serviceError(e));
            }
            p.trailerKey = key == null ? "" : key;
            String found = key;
            main.post(() -> done.accept(found));
        });
    }

    private String bestTrailer(Pick p, String language) throws Exception {
        JSONArray videos = cached("/" + p.kind + "/" + p.id + "/videos?language=" + language, 24 * CatalogPolicy.HOUR).optJSONArray("results");
        String best = null;
        int bestScore = -1;
        for (int i = 0; videos != null && i < videos.length(); i++) {
            JSONObject v = videos.getJSONObject(i);
            if (!"YouTube".equals(v.optString("site")) || v.optString("key").isEmpty()) continue;
            String type = v.optString("type");
            int score = "Trailer".equals(type) ? 4 : "Teaser".equals(type) ? 2 : 0;
            if (v.optBoolean("official")) score += 1;
            if (score > bestScore) {
                bestScore = score;
                best = v.optString("key");
            }
        }
        return bestScore >= 2 ? best : null;
    }

    /** On-demand synopsis fetch for cached titles that predate overview storage. */
    void fetchOverview(Pick p, Runnable onDone) {
        if (p == null || p.id <= 0 || p.kind == null) return;
        interactive.execute(() -> {
            try {
                JSONObject o = cached("/" + p.kind + "/" + p.id + "?language=" + lang(), 24 * CatalogPolicy.HOUR);
                String ov = o.optString("overview", "").trim();
                if (!ov.isEmpty() && !"null".equals(ov)) p.overview = ov;
                String rd = o.optString(p.kind.equals("movie") ? "release_date" : "first_air_date", "");
                if (rd.length() >= 4) p.year = rd.substring(0, 4);
                save();
            } catch (Exception ignored) {
            }
            if (onDone != null) main.post(onDone);
        });
    }

    /**
     * Personal: cards kept built: bounded to 18 so RAM stays lean on 2 GB TVs while keeping the current tab + others ready.
     */
    private int keep() {
        // One lead per category, one app banner and up to two adjacent scenes.
        if (cinemaTiles) return 8;
        int most = 1;
        for (int n : pages.values()) most = Math.max(most, n);
        return Math.min(18, Prefs.cards() * (most + 1) + 6);
    }

    /** Personal: posters kept (0.6 MB each): every tab's first cards and the ones around the focus. */
    private static final int KEEP_POSTERS = 40;
    /** Personal: a poster that isn't on disk yet is looked for again after this long (its download comes with the card's). */
    private static final long POSTER_AGAIN = 12_000;

    /** The poster at the narrow card's size from disk, or null (not downloaded yet or unreadable). */
    private Poster loadPoster(String name) {
        File f = posterFile(name);
        boolean landscape = name.startsWith("@/");
        int width = Backdrop.TALL_W, height = landscape ? Math.round(width * Gallery.HEIGHT / Gallery.WIDTH) : Backdrop.TALL_H;
        File saved = savedFile(f.getName());
        if (saved.exists()) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.HARDWARE;
            Bitmap b = BitmapFactory.decodeFile(saved.getPath(), opts);
            if (b != null && b.getWidth() == width && b.getHeight() == height) {
                touch(saved);
                touch(f);
                return new Poster(b);
            }
            //noinspection ResultOfMethodCallIgnored
            saved.delete();
        }
        if (!f.exists()) return null;
        Bitmap full = BitmapFactory.decodeFile(f.getPath());
        if (full == null) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
        touch(f);
        // A poster is 2:3 and the narrow card a little wider: the strip comes off the bottom (the credits' end), not
        // half off the top, where the title often is.
        Bitmap card = Backdrop.cut(full, width, height, landscape ? .5f : 0);
        full.recycle();   // the decoded 500 × 750 poster is 1.5 MB
        savePoster(card, saved);
        return new Poster(Backdrop.gpu(card));
    }

    private static void savePoster(Bitmap card, File f) {
        File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        boolean ok = false;
        try (FileOutputStream out = new FileOutputStream(part)) {
            ok = card.compress(Bitmap.CompressFormat.JPEG, 94, out);
        } catch (IOException e) {
            AppLog.w("saving a poster: " + e.getMessage());
        }
        if (!ok || !part.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
    }

    /** The narrow card's poster (or null: looks for it on disk in the background and notifies when it's there). */
    Poster poster(Pick p) {
        if (p == null || !light) return null;
        final String key = posterName(p);
        if (key == null || key.isEmpty()) return null;
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (images) {
            Poster ready = posters.get(key);
            if (ready != null) return ready;
            Long asked = posterAsked.get(key);
            if ((asked != null && now - asked < POSTER_AGAIN) || !loadingPosters.add(key)) return null;
        }
        if (p.sport && cinemaTiles) ahead.execute(() -> readPoster(p, key, true));
        else quick.execute(() -> readPoster(p, key, false));
        return null;
    }

    private void readPoster(Pick p, String key, boolean fetch) {
        boolean delegated = false;
        Poster poster = null;
        try {
            if (p.sport && key.startsWith("strip-")) {
                if (!key.equals(posterName(p))) return;
                int width = Backdrop.TALL_W;
                poster = new Poster(Backdrop.gpu(sports.gameStrip(p, width, width * Backdrop.WIDE_H / Backdrop.WIDE_W)));
                return;
            }
            if (fetch) {
                if (!key.equals(posterName(p))) return;
                fetchPoster(p);
            }
            poster = loadPoster(key);
            if (poster == null && !fetch && key.equals(posterName(p))) {
                // A slow network must not occupy either of the two disk readers.
                ahead.execute(() -> readPoster(p, key, true));
                delegated = true;
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            AppLog.w("poster: " + serviceError(e));
        } finally {
            if (!delegated) {
                synchronized (images) {
                    loadingPosters.remove(key);
                    if (poster != null) {
                        posterAsked.remove(key);
                        posters.put(key, poster);
                        while (posters.size() > (cinemaTiles && !Ui.LEGACY ? 60 : KEEP_POSTERS)) posters.remove(posters.keySet().iterator().next());
                    } else {
                        posterAsked.put(key, android.os.SystemClock.uptimeMillis());
                        if (posterAsked.size() > KEEP_POSTERS) posterAsked.remove(posterAsked.keySet().iterator().next());
                    }
                }
                if (poster != null) notifyImages();
            }
        }
    }

    void trim() {
        // Explore's picks stay: the home screen opens on that tab, so its cards are never gray when you come back.
        java.util.Set<String> keep = new java.util.HashSet<>();
        java.util.Set<String> keepPosters = new java.util.HashSet<>();
        for (Pick p : now("movie")) {   // personal: Movies is the first tab
            if (p.backdrop != null) keep.add(backdropName(p));
            if (posterName(p) != null) keepPosters.add(posterName(p));
        }
        synchronized (images) {
            images.keySet().retainAll(keep);
            posters.keySet().retainAll(keepPosters);
            posterAsked.clear();
        }
    }

    private static final int KEEP_FILES = 400;

    private static final Map<File, Integer> pruneCounts = new HashMap<>();
    private static synchronized void prune(File dir) {
        int turn = pruneCounts.getOrDefault(dir, 0);
        pruneCounts.put(dir, (turn + 1) % 8);
        if (turn != 0) return;
        // A download cut off when the system stopped the app leaves its .part behind.
        long stale = System.currentTimeMillis() - 10 * 60_000L;
        File[] parts = dir.listFiles((d, name) -> name.endsWith(".part"));
        for (int i = 0; parts != null && i < parts.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            if (parts[i].lastModified() < stale) parts[i].delete();
        }
        // Separate budgets keep a long search from evicting the home screen.
        File[] files = dir.listFiles((d, name) -> !name.endsWith(".part"));
        if (files == null) return;
        long bytes = 0;
        for (File f : files) bytes += f.length();
        boolean search = "search-art".equals(dir.getName());
        long maxBytes = (search ? 48L : 112L) * 1024 * 1024;
        if (files.length <= KEEP_FILES && bytes <= maxBytes) return;
        Map<File, Long> dates = new HashMap<>();
        for (File f : files) dates.put(f, f.lastModified());
        Arrays.sort(files, (a, b) -> Long.compare(dates.get(a), dates.get(b)));
        for (int i = 0; i < files.length && (i < files.length - KEEP_FILES || bytes > maxBytes); i++) {
            long size = files[i].length();
            if (files[i].delete()) bytes -= size;
        }
    }

    // MARK: - List cache

    private static JSONObject encode(Pick p) throws org.json.JSONException {
        return new JSONObject().put("id", p.id).put("kind", p.kind).put("title", p.title).put("backdrop", p.backdrop)
                        .put("poster", p.poster == null ? "" : p.poster).put("link", p.link == null ? "" : p.link)
                        .put("meta", p.meta).put("rating", p.rating == null ? "" : p.rating).put("app", p.app == null ? "" : p.app).put("pkg", p.pkg == null ? "" : p.pkg)
                        .put("imdbId", p.imdbId).put("tile", p.tile)
                        .put("overview", p.overview == null ? "" : p.overview).put("year", p.year == null ? "" : p.year)
                        .put("detailed", p.detailed).put("rental", p.rental);
    }

    private int savedIndex(Pick p) {
        // A rental and a streaming copy of the same movie occupy one slot.
        for (int i = 0; i < savedPicks.size(); i++) {
            Pick item = savedPicks.get(i);
            if (item.id == p.id && item.kind.equals(p.kind)) return i;
        }
        return -1;
    }

    boolean saved(Pick p) { return p != null && savedIndex(p) >= 0; }

    String savedAction(Pick p) {
        return saved(p) ? Ui.tr("Remove from My List") : Ui.tr("Add to My List");
    }

    String toggleSaved(Pick p) {
        boolean pt = "pt".equals(Ui.language);
        if (p.sport || p.id == 0 || p.kind == null) return Ui.tr("Try again");
        int index = savedIndex(p);
        List<Pick> next = new ArrayList<>(savedPicks);
        if (index >= 0) next.remove(index);
        else if (next.size() >= MAX_SHOWN) return pt ? "Minha Lista está cheia. Remova um título." : "My List is full. Remove a title.";
        else next.add(0, p);
        try {
            JSONArray a = new JSONArray();
            for (Pick item : next) a.put(encode(item));
            savedStore.edit().putString("titles", a.toString()).apply();
            savedPicks = next;
        } catch (org.json.JSONException ex) {
            return Ui.tr("Try again");
        }
        return index < 0 ? (pt ? "Adicionado à Minha Lista" : "Added to My List")
                         : (pt ? "Removido da Minha Lista" : "Removed from My List");
    }

    private void save() {
        try {
            JSONArray a = new JSONArray();
            List<Pick> all = new ArrayList<>(picks);
            all.addAll(rentals);
            for (Pick p : all) {
                a.put(encode(p));
            }
            SharedPreferences.Editor e = cache.edit().putString("picks", a.toString()).putInt("period", period).putLong("listAt", listAt)
                    .putInt("catalogFormat", CATALOG_FORMAT).putString("language", listLanguage)
                    .putLong("keyStamp", keyStamp).putInt("version", CACHE_VERSION);
            // Watchmode links of titles no longer in the list go (the refused-key mark stays).
            Set<String> keep = new HashSet<>();
            for (Pick p : picks) keep.add(linkKey(p));
            for (String k : cache.getAll().keySet()) if ((k.startsWith("wm:") || k.startsWith("wm2:")) && !k.equals("wm:refused") && !keep.contains(k)) e.remove(k);
            // IMDb ratings older than twice their life go; what Watchmode said stays four weeks, for when its calls run out.
            for (Map.Entry<String, ?> en : cache.getAll().entrySet()) {
                boolean imdb = en.getKey().startsWith("imdb:");
                if (!imdb && !en.getKey().startsWith("wmr:")) continue;
                String v = String.valueOf(en.getValue());
                try {
                    if (System.currentTimeMillis() - Long.parseLong(v.substring(0, v.indexOf('|'))) > (imdb ? 7 * CatalogPolicy.HOUR * 24 : 4 * PAGES_EVERY)) e.remove(en.getKey());
                } catch (RuntimeException bad) {
                    e.remove(en.getKey());
                }
            }
            e.apply();
        } catch (Exception ignored) {
        }
    }

    private static List<Pick> parse(JSONArray a) {
        List<Pick> out = new ArrayList<>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            Pick p = new Pick();
            p.id = o.optInt("id");
            p.kind = o.optString("kind");
            p.title = o.optString("title");
            p.backdrop = o.optString("backdrop").isEmpty() ? null : o.optString("backdrop");
            p.poster = o.optString("poster").isEmpty() ? null : o.optString("poster");
            p.link = o.optString("link").isEmpty() ? null : o.optString("link");
            p.meta = o.optString("meta");
            p.imdbId = CatalogPolicy.id(o.optString("imdbId"), null);
            String tile = o.optString("tile");
            if (tile.startsWith("@/")) p.setCinemaArt(tile.substring(1));
            p.rating = o.optString("rating").isEmpty() ? null : o.optString("rating");
            p.overview = o.optString("overview").isEmpty() ? null : o.optString("overview");
            p.year = o.optString("year").isEmpty() ? null : o.optString("year");
            p.app = o.optString("app").isEmpty() ? null : o.optString("app");
            p.pkg = o.optString("pkg").isEmpty() ? null : o.optString("pkg");
            p.detailed = o.optBoolean("detailed");
            p.rental = o.optBoolean("rental");
            out.add(p);
        }
        return out;
    }

    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) {
            if (out.size() + n > 8 * 1024 * 1024) throw new IOException("Oversized metadata response");
            out.write(buffer, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8.name());
    }
}

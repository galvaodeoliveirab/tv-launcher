package io.freemytv;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.media.tv.TvInputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The home screen, styled after the Apple TV app with the macOS 27 glass:
 *  - at the top left, the "For You" title and the tabs (Explore, Movies, Shows); at the top right, the clock and, on
 *    the tab row below it, icon-only glass buttons (Live TV, HDMI Inputs, Settings), with the focused one's name at
 *    their left;
 *  - three cards with the titles recommended for right now in the selected tab (Recs, from TMDB); the background is
 *    the focused card's photo, heavily blurred and almost white (Backdrop); without picks, one of your own photos
 *    (Photos) the same way, or else a light gradient;
 *  - at the bottom, the glass shelf with the apps (icons in each brand's color, like the tvOS Dock; the focused one
 *    grows);
 *  - ↓ on the shelf: everything moves up and the bottom drawer appears (inputs, shortcuts, weather for the next hours or days
 *    and quotes with the 24 h change); the background lightens (darkens at night). ↑ or Back closes it;
 *  - from sunset to sunrise, a night look: dark background, smoked glass and white text.
 * Measurements are in a 1920×1080 space (k = width / 1920). The screen is split into layers so the TV's weak GPU only
 * redraws what changed.
 */
final class HomeView extends ViewGroup implements Choreographer.FrameCallback, HomeData.Listener, Recs.Listener,
        Devices.Listener, Casa.Listener {
    // tvOS grid (Human Interface Guidelines): content inside the safe area, 80 px from the sides and 60 from top and
    // bottom; 40 px between items; 7 columns of 217 px (the apps). The shelf glass extends 36 px past the tiles (the
    // same padding on all four sides) and the tile corners are concentric with it (glass radius = radius + padding).
    private static final float MARGIN = 80, CONTENT_R = 1840;
    // Hero, anchored at the bottom (a two-line title grows upward).
    private static final float HERO_TITLE_W = 900;
    // Shelf: tiles with corners concentric with the glass (glass radius = tile radius + padding).
    // Shelf like the tvOS 27 Dock: icons in each brand's color, 48 apart, and the glass bar hugging them with 40 of
    // padding (the focused icon grows 20% without touching its edge). The icons are 16:9, the shape of the apps' TV
    // banners, so those are never stretched: up to 224 × 126, 178 × 100 with eight apps, 133 × 75 with ten
    // (HomeApps.shelfVisible; past that the shelf scrolls).
    private static final float SHELF_PAD = 40, TILE_GAP = 40;   // personal: the cards' gap (L_CARD_GAP), one rhythm
    private static final float TILE_RADIUS = 22;
    // Tile focus (Apple TV style): it grows from the center and its shadow drops (it "rises" toward the viewer).
    private static final float FOCUS_GROW = 0.2f;
    // Corner capsule.
    // Corner capsule: the height and top offset of the tvOS tab bar (68 and 46).
    private static final float CAPSULE_TOP = 46, CAPSULE_H = 68, BUTTON = 56;
    // Bottom drawer (measured with it open; everything moves up by SHIFT).
    private static final float SHIFT = 560, ROW_TITLE = 518, ROW_TOP = 540, ROW_H = 126, CARDS_TOP = 708, CARDS_H = 300;
    // "All Apps" sheet.
    private static final int COLUMNS = 5, VISIBLE_ROWS = 3;
    private static final float GRID_W = 300, GRID_H = 169, GRID_GAP = 40, GRID_ROW = 239, GRID_TOP = 196, GRID_RADIUS = 22;
    private static final int SMOKE = 0xFF111113, INK = 0xFF1C1C1E, WHITE = 0xFFF5F5F7;
    private static final int UP_COLOR = 0xFF30D158, DOWN_COLOR = 0xFFFF453A;
    private static final long TOAST_MS = 6000, FADE_MS = 800;
    /** Blur radii of the shadow and shadowDeep paints (Shadows needs them to draw the same blur on older TVs). */
    private static final float SHADOW_BLUR = 26, DEEP_BLUR = 30;
    private static final int SKY = 0, HERO = 1, STATUS = 2, PLATTER = 3, TILES = 4, DRAWER = 5, SHEET = 6, TOAST = 7, MENU = 8;
    private static final int Z_STATUS = 0, Z_HERO = 1, Z_SHELF = 2, Z_DRAWER = 3;
    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor();
    // Light design (the L_ constants): title, tab bar, three recommendation cards and the shelf.
    // The tab bar is a 68 px capsule; the cards sit on the 5-column grid (the wide one spans 3).
    private static final float L_TITLE_BASE = 130, L_TABBAR_TOP = 158, L_TABBAR_H = 68, L_CARDS_TOP = 262, L_CARD_H = 442;
    private static final float WATCH_GAP = 40;
    private static final float L_TALL_W = 320, L_CARD_GAP = 40, L_BUTTON = 52, L_BUTTON_GAP = 16;
    // Personal: the buttons on the tab row, as wide together as the clock above them.
    private static final float L_BUTTON_CY = L_TABBAR_TOP + L_TABBAR_H / 2;
    private static final float L_PLATTER_TOP = 814, L_TILE_H = 126;
    private static final float L_DATE_BASE = 330, L_CLOCK_BASE = 540, L_WEATHER_BASE = 626, L_QUOTES_BASE = 694;
    /** Personal: the top right clock, always on Porto Alegre's time, whatever zone the TV is set to. */
    private static final SimpleDateFormat TOP_CLOCK = new SimpleDateFormat("HH:mm", Locale.ROOT);
    static { TOP_CLOCK.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo")); }
    private static final int L_INK = 0xFF1D1D1F, L_DIM = 0xFF6E6E73, L_FAINT = 0xFF8E8E93;
    private static String[] tabs;
    private static int tabsGeneration = -1;
    private static final String[] TAB_KIND = {null, "movie", "tv", Recs.RENT, Sports.KIND, Recs.SAVED};
    /** Personal: Movies, Shows, Rentals, Sports and My List: the top row's first TABS places; the corner buttons follow. */
    private static final int TABS = TAB_KIND.length;
    private static final int Z_TOP = 4, Z_CARDS = 5, Z_WATCH = 6;

    private final Activity activity;
    private final Scene scene = new Scene();
    private final HomeData data;
    private final Recs recs;
    private final NowPlaying.Watch playing;
    private final Click click;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** The background follows the focused pick once it has been there this long (see bgFollow). */
    private static final long BG_FOLLOW_MS = 500;
    private final SharedPreferences ui;
    private final TvInputManager tvInputs;
    private final Spoken spoken = new Spoken(this, new Spoken.Source() {
        @Override public void items(List<Integer> out) { a11yItems(out); }
        @Override public String text(int id) { return a11yText(id); }
        @Override public boolean bounds(int id, Rect out) { return a11yBounds(id, out); }
        @Override public int focused() { return a11yFocused(); }
        @Override public void focus(int id) { a11yFocus(id); }
        @Override public void click(int id) { activate(); }
        @Override public boolean clickable(int id) { return (id - 1) / 1000 != WIDGETS; }
        @Override public boolean holdable(int id) { return a11yHolds(id); }
        @Override public void hold(int id) { if (sheetOpen) a11yHold(); else if (canReorder()) startReorder(); else showMenu(); }
    });
    private final RectF a11yRect = new RectF();
    private final Layer sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, toastLayer, menuLayer;
    private int zone = Z_SHELF;

    // Night look (like Apple's "Automatic" appearance): darker from sunset to sunrise, with a 2 s transition.
    private static final long NIGHT_MS = 2000;
    private boolean nightTarget;
    private float night, nightFrom;     // 0 = day, 1 = night
    private long nightAt;
    private final int[] glassNight = new int[Backdrop.GW * Backdrop.GH], frostNight = new int[Backdrop.FW * Backdrop.FH];
    private final int[] neutralGlassPx = new int[Backdrop.GW * Backdrop.GH], neutralFrostPx = new int[Backdrop.FW * Backdrop.FH];
    private boolean nightPair;          // the glass holds both photos (day and night), blended by `night`
    private Shader nightGradient;

    private final boolean useCinema = Prefs.cinema();
    private Cinema cinema;
    private final Spring browse = new Spring(.32f, .94f, 0);
    private static final int FOLLOW_MS = 86;
    private boolean trailerFocus, trailerLoading;
    private int trailerRequest;
    private String previewTitle;
    private boolean rowHint;
    private void hideRowHint() {
        if (!rowHint) return;
        rowHint = false;
        handler.removeCallbacks(endRowHint);
        heroDirty = true;
        wake();
    }
    private final Runnable endRowHint = this::hideRowHint;

    private void focusTrailer(boolean focus) {
        if (!focus) {
            trailerRequest++;
            trailerLoading = false;
        }
        trailerFocus = focus;
        heroDirty = true;
        wake();
        if (focus && readerOn()) announceForAccessibility("Ver trailer");
    }

    private void previewTrailer(Recs.Pick pick) {
        if (trailerLoading) return;
        focusTrailer(true);
        trailerLoading = true;
        int request = ++trailerRequest;
        recs.trailer(pick, key -> {
            if (request != trailerRequest || !running || !trailerFocus) return;
            trailerLoading = false;
            heroDirty = true;
            wake();
            if (zone != Z_CARDS || menuOpen || cardIndex >= cards.size()
                    || !Recs.key(pick).equals(Recs.key(cards.get(cardIndex)))) return;
            if (key == null || !key.matches("[A-Za-z0-9_-]{6,20}")) {
                showToast("Trailer indisponível para este título.");
                return;
            }
            try {
                TrailerActivity.preview(activity, key);
                previewTitle = Recs.key(pick);
            } catch (ActivityNotFoundException | SecurityException e) {
                showToast("Não foi possível iniciar o trailer.");
            }
        });
    }

    private boolean cinematic() { return cinema != null && picksMode(); }

    private float rowOffset() {
        return cinematic() ? CardRail.firstVisible(cardIndex, cards.size(), Gallery.VISIBLE) : Math.max(0, cardIndex - 2);
    }

    private void bindCinema() {
        if (cinematic()) cinema.bind(recs, cards, cardIndex, tabs()[tab], Recs.SAVED.equals(TAB_KIND[tab]), extraCards);
    }

    private final CardRail rail = new CardRail(TABS);
    private int tab, topIndex, cardIndex;
    private boolean homeTab() { return cinematic() && tab == 0; }
    private int firstTab() { return cinematic() ? 0 : 1; }
    private final Spring expanded = new Spring(.36f, .94f, 0);
    private final Spring appScroll = new Spring(.29f, .96f, 0);
    private boolean gridOpen;
    private QuickPanel quickPanel;
    private int widgetIndex;    // with TalkBack on, the drawer's weather (0) or quotes (1) card can take the focus
    private List<Recs.Pick> cards = new ArrayList<>();
    // Tabs followed by the round buttons at the top right (up to HomeApps.MAX_TOP).
    private final Spring[] topFocus = new Spring[TABS + HomeApps.MAX_TOP];
    private final RectF[] topRects = new RectF[TABS + HomeApps.MAX_TOP];
    private final Spring[] cardFocus = new Spring[Recs.MAX_SHOWN];
    /** How open (wide) each card is: 1 for the one at cardIndex, 0 for the others; the widths always add up to the same. */
    private final Spring[] cardOpen = new Spring[Recs.MAX_SHOWN];
    /** Personal: how much of the wide image shows over the poster (it fades in even when it comes late). */
    private final float[] cardBack = new float[Recs.MAX_SHOWN];
    private static final float BACK_FADE = 0.18f;   // seconds
    /** Personal: the focused card opens once its wide image is in memory, or after this long without it. */
    private static final long OPEN_WAIT = 400;
    private Recs.Pick openFor;      // the card waiting or open, and since when it has the focus
    private long openSince;
    private float frameDt = 1 / 60f;
    /** Picks per tab (Prefs.cards()), read when the cards update, not on every frame. */
    private int cardSlots = 3;
    /** The row scrolls in whole cards: the focused one stays among the first three. */
    private final Spring cardScroll = new Spring(.245f, .91f, 0);
    // Settings > Top of the screen: the picks (above), what you were watching in your apps (a row of 16:9 cards that
    // scrolls, Z_WATCH) or nothing. Its texts are measured once per list and its pictures decoded once (WatchArt), so
    // drawing the row costs no more than the picks.
    private String topMode = Prefs.TOP_PICKS;
    private List<WatchNext.Item> watching = new ArrayList<>();
    private final Spring[] watchFocus = new Spring[WatchNext.MAX];
    private final Spring watchScroll = new Spring(0.32f, 1f, 0);
    private int watchIndex;
    private boolean watchAllowed = true;
    private boolean watchLoaded;   // read at least once: before that, no "nothing half-watched"
    private String[] watchTitles, watchMetas;
    private float watchTextsK;
    private int watchTextsGen = -1;
    private LinearGradient watchSheen, watchRim;   // focus sheen and rim, made once per card size (not per frame)
    private float watchShaderW;
    private WatchArt watchArt;
    // Holding OK on a card: a small menu (hide it, open the app, cancel) on its own layer, drawn only while it shows.
    private static final float MENU_W = 720, MENU_PAD = 44, MENU_INSET = 16, MENU_ROW = 76, MENU_STEP = 80, MENU_R = 36;
    private final Spring menu = new Spring(0.26f, 0.86f, 0), menuPick = new Spring(0.22f, 0.9f, 0);
    private String[] menuOptions = new String[3];
    // Personal: the Rentals menu (OK on a Rentals card): one row per store and rent or buy, its prices on the right.
    private static final float RENT_MENU_W = 980;
    private float menuWidth = MENU_W;
    private String[] menuRight;
    private boolean rentMenu, sportMenu;
    private Recs.Pick loadingOffers;
    private int offerRequest;
    private Recs.Pick sportPick;
    private Set<String> calendarGames;   // personal: games in the Apple Calendar (their bell is filled), read once
    private final Path bell = bellPath(), bellClapper = clapperPath();
    private Recs.Pick rentPick;
    private List<Recs.Offer> rentOffers;
    private final RectF menuPanel = new RectF();
    private final Set<String> hiddenNow = new HashSet<>();   // hidden this session (a reload already under way may not know)
    private boolean menuOpen, pickMenu;
    private boolean fetchingSynopsis;
    private int menuIndex;
    private WatchNext.Item menuItem;
    private Recs.Pick menuPickItem;
    private String menuTitle = "", menuSub = "";
    private final List<String> menuBody = new ArrayList<>();
    private float menuOptionsTop;
    private Paint menuTitlePaint, menuSubPaint, menuOptionPaint;
    private final RectF[] cardRects = new RectF[Recs.MAX_SHOWN];
    private final List<HomeApps.Item> lightButtons = new ArrayList<>();
    private Paint lTitle, lTab, lTabOn, lCardTitle, lCardMeta, lBadge, lTopMeta, lQuote, lTip, lDate, lClock, lWeather, lClockQuote, lTopClock;
    private Shader lightGradient;
    // Continue Watching: the background takes the focused card's colour (worked out once per picture, WatchArt), easing
    // from one to the next. Drawn as a plain fill under a fixed shade, so a colour change creates nothing per frame.
    // Until the first picture's colour is in (a cold start reads the list and the pictures), the tint is a cool grey,
    // so the background and the glass already look as they will and only ease to the card's colour.
    private static final int TINT_WAIT = 0xFF8C93A0;
    private Shader tintShade;
    private int tintFrom = TINT_WAIT, tintTo = TINT_WAIT;
    private boolean tinted;   // a card's colour is in (else TINT_WAIT)
    private final Spring tintMix = new Spring(0.7f, 1f, 1);
    // The glass (shelf, drawer) reads that same colour: two flat images blended while it eases (Android 13+, where the
    // glass reads images), so nothing is made per frame. On older TVs the glass is a flat fill of glassLight().
    private int[] tintGlassPx;
    private boolean glassEasing;

    // Shelf
    private List<HomeApps.Item> shelf = new ArrayList<>();
    private Spring[] tileFocus = new Spring[0];
    private RectF[] tileRects = new RectF[0];
    private final Map<String, Bitmap> crispLogos = new HashMap<>();   // logos already sized for the focused tile
    /** Each app's tile like its Apple TV icon: brand colors (top, bottom) and logo (0 = as is, 1 = white, 2 = dark). */
    private static final Map<String, int[]> TILE_STYLE = new HashMap<>();
    static {
        TILE_STYLE.put("netflix", new int[] {0xFF0A0A0A, 0xFF000000, 0});
        TILE_STYLE.put("youtube", new int[] {0xFF1C1C1E, 0xFF09090A, 0});
        TILE_STYLE.put("globoplay", new int[] {0xFFFF8A1F, 0xFFFF2D5A, 1});
        TILE_STYLE.put("prime", new int[] {0xFF2AA8FF, 0xFF0A68D4, 1});
        TILE_STYLE.put("disney", new int[] {0xFF173584, 0xFF08143F, 0});
        TILE_STYLE.put("max", new int[] {0xFF5C30E8, 0xFF221684, 0});
        TILE_STYLE.put("appletv", new int[] {0xFF1C1C1E, 0xFF000000, 0});
    }
    private final android.graphics.PorterDuffColorFilter whiteLogo =
            new android.graphics.PorterDuffColorFilter(0xFFFFFFFF, android.graphics.PorterDuff.Mode.SRC_IN);
    private final RectF platterRect = new RectF();
    private int shelfIndex;
    /** The first app the shelf shows: with more apps than fit, it scrolls with the focus. */
    private int shelfFirst;
    private final int shelfVisible;

    // Moving apps on the shelf (as on Apple TV): hold OK on a tile, then ← → move it, OK drops it, Back cancels. The
    // lifted tile wiggles; the others slide to their new places (each slot's x offset is a spring that returns to 0).
    private static final long HOLD_MS = 500, WIGGLE_MS = 300;
    private static final float LIFT_GROW = 0.08f, WIGGLE_DEG = 1.5f;
    private boolean reordering, reorderAnim, okHeld, holdArmed;
    private int liftIndex = -1;
    private long reorderAt;
    private float wiggle;
    private Spring[] tileSlide = new Spring[0];
    private final Spring moveLift = new Spring(0.3f, 0.72f, 0);
    private List<HomeApps.Item> reorderOrigin;
    private final Runnable holdStart = () -> { if (this.okDown && this.holdArmed) hold(); };

    // Corner capsule
    private List<HomeApps.Item> statusItems = new ArrayList<>();
    private Spring[] statusFocus = new Spring[0];
    private RectF[] statusRects = new RectF[0];
    private final RectF capsuleRect = new RectF();
    private float capsuleInfoW;
    private int statusIndex;

    // Hero and background
    private List<Recs.Pick> picks = new ArrayList<>();
    private int pickIndex, heroSlide = 1;
    private Hero hero, heroFrom;
    private long heroFadeAt, bgFadeAt;
    private int glassStep;
    private final Spring heroFocus = new Spring(0.28f, 0.85f, 0);
    private final RectF heroButton = new RectF();
    private Backdrop bgFrom, bgTo;     // null = gradient (no photo)
    private final int[] frostMix = new int[Backdrop.FW * Backdrop.FH];

    // Bottom drawer
    private List<HomeApps.Item> drawerItems = new ArrayList<>();
    private int drawerInputs;          // how many leading items are inputs (the rest are shortcuts)
    private Spring[] drawerFocus = new Spring[0];
    private RectF[] drawerRects = new RectF[0];
    private final RectF weatherCard = new RectF(), quotesCard = new RectF();
    // Personal: the Devices card (paired Bluetooth devices) where the quotes were; ↓ from the drawer's row reaches it.
    private static final int Z_DEVICES = 11, DEVICE_SLOTS = 4;
    private int deviceIndex;
    private final RectF deviceCircle = new RectF();
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Runnable devicesTick = new Runnable() {
        @Override public void run() {
            if (!running || !drawerOpen) return;
            Devices.refresh(getContext(), HomeView.this, 0);
            Casa.refresh(HomeView.this, 0);
            handler.postDelayed(this, 8000);
        }
    };
    // Personal: the Casa card (the house's lamps) in the weather card's place: a row of chips (each room turns on or
    // off, then presets), and below it the brightness and colour sliders (◀ ▶). ↓ from the drawer's left side reaches it.
    private static final int Z_CASA = 12;
    private int casaRow, casaChip, casaRoomIndex;
    private final float[] casaChipX = new float[16];
    private Paint casaChipText, casaLabel, casaValue;
    private Shader colourStrip;
    private float colourStripL = -1, colourStripR = -1;
    private final Spring drawer = new Spring(0.46f, 0.92f, 0);
    private boolean drawerOpen;
    private int drawerIndex;

    // "All Apps" sheet
    private List<HomeApps.Item> others = new ArrayList<>();
    private Spring[] gridFocus = new Spring[0];
    private String[] gridLabels;
    private final Spring sheet = new Spring(0.38f, 0.9f, 0);
    private final Spring scroll = new Spring(0.34f, 1f, 0);
    private final RectF focusedCell = new RectF();
    private boolean sheetOpen, shelfEdited;
    private int gridIndex;
    private long toggledAt;

    // Toasts
    private final ArrayDeque<String> toasts = new ArrayDeque<>();
    private StaticLayout toast;
    private long toastAt;

    // Frames
    private boolean running, tilesDirty, statusDirty, heroDirty, drawerDirty, gridDirty, motionDirty = true;
    private boolean drawerWasMoving, idle;
    private long lastNanos, resumedAt, lastStep;
    private static final long BURST_MS = 1500;
    private int w, h;
    private float k = 1;
    private String clockText = "", topClockText = "", dateText = "", weatherLine = "";
    private int greetingHour = 12;
    private static final SimpleDateFormat GREETING_HOUR = new SimpleDateFormat("H", Locale.ROOT);
    static { GREETING_HOUR.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo")); }
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private HomeData.Weather captionWeather;
    private int captionPrefs = -1;
    private String captionLanguage = "", weatherCaption = "";
    /** "Off in 42 min" next to the round buttons while the sleep timer runs (Settings > Sleep Timer); "" otherwise. */
    private String sleepText = "";
    private long weatherLineAt = -1;
    private int weatherLinePrefs = -1;
    private String weatherLineLanguage = "";
    private long clockMinute = -1;
    private boolean okDown, backDown;

    private Paint labelPaint, metaPaint, clockPaint, buttonPaint, capsuleText, tipPaint, quotePaint, staleQuote;
    private Paint rowTitle, drawerLabel, cardTitle, cardText, cardDim, cardDimRight, bigTemp, hourPaint, hourTemp, dayLow;
    private Paint pricePaint, changePaint, sheetTitle, deviceName, deviceStatus;
    private TextPaint titlePaint, gridLabel, toastPaint;
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint shadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowSoft = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowDeep = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Shadows shadows = new Shadows();
    private final Matrix imageMatrix = new Matrix();
    private final Paint imageFill = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint veil = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tileFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tmp = new RectF(), cell = new RectF(), screen = new RectF();
    private final TextPaint fitPaint = new TextPaint();
    private final RectF gridCell = new RectF();
    private LinearGradient[] tileShaders = new LinearGradient[0];
    private LinearGradient tileGlow, cardSheen;
    private float tileShaderH, cardSheenH;
    private final LinearGradient lightSheen = new LinearGradient(-0.5f, -0.5f, 0, 0.5f,
            0x38FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
    private final LinearGradient lightRim = new LinearGradient(0, -0.5f, 0, 0.5f,
            0xE6FFFFFF, 0x59FFFFFF, Shader.TileMode.CLAMP);
    private final Paint railPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private android.graphics.ColorFilter veilFilter;
    private float veilAmount = -1;
    private int veilColor;
    private HomeData.Weather textWeather;
    private long textPricesAt = -1, textMinute = -1;
    private int textPrefs = -1;
    private boolean clock24;
    private String textLanguage;
    private String weatherTitle, nowTemp, highLow, sunriseText, sunsetText, staleText;
    private final String[] hourText = new String[6], hourTempText = new String[6];
    private final String[] dayText = new String[5], dayMaxText = new String[5], dayMinText = new String[5];
    private boolean textDays;   // the weather card shows the next days (Home Settings → Forecast) and has them
    private final String[] priceText = new String[HomeData.COINS.length], changeText = new String[HomeData.COINS.length];

    /** What the hero shows: a recommendation or, without any, the date, the time and the weather. */
    private static final class Hero {
        String label = "", title = "", meta = "";
        boolean clock, button;
        int dots, dot;
        StaticLayout titleLayout;

        boolean sameText(Hero o) {
            return o != null && clock == o.clock && label.equals(o.label) && title.equals(o.title) && meta.equals(o.meta);
        }
    }

    /** One layer of the screen. It draws in full-screen coordinates: the glass needs each pixel's real position. */
    private final class Layer extends View {
        private final int kind;

        Layer(Context c, int kind) {
            super(c);
            this.kind = kind;
        }

        @Override protected void onDraw(Canvas c) {
            if (labelPaint == null) return;
            c.translate(-getLeft(), -getTop());
            // The layer may be shifted (bottom drawer): the glass reads the background from where it really is. The
            // drawer and the top buttons are always drawn as if resting in place (they are only visible there and are
            // not redrawn while they move).
            scene.setOffset(0, kind == DRAWER || kind == STATUS ? 0 : getTranslationY());
            shadows.dither = dark() > 0.5f;
            switch (kind) {
                case SKY: drawSky(c); break;
                case HERO: drawLightTop(c); break;
                case STATUS: drawLightButtons(c); break;
                case PLATTER: drawPlatter(c); break;
                case TILES: drawTiles(c); break;
                case DRAWER: drawDrawer(c); break;
                case SHEET: drawSheet(c); break;
                case MENU: drawMenu(c); break;
                default: drawToast(c); break;
            }
            scene.setOffset(0, 0);
        }
    }

    private final Runnable reloadSoon = this::reload;
    private static final long APPS_MAX_AGE_MS = 15 * 60_000;
    private final LauncherApps launcherApps;
    private boolean appsStale = true;
    private int appsVersion, appsGeneration;
    private long appsAt;

    private final TvInputManager.TvInputCallback inputCallback = new TvInputManager.TvInputCallback() {
        @Override public void onInputStateChanged(String inputId, int state) { reloadSoon(); }
        @Override public void onInputAdded(String inputId) { reloadSoon(); }
        @Override public void onInputRemoved(String inputId) { reloadSoon(); }
    };

    private void reloadSoon() {
        handler.removeCallbacks(reloadSoon);
        handler.postDelayed(reloadSoon, 500);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            wake();
            playing.start();   // the listener allowed after the screen showed (a no-op once watching)
            data.refreshIfStale();
            recs.refreshIfStale();
            checkNotices();
            updatePalette();
            checkNight(true);
            updatePicks();      // new ones every hour
            updateSleep();
            handler.postDelayed(this, 15_000);
        }
    };

    HomeView(Activity a) {
        super(a);
        activity = a;
        data = HomeData.get(a);
        recs = Recs.get(a);
        playing = new NowPlaying.Watch(a, this::onPlaying);
        click = new Click(a);
        shelfVisible = useCinema ? Gallery.VISIBLE : HomeApps.shelfVisible(a);
        ui = a.getSharedPreferences("home-ui", Context.MODE_PRIVATE);
        tvInputs = (TvInputManager) a.getSystemService(Context.TV_INPUT_SERVICE);
        launcherApps = (LauncherApps) a.getSystemService(Context.LAUNCHER_APPS_SERVICE);
        try {
            if (launcherApps != null) launcherApps.registerCallback(packages, handler);
        } catch (RuntimeException e) {   // some projectors (Rockchip rk3566 HY300) ship without the launcherapps service
            AppLog.w("no app-change callback: " + e.getMessage());
        }
        setFocusable(true);
        sky = new Layer(a, SKY);
        heroLayer = new Layer(a, HERO);
        status = new Layer(a, STATUS);
        platter = new Layer(a, PLATTER);
        tiles = new Layer(a, TILES);
        drawerLayer = new Layer(a, DRAWER);
        sheetLayer = new Layer(a, SHEET);
        toastLayer = new Layer(a, TOAST);
        menuLayer = new Layer(a, MENU);
        // Hardware layers on the GPU: only the one that changed is redrawn; moving, fading and scaling stay cheap.
        // Not on Android 8 to 11: on older GPUs (a Mi Box 3's Mali-450) redrawing and compositing a big layer on every
        // frame cost more than drawing straight to the screen (measured: focus on the picks 33 → 12 ms a frame, the
        // drawer 19 → 17 ms).
        for (View v : new View[] {heroLayer, status, platter, tiles, drawerLayer, sheetLayer}) v.setLayerType(Ui.LEGACY ? LAYER_TYPE_NONE : LAYER_TYPE_HARDWARE, null);
        for (View v : new View[] {sky, heroLayer, status, platter, tiles, drawerLayer, sheetLayer, menuLayer, toastLayer}) {
            v.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);   // TalkBack reads the items (Spoken)
            addView(v);
        }
        setContentDescription("TV Launcher");
        drawerLayer.setVisibility(INVISIBLE);
        menuLayer.setVisibility(INVISIBLE);
        for (int i = 0; i < topFocus.length; i++) {
            topFocus[i] = new Spring(.21f, .90f, 0);
            topRects[i] = new RectF();
        }
        for (int i = 0; i < Recs.MAX_SHOWN; i++) {
            cardFocus[i] = new Spring(.23f, .88f, 0);
            cardOpen[i] = new Spring(0.32f, 0.78f, 0);
            cardRects[i] = new RectF();
        }
        for (int i = 0; i < watchFocus.length; i++) watchFocus[i] = new Spring(0.32f, 0.78f, 0);
        topMode = Prefs.topContent();
        tab = topIndex = useCinema && picksMode() ? 0 : 1;
        watchArt = new WatchArt(a, () -> {
            heroDirty = true;
            updateTint();
            heroLayer.invalidate();
            wake();
        });
        setLightButtons(HomeApps.topButtons());
        recs.setLight(true);
        checkNight(false);
        sheetLayer.setVisibility(INVISIBLE);
        scene.setMotion(0.6f, 0f);
        updatePalette();
        // First time: right away (a cold start opens with the apps already there); missing logos come from reload().
        setShelf(HomeApps.shelf(a, false));
        setStatusItems(statusList(a));
        if (!useCinema) setDrawerItems(drawerList(a));
        if (useCinema) tiles.setLayerType(LAYER_TYPE_NONE, null);
    }

    // MARK: - Lifecycle (called by HomeActivity)

    void resume() {
        if (running) return;
        running = true;
        checkNight(false);
        boolean h24 = Ui.h24();
        if (h24 != clock24) {   // 12/24 hours changed (the TV's or the Clock row's): the clock and the drawer's times again
            clock24 = h24;
            clockMinute = -1;
            textPrefs = -1;
        }
        long now = SystemClock.uptimeMillis();
        // Some remotes (Xiaomi's) send one Home press as a burst of 5 to 8, and each one pauses and resumes the home
        // screen: those after the first change nothing, so the lists are read only once.
        boolean again = resumedAt != 0 && now - resumedAt < BURST_MS;
        resumedAt = now;
        lastNanos = 0;
        lastStep = 0;
        data.addListener(this);
        recs.addListener(this);
        data.refreshIfStale();
        recs.refreshIfStale();
        if (!useCinema) {
            Devices.refresh(getContext(), this, 30_000);
            Casa.refresh(this, 30_000);
        }
        Photos.importInbox(getContext(), ownReady);   // photos a computer just sent
        if (tvInputs != null) tvInputs.registerCallback(inputCallback, handler);
        handler.postDelayed(tick, 15_000);
        if (drawerOpen) handler.post(devicesTick);
        playing.start();
        checkNotices();
        hiddenNow.retainAll(Prefs.watchHidden());   // Home Settings may have shown the hidden ones again
        if (!again) reload();
        updatePalette();
        updatePicks();
        updateSleep();      // a timer just set in Settings shows at once, not at the next tick
        if (allAppsOnResume) {
            allAppsOnResume = false;
            reset(false);
            openSheet();
        } else if (sheetOpen) {
            closeSheet();
        }
        sheet.snap(sheet.target);
        if (previewTitle != null) {
            if (cinematic() && zone == Z_CARDS && cardIndex < cards.size()
                    && previewTitle.equals(Recs.key(cards.get(cardIndex)))) {
                rowHint = true;
                heroDirty = true;
                handler.postDelayed(endRowHint, 4500);
            }
            previewTitle = null;
        }
        motionDirty = true;
        invalidateAll();
        idle = false;
        Choreographer.getInstance().postFrameCallback(this);
        spoken.readAgain();
    }

    void pause() {
        if (!running) return;
        running = false;
        handler.removeCallbacks(loadBanner);
        handler.removeCallbacks(warmNeighbors);
        pendingBanner = null;
        if (quickPanel != null) quickPanel.dismiss();
        hideRowHint();
        focusTrailer(false);
        handler.removeCallbacks(bgFollow);
        handler.removeCallbacks(openLate);
        handler.removeCallbacks(devicesTick);
        loadingOffers = null;
        offerRequest++;
        okDown = backDown = false;
        cancelReorder(true);
        handler.removeCallbacks(holdStart);
        okHeld = holdArmed = false;
        closeMenu(true);
        Choreographer.getInstance().removeFrameCallback(this);
        handler.removeCallbacks(tick);
        handler.removeCallbacks(reloadSoon);
        handler.removeCallbacks(bars);
        playing.stop();
        data.removeListener(this);
        recs.removeListener(this);
        if (tvInputs != null) tvInputs.unregisterCallback(inputCallback);
    }

    void destroy() {
        pause();
        try {
            if (launcherApps != null) launcherApps.unregisterCallback(packages);
        } catch (RuntimeException ignored) {
        }
        click.release();
        watchArt.close();   // its thread is shared: nothing is left running for this view
    }

    /**
     * Starting state (Home pressed while the home screen is showing): first app focused, the first tab at its first
     * pick, drawer and sheet closed.
     */
    void reset(boolean animated) {
        previewTitle = null;
        hideRowHint();
        wake();
        cancelReorder(!animated);
        closeMenu(!animated);
        zone = Z_SHELF;
        shelfIndex = 0;
        gridOpen = false;
        topIndex = firstTab();
        rail.reset();
        cardIndex = 0;
        handler.removeCallbacks(devicesTick);
        sheetOpen = false;
        drawerOpen = false;
        if (animated) {
            sheet.target = 0;
            drawer.target = 0;
        } else {
            sheet.snap(0);
            drawer.snap(0);
        }
        if (pickIndex != 0 && !picks.isEmpty()) {
            pickIndex = 0;
            updatePicks();
        }
        boolean collapsed = recs.resetPages();
        if (tab != firstTab()) selectTab(firstTab());
        else if (collapsed) updateCards();
        endBumpAt = 0;
        retarget(!animated);
        motionDirty = true;
    }

    /** Personal: when → was last pressed on the last card (that press only bumps), or 0. */
    private long endBumpAt;
    private int extraCards;
    private String warmedTab;
    private int warmedSize;
    /** Personal: a second → on the last card within this long loads the next page. */
    private static final long END_AGAIN_MS = 2500;

    /**
     * Personal: → on the last card. The first press makes the row bump against its end; a second one soon after
     * loads Prefs.cards() more titles (while the tab has more) and moves on to the first of them.
     */
    private void endOfCards() {
        long now = android.os.SystemClock.uptimeMillis();
        String kind = TAB_KIND[tab];
        if (endBumpAt != 0 && now - endBumpAt < END_AGAIN_MS && extraCards > 0) {
            endBumpAt = 0;
            int last = cardIndex;
            recs.setPages(kind, recs.pages(kind) + 1);
            updateCards();
            if (cards.size() > last + 1) cardIndex = last + 1;
            retarget(false);
            click.move();
        } else {
            endBumpAt = now;
            if (extraCards > 0) recs.prefetch(kind);
            cardScroll.velocity += 3f;   // a short push past the end; the spring brings the row back
            heroDirty = true;
            wake();
        }
    }

    /** The round buttons at the top right (Settings > Top Buttons), with their names in the current language. */
    private void setLightButtons(List<HomeApps.Item> list) {
        lightButtons.clear();
        lightButtons.addAll(list);
        if (zone == Z_TOP && topIndex >= TABS + lightButtons.size()) {
            topIndex = TABS - 1 + lightButtons.size();
            if (topIndex < TABS && !picksOn()) zone = Z_SHELF;   // without the picks the tabs can't hold focus
            else if (topIndex < TABS) selectTab(topIndex);
            retarget(true);
        }
        layoutLight();
        statusDirty = true;
    }

    /** The tab names, made again only when the language changes (they are drawn on every frame). */
    private static String[] tabs() {
        if (tabsGeneration != Ui.generation) {
            tabs = new String[] {"pt".equals(Ui.language) ? "Início" : "Home", Ui.tr("Movies"), Ui.tr("Shows"), Ui.tr("Rentals"), Ui.tr("Sports"), Ui.tr("My List")};
            tabsGeneration = Ui.generation;
        }
        return tabs;
    }

    @Override public void onData() {
        wake();
        updatePalette();
        checkNight(true);
        layoutStatus();
        heroDirty = statusDirty = drawerDirty = true;
        platter.invalidate();
    }

    @Override public void onRecs() {
        wake();
        updatePicks();
    }

    @Override public void onImages() {
        if (running && homeTab() && pendingBanner != null) finishBanner(recs.peekBackdrop(pendingBanner));
        if (!running || !picksMode() || cards.isEmpty()) return;
        // An image arriving must not rebuild the catalogue or run package queries.
        if (openFor != null && cardOpen[cardIndex].target == 0) aimOpen(false);
        Backdrop ready = recs.peekBackdrop(cards.get(cardIndex));
        if (cinematic() && browse.value > 0 && (cards.get(cardIndex).sport || ready == null && bgTo == null)) sky.invalidate();
        if (ready != null && ready != bgTo && SystemClock.uptimeMillis() - openSince >= (cinematic() ? FOLLOW_MS : BG_FOLLOW_MS)) showBackdrop(ready);
        heroDirty = true;
        wake();
    }

    private void invalidateAll() {
        for (View v : new View[] {sky, heroLayer, status, platter, tiles, drawerLayer}) v.invalidate();
    }

    // MARK: - Size and layers

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        float kk = width / 1920f;
        measure(sky, width, height);
        measure(heroLayer, width, useCinema ? height : Math.round(790 * kk));
        measure(status, Math.round(1160 * kk), Math.round(300 * kk));   // personal: down to the lower buttons' shadow
        // Sized to what they draw (the glass and its shadow; the grown tiles and their shadows): smaller layers are
        // cheaper for the GPU to composite on every frame of the drawer animation.
        measure(platter, width, Math.round(320 * kk));
        measure(tiles, width, Math.round((useCinema ? 940 : 270) * kk));
        measure(drawerLayer, width, Math.round(600 * kk));
        measure(sheetLayer, width, height);
        measure(menuLayer, width, height);
        measure(toastLayer, width, Math.round(220 * kk));   // full width: a toast may sit right of a long title
        setMeasuredDimension(width, height);
    }

    private static void measure(View v, int width, int height) {
        v.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l, height = b - t;
        float kk = width / 1920f;
        sky.layout(0, 0, width, height);
        place(heroLayer, 0, 0);
        place(status, width - status.getMeasuredWidth(), 0);
        place(platter, 0, Math.round(750 * kk));
        place(tiles, 0, Math.round((useCinema ? 140 : 790) * kk));
        place(drawerLayer, 0, Math.round(470 * kk));
        sheetLayer.layout(0, 0, width, height);
        menuLayer.layout(0, 0, width, height);
        sheetLayer.setPivotX(width / 2f);
        sheetLayer.setPivotY(height / 2f);
        place(toastLayer, 0, 0);
    }

    private static void place(View v, int x, int y) {
        v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        w = width;
        h = height;
        k = w / 1920f;
        cinema = useCinema && k > 0 ? new Cinema(getContext(), k) : null;
        if (cinema != null) cinema.setPalette(palette());
        screen.set(0, 0, w, h);
        scene.setSize(w, h);
        watchArt.setScale(k);
        makePaints();
        gridLabels = null;
        clockMinute = -1;
        updateClock();
        Symbols.warm(getContext(), "bell", 26 * k);
        Symbols.warm(getContext(), "bedtime", 21 * k);   // the sleep timer's "Off in", at lQuote's size
        layoutShelf();
        layoutStatus();
        layoutDrawer();
        layoutLight();
        hero = null;
        heroFrom = null;
        // No photo yet (or none at all, in Continue Watching): the glass reads the plain background from the first frame.
        if (bgTo == null && bgFadeAt == 0) neutralGlass();
        updatePicks();
        motionDirty = true;
        wake();
    }

    private void makePaints() {
        labelPaint = Ui.text(Ui.medium, 25 * k, 0xC7FFFFFF);
        labelPaint.setLetterSpacing(0.1f);
        titlePaint = new TextPaint(Ui.text(Ui.displayMedium, 76 * k, 0xFFFFFFFF));
        titlePaint.setLetterSpacing(0.005f);
        metaPaint = Ui.text(Ui.medium, 29 * k, 0xD1FFFFFF);
        metaPaint.setLetterSpacing(0.014f);
        clockPaint = Ui.numbers(Ui.thin, 176 * k, 0xFFFFFFFF);
        clockPaint.setLetterSpacing(-0.01f);
        for (Paint p : new Paint[] {labelPaint, titlePaint, metaPaint, clockPaint}) p.setShadowLayer(22 * k, 0, 2 * k, 0x59000000);
        lTitle = Ui.text(Ui.displaySemibold, 76 * k, L_INK);
        lTitle.setLetterSpacing(-0.008f);   // personal: tighter, as large display titles are on tvOS
        lTab = Ui.text(useCinema ? Ui.semibold : Ui.medium, 30 * k, L_DIM);
        lTabOn = Ui.text(useCinema ? Ui.displayBold : Ui.semibold, 30 * k, L_INK);
        lCardTitle = Ui.text(Ui.semibold, 31 * k, L_INK);
        lCardTitle.setLetterSpacing(0.012f);
        lCardMeta = Ui.text(Ui.medium, 25 * k, L_DIM);
        lBadge = Ui.numbers(Ui.semibold, 21 * k, L_INK);
        lTopMeta = Ui.text(Ui.medium, 26 * k, L_DIM);
        lQuote = Ui.numbers(Ui.regular, 21 * k, L_FAINT);
        lTip = Ui.text(Ui.semibold, 25 * k, L_INK);
        lTip.setTextAlign(Paint.Align.CENTER);
        lDate = Ui.text(Ui.semibold, 34 * k, L_DIM);
        lClock = Ui.numbers(Ui.light, 200 * k, L_INK);
        lClock.setLetterSpacing(-0.01f);
        lWeather = Ui.text(Ui.medium, 34 * k, L_DIM);
        lClockQuote = Ui.numbers(Ui.medium, 28 * k, L_DIM);
        lTopClock = Ui.numbers(Ui.medium, 76 * k, L_INK);
        lightGradient = tintShade = null;
        buttonPaint = Ui.text(Ui.semibold, 29 * k, INK);
        capsuleText = Ui.numbers(Ui.medium, 29 * k, 0xF2FFFFFF);
        tipPaint = Ui.text(Ui.semibold, 25 * k, 0xF2FFFFFF);
        tipPaint.setTextAlign(Paint.Align.CENTER);
        tipPaint.setShadowLayer(16 * k, 0, 1 * k, 0x99000000);
        // Quotes: a subtle detail, smaller and dimmer than the rest.
        quotePaint = Ui.numbers(Ui.regular, 21 * k, 0xB8FFFFFF);
        quotePaint.setShadowLayer(14 * k, 0, 1 * k, 0x99000000);
        staleQuote = Ui.text(Ui.medium, 21 * k, 0x99FFFFFF);
        staleQuote.setTextAlign(Paint.Align.RIGHT);
        rowTitle = Ui.text(Ui.semibold, 25 * k, 0xB3FFFFFF);
        drawerLabel = Ui.text(Ui.medium, 23 * k, 0xEBFFFFFF);
        drawerLabel.setTextAlign(Paint.Align.CENTER);
        cardTitle = Ui.text(Ui.semibold, 25 * k, 0xB3FFFFFF);
        cardText = Ui.text(Ui.medium, 29 * k, 0xF2FFFFFF);
        cardDim = Ui.numbers(Ui.medium, 23 * k, 0xADFFFFFF);
        cardDimRight = Ui.text(Ui.medium, 21 * k, 0x99FFFFFF);
        cardDimRight.setTextAlign(Paint.Align.RIGHT);
        bigTemp = Ui.numbers(Ui.light, 100 * k, 0xFFFFFFFF);
        hourPaint = Ui.numbers(Ui.medium, 22 * k, 0xADFFFFFF);
        hourPaint.setTextAlign(Paint.Align.CENTER);
        hourTemp = Ui.numbers(Ui.medium, 26 * k, 0xF2FFFFFF);
        hourTemp.setTextAlign(Paint.Align.CENTER);
        dayLow = Ui.numbers(Ui.medium, 22 * k, 0xADFFFFFF);
        dayLow.setTextAlign(Paint.Align.CENTER);
        pricePaint = Ui.numbers(Ui.medium, 26 * k, 0xF2FFFFFF);
        pricePaint.setTextAlign(Paint.Align.RIGHT);
        changePaint = Ui.numbers(Ui.semibold, 21 * k, 0xFFFFFFFF);
        changePaint.setTextAlign(Paint.Align.CENTER);
        deviceName = Ui.text(Ui.medium, 24 * k, 0xF2FFFFFF);
        deviceName.setTextAlign(Paint.Align.CENTER);
        deviceStatus = Ui.numbers(Ui.medium, 20 * k, 0xADFFFFFF);
        deviceStatus.setTextAlign(Paint.Align.CENTER);
        casaChipText = Ui.text(Ui.medium, 23 * k, 0xF2FFFFFF);
        casaLabel = Ui.text(Ui.semibold, 24 * k, 0xF2FFFFFF);
        casaValue = Ui.numbers(Ui.medium, 22 * k, 0xADFFFFFF);
        casaValue.setTextAlign(Paint.Align.RIGHT);
        colourStrip = null;
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
        ring.setStrokeWidth(7 * k);
        sheetTitle = Ui.text(Ui.displaySemibold, 40 * k, 0xFFFFFFFF);
        sheetTitle.setTextAlign(Paint.Align.CENTER);
        gridLabel = new TextPaint(Ui.text(Ui.medium, 24 * k, 0x99FFFFFF));
        gridLabel.setTextAlign(Paint.Align.CENTER);
        toastPaint = new TextPaint(Ui.text(Ui.medium, 26 * k, 0xF2FFFFFF));
        menuTitlePaint = Ui.text(Ui.semibold, 34 * k, L_INK);
        menuSubPaint = Ui.text(Ui.medium, 25 * k, L_DIM);
        menuOptionPaint = Ui.text(Ui.medium, 30 * k, L_INK);
        if (menuOpen) layoutMenu();
        shadow.setMaskFilter(new BlurMaskFilter(SHADOW_BLUR * k, BlurMaskFilter.Blur.NORMAL));
        shadowSoft.setMaskFilter(new BlurMaskFilter(12 * k, BlurMaskFilter.Blur.NORMAL));
        shadowDeep.setMaskFilter(new BlurMaskFilter(DEEP_BLUR * k, BlurMaskFilter.Blur.NORMAL));
        halo.setMaskFilter(new BlurMaskFilter(22 * k, BlurMaskFilter.Blur.NORMAL));
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(2 * k);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(2.5f * k);
        onPlaying();   // the line fits the new size; a title that came before the first layout bounces and is said now
    }

    // MARK: - Frames: 60 per second while something moves; nothing is redrawn when still

    @Override public void doFrame(long frameTimeNanos) {
        if (!running) return;
        float dt = lastNanos == 0 ? 1 / 60f : Math.min(0.05f, (frameTimeNanos - lastNanos) / 1e9f);
        lastNanos = frameTimeNanos;
        frameDt = dt;
        long up = SystemClock.uptimeMillis();

        settleWhileSliding();
        boolean tilesMoving = step(tileFocus, dt);
        if (reorderAnim) tilesMoving |= stepReorder(dt, up);
        boolean statusMoving = step(statusFocus, dt);
        boolean heroMoving = heroFocus.step(dt);
        boolean topMoving = step(topFocus, dt), cardsMoving = step(cardFocus, dt) | step(cardOpen, dt) | cardScroll.step(dt)
                | step(watchFocus, dt) | watchScroll.step(dt);
        boolean tintMoving = tintMix.step(dt);
        if (tintMoving) {
            sky.invalidate();
            platter.invalidate();   // the glass follows the background's colour
            heroDirty = true;       // the cards' text colours too
            statusDirty = true;     // and the corner buttons' glass, on the status layer
            if (glassEasing) scene.setGlassMix(tintMix.value);
        }
        heroMoving |= topMoving | cardsMoving;
        boolean drawerItemsMoving = step(drawerFocus, dt);
        boolean gridMoving = step(gridFocus, dt) | scroll.step(dt);
        boolean drawerMoving = drawer.step(dt);
        boolean sheetMoving = sheet.step(dt);
        boolean toastFading = tickToast(up);
        boolean heroFading = tickHeroFade(up);
        boolean bgFading = tickBackgroundFade(up);
        boolean nightMoving = tickNight(up);
        boolean opening = menu.step(dt);
        boolean menuMoving = opening | menuPick.step(dt);
        if (menuMoving || nightMoving && menuOpen) menuLayer.invalidate();
        else if (!menuOpen && menuLayer.getVisibility() == VISIBLE) menuLayer.setVisibility(INVISIBLE);

        boolean gridSlide = expanded.step(dt) | appScroll.step(dt);
        if (gridSlide) {
            tilesMoving = true;
            motionDirty = true;
            layoutAppRows();
        }
        boolean entering = browse.step(dt);
        if (drawerMoving || sheetMoving || entering || motionDirty || (menuMoving && cinematic())) updateMotion();
        boolean bannerMoving = bannerFade != 0;
        if (bannerMoving && up-bannerFade >= 220) bannerFade = 0;
        if (entering || bannerMoving || gridSlide || (opening && cinematic() && pickMenu)) sky.invalidate();
        // Opening and closing the drawer only moves the cached layers: redrawing the glass on every frame made the TV
        // drop frames (measured: ~50 ms of GPU per frame). The app tiles have no glass; the top buttons fade out as
        // they rise; the drawer is drawn resting in place; the glass shelf is redrawn once the drawer stops, so the
        // glass shows the background where it ended up.
        // Personal: during a background swap the glass (shelf, corner buttons, drawer) follows it at 20 frames a second,
        // not 60: it shows a soft blur of the photo, so the steps don't show, and its shader was most of the GPU's time
        // on the picks (TCL Mali-G52, browsing quickly: 7% of the frames late, 0.5% like this). The background
        // itself still fades on every frame; the fade's last frame always redraws the glass.
        // Cinema's dock and status bar have a fixed tint. Only the drawer still samples the changing glass.
        boolean glassFrame = bgFading && !cinematic()
                && (bgFadeAt == 0 || glassStep++ % 3 == 0);
        if (!bgFading) glassStep = 0;
        if (tilesMoving || tilesDirty) tiles.invalidate();
        if (topMoving || statusMoving || statusDirty || glassFrame) status.invalidate();
        if (heroMoving || heroDirty || heroFading) heroLayer.invalidate();
        if (drawerItemsMoving || drawerDirty || glassFrame) drawerLayer.invalidate();
        if (gridMoving || gridDirty) sheetLayer.invalidate();
        // The app landing page is opaque, so new artwork need not redraw it until the catalogue opens.
        if (drawerMoving || (bgFading && (!cinematic() || browse.value > 0 || sheet.value > 0))
                || (sheetMoving && cinematic())) sky.invalidate();
        if (glassFrame || (drawerWasMoving && !drawerMoving)) platter.invalidate();
        drawerWasMoving = drawerMoving;
        tilesDirty = statusDirty = heroDirty = drawerDirty = gridDirty = motionDirty = false;
        if (updateClock()) {
            layoutStatus();
            status.invalidate();
            if (hero != null && hero.clock) {
                refreshHero(false);
                heroLayer.invalidate();
            }
            if (clockMode()) heroLayer.invalidate();
        }

        // An open layer at rest is static. Input, data and timers call wake() when it changes.
        boolean busy = entering || bannerMoving || tilesMoving || statusMoving || heroMoving || drawerItemsMoving || gridMoving || drawerMoving
                || menuMoving || sheetMoving || toastFading || heroFading || bgFading || nightMoving || tintMoving;
        idle = !busy;
        if (busy) Choreographer.getInstance().postFrameCallback(this);
        else {
            long delay = 60_000 - System.currentTimeMillis() % 60_000;
            if (toast != null) delay = Math.min(delay, Math.max(1, toastAt + TOAST_MS - 450 - up));
            Choreographer.getInstance().postFrameCallbackDelayed(this, delay);
        }
    }

    private void wake() {
        if (!running || !idle) return;
        idle = false;
        lastNanos = 0;
        Choreographer.getInstance().removeFrameCallback(this);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private static boolean step(Spring[] springs, float dt) {
        boolean moving = false;
        for (Spring s : springs) moving |= s.step(dt);
        return moving;
    }

    /** Drawer and sheet: the layers' positions and opacity (without redrawing their content). */
    private void updateMotion() {
        float d = drawer.value, dc = Ui.clamp(d), s = Ui.clamp(sheet.value);
        float home = 1 - s, top = home * (1 - smoothstep(0, 0.32f, dc));
        float shift = SHIFT * k;
        float lift = -d * shift;
        // The two planes slide past one another. Neither the old app rail nor its focus
        // remains on top of a film when the movement finishes.
        float b = cinematic() ? Ui.clamp(browse.value) : 1;
        float apps = cinematic() ? 1-b : 1;
        float travel = cinematic() ? 112*k : 0;
        float spread = Ui.clamp(expanded.value);
        float front = cinematic() && pickMenu ? 1-Ui.clamp(menu.value*1.25f) : 1;
        show(heroLayer, top*front, lift);
        show(status, top*front, lift);
        show(platter, cinematic() ? top*apps*(1-spread) : home, lift + b*travel);
        show(tiles, home*apps, lift + b*travel);
        float da = home * smoothstep(0.1f, 0.6f, dc);
        drawerLayer.setTranslationY((1 - d) * shift);
        drawerLayer.setAlpha(da);
        drawerLayer.setVisibility(da > 0.002f ? VISIBLE : INVISIBLE);
        sheetLayer.setVisibility(s > 0.001f || sheetOpen ? VISIBLE : INVISIBLE);
        sheetLayer.setAlpha(s);
        float scale = 1.04f - 0.04f * s;
        sheetLayer.setScaleX(scale);
        sheetLayer.setScaleY(scale);
    }

    /**
     * While the drawer slides, the focus in the drawer, the hero and the capsule jumps instead of animating: the shelf's
     * focus alone is cheap over the sliding sky (10 ms a frame on a Realtek TCL), but a redraw of the drawer's cards or
     * of the hero on top of it took 35 to 45 ms of GPU there (most frames dropped when a key came during the slide).
     */
    private void settleWhileSliding() {
        if (drawer.settled()) return;
        if (settle(drawerFocus)) drawerDirty = true;
        if (settle(cardFocus) | settle(topFocus)) heroDirty = statusDirty = true;
        if (settle(statusFocus)) statusDirty = true;
        if (!heroFocus.settled()) {
            heroFocus.snap(heroFocus.target);
            heroDirty = true;
        }
    }

    private static boolean settle(Spring[] springs) {
        boolean moved = false;
        for (Spring s : springs) {
            if (s.settled()) continue;
            s.snap(s.target);
            moved = true;
        }
        return moved;
    }

    private static void show(View v, float alpha, float translationY) {
        v.setAlpha(alpha);
        v.setTranslationY(translationY);
        v.setVisibility(alpha > 0.002f ? VISIBLE : INVISIBLE);
    }

    private void updateSleep() {
        boolean here = Prefs.sleepShown() && !android.provider.Settings.canDrawOverlays(getContext());   // else SleepOverlay
        int left = here ? SleepTimer.minutesLeft(getContext()) : 0;
        String text = left == 0 ? "" : Ui.trf("Off in {time}", "time", SleepTimer.duration(left));
        if (text.equals(sleepText)) return;
        sleepText = text;
        statusDirty = true;
    }

    private boolean updateClock() {
        long now = System.currentTimeMillis();
        long minute = now / 60_000;
        if (minute == clockMinute || clockPaint == null) return false;
        clockMinute = minute;
        clockText = Ui.clock(now);
        topClockText = TOP_CLOCK.format(now);
        if (cinematic()) {
            if (drawerOpen) sky.invalidate();
        }
        dateText = Ui.date(now);
        greetingHour = Integer.parseInt(GREETING_HOUR.format(now));
        if (heroLayer != null) heroLayer.invalidate();   // the date and the greeting, once a minute
        return true;
    }

    private void updatePalette() {
        HomeData.Weather wx = data.weather;
        Shaders.sky(scene.palette, System.currentTimeMillis(), wx.sunrise, wx.sunset);
        scene.applyPalette();
    }

    // MARK: - Recommendations: hero and background

    private Recs.Pick currentPick() {
        return picks.isEmpty() ? null : picks.get(Math.min(pickIndex, picks.size() - 1));
    }

    /** This hour's picks: the cards and the background image (called when Recs notifies and every 15 s). */
    private void updatePicks() {
        if (labelPaint == null) return;
        updateCards();
    }

    private static boolean samePicks(List<Recs.Pick> a, List<Recs.Pick> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!Recs.key(a.get(i)).equals(Recs.key(b.get(i)))) return false;
        return true;
    }

    /**
     * Rebuilds the hero. With `animate`, a different title slides in while the previous one slides out; details that
     * arrive later (genre, runtime) just appear.
     */
    private void refreshHero(boolean animate) {
        Hero next = makeHero();
        if (next.sameText(hero) && hero.dots == next.dots && hero.dot == next.dot && hero.button == next.button) return;
        boolean other = hero != null && (hero.clock != next.clock || !hero.title.equals(next.title));
        if (animate && other) {
            heroFrom = hero;
            heroFadeAt = SystemClock.uptimeMillis();
        }
        boolean layoutChanged = hero == null || hero.clock != next.clock;
        hero = next;
        heroDirty = true;
        if (layoutChanged) layoutStatus();
    }

    private Hero makeHero() {
        Hero h = new Hero();
        Recs.Pick p = currentPick();
        if (p == null) {
            h.clock = true;
            h.label = Ui.date(System.currentTimeMillis()).toUpperCase(Ui.locale());
            return h;
        }
        h.label = Recs.periodLabel();
        h.title = p.title == null ? "" : p.title;
        h.meta = p.metaWithRating() == null ? "" : p.metaWithRating();
        h.button = p.pkg != null;
        h.dots = picks.size();
        h.dot = pickIndex;
        h.titleLayout = StaticLayout.Builder.obtain(h.title, 0, h.title.length(), titlePaint, Math.max(1, Math.round(HERO_TITLE_W * k)))
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(0, 0.94f)
                .setIncludePad(false)
                .build();
        return h;
    }

    /** ←/→ on the hero: the next (or previous) of this hour's picks. */
    private boolean browse(int dir) {
        if (picks.size() < 2) return false;
        int next = pickIndex;
        for (int i = 0; i < picks.size(); i++) {
            next = (next + dir + picks.size()) % picks.size();
            if (zone != Z_HERO || picks.get(next).pkg != null) break;
        }
        if (next == pickIndex) return false;
        pickIndex = next;
        heroSlide = dir;
        refreshHero(true);
        Backdrop b = recs.backdrop(currentPick());
        if (b != null) showBackdrop(b);
        spoken.focusMoved();
        return true;
    }

    /** Swaps the background with a cross-fade (from one image to another, from the gradient to an image, or back). */
    private void showBackdrop(Backdrop b) {
        if (b == bgTo) {
            if (cinematic() && b == null && browse.value > 0) sky.invalidate();
            return;
        }
        long up = SystemClock.uptimeMillis();
        // In the middle of another swap, start from whichever is more visible.
        if (bgFadeAt == 0 || fadeEase(bgFadeAt, up) >= 0.5f) bgFrom = bgTo;
        bgTo = b;
        bgFadeAt = up;
        nightPair = false;
        if (cinematic() || b == null || glassOf(b) == null) return;
        if (bgFrom == null || glassOf(bgFrom) == null) {
            scene.setFrost(frostOf(b));
            scene.setGlassImage(glassOf(b));
        } else {
            scene.setGlassImages(glassOf(bgFrom), glassOf(b));
        }
    }

    /** What the glass shows: the photo lightened (by day), darkened (at night) or blended in between. */
    private int[] glassOf(Backdrop b) {
        if (b.nightGlass == null || night <= 0.001f) return b.lightGlass;
        if (night >= 0.999f) return b.nightGlass;
        // During the transition, the blend (only for the current background; a photo fading in uses the nearer side).
        if (b != bgTo) return night < 0.5f ? b.lightGlass : b.nightGlass;
        for (int i = 0; i < glassNight.length; i++) glassNight[i] = mix(b.lightGlass[i], b.nightGlass[i], night);
        return glassNight;
    }

    /**
     * No photo: the glass reads the background's own colour (not Scene's default aurora, which isn't on screen): the
     * gray, or in Continue Watching the focused card's tint.
     */
    private void neutralGlass() {
        if (!scene.shaded()) {   // Android 8 to 12: a gray image would be one more full-area pass for the flat look
            scene.clearFrost();
            scene.clearGlass();
            nightPair = false;
            glassEasing = false;
            return;
        }
        plainImage(neutralFrostPx, Backdrop.FW, Backdrop.FH, tintTo);
        plainImage(neutralGlassPx, Backdrop.GW, Backdrop.GH, tintTo);
        scene.setFrost(neutralFrostPx);
        scene.setGlassImage(neutralGlassPx);
        nightPair = false;
        glassEasing = false;
    }

    /** The plain background (no photo) as an image for the glass, row by row (`card`: the tint's colour). */
    private void plainImage(int[] px, int width, int height, int card) {
        for (int j = 0; j < height; j++) {
            java.util.Arrays.fill(px, j * width, (j + 1) * width, plainAt((j + 0.5f) / height, card));
        }
    }

    /** The plain background's colour at height y (0 = top, 1 = bottom), as drawLightSky draws it. */
    private int plainAt(float y, int card) {
        if (!continueMode()) return blend(0xFFEBEBF0, 0xFF141416, night);
        return blend(tintColor(card), 0xFF000000, 0.2f * y);   // under drawTint's shade
    }

    /** The card's colour as a pale tint by day, a deep one at night (drawTint, before its shade). */
    private int tintColor(int card) {
        return blend(blend(0xFFEEEFF3, card, 0.34f), blend(0xFF141416, card, 0.3f), night);
    }

    /** The day glass's colour: white, or in Continue Watching white with a little of the background's tint. */
    private int glassLight() {
        if (!continueMode()) return 0xFFFFFFFF;
        return blend(0xFFFFFFFF, blend(tintFrom, tintTo, Ui.clamp(tintMix.value)), 0.18f);
    }

    /** What the frosted glass shows (drawer, toasts): the blurred photo, darkened at night. */
    private int[] frostOf(Backdrop b) {
        if (b.nightFrost == null || night <= 0.001f) return b.frost;
        if (night >= 0.999f) return b.nightFrost;
        if (b != bgTo) return night < 0.5f ? b.frost : b.nightFrost;
        for (int i = 0; i < frostNight.length; i++) frostNight[i] = mix(b.frost[i], b.nightFrost[i], night);
        return frostNight;
    }

    // MARK: - Night look

    /** Day or night right now (from the sun at your location); `animate`: with the transition. */
    private void checkNight(boolean animate) {
        boolean want = data.isNight(System.currentTimeMillis());
        if (want == nightTarget) return;
        nightTarget = want;
        if (cinema != null) cinema.setPalette(palette());
        if (animate && running && !cinematic()) {
            nightFrom = night;
            nightAt = SystemClock.uptimeMillis();
        } else {
            night = want ? 1 : 0;
            nightAt = 0;
            nightChanged();
        }
    }

    /** Advances the day ⇄ night transition; true while it runs. */
    private boolean tickNight(long up) {
        if (nightAt == 0) return false;
        float t = Ui.clamp((up - nightAt) / NIGHT_MS), to = nightTarget ? 1 : 0;
        night = nightFrom + (to - nightFrom) * t * t * (3 - 2 * t);
        if (t >= 1) {
            night = to;
            nightAt = 0;
        }
        nightChanged();
        return true;
    }

    /** Redraws for the current night value (the glass now reads the lightened, blended or darkened photo). */
    private void nightChanged() {
        if (bgFadeAt == 0 && bgTo != null && bgTo.lightGlass != null) {
            scene.setFrost(frostOf(bgTo));
            if (nightAt != 0 && bgTo.nightGlass != null) {
                if (!nightPair) {
                    scene.setGlassImages(bgTo.lightGlass, bgTo.nightGlass);
                    nightPair = true;
                }
                scene.setGlassMix(night);
            } else {
                scene.setGlassImage(glassOf(bgTo));
                nightPair = false;
            }
        } else if (bgFadeAt == 0 && bgTo == null) {
            neutralGlass();
        }
        heroDirty = statusDirty = tilesDirty = drawerDirty = true;
        sky.invalidate();
        platter.invalidate();
        sheetLayer.invalidate();
        menuLayer.invalidate();
    }

    /** How dark it is: 0 = day, 1 = night (in between during the transition). */
    private float dark() {
        return night;
    }

    /** The day color or the night color, depending on the night value (blended during the transition). */
    private int tone(int onLight, int onDark) {
        return blend(onLight, onDark, dark());
    }

    private float tone(float onLight, float onDark) {
        return onLight + (onDark - onLight) * dark();
    }

    /** Text colors for the current night value (dark by day, white at night). */
    private void applyTone() {
        lTitle.setColor(tone(L_INK, WHITE));
        lTab.setColor(tone(L_DIM, 0xFF8E8E93));
        lTabOn.setColor(tone(L_INK, WHITE));
        lCardTitle.setColor(tone(L_INK, WHITE));
        lCardMeta.setColor(tone(L_DIM, 0xFF98989D));
        lTopMeta.setColor(tone(L_DIM, 0xFF98989D));
        lQuote.setColor(tone(L_FAINT, 0xB8FFFFFF));
        lTip.setColor(tone(L_INK, WHITE));
        lDate.setColor(tone(L_DIM, 0xFF98989D));
        lClock.setColor(tone(L_INK, WHITE));
        lWeather.setColor(tone(L_DIM, 0xFF98989D));
        lClockQuote.setColor(tone(L_DIM, 0xFF98989D));
        lTopClock.setColor(tone(L_INK, WHITE));
        staleQuote.setColor(tone(L_FAINT, 0x99FFFFFF));
        if (continueMode()) applyWatchContrast();
    }

    private int watchTextBg, watchQuoteBg, watchTitleInk, watchMetaInk, watchQuoteInk;
    private int watchTitleColor, watchMetaColor, watchQuoteColor;
    private boolean watchColorsReady;

    /** Contrast changes only with the background or the day/night text colours. */
    private void applyWatchContrast() {
        int card = blend(tintFrom, tintTo, Ui.clamp(tintMix.value));
        int behind = plainAt((L_CARDS_TOP + WatchArt.H + 70) * k / Math.max(1, h), card);
        int quoteBg = plainAt((L_TABBAR_TOP + L_TABBAR_H / 2) * k / Math.max(1, h), card);
        int title = lCardTitle.getColor(), meta = lCardMeta.getColor(), quote = lQuote.getColor();
        if (!watchColorsReady || behind != watchTextBg || quoteBg != watchQuoteBg
                || title != watchTitleInk || meta != watchMetaInk || quote != watchQuoteInk) {
            watchTextBg = behind;
            watchQuoteBg = quoteBg;
            watchTitleInk = title;
            watchMetaInk = meta;
            watchQuoteInk = quote;
            watchTitleColor = readable(title, behind);
            watchMetaColor = readable(meta, behind);
            watchQuoteColor = readable(quote, quoteBg);
            watchColorsReady = true;
        }
        lCardTitle.setColor(watchTitleColor);
        lCardMeta.setColor(watchMetaColor);
        lQuote.setColor(watchQuoteColor);
    }

    private boolean tickBackgroundFade(long up) {
        if (bgFadeAt == 0) return false;
        float e = fadeEase(bgFadeAt, up);
        if (!cinematic() && bgTo != null && bgFrom != null && glassOf(bgFrom) != null && glassOf(bgTo) != null) {
            if (drawerLayer.getVisibility() == VISIBLE || toast != null) {
                int[] from = frostOf(bgFrom), to = frostOf(bgTo);
                for (int i = 0; i < frostMix.length; i++) frostMix[i] = mix(from[i], to[i], e);
                scene.setFrost(frostMix);
            }
            scene.setGlassMix(e);
        }
        if (e >= 1) {
            bgFadeAt = 0;
            bgFrom = null;
            if (cinematic()) return true;
            if (bgTo == null) {
                neutralGlass();
            } else {
                scene.setFrost(frostOf(bgTo));
                if (glassOf(bgTo) != null) scene.setGlassImage(glassOf(bgTo));
            }
        }
        return true;
    }

    private boolean tickHeroFade(long up) {
        if (heroFadeAt == 0) return false;
        if (fadeEase(heroFadeAt, up) >= 1) {
            heroFadeAt = 0;
            heroFrom = null;
        }
        return true;
    }

    private float fadeEase(long start, long up) {
        return fadeEase(start, up, cinematic() && start == bgFadeAt ? 205 : FADE_MS);
    }

    private static float fadeEase(long start, long up, float duration) {
        float t = Ui.clamp((up - start) / duration);
        return t * t * (3 - 2 * t);
    }

    private static int mix(int a, int b, float f) {
        int r = Math.round(((a >> 16) & 255) * (1 - f) + ((b >> 16) & 255) * f);
        int g = Math.round(((a >> 8) & 255) * (1 - f) + ((b >> 8) & 255) * f);
        int bl = Math.round((a & 255) * (1 - f) + (b & 255) * f);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    // MARK: - Background

    private final RectF featuredArt = new RectF();

    /** The artwork has its own space next to the copy. Reuse the cached card
     * shader so the transition never decodes or blurs a screen-sized photo. */
    private void drawFeature(Canvas c, float reveal) {
        if (reveal < .002f || cardIndex >= cards.size()) return;
        float fade = bgFadeAt == 0 ? 1 : fadeEase(bgFadeAt, SystemClock.uptimeMillis());
        float page = pickMenu ? Ui.clamp(menu.value) : 0;
        float r = 42*k;
        featuredArt.set(Gallery.ART_LEFT*k, Gallery.ART_TOP*k, Gallery.RIGHT*k, Gallery.ART_BOTTOM*k);
        featuredArt.offset(0, (h*.5f-featuredArt.centerY())*page - 112*k*(1-reveal));
        tmp.set(featuredArt);
        tmp.offset(0,12*k);
        shadowDeep.setColor(Ui.alpha(0x22000000,reveal));
        shadows.drawCached(c,tmp,r,DEEP_BLUR*k,shadowDeep);
        fill.setShader(null);
        fill.setColor(palette().surface);
        c.drawRoundRect(featuredArt,r,r,fill);
        Recs.Pick pick = cards.get(cardIndex);
        if (pick.sport) {
            Backdrop game = recs.peekBackdrop(pick);
            Recs.Poster preview = recs.peekPoster(pick);
            if (game != null && game.wide != null) coverImage(c, game.wide, game.wideShader, featuredArt, r, 1);
            else if (preview != null) coverImage(c, preview.bitmap, preview.shader, featuredArt, r, 1);
            if (reveal < 1) {
                fill.setColor(Ui.alpha(palette().background,1-reveal));
                c.drawRoundRect(featuredArt,r,r,fill);
            }
            return;
        }
        boolean hasArt = bgTo != null && bgTo.wide != null;
        if (!hasArt) {
            Recs.Poster small = recs.peekPoster(cards.get(cardIndex));
            if (small != null && !cards.get(cardIndex).sport)
                coverImage(c,small.bitmap,small.shader,featuredArt,r,1);
        }
        if (fade < 1 && bgFrom != null && bgFrom.wide != null)
            coverImage(c,bgFrom.wide,bgFrom.wideShader,featuredArt,r,hasArt ? 1 : 1-fade);
        if (hasArt) coverImage(c,bgTo.wide,bgTo.wideShader,featuredArt,r,fade);
        if (reveal < 1) {
            fill.setColor(Ui.alpha(palette().background,1-reveal));
            c.drawRoundRect(featuredArt,r,r,fill);
        }
    }

    private HomeBanner banner;
    private Recs.Pick pendingBanner;
    private String bannerPackage;
    private long bannerFade;
    private final Runnable loadBanner = this::loadHomeBanner;
    private final Paint wash = new Paint(Paint.FILTER_BITMAP_FLAG);

    private void queueBanner() {
        handler.removeCallbacks(loadBanner);
        pendingBanner = null;
        if (running && homeTab() && !gridOpen && shelfIndex < shelf.size())
            handler.postDelayed(loadBanner, banner == null ? 0 : 155);
    }

    private void loadHomeBanner() {
        if (!running || !homeTab() || gridOpen || shelfIndex >= shelf.size()) return;
        bannerPackage = shelf.get(shelfIndex).pkg;
        pendingBanner = recs.bannerMovie(bannerPackage);
        if (pendingBanner == null) return;
        finishBanner(recs.backdrop(pendingBanner));
    }

    private void finishBanner(Backdrop ready) {
        if (ready == null || ready.wide == null || pendingBanner == null) return;
        Recs.Pick pick = pendingBanner;
        pendingBanner = null;
        if (!homeTab() || gridOpen || shelfIndex >= shelf.size()) return;
        HomeApps.Item app = shelf.get(shelfIndex);
        String offer = BannerPolicy.match(app.pkg,pick.pkg,pick.where);
        if (offer == null || !app.pkg.equals(bannerPackage)) return;
        if (banner != null && banner.art == ready && app.pkg.equals(banner.pkg)) return;
        banner = new HomeBanner(ready,pick,app.pkg,app.label == null ? app.key : app.label,offer);
        bannerFade = SystemClock.uptimeMillis();
        sky.invalidate();
        wake();
    }

    // Blend the already blurred colours at 48x27, then submit one opaque background
    // instead of two translucent full-screen images plus a clear on every frame.
    private static final int WASH_W = Backdrop.FW/4, WASH_H = Backdrop.FH/4;
    private final int[] washPixels = new int[WASH_W*WASH_H];
    private Bitmap washImage;
    private int[] washFrom, washTo;
    private float washFade, washStrength;
    private int washBase;

    private int[] washSource(Backdrop b) {
        return b == null ? null : nightTarget ? b.nightFrost : b.light;
    }

    private void drawCinemaBackground(Canvas c) {
        float reveal = Ui.clamp(browse.value);
        int base = palette().background;
        if (homeTab() || cards.isEmpty()) {
            c.drawColor(base);
            if (!homeTab() || banner == null) return;
            float alpha = (1-reveal)*(1-Ui.clamp(expanded.value));
            if (bannerFade != 0) alpha *= fadeEase(bannerFade,SystemClock.uptimeMillis(),220);
            banner.draw(c,k,palette(),alpha);
            return;
        }
        int[] from = washSource(bgFrom), to = washSource(bgTo);
        if (from == null && to == null) {
            c.drawColor(base);
            return;
        }
        float fade = bgFadeAt == 0 ? 1 : fadeEase(bgFadeAt,SystemClock.uptimeMillis());
        float strength = reveal*.82f;
        if (washImage == null) {
            washImage = Bitmap.createBitmap(WASH_W,WASH_H,Bitmap.Config.ARGB_8888);
            washImage.setHasAlpha(false);
        }
        if (from != washFrom || to != washTo || fade != washFade || base != washBase || strength != washStrength) {
            int n = 0;
            for (int y=2; y<Backdrop.FH; y+=4) {
                for (int x=2; x<Backdrop.FW; x+=4) {
                    int i = y*Backdrop.FW+x;
                    int a = from == null ? base : from[i], b = to == null ? base : to[i];
                    washPixels[n++] = mix(base,fade==1 ? b : mix(a,b,fade),strength);
                }
            }
            washImage.setPixels(washPixels,0,WASH_W,0,0,WASH_W,WASH_H);
            washFrom = from;
            washTo = to;
            washFade = fade;
            washBase = base;
            washStrength = strength;
        }
        c.drawBitmap(washImage,null,screen,wash);
    }

    LauncherPalette palette() { return LauncherPalette.of(nightTarget); }

    private void drawSky(Canvas c) {
        if (cinematic()) {
            drawCinemaBackground(c);
            drawFeature(c, Ui.clamp(browse.value));
            if (drawer.value > 0) {
                cinema.mono.controls(c, Ui.clamp(drawer.value), tone(0xe4eeeeee,0xc9090909),
                        tone(L_INK,WHITE), topClockText);
            }
            if (sheet.value > 0) {
                c.drawColor(Ui.alpha(palette().background,Ui.clamp(sheet.value)));
            }
            return;
        }
        drawLightSky(c);
    }

    /** Blends a color on top (the drawer's veil) as part of drawing the image, without another layer. */
    private android.graphics.ColorFilter veil(float amount, int color) {
        if (amount <= 0.002f) return null;
        amount = Math.round(amount * 255) / 255f;
        if (amount == veilAmount && color == veilColor) return veilFilter;
        veilAmount = amount;
        veilColor = color;
        float keep = 1 - amount;
        return veilFilter = new android.graphics.ColorMatrixColorFilter(new float[] {
            keep, 0, 0, 0, ((color >> 16) & 255) * amount,
            0, keep, 0, 0, ((color >> 8) & 255) * amount,
            0, 0, keep, 0, (color & 255) * amount,
            0, 0, 0, 1, 0});
    }

    private void drawImage(Canvas c, Bitmap image, float alpha) {
        if (image == null || alpha <= 0.004f) return;
        imagePaint.setAlpha(Math.round(255 * Math.min(1, alpha)));
        c.drawBitmap(image, null, screen, imagePaint);
    }

    // MARK: - Hero

    private static void text(Canvas c, String s, float x, float y, Paint p, int color, float alpha) {
        if (s == null || s.isEmpty()) return;
        p.setColor(Ui.alpha(color, alpha));
        c.drawText(s, x, y, p);
    }

    // MARK: - Corner capsule: time and weather (when the hero shows a recommendation) and icon-only buttons

    /** Live TV, the inputs with a device on, All Apps and Settings. */
    private static List<HomeApps.Item> statusList(Context c) {
        List<HomeApps.Item> list = new ArrayList<>();
        list.addAll(HomeApps.shortcuts(c));
        list.add(HomeApps.settings());
        return list;
    }

    private void setStatusItems(List<HomeApps.Item> list) {
        boolean same = list.size() == statusItems.size();
        for (int i = 0; same && i < list.size(); i++) same = list.get(i).key.equals(statusItems.get(i).key);
        String focusedKey = statusIndex < statusItems.size() ? statusItems.get(statusIndex).key : null;
        statusItems = list;
        if (!same || statusFocus.length != list.size()) {
            statusFocus = new Spring[list.size()];
            statusRects = new RectF[list.size()];
            int index = Math.min(statusIndex, Math.max(0, list.size() - 1));
            for (int i = 0; i < statusFocus.length; i++) {
                statusFocus[i] = new Spring(0.26f, 0.85f, 0);
                statusRects[i] = new RectF();
                if (list.get(i).key.equals(focusedKey)) index = i;   // a device came on: keep focus on the same button
            }
            statusIndex = index;
            if (zone == Z_STATUS && list.isEmpty()) zone = Z_SHELF;
            aim(statusFocus, zone == Z_STATUS ? statusIndex : -1, true);   // only the capsule's springs
            statusDirty = true;
        }
        layoutStatus();
    }

    private boolean showInfo() {
        return hero != null && !hero.clock;
    }

    private void layoutStatus() {
        if (capsuleText == null) return;
        int n = statusItems.size();
        float b = BUTTON * k, gap = 4 * k, pad = 6 * k;
        float info = 0;
        if (showInfo()) {
            info = 26 * k + capsuleText.measureText(clockText);
            HomeData.Weather wx = data.weather;
            if (!Double.isNaN(wx.temp) && Prefs.weather()) {
                info += 22 * k + Symbols.width(getContext(), Symbols.weather(wx.code, wx.isDay), 24 * k) + 8 * k
                        + capsuleText.measureText(HomeData.degrees(wx.temp));
            }
            info += 22 * k;
        }
        capsuleInfoW = info;
        float buttons = n * b + Math.max(0, n - 1) * gap;
        float right = CONTENT_R * k, top = CAPSULE_TOP * k;
        float left = right - pad - buttons - (info > 0 ? info + 12 * k : pad);
        capsuleRect.set(left, top, right, top + CAPSULE_H * k);
        float x = right - pad - buttons, cy = capsuleRect.centerY();
        for (int i = 0; i < n; i++) {
            statusRects[i].set(x, cy - b / 2, x + b, cy + b / 2);
            x += b + gap;
        }
        statusDirty = true;
    }

    // MARK: - Quotes and shelf

    private void setShelf(List<HomeApps.Item> list) {
        wake();
        cancelReorder(true);    // the list changed under the move (an app installed or removed)
        tileShaders = new LinearGradient[0];
        boolean same = list.size() == shelf.size();
        for (int i = 0; same && i < list.size(); i++) same = list.get(i).key.equals(shelf.get(i).key);
        shelf = list;
        if (!same || tileFocus.length != list.size()) {
            tileFocus = new Spring[list.size()];
            tileSlide = new Spring[list.size()];
            tileRects = new RectF[list.size()];
            for (int i = 0; i < tileFocus.length; i++) {
                tileFocus[i] = useCinema ? new Spring(.29f, .72f, 0) : new Spring(.235f, .84f, 0);
                tileSlide[i] = new Spring(.24f, .92f, 0);
                tileRects[i] = new RectF();
            }
            shelfIndex = Math.min(shelfIndex, Math.max(0, list.size() - 1));
            retarget(true);
            layoutShelf();
        }
        tilesDirty = true;
        platter.invalidate();
    }

    private void layoutAppRows() {
        float top = AppRows.REST + (AppRows.OPEN-AppRows.REST)*Ui.clamp(expanded.value)
                - appScroll.value*AppRows.STRIDE;
        for (int i=0; i<tileRects.length; i++) {
            float left = Gallery.ROW_LEFT + (i%AppRows.COLS)*Gallery.STEP;
            float y = top + (i/AppRows.COLS)*AppRows.STRIDE;
            tileRects[i].set(left*k, y*k, (left+AppRows.WIDTH)*k, (y+AppRows.HEIGHT)*k);
            snap(tileRects[i]);
        }
    }

    private void layoutShelf() {
        if (cinematic()) { layoutAppRows(); return; }
        int n = Math.min(shelf.size(), shelfVisible);
        float pad = SHELF_PAD * k, gap = (cinematic() ? Gallery.GAP : TILE_GAP) * k;
        // Personal: the glass, not the tiles, sits on the margins (MARGIN to CONTENT_R) like the title, tabs and cards;
        // the tiles keep its padding inside, room enough for the focused one to grow without crossing them.
        float full = (CONTENT_R - MARGIN) * k - 2 * pad;
        // Tiles in the TV banners' own 16:9, so an app's art is never stretched; never taller than L_TILE_H. The glass
        // keeps its bottom edge, so with more apps it only gets lower. A full shelf (personal: 6 bigger apps) spans the
        // content's width instead.
        float fill = (full - Math.max(0, n - 1) * gap) / Math.max(1, n);
        float tw = cinematic() ? Gallery.WIDTH * k
                : n >= shelfVisible ? fill : Math.min(L_TILE_H * 16f / 9 * k, fill);
        float th = cinematic() ? Gallery.HEIGHT * k : tw * 9f / 16;
        float width = n * tw + Math.max(0, n - 1) * gap, left = (w - width) / 2f;
        float top = cinematic() ? 837*k - th/2 : (L_PLATTER_TOP + L_TILE_H) * k - th;
        platterRect.set(left - pad, top, left + width + pad, top + th + 2 * pad);
        snap(platterRect);
        shelfFirst = Math.max(0, Math.min(shelfFirst, shelf.size() - n));
        float x = left - shelfFirst * (tw + gap), y = top + pad;
        for (int i = 0; i < shelf.size(); i++) {
            tileRects[i].set(x, y, x + tw, y + th);
            snap(tileRects[i]);
            x += tw + gap;
        }
        crispLogos.clear();
    }

    /** Scrolls the shelf, one app at a time, so the focused app is shown: the tiles slide there (unless `snap`). */
    private void revealShelf(boolean snap) {
        if (cinematic()) {
            boolean open = homeTab() && zone == Z_SHELF && gridOpen;
            if (!open) gridOpen = false;
            int start = open ? AppRows.first(shelfIndex, shelf.size(), shelfFirst/AppRows.COLS) : 0;
            shelfFirst = start*AppRows.COLS;
            if (expanded.target != (open ? 1 : 0)) statusDirty = motionDirty = true;
            expanded.target = open ? 1 : 0;
            appScroll.target = start;
            if (snap) {
                expanded.snap(expanded.target);
                appScroll.snap(start);
                layoutAppRows();
                tilesDirty = motionDirty = true;
            }
            return;
        }
        int n = Math.min(shelf.size(), shelfVisible);
        int first = Math.max(0, Math.min(Math.max(shelfFirst, shelfIndex - n + 1), Math.min(shelfIndex, shelf.size() - n)));
        if (first == shelfFirst || tileRects.length == 0) return;
        float dx = (shelfFirst - first) * (cinematic() ? Gallery.STEP*k : tileRects[0].width() + TILE_GAP * k);
        for (int i = 0; i < tileRects.length; i++) {
            tileRects[i].offset(dx, 0);
            if (!snap && i < tileSlide.length) tileSlide[i].value -= dx;
        }
        shelfFirst = first;
        tilesDirty = true;
        if (snap) return;
        reorderAnim = true;   // the same slides as moving an app
        wake();
    }

    /** Shelf layer: the glass bar and its shadow (it only changes with the background). */
    private void drawPlatter(Canvas c) {
        if (cinematic()) {
            if (shelf.size() > AppRows.COLS) cinema.mono.appsHint(c);
            return;
        }
        if (shelf.isEmpty()) return;
        float radius = (TILE_RADIUS + SHELF_PAD) * k;
        tmp.set(platterRect);
        tmp.offset(0, 18 * k);
        shadow.setColor(tone(0x1F000000, 0x1A000000));
        shadows.drawCached(c, tmp, radius, SHADOW_BLUR * k, shadow);
        // White glass by day; smoked glass at night. Personal: at night a quiet one (more smoke, so the photo's colour
        // doesn't tint it brown; a soft rim and little lift), so the shelf doesn't read as a big outlined box.
        scene.liquid(c, platterRect, radius, tone(glassLight(), SMOKE), tone(0.42f, 0.38f), tone(0.03f, 0.02f),
                tone(30, 30) * k, tone(22, 14) * k, tone(0.65f, 0.18f), tone(1f, 0.6f));
    }

    /** The quotes row's text and sizes, for one set of coins, prices and text size. */
    private final class Quotes {
        final int[] coins;
        final double[] prices;
        final float size, cap, halfCap;
        final String[] values;
        final float[] glyphs, widths;

        Quotes(int[] coins, double[] all, Paint text) {
            this.coins = coins;
            size = text.getTextSize();
            cap = Ui.cap(text);
            halfCap = Ui.halfCap(text);
            int n = coins.length;
            prices = new double[n];
            values = new String[n];
            glyphs = new float[n];
            widths = new float[n];
            for (int i = 0; i < n; i++) {
                prices[i] = all[coins[i]];
                values[i] = HomeData.compact(prices[i]);
                glyphs[i] = Glyphs.width(getContext(), HomeData.COINS[coins[i]], cap);
                widths[i] = text.measureText(values[i]);
            }
        }

        boolean matches(int[] now, double[] all, float textSize) {
            if (now != coins || textSize != size) return false;
            for (int i = 0; i < coins.length; i++) if (Double.compare(all[coins[i]], prices[i]) != 0) return false;
            return true;
        }
    }

    private Quotes quotes;
    // What's playing, cut to fit the tab row and the clock's row: once per title, never while drawing.
    private String playingTab, playingClock;
    private float playingTabWidth, playingTabCap, playingClockCap;
    private final RectF barRect = new RectF();
    // The bars bounce for a few seconds when the title changes, then stand still: bouncing all along redrew the top
    // layer 10 times a second (~8% of a core on a Skyworth's Cortex-A55), the still screen nothing.
    private static final long BAR_FRAME_MS = 100, BARS_BOUNCE_MS = 3000;
    private long barsUntil;
    private String shownTitle;   // kept while the screen is hidden: showing it again with the same title is no change
    private final Runnable bars = new Runnable() {
        @Override public void run() {
            if (!running || playingTab == null) return;
            heroDirty = true;
            wake();
            if (SystemClock.uptimeMillis() < barsUntil) handler.postDelayed(this, BAR_FRAME_MS);
        }
    };

    private void bounceBars() {
        handler.removeCallbacks(bars);
        if (playingTab == null) return;
        barsUntil = SystemClock.uptimeMillis() + BARS_BOUNCE_MS;
        handler.post(bars);
    }

    /** What's playing changed (or stopped). */
    private void onPlaying() {
        fitPlaying();
        heroDirty = true;
        wake();
        // Only a new title bounces the bars and is said to TalkBack: not a subtitle some players rewrite every second (the
        // time), and not the same title again when the screen shows.
        String title = playing.title, now = playing.text;
        if (title != null && now != null && running && playingTab != null && !title.equals(shownTitle)) {
            shownTitle = title;
            bounceBars();
            if (readerOn()) announceForAccessibility(Ui.trf("Now playing: {what}", "what", now.replace(" · ", ", ")));
        }
    }

    /**
     * A screen reader is on (TalkBack, or another service that speaks): only then is a new title announced. Other
     * accessibility services (a button mapper, a sleep timer) would get the announcement too, for nothing.
     */
    private boolean readerOn() {
        AccessibilityManager am = getContext().getSystemService(AccessibilityManager.class);
        return am != null && am.isEnabled()
                && !am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isEmpty();
    }

    private void fitPlaying() {
        String now = playing.text;
        if (now == null || lQuote == null) {
            playingTab = playingClock = null;
            return;
        }
        fitPaint.set(lQuote);
        playingTab = TextUtils.ellipsize(now, fitPaint, 640 * k, TextUtils.TruncateAt.END).toString();
        playingTabWidth = lQuote.measureText(playingTab);
        playingTabCap = Ui.cap(lQuote);
        playingClockCap = Ui.cap(lClockQuote);
        fitPaint.set(lClockQuote);
        playingClock = TextUtils.ellipsize(now, fitPaint, (CONTENT_R - MARGIN - 60) * k, TextUtils.TruncateAt.END).toString();
    }

    /** Coin logo + price in the configured currency, in a row at the right end of the tab bar. */
    private void drawQuotes(Canvas c) {
        boolean clock = clockMode();
        // Left of the round buttons, in their row: the shelf's glass is narrower and centred with few apps.
        float right = (lightButtons.size() <= firstRound() - TABS ? CONTENT_R * k : topRects[firstRound()].left - 28 * k);
        applyTone();
        Paint text = clock ? lClockQuote : lQuote;
        // The corner buttons' names appear in this row: the quotes fade out while one of them has focus.
        float fade = 1;
        for (int i = firstRound(); i < TABS + lightButtons.size() && !clock; i++) fade = Math.min(fade, 1 - Ui.clamp(topFocus[i].value));
        if (fade <= 0.01f) return;
        int textColor = text.getColor();
        text.setColor(Ui.alpha(cinematic() ? palette().ink : textColor, fade));
        // What an app is playing takes the quotes' place while it plays.
        String line = clock ? playingClock : playingTab;
        if (line != null) {
            float cap = clock ? playingClockCap : playingTabCap, gap = cap * 0.6f;
            float base = clock ? L_QUOTES_BASE * k : (cinematic() ? 146 : L_TABBAR_TOP + L_TABBAR_H / 2) * k + cap / 2;
            float x = clock ? MARGIN * k : right - playingTabWidth - gap - NowPlaying.barsWidth(cap);
            NowPlaying.drawBars(c, x, base, cap, text, SystemClock.uptimeMillis() < barsUntil, barRect);
            c.drawText(line, x + NowPlaying.barsWidth(cap) + gap, base, text);
            text.setColor(textColor);
            return;
        }
        // Personal: no coins on the tab row (the clock took the corner); the drawer's card still has them.
        if (!clock) { text.setColor(textColor); return; }
        // One read of the list, so n always matches the coins drawn below.
        int[] coins = HomeData.active();
        int n = coins.length;
        if (n == 0) { text.setColor(textColor); return; }
        // Measured once per set of prices: this row is redrawn on every frame of the cards' focus animation, and
        // measuring text there cost ~3 ms a frame on a Mi Box 3.
        Quotes q = quotes;
        if (q == null || !q.matches(coins, data.prices, text.getTextSize())) {
            q = quotes = new Quotes(coins, data.prices, text);
        }
        float base = L_QUOTES_BASE * k;
        float cap = q.cap, gap = 8 * k, spacing = 32 * k;
        float total = spacing * (n - 1);
        for (int i = 0; i < n; i++) total += q.glyphs[i] + gap + q.widths[i];
        float x = MARGIN * k;
        int coinColor = text.getColor();
        for (int i = 0; i < n; i++) {
            Glyphs.coin(getContext(), c, HomeData.COINS[coins[i]], x + q.glyphs[i] / 2, base - cap / 2, cap, coinColor);
            x += q.glyphs[i] + gap;
            c.drawText(q.values[i], x, base, text);
            x += q.widths[i] + spacing;
        }
        text.setColor(textColor);
        String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
        if (stale.isEmpty()) return;
        c.drawText(stale, x - spacing + 24 * k + staleQuote.measureText(stale), base, staleQuote);
    }

    private void drawAppRows(Canvas c) {
        float progress = Ui.clamp(expanded.value);
        int end = progress < .001f ? Math.min(AppRows.COLS, shelf.size()) : shelf.size();
        int selected = zone == Z_SHELF ? shelfIndex : -1;
        c.save();
        // Keep the next row below the viewport during expansion and at rest.
        c.clipRect(0, 151*k, w, progress < .001f ? h : (1020-58*progress)*k);
        for (int i=0; i<end; i++) {
            RectF rect = tileRects[i];
            if (rect.top > h || rect.bottom < 140*k) continue;
            float f = Ui.clamp(tileFocus[i].value);
            if (f > .01f) cinema.mono.halo(c,rect,tileSlide[i].value,f);
        }
        for (int i=0; i<end; i++) {
            if (i != selected && tileRects[i].top <= h && tileRects[i].bottom >= 140*k) drawApp(c,i);
        }
        if (selected >= 0 && selected < end) drawApp(c,selected);
        int rows = (shelf.size()+AppRows.COLS-1)/AppRows.COLS;
        if (rows > AppRows.ROWS && progress > .01f) {
            float rail = 692*k, grip = rail*AppRows.ROWS/rows;
            float y = AppRows.OPEN*k, start = y+(rail-grip)*Ui.clamp(appScroll.value/(rows-AppRows.ROWS));
            fill.setShader(null);
            fill.setColor(Ui.alpha(tone(0x18000000,0x33ffffff),progress));
            c.drawRoundRect(1860*k,y,1866*k,y+rail,3*k,3*k,fill);
            fill.setColor(Ui.alpha(tone(0xa0161616,0xb0ffffff),progress));
            c.drawRoundRect(1860*k,start,1866*k,start+grip,3*k,3*k,fill);
        }
        c.restore();
    }

    private void drawApp(Canvas c, int i) {
        c.save();
        c.translate(tileSlide[i].value,0);
        if (i==liftIndex) c.rotate(wiggle*moveLift.value,tileRects[i].centerX(),tileRects[i].centerY());
        drawShelfTile(c,i);
        c.restore();
    }

    private void drawTiles(Canvas c) {
        if (cinematic()) { drawAppRows(c); return; }
        // The focused one last: it grows over its neighbors without being covered by them.
        int top = -1;
        float most = 0.02f;
        for (int i = 0; i < shelf.size(); i++) {
            if (tileFocus[i].value > most) {
                most = tileFocus[i].value;
                top = i;
            }
        }
        if (liftIndex >= 0 && liftIndex < shelf.size() && moveLift.value > 0.02f) top = liftIndex;
        int last = Math.min(shelf.size(), shelfFirst + shelfVisible);
        // Scrolling, tiles slide in and out through the glass's sides (only those that show any part are drawn). Only
        // then: on a shelf that fits, the clip would cut the end tiles' shadows in a straight line.
        boolean scrolls = shelf.size() > shelfVisible;
        // The spotlight is under all the tiles and extends past the rail's clipping edges.
        if (cinematic()) {
            for (int i=0; i<shelf.size(); i++) {
                float f = Ui.clamp(tileFocus[i].value);
                if (f > .01f) cinema.mono.halo(c, tileRects[i], i < tileSlide.length ? tileSlide[i].value : 0, f);
            }
        }
        if (scrolls) {
            c.save();
            float inset = cinematic() ? 2*k : 0;
            c.clipRect(platterRect.left+inset, 0, platterRect.right-inset, h);
        }
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < shelf.size(); i++) {
                if ((pass == 0) == (i == top)) continue;
                float slid = i < tileSlide.length ? tileSlide[i].value : 0;
                // A spring may settle just short of zero and the tile rim extends half a pixel.
                if (Math.abs(slid) < 2*k && (i < shelfFirst || i >= last)) continue;
                if (tileRects[i].right + slid <= platterRect.left || tileRects[i].left + slid >= platterRect.right) continue;
                // Moving apps: the tile slides from where it was and the lifted one wiggles (only then: no extra work
                // otherwise).
                float dx = i < tileSlide.length ? tileSlide[i].value : 0;
                float angle = i == liftIndex ? wiggle * moveLift.value : 0;
                if (dx == 0 && angle == 0) {
                    drawShelfTile(c, i);
                    continue;
                }
                c.save();
                c.translate(dx, 0);
                c.rotate(angle, tileRects[i].centerX(), tileRects[i].centerY());
                drawShelfTile(c, i);
                c.restore();
            }
        }
        if (scrolls) c.restore();
        // More apps than fit: a small arrow inside the glass's edge on each side that has more, where no tile reaches
        // even focused (inside the screen's safe area).
        float cy = platterRect.centerY(), size = 28 * k;
        float inset = cinematic() ? 0 : 14*k;
        int ink = cinematic() ? 0xbe161616 : tone(0x99000000, 0xCCFFFFFF);
        if (last < shelf.size()) Symbols.draw(getContext(), c, "chevron_right", platterRect.right - inset, cy, size, ink);
        if (shelfFirst > 0) {
            c.save();
            c.scale(-1, 1, platterRect.left + inset, cy);
            Symbols.draw(getContext(), c, "chevron_right", platterRect.left + inset, cy, size, ink);
            c.restore();
        }
    }

    /**
     * App icon like the ones in the tvOS 27 Dock: the brand color edge to edge (a soft gradient) with the logo.
     * Focused: it grows 20% from the center, with a deep shadow (it "rises" toward the viewer) and a subtle glow at the
     * top. No border and no reflection, as Apple does it.
     */
    private void drawShelfTile(Canvas c, int i) {
        HomeApps.Item it = shelf.get(i);
        // Lifted to be moved: a little bigger than focused, with a deeper shadow.
        float l = i == liftIndex ? Math.max(0, moveLift.value) : 0;
        float f = tileFocus[i].value, fc = Ui.clamp(f), s = 1 + FOCUS_GROW * f + LIFT_GROW * l;
        RectF base = tileRects[i];
        float bw = base.width(), bh = base.height(), r0 = TILE_RADIUS * k;
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        float r = r0 * s;
        if (cinema != null) {
            cell.set(base);
            // A small lift on adjacent apps follows focus without crossing the row boundary.
            float near = 0;
            if (i%AppRows.COLS > 0) near += Ui.clamp(tileFocus[i-1].value);
            if (i%AppRows.COLS < AppRows.COLS-1 && i+1<tileFocus.length) near += Ui.clamp(tileFocus[i+1].value);
            // Shift the remaining cards in this row as focus grows into the 30 px gap.
            float push = 0;
            int start = i - i%AppRows.COLS;
            for (int j=start; j<Math.min(start+AppRows.COLS,tileFocus.length); j++) {
                if (j != i) push += (j<i ? 1 : -1)*Ui.clamp(tileFocus[j].value);
            }
            float rise = fc * (2-fc);
            float grow = .146f*Math.max(0,f) + .032f*near + .04f*l;
            cell.inset(-bw*grow/2, -bh*grow/2);
            cell.offset(18*k*push, -(15*rise+4*near)*k);
            cinema.mono.tile(c,cell,fc*fc*(3-2*fc),23*k*(1+grow));
            cinema.mono.mark(c,it,cell,fc);
            return;
        }
        // Shadow at the resting icon size, enlarged by the transform (so the blur stays cached): short at rest, deep
        // and lower when focused.
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (4 + 14 * f + 6 * l) * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.14f, 0.3f) + tone(0.18f, 0.3f) * fc + 0.14f * Ui.clamp(l)));
        shadows.drawCached(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        int[] style = TILE_STYLE.get(it.key);
        if (it.logo != null && style != null) {
            if (tileShaders.length != shelf.size() || tileShaderH != bh) {
                tileShaders = new LinearGradient[shelf.size()];
                tileShaderH = bh;
                tileGlow = new LinearGradient(0, -bh / 2, 0, 0, 0x14FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
            }
            if (tileShaders[i] == null) {
                tileShaders[i] = new LinearGradient(0, -bh / 2, 0, bh / 2, style[0], style[1], Shader.TileMode.CLAMP);
            }
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            tileFill.setShader(tileShaders[i]);
            tileFill.setAlpha(255);
            c.drawRoundRect(tmp, r0, r0, tileFill);
            if (fc > 0.01f) {
                tileFill.setShader(tileGlow);
                tileFill.setAlpha(Math.round(255 * fc));
                c.drawRoundRect(tmp, r0, r0, tileFill);
                tileFill.setAlpha(255);
            }
            tileFill.setShader(null);
            c.restore();
            drawLogo(c, it, cell, s, style[2]);
        } else if (it.logo != null) {
            tileFill.setShader(null);
            tileFill.setColor(0xFF161618);
            c.drawRoundRect(cell, r, r, tileFill);
            drawLogo(c, it, cell, s, 0);
        } else {
            if (it.tile != null) roundImage(c, it.tile, it.tileShader, cell, r);
        }
    }

    /**
     * `image` stretched over `cell`, with corners of radius `r`: the shader of an anti-aliased rounded rectangle. A
     * clipPath there isn't anti-aliased on some GPUs (stair-stepped corners on a MediaTek TV), and on Android 8 to 11 it
     * cost a mask on every frame of a focus animation (measured on a Mi Box 3: most of a 49 ms frame). `shader` is the
     * image's own, made with it (HomeApps.Item, Backdrop) and dropped with it; the canvas does the scaling, so drawing
     * changes nothing in it and allocates nothing.
     */
    private void roundImage(Canvas c, Bitmap image, BitmapShader shader, RectF cell, float r) {
        float sx = cell.width() / image.getWidth(), sy = cell.height() / image.getHeight();
        c.save();
        c.translate(cell.left, cell.top);
        c.scale(sx, sy);
        imageFill.setShader(shader);
        c.drawRoundRect(0, 0, image.getWidth(), image.getHeight(), r / sx, r / sy, imageFill);
        imageFill.setShader(null);
        c.restore();
    }

    /** The image cropped at the center to the cell's shape (not stretched), at `alpha`. */
    private void coverImage(Canvas c, Bitmap image, BitmapShader shader, RectF cell, float r, float alpha) {
        float iw = image.getWidth(), ih = image.getHeight();
        float sw = Math.min(iw, cell.width() / cell.height() * ih), sl = (iw - sw) / 2;
        // Personal: a cell wider than the image cuts its height (a little above the middle) instead of stretching it.
        float sh = Math.min(ih, cell.height() / cell.width() * iw), st = (ih - sh) * 0.35f;
        float sx = cell.width() / sw, sy = cell.height() / sh;
        c.save();
        c.translate(cell.left, cell.top);
        c.scale(sx, sy);
        c.translate(-sl, -st);
        imageFill.setShader(shader);
        imageFill.setAlpha(Math.round(255 * alpha));
        c.drawRoundRect(sl, st, sl + sw, st + sh, r / sx, r / sy, imageFill);
        imageFill.setAlpha(255);
        imageFill.setShader(null);
        c.restore();
    }

    /**
     * Logo at its "optical" size (all with the same amount of ink, plus each one's own adjustment, never past 80% × 62%
     * of the tile), centered and already filtered down to the focused tile size and to the resting one: focused or at
     * rest it is drawn pixel for pixel, without resampling (on a 720p UI, shrinking at draw time made it look jagged).
     */
    private void drawLogo(Canvas c, HomeApps.Item it, RectF box, float s, int mode) {
        boolean rest = s < 1 + FOCUS_GROW / 2;
        Bitmap logo = crispLogo(it, mode == 2 && it.logoDark != null, rest);
        if (logo == null) return;
        float scale = rest ? s : s / (1 + FOCUS_GROW);
        float dw = logo.getWidth() * scale, dh = logo.getHeight() * scale;
        float left = box.centerX() - dw / 2, top = box.centerY() - dh / 2;
        if (rest ? Math.abs(scale - 1) < 0.002f : scale > 0.998f) {
            left = Math.round(left);
            top = Math.round(top);
        }
        tmp.set(left, top, left + dw, top + dh);
        bitmapPaint.setColorFilter(mode == 1 ? whiteLogo : null);
        c.drawBitmap(logo, null, tmp, bitmapPaint);
        bitmapPaint.setColorFilter(null);

    }

    private Bitmap crispLogo(HomeApps.Item it, boolean dark, boolean rest) {
        Bitmap src = dark ? it.logoDark : it.logo;
        if (tileRects.length == 0) return src;
        String key = it.key + "@" + System.identityHashCode(src) + "@" + Math.round(tileRects[0].width()) + (rest ? "@rest" : "");
        Bitmap cached = crispLogos.get(key);
        if (cached != null) return cached;
        float bw = tileRects[0].width() * (1 + FOCUS_GROW), bh = tileRects[0].height() * (1 + FOCUS_GROW);
        float lw = src.getWidth(), lh = src.getHeight();
        float scale = (float) Math.sqrt(bw * bh * 0.085f / (lw * lh * Math.max(0.08f, it.logoInk))) * it.logoScale;
        scale = Math.min(scale, Math.min(bw * 0.76f / lw, bh * 0.58f / lh));
        if (rest) scale /= 1 + FOCUS_GROW;
        Bitmap out = Ui.downscale(src, Math.round(lw * scale), Math.round(lh * scale));
        crispLogos.put(key, out);
        return out;
    }

    // MARK: - Bottom drawer

    private static List<HomeApps.Item> drawerList(Context c) {
        List<HomeApps.Item> list = HomeApps.allInputs(c);
        list.addAll(HomeApps.drawerShortcuts(c));
        return list;
    }

    private void setDrawerItems(List<HomeApps.Item> list) {
        int inputs = 0;
        while (inputs < list.size() && (list.get(inputs).kind == HomeApps.INPUT || list.get(inputs).kind == HomeApps.LIVE_TV)) inputs++;
        boolean same = list.size() == drawerItems.size();
        for (int i = 0; same && i < list.size(); i++) {
            same = list.get(i).key.equals(drawerItems.get(i).key) && list.get(i).connected == drawerItems.get(i).connected;
        }
        drawerItems = list;
        drawerInputs = inputs;
        if (drawerFocus.length != list.size()) {
            drawerFocus = new Spring[list.size()];
            drawerRects = new RectF[list.size()];
            for (int i = 0; i < drawerFocus.length; i++) {
                drawerFocus[i] = new Spring(0.28f, 0.85f, 0);
                drawerRects[i] = new RectF();
            }
            drawerIndex = Math.min(drawerIndex, Math.max(0, list.size() - 1));
            retarget(true);
        }
        layoutDrawer();
        if (!same) drawerDirty = true;
    }

    private void layoutDrawer() {
        int n = drawerItems.size();
        float left = MARGIN * k, right = CONTENT_R * k;
        float gap = 18 * k, groupGap = 56 * k;
        int groups = drawerInputs > 0 && drawerInputs < n ? 2 : 1;
        float tw = Math.min(230 * k, (right - left - Math.max(0, n - groups) * gap - (groups - 1) * groupGap) / Math.max(1, n));
        float x = left, top = ROW_TOP * k;
        for (int i = 0; i < n; i++) {
            if (i == drawerInputs && i > 0) x += groupGap - gap;
            drawerRects[i].set(x, top, x + tw, top + ROW_H * k);
            snap(drawerRects[i]);
            x += tw + gap;
        }
        float cardsTop = CARDS_TOP * k, split = left + (right - left) * 0.585f;
        boolean wx = Prefs.weather() || casaOn(), qt = Devices.supported();   // personal: the Devices card in the quotes' place
        // A card that is off gives its room to the other one.
        weatherCard.set(left, cardsTop, qt ? split - 16 * k : right, cardsTop + CARDS_H * k);
        quotesCard.set(wx ? split + 16 * k : left, cardsTop, right, cardsTop + CARDS_H * k);
        snap(weatherCard);
        snap(quotesCard);
        // The symbols at their sizes at rest and focused: drawing them never scales one.
        for (HomeApps.Item it : drawerItems) {
            Symbols.warm(getContext(), it.symbol, 34 * k);
            Symbols.warm(getContext(), it.symbol, 34 * k * 1.07f);
        }
        Symbols.warmWeather(getContext(), 52 * k);
        Symbols.warmWeather(getContext(), 30 * k);
        Symbols.warm(getContext(), "sunrise", 22 * k);
        Symbols.warm(getContext(), "sunset", 22 * k);
        for (String sym : new String[] {"headphones", "speaker", "gamepad", "keyboard", "mouse", "bluetooth", "lightbulb"}) {
            Symbols.warm(getContext(), sym, 40 * k);
        }
        drawerDirty = true;
    }

    private void openDrawer() {
        if (drawerItems.isEmpty()) return;
        drawerOpen = true;
        drawer.target = 1;
        zone = Z_DRAWER;
        drawerIndex = shelf.isEmpty() ? 0 : nearest(drawerRects, tileRects[shelfIndex].centerX());
        for (int i = 0; i < drawerFocus.length; i++) drawerFocus[i].snap(i == drawerIndex ? 1 : 0);
        drawerDirty = true;
        handler.removeCallbacks(devicesTick);
        handler.post(devicesTick);
    }

    private void closeDrawer() {
        handler.removeCallbacks(devicesTick);
        drawerOpen = false;
        drawer.target = 0;
        zone = Z_SHELF;
        for (Spring f : drawerFocus) f.snap(0);   // the drawer goes away: its focus doesn't need to animate
        if (!cinematic() && !shelf.isEmpty() && drawerIndex < drawerRects.length) shelfIndex = nearest(tileRects, drawerRects[drawerIndex].centerX());
    }

    /** Color for the drawer's text and symbols: dark by day, white at night. */
    private int drawerInk(float alpha) {
        return Ui.alpha(tone(L_INK, 0xFFFFFFFF), alpha);
    }

    /** Glass for a drawer card or button: white by day, smoked at night (both during the transition). */
    private void drawerGlass(Canvas c, RectF r, float radius, float lightTint, int shadowColor, float drop) {
        float dk = dark();
        if (cinematic()) {
            cinema.mono.panel(c,r,radius,dk);
            return;
        }
        if (dk < 0.999f) {
            tmp.set(r);
            tmp.offset(0, drop);
            shadow.setColor(Ui.alpha(shadowColor, 1 - dk));
            shadows.drawCached(c, tmp, radius, SHADOW_BLUR * k, shadow);
            scene.glass(c, r, radius, glassLight(), lightTint, 0, 0, 0.02f, 1, 1 - dk);
        }
        if (dk > 0.001f) scene.glass(c, r, radius, SMOKE, 0.4f, 0, 0, 0.02f, 1, dk);
    }

    private void drawerCard(Canvas c, RectF r) {
        drawerGlass(c, r, 30 * k, 0.72f, 0x1A000000, 10 * k);
    }

    private void drawDrawer(Canvas c) {
        if (drawerItems.isEmpty()) return;
        rowTitle.setColor(tone(L_DIM, 0xB3FFFFFF));
        cardTitle.setColor(tone(L_DIM, 0xB3FFFFFF));
        cardText.setColor(drawerInk(0.95f));
        cardDim.setColor(tone(L_DIM, 0xADFFFFFF));
        cardDimRight.setColor(tone(L_FAINT, 0x99FFFFFF));
        bigTemp.setColor(drawerInk(1));
        hourPaint.setColor(tone(L_DIM, 0xADFFFFFF));
        hourTemp.setColor(drawerInk(0.95f));
        dayLow.setColor(tone(L_DIM, 0xADFFFFFF));
        pricePaint.setColor(drawerInk(0.95f));
        float titleBase = ROW_TITLE * k;
        if (drawerInputs > 0) c.drawText(Ui.tr("Inputs"), drawerRects[0].left + 4 * k, titleBase, rowTitle);
        if (drawerInputs < drawerItems.size()) c.drawText(Ui.tr("Shortcuts"), drawerRects[drawerInputs].left + 4 * k, titleBase, rowTitle);
        int top = -1;
        for (int i = 0; i < drawerItems.size(); i++) if (drawerFocus[i].value > 0.02f && (top < 0 || drawerFocus[i].value > drawerFocus[top].value)) top = i;
        for (int i = 0; i < drawerItems.size(); i++) if (i != top) drawDrawerTile(c, i);
        if (top >= 0) drawDrawerTile(c, top);
        if (casaOn()) drawCasaCard(c, weatherCard);
        else if (Prefs.weather()) drawWeatherCard(c, weatherCard);
        if (Devices.supported()) drawDevicesCard(c, quotesCard);
    }

    /** Square drawer button: symbol and name; an input with no device is dimmed. Focused: white, with dark text. */
    private void drawDrawerTile(Canvas c, int i) {
        HomeApps.Item it = drawerItems.get(i);
        float f = Ui.clamp(drawerFocus[i].value), s = 1 + 0.07f * f;
        RectF base = drawerRects[i];
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - base.width() * s / 2, cy - base.height() * s / 2, cx + base.width() * s / 2, cy + base.height() * s / 2);
        float r = 20 * k * s;
        if (f > 0.01f) {
            tmp.set(cell);
            tmp.offset(0, 12 * k * f);
            shadow.setColor(Ui.alpha(0xFF000000, 0.45f * f));
            shadows.draw(c, tmp, r, SHADOW_BLUR * k, shadow);
        }
        if (f < 0.99f) drawerGlass(c, cell, r, 0.7f, 0x14000000, 6 * k);
        if (f > 0.01f) {
            fill.setShader(null);
            fill.setColor(Ui.alpha(WHITE, f));
            c.drawRoundRect(cell, r, r, fill);
        }
        boolean off = it.kind == HomeApps.INPUT && !it.connected;
        int ink = blend(tone(off ? 0xFF8E8E93 : L_INK, off ? 0x6BFFFFFF : 0xF2FFFFFF), INK, f);
        Symbols.draw(getContext(), c, it.symbol, cx, cell.top + cell.height() * 0.4f, 34 * k * s, ink);
        drawerLabel.setColor(ink);
        drawerLabel.setTextSize(23 * k * s);
        float room = cell.width() - 16 * k, wide = drawerLabel.measureText(it.label);
        // A long name ("Home Settings", an input you renamed) shrinks a little before it gets cut.
        if (wide > room) drawerLabel.setTextSize(Math.max(18 * k * s, 23 * k * s * room / wide));
        fitPaint.set(drawerLabel);
        String label = TextUtils.ellipsize(it.label, fitPaint, room, TextUtils.TruncateAt.END).toString();
        c.drawText(label, cx, cell.top + cell.height() * 0.8f, drawerLabel);
        drawerLabel.setTextSize(23 * k);
    }

    private int deviceCount() {
        return Devices.list().size();
    }

    @Override public void onCasa() {
        onDevices();
    }

    @Override public void onDevices() {
        int n = deviceCount();
        if (zone == Z_DEVICES && n == 0) {
            zone = Z_DRAWER;
            retarget(false);
        }
        deviceIndex = Math.max(0, Math.min(deviceIndex, n - 1));
        drawerDirty = true;
        wake();
    }

    /** First device shown: the card holds DEVICE_SLOTS, and scrolls to keep the focused one in view. */
    private int deviceFirst() {
        int n = deviceCount();
        return Math.max(0, Math.min(deviceIndex - (DEVICE_SLOTS - 1), n - DEVICE_SLOTS));
    }

    private float deviceCenter(int i) {
        RectF r = quotesCard;
        float slot = (r.width() - 40 * k) / DEVICE_SLOTS;
        return r.left + 20 * k + slot * (i - deviceFirst() + 0.5f);
    }

    /**
     * Personal: the paired Bluetooth devices, like the Mac's Batteries widget: a ring per device (the battery when it
     * tells, else full while connected), its symbol inside, the name and the state under it. OK connects or
     * disconnects; pairing stays in the TV's settings.
     */
    private void drawDevicesCard(Canvas c, RectF r) {
        drawerCard(c, r);
        float x = r.left + 34 * k, right = r.right - 34 * k;
        boolean here = zone == Z_DEVICES && !sheetOpen;
        c.drawText(Ui.tr("Devices"), x, r.top + 54 * k, cardTitle);
        List<Devices.Device> list = Devices.list();
        String problem = Devices.problem();
        if (!problem.isEmpty()) c.drawText(problem, right, r.top + 54 * k, cardDimRight);
        if (list.isEmpty()) {
            if (problem.isEmpty()) c.drawText(Ui.tr("Pair a device in the TV's settings."), x, r.top + 130 * k, cardDim);
            return;
        }
        deviceName.setColor(drawerInk(0.95f));
        deviceStatus.setColor(tone(L_DIM, 0xADFFFFFF));
        int first = deviceFirst();
        float slot = (r.width() - 40 * k) / DEVICE_SLOTS, d = 112 * k, cy = r.top + 80 * k + d / 2;
        for (int i = first; i < list.size() && i < first + DEVICE_SLOTS; i++) {
            Devices.Device dev = list.get(i);
            boolean focused = here && i == deviceIndex;
            float cx = deviceCenter(i), rr = d / 2 * (focused ? 1.07f : 1);
            deviceCircle.set(cx - rr, cy - rr, cx + rr, cy + rr);
            if (focused) {
                tmp.set(deviceCircle);
                tmp.offset(0, 10 * k);
                shadow.setColor(0x73000000);
                shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
                fill.setShader(null);
                fill.setColor(WHITE);
                c.drawOval(deviceCircle, fill);
            }
            float inset = ring.getStrokeWidth() / 2 + 2 * k;
            deviceCircle.inset(inset, inset);
            ring.setColor(focused ? 0x1F000000 : tone(0x1A000000, 0x2EFFFFFF));
            c.drawOval(deviceCircle, ring);
            boolean busy = dev.state != Devices.IDLE;
            if (dev.connected || busy) {
                float level = busy ? 0.25f : dev.battery >= 0 ? Math.max(0.04f, dev.battery / 100f) : 1;
                int color = busy ? tone(L_DIM, 0xCCFFFFFF)
                        : dev.battery >= 0 && dev.battery <= 20 ? tone(0xFFD70015, DOWN_COLOR) : tone(0xFF248A3D, UP_COLOR);
                ring.setColor(color);
                c.drawArc(deviceCircle, -90, 360 * level, false, ring);
            }
            int ink = focused ? INK : dev.connected ? drawerInk(0.95f) : tone(0xFF8E8E93, 0x80FFFFFF);
            Symbols.draw(getContext(), c, dev.symbol, cx, cy, 40 * k, ink);
            float room = slot - 16 * k;
            fitPaint.set(deviceName);
            String name = TextUtils.ellipsize(dev.name, fitPaint, room, TextUtils.TruncateAt.END).toString();
            c.drawText(name, cx, cy + d / 2 + 42 * k, deviceName);
            c.drawText(dev.status(), cx, cy + d / 2 + 74 * k, deviceStatus);
        }
    }

    // MARK: - Casa card (personal)

    private static boolean casaOn() {
        return !Casa.rooms().isEmpty();
    }

    private static int casaChipCount() {
        return Casa.rooms().size() + Casa.scenes().size();
    }

    private Casa.Room casaRoom() {
        List<Casa.Room> rooms = Casa.rooms();
        return rooms.get(Math.min(casaRoomIndex, rooms.size() - 1));
    }

    /** ◀ ▶ on a slider: 5% of brightness, or a step along the colour strip (holding the key keeps going). */
    private void adjustCasa(int dx) {
        Casa.Room room = casaRoom();
        int bright = room.bright(), colour = room.colour();
        if (casaRow == 1) bright = Math.max(10, Math.min(1000, (bright <= 10 && dx > 0 ? 0 : bright) + dx * 50));
        else colour = Math.max(0, Math.min(1000, colour + dx * 20));
        Casa.adjust(room, bright, colour, this);
        drawerDirty = true;
        wake();
    }

    private static String colourName(int c) {
        if (c <= 300) return c < 90 ? "Quente" : c < 210 ? "Neutra" : "Fria";
        float h = (c - 300) * 360f / 700f;
        return h < 18 ? "Vermelho" : h < 45 ? "Laranja" : h < 70 ? "Amarelo" : h < 165 ? "Verde" : h < 200 ? "Ciano"
                : h < 255 ? "Azul" : h < 290 ? "Roxo" : h < 340 ? "Rosa" : "Vermelho";
    }

    /** The lamps: the room and preset chips on top, then Brilho and Cor as glowing bars with a knob. */
    private void drawCasaCard(Canvas c, RectF r) {
        drawerCard(c, r);
        List<Casa.Room> rooms = Casa.rooms();
        List<Casa.Scene> scenes = Casa.scenes();
        Casa.Room room = casaRoom();
        boolean here = zone == Z_CASA && !sheetOpen;
        float x = r.left + 30 * k, right = r.right - 30 * k;
        // Chips
        float cy = r.top + 64 * k, ch = 58 * k, cx = x;
        int n = rooms.size() + scenes.size();
        for (int i = 0; i < n; i++) {
            boolean isRoom = i < rooms.size();
            Casa.Room rm = isRoom ? rooms.get(i) : null;
            String label = isRoom ? rm.chip() : scenes.get(i - rooms.size()).label;
            float icon = isRoom ? 40 * k : 0;
            float w = casaChipText.measureText(label) + 44 * k + icon;
            if (i < casaChipX.length) casaChipX[i] = cx + w / 2;
            boolean focused = here && casaRow == 0 && casaChip == i;
            cell.set(cx, cy - ch / 2, cx + w, cy + ch / 2);
            fill.setShader(null);
            fill.setColor(focused ? WHITE : tone(0x12000000, 0x1CFFFFFF));
            c.drawRoundRect(cell, ch / 2, ch / 2, fill);
            int ink = focused ? INK : drawerInk(0.95f);
            float tx = cx + 22 * k;
            if (isRoom) {
                boolean lit = rm.on() && rm.reachable();
                float dot = 15 * k, dx = tx + dot;
                fill.setColor(lit ? rm.argb() : tone(0x1F000000, 0x2EFFFFFF));
                c.drawCircle(dx, cy, dot, fill);
                Symbols.draw(getContext(), c, "lightbulb", dx, cy, 22 * k, lit ? 0xE61C1C1E : ink);
                tx += icon;
            }
            casaChipText.setColor(ink);
            c.drawText(label, tx, cy + Ui.halfCap(casaChipText), casaChipText);
            cx += w + 12 * k;
        }
        // Sliders
        float l = x + 110 * k, rr = right - 120 * k;
        if (colourStrip == null || colourStripL != l || colourStripR != rr) {
            int[] colors = new int[11];
            float[] stops = new float[11];
            for (int i = 0; i < 4; i++) {   // warm to cold white
                colors[i] = Casa.argb(i * 100);
                stops[i] = i * 0.1f;
            }
            for (int i = 0; i < 7; i++) {   // the hue circle, red to red
                colors[4 + i] = Casa.argb(300 + Math.round(i * 700 / 6f));
                stops[4 + i] = 0.3f + i * 0.7f / 6f + (i == 0 ? 0.001f : 0);
            }
            colourStrip = new LinearGradient(l, 0, rr, 0, colors, stops, Shader.TileMode.CLAMP);
            colourStripL = l;
            colourStripR = rr;
        }
        int light = room.argb();
        boolean on = room.on() && room.reachable();
        int dim = blend(0xFF1C1C1E, light, 0.12f);
        Shader brightness = new LinearGradient(l, 0, rr, 0, dim, light, Shader.TileMode.CLAMP);
        casaSlider(c, "Brilho", room.percent() + "%", on ? room.bright() / 1000f : 0, r.top + 160 * k, x, l, rr, right,
                brightness, light, here && casaRow == 1);
        casaSlider(c, "Cor", colourName(room.colour()), room.colour() / 1000f, r.top + 238 * k, x, l, rr, right,
                colourStrip, light, here && casaRow == 2);
    }

    private void casaSlider(Canvas c, String label, String value, float pos, float y, float x, float l, float rr,
                            float right, Shader track, int knob, boolean focused) {
        casaLabel.setColor(focused ? drawerInk(1) : tone(L_DIM, 0xB3FFFFFF));
        c.drawText(label, x + 4 * k, y + Ui.halfCap(casaLabel), casaLabel);
        float th = (focused ? 18 : 10) * k;
        cell.set(l, y - th / 2, rr, y + th / 2);
        fill.setShader(track);
        fill.setColor(focused ? 0xFFFFFFFF : 0xD9FFFFFF);
        c.drawRoundRect(cell, th / 2, th / 2, fill);
        fill.setShader(null);
        float kx = l + Math.max(0, Math.min(1, pos)) * (rr - l), kr = (focused ? 21 : 15) * k;
        fill.setColor(0x40000000);
        c.drawCircle(kx, y + 3 * k, kr, fill);
        fill.setColor(WHITE);
        c.drawCircle(kx, y, kr, fill);
        fill.setColor(knob);
        c.drawCircle(kx, y, kr - 5 * k, fill);
        casaValue.setColor(focused ? drawerInk(0.95f) : tone(L_DIM, 0xADFFFFFF));
        c.drawText(value, right, y + Ui.halfCap(casaValue), casaValue);
    }

    /** Weather for your location: now (large), the next 6 hours or 5 days, and sunrise and sunset. */
    private void drawWeatherCard(Canvas c, RectF r) {
        drawerCard(c, r);
        if (Ui.LEGACY) weatherSnapshot.draw(c, r, drawerCardsKey(), cc -> drawWeather(cc, r));
        else drawWeather(c, r);
    }

    private void drawWeather(Canvas c, RectF r) {
        refreshDrawerText();
        float x = r.left + 34 * k;
        c.drawText(weatherTitle, x, r.top + 54 * k, cardTitle);
        HomeData.Weather wx = textWeather;
        if (Double.isNaN(wx.temp)) {
            c.drawText(Ui.tr("No weather data right now."), x, r.top + 120 * k, cardDim);
            return;
        }
        String symbol = Symbols.weather(wx.code, wx.isDay);
        float sw = Symbols.width(getContext(), symbol, 52 * k);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, r.top + 132 * k, 52 * k, drawerInk(0.95f));
        c.drawText(nowTemp, x + sw + 18 * k - Ui.leftBearing(bigTemp, nowTemp), r.top + 170 * k, bigTemp);
        c.drawText(HomeData.condition(wx.code, wx.isDay), x, r.top + 220 * k, cardText);
        c.drawText(highLow, x, r.top + 258 * k, cardDim);
        float split = r.left + 392 * k;
        fill.setShader(null);
        fill.setColor(tone(0x1A000000, 0x24FFFFFF));
        c.drawRoundRect(split - k, r.top + 34 * k, split + k, r.bottom - 34 * k, k, k, fill);
        float hx = split + 30 * k;
        if (textDays) {
            float hw = (r.right - 30 * k - hx) / 5;
            for (int i = 0; i < wx.days.size() && i < 5; i++) {
                float hc = hx + hw * (i + 0.5f);
                c.drawText(dayText[i], hc, r.top + 96 * k, hourPaint);
                Symbols.draw(getContext(), c, Symbols.weather(wx.dayCode.get(i), true), hc, r.top + 142 * k, 30 * k, drawerInk(0.9f));
                // The high, then the low dimmed, centered together (closer than the next day, so the pairs read apart).
                float maxW = hourTemp.measureText(dayMaxText[i]), minW = dayLow.measureText(dayMinText[i]), gap = 6 * k;
                float left = hc - (maxW + gap + minW) / 2;
                c.drawText(dayMaxText[i], left + maxW / 2, r.top + 196 * k, hourTemp);
                c.drawText(dayMinText[i], left + maxW + gap + minW / 2, r.top + 196 * k, dayLow);
            }
        } else {
            float hw = (r.right - 30 * k - hx) / 6;
            for (int i = 0; i < wx.hours.size() && i < 6; i++) {
                float hc = hx + hw * (i + 0.5f);
                c.drawText(hourText[i], hc, r.top + 96 * k, hourPaint);
                Symbols.draw(getContext(), c, Symbols.weather(wx.hourCode.get(i), wx.hourDay.get(i)), hc, r.top + 142 * k, 30 * k, drawerInk(0.9f));
                c.drawText(hourTempText[i], hc, r.top + 196 * k, hourTemp);
            }
        }
        float sx = hx, base = r.top + 258 * k;
        if (wx.sunrise != 0) sx = sunItem(c, "sunrise", sunriseText, sx, base) + 36 * k;
        if (wx.sunset != 0) sunItem(c, "sunset", sunsetText, sx, base);
    }

    private void refreshDrawerText() {
        HomeData.Weather wx = data.weather;
        boolean settings = Prefs.version != textPrefs || !Ui.language.equals(textLanguage);
        textPrefs = Prefs.version;
        textLanguage = Ui.language;
        if (wx != textWeather || settings) {
            textWeather = wx;
            weatherTitle = Prefs.city().isEmpty() ? Ui.tr("Weather") : Prefs.city();
            nowTemp = HomeData.degrees(wx.temp);
            highLow = HomeData.highLow(wx, "   ");
            textDays = Prefs.forecast().equals("days") && !wx.days.isEmpty();   // no days yet (an older forecast, offline): the hours
            for (int i = 0; textDays && i < wx.days.size() && i < 5; i++) {
                dayText[i] = HomeData.weekday(wx.days.get(i));
                dayMaxText[i] = HomeData.degrees(wx.dayMax.get(i));
                dayMinText[i] = HomeData.degrees(wx.dayMin.get(i));
            }
            for (int i = 0; !textDays && i < wx.hours.size() && i < 6; i++) {
                hourText[i] = HomeData.hour(wx.hours.get(i));
                hourTempText[i] = HomeData.degrees(wx.hourTemp.get(i));
            }
            sunriseText = Ui.trf("Sunrise {time}", "time", Ui.time(wx.sunrise));
            sunsetText = Ui.trf("Sunset {time}", "time", Ui.time(wx.sunset));
        }
        long minute = System.currentTimeMillis() / 60_000;
        if (data.pricesAt != textPricesAt || minute != textMinute || settings) {
            textPricesAt = data.pricesAt;
            textMinute = minute;
            String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
            staleText = stale.isEmpty() ? Ui.tr("24h change") : Ui.trf("quotes|{ago}", "ago", stale);
            for (int i = 0; i < HomeData.COINS.length; i++) {
                priceText[i] = HomeData.brl(data.prices[i]);
                changeText[i] = HomeData.change(data.changes[i]);
            }
        }
    }

    private float sunItem(Canvas c, String symbol, String label, float x, float base) {
        float size = 22 * k, sw = Symbols.width(getContext(), symbol, size);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, base - Ui.halfCap(cardDim), size, tone(L_DIM, 0xB3FFFFFF));
        c.drawText(label, x + sw + 10 * k, base, cardDim);
        return x + sw + 10 * k + cardDim.measureText(label);
    }

    /** Prices in the configured currency with the 24 h change (green/red, like Apple's Stocks app). */
    private void drawQuotesCard(Canvas c, RectF r) {
        drawerCard(c, r);
        if (Ui.LEGACY) quotesSnapshot.draw(c, r, drawerCardsKey(), cc -> drawPrices(cc, r));
        else drawPrices(c, r);
    }

    /**
     * What the drawer cards show depends on: the data, the settings, the language, day or night, and the minute (the
     * sunrise and sunset, "12 min ago").
     */
    private String drawerCardsKey() {
        return data.weatherAt + "|" + data.pricesAt + "|" + Prefs.version + "|" + Ui.language + "|"
                + Float.floatToIntBits(dark()) + "|" + System.currentTimeMillis() / 60_000;
    }

    /**
     * Android 8 to 11: a drawer card's content (its text and symbols, not its glass) kept as a bitmap. The drawer is
     * redrawn on every frame of its focus animation, and laying that text out again took ~15 ms a frame on a Mi Box 3.
     */
    private static final class Snapshot {
        private Bitmap bitmap;
        private String key = "";

        void draw(Canvas c, RectF r, String key, Consumer<Canvas> content) {
            int left = Math.round(r.left), top = Math.round(r.top);
            int w = Math.max(1, Math.round(r.right) - left), h = Math.max(1, Math.round(r.bottom) - top);
            if (bitmap == null || bitmap.getWidth() != w || bitmap.getHeight() != h) {
                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                this.key = "";
            }
            if (!key.equals(this.key)) {
                bitmap.eraseColor(0);
                Canvas cc = new Canvas(bitmap);
                cc.translate(-left, -top);
                content.accept(cc);
                this.key = key;
            }
            c.drawBitmap(bitmap, left, top, null);
        }
    }

    private final Snapshot weatherSnapshot = new Snapshot(), quotesSnapshot = new Snapshot();

    private void drawPrices(Canvas c, RectF r) {
        float x = r.left + 34 * k, right = r.right - 34 * k;
        refreshDrawerText();
        c.drawText(Ui.tr("Crypto"), x, r.top + 54 * k, cardTitle);
        c.drawText(staleText, right, r.top + 54 * k, cardDimRight);
        float cap = Ui.cap(cardText);
        int[] coins = HomeData.active();
        for (int j = 0; j < coins.length; j++) {
            int i = coins[j];
            float base = r.top + (110 + 52 * j) * k, mid = base - cap / 2;
            float gw = Glyphs.width(getContext(), HomeData.COINS[i], cap);
            Glyphs.coin(getContext(), c, HomeData.COINS[i], x + 14 * k, mid, cap, tone(L_DIM, 0xCCFFFFFF));
            c.drawText(HomeData.coinName(i), x + Math.max(gw, 28 * k) / 2 + 30 * k, base, cardText);
            c.drawText(priceText[i], right - 128 * k, base, pricePaint);
            double change = data.changes[i];
            if (Double.isNaN(change)) continue;
            int color = change >= 0 ? tone(0xFF248A3D, UP_COLOR) : tone(0xFFD70015, DOWN_COLOR);
            tmp.set(right - 108 * k, mid - 17 * k, right, mid + 17 * k);
            fill.setShader(null);
            fill.setColor(Ui.alpha(color, 0.2f));
            c.drawRoundRect(tmp, 17 * k, 17 * k, fill);
            changePaint.setColor(color);
            c.drawText(changeText[i], tmp.centerX(), mid + Ui.halfCap(changePaint), changePaint);
        }
    }

    // MARK: - Focus

    /** Sets the springs' targets from the current focus (snap: no animation). */
    private void retarget(boolean snap) {
        if (trailerFocus && (zone != Z_CARDS || sheetOpen || cardIndex >= cards.size()
                || !Cinema.hasTrailerAction(cards.get(cardIndex)))) focusTrailer(false);
        revealShelf(snap);
        queueBanner();
        float destination = cinematic() && !homeTab() ? 1 : 0;
        if (snap || browse.target != destination) {
            if (snap) browse.snap(destination); else browse.target = destination;
            motionDirty = true;
            sky.invalidate();
        }
        // Only the group whose focus changed is redrawn (moving along the shelf doesn't redraw the hero or capsule).
        boolean tilesChanged = aim(tileFocus, !sheetOpen && zone == Z_SHELF ? shelfIndex : -1, snap);
        boolean statusChanged = aim(statusFocus, !sheetOpen && zone == Z_STATUS ? statusIndex : -1, snap);
        boolean drawerChanged = aim(drawerFocus, !sheetOpen && zone == Z_DRAWER ? drawerIndex : -1, snap);
        boolean heroChanged = heroFocus.target != (!sheetOpen && zone == Z_HERO ? 1 : 0);
        heroFocus.target = !sheetOpen && zone == Z_HERO ? 1 : 0;
        if (snap) heroFocus.snap(heroFocus.target);
        boolean topChanged = aim(topFocus, !sheetOpen && zone == Z_TOP ? topIndex : -1, snap);
        heroChanged |= aim(cardFocus, !sheetOpen && zone == Z_CARDS ? cardIndex : -1, snap) | topChanged;
        // Personal: a card opens only while it has the focus; with the focus elsewhere the row is all posters.
        heroChanged |= aimOpen(snap);
        bindCinema();
        float scrollTo = rowOffset();
        heroChanged |= cardScroll.target != scrollTo;
        cardScroll.target = scrollTo;
        if (snap) cardScroll.snap(scrollTo);
        if (loadingOffers != null && (zone != Z_CARDS || sheetOpen || cardIndex >= cards.size()
                || cards.get(cardIndex) != loadingOffers)) {
            loadingOffers = null;
            offerRequest++;
        }
        if (zone == Z_CARDS && cardIndex < cards.size() && !sheetOpen) {
            rail.remember(tab, cardIndex, Recs.key(cards.get(cardIndex)));
            warmRow();
            if (cardIndex >= cards.size() - 4 && extraCards > 0
                    && (warmedTab != TAB_KIND[tab] || warmedSize != cards.size())) {
                warmedTab = TAB_KIND[tab];
                warmedSize = cards.size();
                recs.prefetch(warmedTab);
            }
        }
        handler.removeCallbacks(bgFollow);
        if (picksMode() && !cards.isEmpty() && (!cinematic() || destination > 0)) {
            if (cinematic()) openSince = SystemClock.uptimeMillis();
            handler.postDelayed(bgFollow, cinematic() ? FOLLOW_MS : BG_FOLLOW_MS);
        }
        heroChanged |= aim(watchFocus, !sheetOpen && zone == Z_WATCH ? watchIndex : -1, snap);
        updateTint();
        // The row scrolls so the focused card is at most the third one on screen.
        float watchTo = Math.max(0, Math.min(watchIndex - 2, watching.size() - 3));
        if (watchScroll.target != watchTo || snap) {
            heroChanged = true;
            if (snap) watchScroll.snap(watchTo); else watchScroll.target = watchTo;
        }
        statusChanged |= topChanged;
        tilesDirty |= snap || tilesChanged;
        statusDirty |= snap || statusChanged;
        heroDirty |= snap || heroChanged;
        drawerDirty |= snap || drawerChanged;
        spoken.focusMoved();
    }

    /**
     * Personal: opens the focused card, and only it. Without its wide image the narrow poster would be blown up to the
     * open card's width, so it waits for it a moment; on the way, the neighbours' are asked for.
     */
    private boolean aimOpen(boolean snap) {
        handler.removeCallbacks(openLate);
        if (cinematic()) {
            openFor = null;
            return false;
        }
        Recs.Pick p = zone == Z_CARDS && cardIndex < cards.size() ? cards.get(cardIndex) : null;
        if (p == null) {
            openFor = null;
            return aim(cardOpen, zone == Z_CARDS ? cardIndex : -1, snap);
        }
        long now = SystemClock.uptimeMillis();
        if (p != openFor) {
            openFor = p;
            openSince = now;
        }
        boolean ready = recs.backdrop(p) != null;
        long left = openSince + OPEN_WAIT - now;
        if (ready || p.backdrop == null || left <= 0 || cardOpen[cardIndex].target == 1) return aim(cardOpen, cardIndex, snap);
        handler.postDelayed(openLate, left);
        return aim(cardOpen, -1, snap);
    }

    // Rapid tab movement should not evict the five lead images with their neighbours.
    private final Runnable warmNeighbors = this::warmAdjacentArt;

    private void warmAdjacentArt() {
        if (!running || zone != Z_CARDS || sheetOpen || menuOpen || !cinematic()
                || cardIndex >= cards.size() || cards.get(cardIndex).sport) return;
        if (cardIndex+1 < cards.size()) recs.backdrop(cards.get(cardIndex+1));
        if (cardIndex > 0) recs.backdrop(cards.get(cardIndex-1));
    }

    private void warmRow() {
        int start = (int) rowOffset();
        for (int i = start; i < Math.min(cards.size(), start + 7); i++) recs.poster(cards.get(i));
        if (cinematic()) {
            handler.removeCallbacks(warmNeighbors);
            if (zone == Z_CARDS && running) handler.postDelayed(warmNeighbors, 320);
            return;
        }
        for (int i = start; i < Math.min(cards.size(),cardIndex+4); i++) recs.backdrop(cards.get(i));
    }

    /** The focused card's image came, or the wait is over. */
    private final Runnable openLate = new Runnable() {
        @Override public void run() {
            if (!running || !aimOpen(false)) return;
            heroDirty = true;
            wake();
        }
    };

    /** Aims a group's springs (only `focused` at 1); returns true if any target changed. */
    private static boolean aim(Spring[] springs, int focused, boolean snap) {
        boolean changed = false;
        for (int i = 0; i < springs.length; i++) {
            float target = i == focused ? 1 : 0;
            changed |= springs[i].target != target;
            springs[i].target = target;
            if (snap) springs[i].snap(target);
        }
        return changed;
    }

    // MARK: - "All Apps" sheet

    private void setOthers(List<HomeApps.Item> list) {
        others = list;
        gridFocus = new Spring[list.size()];
        for (int i = 0; i < gridFocus.length; i++) gridFocus[i] = new Spring(0.3f, 0.82f, 0);
        gridLabels = null;
        gridIndex = Math.min(gridIndex, Math.max(0, list.size() - 1));
        retargetGrid(true);
        gridDirty = true;
    }

    /** All Apps from the remote's button. Coming back from another app, resume() opens it (it closes the sheet). */
    void showAllApps() {
        if (!running) {
            allAppsOnResume = true;
            return;
        }
        reset(false);
        openSheet();
    }

    private boolean allAppsOnResume;

    private void openSheet() {
        if (cinematic()) {
            selectTab(0);
            zone = Z_SHELF;
            gridOpen = true;
            retarget(false);
            wake();
            return;
        }
        sheetOpen = true;
        gridIndex = 0;
        scroll.snap(0);
        retargetGrid(true);
        retarget(false);
        sheet.target = 1;
        gridDirty = true;
    }

    private void closeSheet() {
        sheetOpen = false;
        sheet.target = 0;
        retarget(false);
        if (shelfEdited) {     // the grid was kept as it was while open: apps that went to the shelf leave it now
            shelfEdited = false;
            reload();
        }
    }

    private void retargetGrid(boolean snap) {
        for (int i = 0; i < gridFocus.length; i++) {
            gridFocus[i].target = sheetOpen && i == gridIndex ? 1 : 0;
            if (snap) gridFocus[i].snap(gridFocus[i].target);
        }
        int rows = Math.max(1, (others.size() + COLUMNS - 1) / COLUMNS);
        int visible = Math.min(rows, VISIBLE_ROWS);
        int r = gridIndex / COLUMNS;
        float target = scroll.target;
        if (r < target) target = r;
        else if (r > target + visible - 1) target = r - visible + 1;
        scroll.target = Math.max(0, Math.min(rows - visible, target));
        if (snap) scroll.snap(scroll.target);
        spoken.focusMoved();
    }

    private float gridStride() { return cinema == null ? GRID_ROW : 269; }

    private void drawSheet(Canvas c) {
        c.drawColor(cinema!=null ? palette().background : 0xA8000000);
        sheetTitle.setColor(cinema!=null ? palette().ink : WHITE);
        float shift = scroll.value * gridStride() * k;
        c.drawText(Ui.tr("All Apps"), w / 2f, 124 * k - (cinema==null ? shift : 0), sheetTitle);
        int n = others.size();
        if (gridLabels == null || gridLabels.length != n) {
            gridLabels = new String[n];
            for (int i = 0; i < n; i++) {
                gridLabels[i] = TextUtils.ellipsize(others.get(i).label, gridLabel, (GRID_W - 10) * k, TextUtils.TruncateAt.END).toString();
            }
        }
        float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
        float left = (1920 - gridWidth) / 2 * k;
        float gridTop = GRID_TOP * k;
        if (cinema!=null) {
            int rows=(n+COLUMNS-1)/COLUMNS;
            if (rows>VISIBLE_ROWS) {
                float track=747*k, grip=track*VISIBLE_ROWS/rows;
                float start=gridTop+(track-grip)*Ui.clamp(scroll.value/(rows-VISIBLE_ROWS));
                fill.setShader(null);
                fill.setColor(0x22000000);
                c.drawRoundRect(1844*k,gridTop,1849*k,gridTop+track,3*k,3*k,fill);
                fill.setColor(0xbf000000);
                c.drawRoundRect(1844*k,start,1849*k,start+grip,3*k,3*k,fill);
            }
            c.save();
            c.clipRect(0,159*k,w,985*k);
        }
        for (int i = 0; i < n; i++) {
            int r = i / COLUMNS, col = i % COLUMNS;
            float y = gridTop + r * gridStride() * k - shift;
            if (y > h || y + gridStride() * k < 0) continue;
            float x = left + col * (GRID_W + GRID_GAP) * k;
            gridCell.set(x, y, x + GRID_W * k, y + GRID_H * k);
            float f = gridFocus[i].value;
            drawCard(c, others.get(i), gridCell, GRID_RADIUS * k, f, 0.08f);
            if (sheetOpen && i == gridIndex) focusedCell.set(cell);
            gridLabel.setColor(cinema!=null ? blend(palette().muted, palette().ink, Ui.clamp(f)) : blend(0x99FFFFFF, WHITE, Ui.clamp(f)));
            c.drawText(gridLabels[i], gridCell.centerX(), gridCell.bottom + (40 + 6 * f) * k, gridLabel);
        }
        if (cinema!=null) c.restore();
    }

    /** 16:9 sheet card. Focused (the shelf's subtle focus): it grows, with a shadow, a soft sheen and a thin border. */
    private void drawCard(Canvas c, HomeApps.Item it, RectF base, float radius, float f, float grow) {
        float s = 1 + grow * f;
        float cx = base.centerX(), cy = base.centerY();
        cell.set(cx - base.width() * s / 2, cy - base.height() * s / 2, cx + base.width() * s / 2, cy + base.height() * s / 2);
        float r = radius * s;
        float fc = Ui.clamp(f);
        if (cinema!=null) {
            if (fc>.01f) cinema.mono.halo(c,base,0,fc*.42f);
            cinema.mono.tile(c,cell,fc,Math.min(cell.height()*.24f,36*k*s));
            cinema.mono.mark(c,it,cell,fc);
            return;
        }
        if (f > 0.01f) {
            tmp.set(cell);
            tmp.offset(0, 16 * k * f);
            shadow.setColor(Ui.alpha(0xFF000000, 0.55f * fc));
            shadows.draw(c, tmp, r, SHADOW_BLUR * k, shadow);
        }
        if (it.tile != null) roundImage(c, it.tile, it.tileShader, cell, r);
        if (f > 0.01f) {
            float bh = base.height();
            if (cardSheen == null || cardSheenH != bh) {
                cardSheen = new LinearGradient(0, -bh / 2, 0, 0, 0x1AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                cardSheenH = bh;
            }
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-base.width() / 2, -bh / 2, base.width() / 2, bh / 2);
            sheen.setShader(cardSheen);
            sheen.setAlpha(Math.round(255 * fc));
            c.drawRoundRect(tmp, radius, radius, sheen);
            sheen.setAlpha(255);
            c.restore();
        }
        if (fc < 0.99f) {
            veil.setColor(Ui.alpha(0xFF000000, 0.08f * (1 - fc)));
            c.drawRoundRect(cell, r, r, veil);
        }
        border.setColor(0x14FFFFFF);
        c.drawRoundRect(cell, r, r, border);
        if (f > 0.01f) {
            rim.setShader(null);
            rim.setColor(Ui.alpha(0xFFFFFFFF, 0.4f * fc));
            rim.setStrokeWidth(1.5f * k);
            c.drawRoundRect(cell, r, r, rim);
            rim.setStrokeWidth(2.5f * k);
        }
    }

    // MARK: - Toasts

    void showToast(String text) {
        toasts.add(text);
        announceForAccessibility(text);
        wake();
    }

    /** Advances the toast queue; returns true while a toast fades in or out (animation). */
    private boolean tickToast(long up) {
        if (toast != null && up - toastAt > TOAST_MS) {
            toast = null;
            toastLayer.invalidate();
        }
        if (toast == null && toastPaint != null) {
            String next = toasts.poll();
            if (next != null) {
                toast = layout(next);
                toastAt = up;
            }
        }
        if (toast == null) return false;
        long age = up - toastAt;
        boolean fading = age < 350 || age >= TOAST_MS - 450;
        if (fading) toastLayer.invalidate();
        return fading;
    }

    private float titleRight;   // where the top title ends (0: none), so toasts don't cover it

    private void drawToast(Canvas c) {
        if (toast == null) return;
        float age = (SystemClock.uptimeMillis() - toastAt) / 1000f;
        float a = Math.min(Ui.clamp(age / 0.3f), Ui.clamp((TOAST_MS / 1000f - age) / 0.4f));
        if (a <= 0) return;
        float padX = 28 * k, padY = 18 * k, icon = 26 * k, iconW = Symbols.width(getContext(), "bell", icon);
        float tw = toast.getWidth() + iconW + 16 * k, th = toast.getHeight();
        float toastTop = (cinematic() ? 126 : 64) * k - (1 - a) * 16 * k;
        // Centered, unless that covers the title (a long one, such as Continue Watching): then just right of it.
        float left = cinematic() ? w - MARGIN * k - tw - 2 * padX
                : Math.max((w - tw) / 2f - padX, Math.min(titleRight + 40 * k, w - tw - 2 * padX - MARGIN * k));
        tmp.set(left, toastTop, left + tw + 2 * padX, toastTop + th + 2 * padY);
        int save = c.saveLayerAlpha(tmp.left - 4, tmp.top - 4, tmp.right + 4, tmp.bottom + 4, Math.round(255 * a));
        if (cinematic()) {
            fill.setShader(null);
            fill.setColor(0xF2161616);
            c.drawRoundRect(tmp, 32 * k, 32 * k, fill);
        } else scene.glass(c, tmp, Math.min(tmp.height() / 2, 32 * k), SMOKE, 0.55f, 0, 0, 0.02f, 1);
        Symbols.draw(getContext(), c, "bell", tmp.left + padX + iconW / 2, tmp.centerY(), icon, 0xEBFFFFFF);
        c.translate(tmp.left + padX + iconW + 16 * k, tmp.top + padY);
        toast.draw(c);
        c.restoreToCount(save);
    }

    private StaticLayout layout(String text) {
        int max = Math.round(720 * k);
        int width = (int) Math.min(max, Math.ceil(Layout.getDesiredWidth(text, toastPaint)));
        return StaticLayout.Builder.obtain(text, 0, text.length(), toastPaint, Math.max(1, width))
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build();
    }

    /** New notices from the main process (mode switches, the check after the TV boots): those from the last 24 h. */
    private void checkNotices() {
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            JSONArray list = HomeMode.state(c).optJSONArray("notices");
            if (list == null) return;
            long seen = ui.getLong("seenNotice", 0), newest = seen;
            long cutoff = System.currentTimeMillis() - 24 * 3600_000L;
            final List<String> fresh = new ArrayList<>();
            for (int i = list.length() - 1; i >= 0; i--) {   // the list comes newest first
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                long at = o.optLong("at");
                if (at <= seen || at < cutoff) continue;
                fresh.add(o.optString("text"));
                newest = Math.max(newest, at);
            }
            if (newest > seen) ui.edit().putLong("seenNotice", newest).apply();
            if (!fresh.isEmpty()) handler.post(() -> { for (String t : fresh) showToast(t); });
        });
    }

    // MARK: - Lists (in the background, so returning to the home screen isn't delayed)

    private void reload() {
        final Context c = getContext().getApplicationContext();
        // The shelf and All Apps (100 to 500 ms of package queries on a TV) only when they can have changed.
        long up = SystemClock.uptimeMillis();
        final boolean apps = appsStale || Prefs.version != appsVersion || Ui.generation != appsGeneration
                || up - appsAt > APPS_MAX_AGE_MS;
        if (apps) {
            appsStale = false;
            appsVersion = Prefs.version;
            appsGeneration = Ui.generation;
            appsAt = up;
        }
        LOADER.execute(() -> {
            final List<HomeApps.Item> s = apps ? HomeApps.shelf(c, true) : null;
            final List<HomeApps.Item> st = statusList(c);
            final List<HomeApps.Item> d = useCinema ? null : drawerList(c);
            final List<HomeApps.Item> o = apps ? HomeApps.others(c) : null;
            if (useCinema && apps) HomeApps.appendApps(s, o);
            final List<HomeApps.Item> top = apps ? HomeApps.topButtons() : null;   // they change with Prefs too
            // Only read when it's shown: with the picks or the clock, Continue Watching costs nothing.
            final String mode = Prefs.topContent();
            final boolean allowed = WatchNext.allowed(c);
            final List<WatchNext.Item> w = mode.equals(Prefs.TOP_CONTINUE) ? WatchNext.load(c) : new ArrayList<>();
            handler.post(() -> {
                if (activity.isDestroyed()) return;
                if (top != null) setLightButtons(top);
                setTopContent(mode, w, allowed);
                if (s != null) setShelf(s);
                setStatusItems(st);
                if (d != null) setDrawerItems(d);
                if (o != null && !sheetOpen && !useCinema) setOthers(o);
                else if (o != null && !useCinema) appsStale = true;   // All Apps is open: its list comes next time
                wake();
            });
        });
    }

    /** Apps installed, removed or updated (also while another app is open): the next reload reads them again. */
    private final LauncherApps.Callback packages = new LauncherApps.Callback() {
        @Override public void onPackageAdded(String pkg, UserHandle user) { appsChanged(); }
        @Override public void onPackageRemoved(String pkg, UserHandle user) { appsChanged(); }
        @Override public void onPackageChanged(String pkg, UserHandle user) { appsChanged(); }
        @Override public void onPackagesAvailable(String[] pkgs, UserHandle user, boolean replacing) { appsChanged(); }
        @Override public void onPackagesUnavailable(String[] pkgs, UserHandle user, boolean replacing) { appsChanged(); }
    };

    private void appsChanged() {
        appsStale = true;
        recs.invalidateApps();
        if (running) reloadSoon();
    }

    // MARK: - Keys: only the arrows, OK, Back and Settings (system keys pass through to the system)

    boolean onKey(KeyEvent e) {
        wake();
        if (menuOpen) return menuKey(e);
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (reordering) return reorderKey(e, down);
        if (down) hideRowHint();
        int code = e.getKeyCode();
        if (down && code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER
                && code != KeyEvent.KEYCODE_NUMPAD_ENTER) {
            holdArmed = false;      // another key while OK is held: no move mode, no menu
            handler.removeCallbacks(holdStart);
        }
        switch (code) {
            case KeyEvent.KEYCODE_SEARCH:
            case KeyEvent.KEYCODE_VOICE_ASSIST:
            case KeyEvent.KEYCODE_ASSIST:
                if (sheetOpen || drawerOpen || !picksMode()) return false;
                if (!down && !e.isCanceled()) {
                    activity.startActivity(new Intent(activity, SearchActivity.class)
                            .putExtra("voice",code!=KeyEvent.KEYCODE_SEARCH));
                }
                return true;
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                if (zone != Z_CARDS || drawerOpen || sheetOpen || cards.isEmpty()) return false;
                if (down && e.getRepeatCount() == 0) {
                    int direction = code == KeyEvent.KEYCODE_PAGE_UP ? -1 : 1;
                    if (direction > 0 && cardIndex + cardSlots >= cards.size() && extraCards > 0) {
                        recs.setPages(TAB_KIND[tab], recs.pages(TAB_KIND[tab]) + 1);
                        updateCards();
                    }
                    cardIndex = Math.max(0, Math.min(cards.size() - 1, cardIndex + direction * cardSlots));
                    retarget(false);
                    click.move();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (down) move(-1, 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) move(1, 0);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) move(0, -1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) move(0, 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // Opens on release, and only if the press happened here: the release of an OK pressed inside another
                // app opens nothing.
                // Held (~0.5 s) on a shelf app: move mode; on an app in All Apps: on or off the shelf; on a Continue
                // Watching card: its menu. A timer, since not every remote repeats a held key, or the long-press repeat,
                // whichever comes first; the release after a hold opens nothing.
                if (down) {
                    if (e.getRepeatCount() == 0) {
                        okDown = true;
                        okHeld = false;
                        handler.removeCallbacks(holdStart);
                        holdArmed = sheetOpen ? canToggleShelf(gridIndex) : canReorder() || canHold();
                        if (holdArmed) handler.postDelayed(holdStart, HOLD_MS);
                    } else if (okDown && holdArmed && e.isLongPress()) {
                        hold();
                    }
                } else {
                    holdArmed = false;
                    handler.removeCallbacks(holdStart);
                    if (okDown && !okHeld && !e.isCanceled() && spoken.keyClick()) activate();
                    okDown = okHeld = false;
                }
                return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO:
                if (down && e.getRepeatCount() == 0 && zone == Z_CARDS && !sheetOpen && !drawerOpen && picksMode() && cardIndex < cards.size()) {
                    showMenu();
                    return true;
                }
                return false;
            case KeyEvent.KEYCODE_SETTINGS:
            case KeyEvent.KEYCODE_NOTIFICATION:
                // The remote's Settings button (TCL's sends NOTIFICATION) opens TV Settings, as Hisense's gear does by
                // default; ours stay on the gear on screen. Hisense's gear is a Remote Buttons choice (RemoteKeys); where
                // the system takes the key first, it never gets here.
                if (RemoteKeys.HISENSE) return false;
                if (down && e.getRepeatCount() == 0) HomeApps.open(activity, HomeApps.tvSettings(), this, w / 2, h / 2, 1, 1);
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) back();
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    private void back() {
        if (trailerFocus) { focusTrailer(false); click.move(); return; }
        if (sheetOpen) {
            closeSheet();
        } else if (cinematic()) {
            if (gridOpen) {
                gridOpen = false;
                shelfIndex %= AppRows.COLS;
            } else if (zone == Z_SHELF) return;
            selectTab(0);
            topIndex = 0;
            zone = Z_SHELF;
            retarget(false);
        } else if (picksMode() && picksOn()) {
            // Personal: Back goes to the tabs (the selected one) from anywhere, not to the apps.
            if (zone == Z_TOP && topIndex == tab) return;
            if (zone == Z_DRAWER || zone == WIDGETS || zone == Z_DEVICES || zone == Z_CASA) closeDrawer();
            zone = Z_TOP;
            topIndex = tab;
            retarget(false);
        } else if (zone == Z_DRAWER || zone == WIDGETS || zone == Z_DEVICES || zone == Z_CASA) {
            closeDrawer();
            retarget(false);
        } else if (zone != Z_SHELF) {
            zone = Z_SHELF;
            retarget(false);
        } else {
            return;
        }
        click.move();
    }

    private void move(int dx, int dy) {
        if (sheetOpen) {
            moveGrid(dx, dy);
            return;
        }
        if (trailerFocus) {
            focusTrailer(false);
            if (dy > 0) { click.move(); return; }
        } else if (dy < 0 && zone == Z_CARDS && cinematic() && cardIndex < cards.size()
                && Cinema.hasTrailerAction(cards.get(cardIndex))) {
            focusTrailer(true);
            click.move();
            return;
        }
        if (moveLight(dx, dy)) return;
        switch (zone) {
            case Z_SHELF:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(shelf.size() - 1, shelfIndex + dx));
                    if (next == shelfIndex) return;
                    shelfIndex = next;
                } else if (dy < 0) {
                    if (hero != null && hero.button) {
                        zone = Z_HERO;
                    } else if (!statusItems.isEmpty()) {
                        zone = Z_STATUS;
                        statusIndex = shelf.isEmpty() ? 0 : nearest(statusRects, tileRects[shelfIndex].centerX());
                    } else {
                        return;
                    }
                } else {
                    if (drawerItems.isEmpty()) return;
                    openDrawer();
                }
                break;
            case Z_HERO:
                if (dx != 0) {
                    if (!browse(dx)) return;
                } else if (dy < 0) {
                    if (statusItems.isEmpty()) return;
                    zone = Z_STATUS;
                    statusIndex = 0;
                } else {
                    zone = Z_SHELF;
                }
                break;
            case Z_STATUS:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(statusItems.size() - 1, statusIndex + dx));
                    if (next == statusIndex) return;
                    statusIndex = next;
                } else if (dy > 0) {
                    if (hero != null && hero.button) {
                        zone = Z_HERO;
                    } else {
                        zone = Z_SHELF;
                        if (!shelf.isEmpty()) shelfIndex = nearest(tileRects, statusRects[statusIndex].centerX());
                    }
                } else {
                    return;
                }
                break;
            case Z_DEVICES: {
                int n = deviceCount();
                if (dy < 0 || n == 0) {
                    zone = Z_DRAWER;
                    if (n > 0) drawerIndex = nearest(drawerRects, deviceCenter(deviceIndex));
                } else if (dx < 0 && deviceIndex == 0 && casaOn()) {
                    zone = Z_CASA;
                    casaRow = 0;
                    casaChip = casaChipCount() - 1;
                } else if (dx != 0 && deviceIndex + dx >= 0 && deviceIndex + dx < n) {
                    deviceIndex += dx;
                } else {
                    return;
                }
                drawerDirty = true;
                break;
            }
            case Z_CASA: {
                int chips = casaChipCount();
                if (casaRow == 0) {
                    if (dx > 0 && casaChip + 1 >= chips) {
                        if (!Devices.supported() || deviceCount() == 0) return;
                        zone = Z_DEVICES;
                        deviceIndex = 0;
                    } else if (dx != 0) {
                        int next = casaChip + dx;
                        if (next < 0) return;
                        casaChip = next;
                        if (next < Casa.rooms().size()) casaRoomIndex = next;
                    } else if (dy < 0) {
                        zone = Z_DRAWER;
                        drawerIndex = nearest(drawerRects, casaChipX[Math.min(casaChip, casaChipX.length - 1)]);
                    } else {
                        casaRow = 1;
                    }
                } else if (dx != 0) {
                    adjustCasa(dx);
                    return;
                } else if (dy < 0) {
                    casaRow--;
                } else if (casaRow < 2) {
                    casaRow++;
                } else {
                    return;
                }
                drawerDirty = true;
                break;
            }
            case WIDGETS: {
                List<Integer> on = widgets();
                int at = on.indexOf(widgetIndex);
                if (dy < 0 || at < 0) {
                    zone = Z_DRAWER;
                } else if (dx != 0 && at + dx >= 0 && at + dx < on.size()) {
                    widgetIndex = on.get(at + dx);
                } else {
                    return;
                }
                break;
            }
            default:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(drawerItems.size() - 1, drawerIndex + dx));
                    if (next == drawerIndex) return;
                    drawerIndex = next;
                } else if (dy < 0) {
                    closeDrawer();
                } else if (casaOn() && (!Devices.supported() || deviceCount() == 0
                        || drawerRects[drawerIndex].centerX() < weatherCard.right)) {
                    zone = Z_CASA;
                    casaRow = 0;
                    casaChip = 0;
                    float x = drawerRects[drawerIndex].centerX(), best = Float.MAX_VALUE;
                    for (int i = 0; i < Math.min(casaChipCount(), casaChipX.length); i++) {
                        float dist = Math.abs(casaChipX[i] - x);
                        if (dist < best) { best = dist; casaChip = i; }
                    }
                    if (casaChip < Casa.rooms().size()) casaRoomIndex = casaChip;
                    drawerDirty = true;
                } else if (Devices.supported() && deviceCount() > 0) {
                    zone = Z_DEVICES;
                    deviceIndex = Math.min(deviceIndex, deviceCount() - 1);
                    drawerDirty = true;
                } else if (talkBack() && !widgets().isEmpty()) {
                    // Only with TalkBack: the widgets are there to be read, and this is how it gets to them.
                    zone = WIDGETS;
                    widgetIndex = widgets().get(0);
                } else {
                    return;
                }
                break;
        }
        retarget(false);
        click.move();
    }

    private static int nearest(RectF[] rects, float x) {
        int best = 0;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < rects.length; i++) {
            float d = Math.abs(rects[i].centerX() - x);
            if (d < bestDistance) {
                bestDistance = d;
                best = i;
            }
        }
        return best;
    }

    private void moveGrid(int dx, int dy) {
        int n = others.size();
        if (n == 0) return;
        int r = gridIndex / COLUMNS, col = gridIndex % COLUMNS;
        int rows = (n + COLUMNS - 1) / COLUMNS;
        int next = gridIndex;
        if (dx != 0) {
            int candidate = gridIndex + dx;
            if (candidate >= 0 && candidate < n && candidate / COLUMNS == r) next = candidate;
        } else {
            int targetRow = r + dy;
            if (targetRow >= 0 && targetRow < rows) next = Math.min(n - 1, targetRow * COLUMNS + col);
        }
        if (next == gridIndex) return;
        gridIndex = next;
        retargetGrid(false);
        click.move();
        gridDirty = true;
    }

    private void activate() {
        wake();
        if (reordering) {   // TalkBack's click while moving an app: drop it
            dropReorder();
            return;
        }
        if (menuOpen) {
            pickMenu();
            return;
        }
        HomeApps.Item it;
        RectF r;
        if (!sheetOpen && zone == WIDGETS) return;   // a widget is only read
        if (!sheetOpen && zone == Z_CASA) {
            if (casaRow != 0) return;
            List<Casa.Room> rooms = Casa.rooms();
            click.open();
            if (casaChip < rooms.size()) Casa.toggle(rooms.get(casaChip), this);
            else Casa.apply(casaRoom(), Casa.scenes().get(casaChip - rooms.size()).dps, this);
            return;
        }
        if (!sheetOpen && zone == Z_DEVICES) {
            List<Devices.Device> list = Devices.list();
            if (deviceIndex >= list.size()) return;
            click.open();
            Devices.toggle(getContext(), list.get(deviceIndex), this);
            return;
        }
        if (sheetOpen) {
            if (others.isEmpty()) return;
            it = others.get(gridIndex);
            r = focusedCell;
        } else if (zone == Z_HERO) {
            Recs.Pick p = currentPick();
            if (p == null || p.pkg == null) return;
            if (p.id > 0 && !p.sport && p.app != null && !"plex".equals(p.app)) {
                Recs.Offer offer = new Recs.Offer();
                offer.store = Recs.serviceName(p);
                offer.pkg = p.pkg;
                offer.how = "Assinatura";
                offer.url = p.link;
                click.open();
                resolveOffer(p, offer, true);
                return;
            }
            it = HomeApps.app(p.pkg, Recs.serviceName(p), p.link);
            r = heroButton;
        } else if (zone == Z_STATUS) {
            if (statusItems.isEmpty()) return;
            it = statusItems.get(statusIndex);
            r = statusRects[statusIndex];
        } else if (zone == Z_DRAWER) {
            if (drawerItems.isEmpty()) return;
            it = drawerItems.get(drawerIndex);
            r = drawerRects[drawerIndex];
        } else if (zone == Z_TOP) {
            if (topIndex < TABS) {
                selectTab(topIndex);
                if (homeTab()) {
                    zone = Z_SHELF;
                    retarget(false);
                    click.move();
                } else if (!cards.isEmpty()) {
                    zone = Z_CARDS;
                    retarget(false);
                    click.move();
                }
                return;
            }
            it = lightButtons.get(topIndex - TABS);
            r = topRects[topIndex];
        } else if (zone == Z_WATCH) {
            if (watchIndex >= watching.size()) return;
            click.open();
            openWatching(watching.get(watchIndex));
            return;
        } else if (zone == Z_CARDS) {
            Recs.Pick p = cardIndex < cards.size() ? cards.get(cardIndex) : null;
            if (p != null && p.sport) {
                showSportMenu(p);
                return;
            }
            if (trailerFocus && Cinema.hasTrailerAction(p)) {
                previewTrailer(p);
                return;
            }
            if (p != null && p.id > 0) {   // personal: where to watch, rent or buy it (Plex's own titles open straight)
                if (cinematic()) showPickMenu(p); else openOptions(p);
                return;
            }
            if (p == null || p.pkg == null) return;
            it = HomeApps.app(p.pkg, Recs.serviceName(p), p.link);
            r = cardRects[cardIndex];
        } else {
            if (shelf.isEmpty()) return;
            it = shelf.get(shelfIndex);
            r = tileRects[shelfIndex];
        }
        click.open();
        if (it.kind == HomeApps.ALL_APPS) {
            openSheet();
            return;
        }
        if (it.kind == HomeApps.SEARCH) {   // personal
            try {
                activity.startActivity(new Intent(activity, SearchActivity.class));
            } catch (ActivityNotFoundException | SecurityException e) {
                showToast("Não consegui abrir a busca.");
            }
            return;
        }
        if (cinematic() && (it.kind == HomeApps.INPUTS || it.kind == HomeApps.BLUETOOTH)) {
            quickPanel = new QuickPanel(activity, this, it.kind == HomeApps.BLUETOOTH);
            quickPanel.show(LOADER);
            return;
        }
        if (it.kind == HomeApps.INPUTS) {
            openDrawer();
            for (int i = 0; i < drawerItems.size(); i++) {
                if (drawerItems.get(i).kind == HomeApps.INPUT) {
                    drawerIndex = i;
                    break;
                }
            }
            retarget(false);
            return;
        }
        boolean opened = HomeApps.open(activity, it, this, Math.round(r.left), Math.round(r.top),
                Math.round(r.width()), Math.round(r.height()));
        if (!opened) showToast(Ui.trf("Couldn't open {app}.", "app", it.label));
    }

    // MARK: - Holding OK: All Apps puts the app on the shelf or takes it off; on the shelf, the app is lifted to move;
    // on a Continue Watching card, its menu opens

    private void hold() {
        if (sheetOpen) {
            toggleShelf();
        } else if (canReorder()) {
            startReorder();
        } else if (canHold()) {
            handler.removeCallbacks(holdStart);
            holdArmed = false;
            okDown = false;     // the menu gets keys now: this press's release must not pick an option
            Recs.Pick held = zone == Z_CARDS && picksMode() && cardIndex < cards.size() ? cards.get(cardIndex) : null;
            if (held != null && !held.sport && cinematic()) {
                okHeld = true;
                toggleSaved(held);
                return;
            }
            if (held != null && canRemind(held)) {   // personal: a game to come goes in (or out of) the calendar
                okHeld = true;
                toggleCalendar(held);
                return;
            }
            showMenu();
        }
    }

    /** TalkBack's long click on an app in All Apps (once per press, if the remote's hold also arrives). */
    private void a11yHold() {
        if (SystemClock.uptimeMillis() - toggledAt < 1000) return;
        if (okDown) okHeld = true;     // the remote's release must not open the app
        toggleShelf();
    }

    private boolean canToggleShelf(int i) {
        if (!sheetOpen || i >= others.size()) return false;
        HomeApps.Item it = others.get(i);
        return it.kind == HomeApps.APP && it.pkg != null;
    }

    /** Puts the focused app at the end of the shelf, or takes it off if it's there; a toast says which. */
    private void toggleShelf() {
        handler.removeCallbacks(holdStart);
        holdArmed = false;
        if (!canToggleShelf(gridIndex)) return;
        okHeld = true;
        toggledAt = SystemClock.uptimeMillis();
        final HomeApps.Item it = others.get(gridIndex);
        final Context c = getContext().getApplicationContext();
        click.open();
        LOADER.execute(() -> {
            // On the shelf means shown there: installed and within the limit, as in Settings > Shelf.
            List<String> list = new ArrayList<>(HomeApps.shelfPackages(c));
            PackageManager pm = c.getPackageManager();
            int max = HomeApps.maxShelf(c), shown = 0;
            boolean on = false;
            for (String p : list) {
                if (shown >= max) break;
                if (HomeApps.launchIntent(pm, p) == null) continue;
                shown++;
                on |= p.equals(it.pkg);
            }
            final String text;
            list.remove(it.pkg);
            if (on) {
                text = Ui.trf("Removed from the shelf: {app}", "app", it.label);
            } else {
                if (shown >= max) {
                    handler.post(() -> showToast(Ui.tr("The shelf is full. Make room in TV Launcher › Shelf.")));
                    return;
                }
                list.add(it.pkg);
                text = Ui.trf("Added to the shelf: {app}", "app", it.label);
            }
            Prefs.setShelf(list);   // here, so the next hold reads the new list
            handler.post(() -> {
                shelfEdited = true;
                showToast(text);
                reload();
            });
        });
    }

    // MARK: - Moving apps on the shelf

    private boolean canReorder() {
        if (sheetOpen || zone != Z_SHELF || shelfIndex >= shelf.size() || shelf.size() < 2) return false;
        HomeApps.Item it = shelf.get(shelfIndex);
        return it.kind == HomeApps.APP && it.pkg != null;
    }

    private void startReorder() {
        handler.removeCallbacks(holdStart);
        holdArmed = false;
        if (reordering || !canReorder()) return;
        wake();
        reordering = reorderAnim = okHeld = true;
        reorderOrigin = new ArrayList<>(shelf);
        liftIndex = shelfIndex;
        reorderAt = SystemClock.uptimeMillis();
        moveLift.target = 1;
        click.open();
        showToast(cinematic() && "pt".equals(Ui.language) ? "Setas para mover · OK para soltar · Voltar para cancelar" : Ui.tr("← → to move · OK to drop · Back to cancel"));
        retarget(false);    // TalkBack reads "Moving <app>, position i of n"
    }

    /** Keys while moving an app: nothing else on the home screen gets them (system keys still go to the system). */
    private boolean reorderKey(KeyEvent e, boolean down) {
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down) {
                    int dx = e.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                    if (!cinematic() || AppRows.move(shelfIndex,shelf.size(),dx,0) != shelfIndex) shiftReorder(dx);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down && cinematic()) {
                    int dy = e.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1;
                    int target = AppRows.move(shelfIndex,shelf.size(),0,dy);
                    if (target != shelfIndex) shiftReorder(target-shelfIndex);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                // The press that lifted the app is still held: its repeats and release do nothing; a new press drops it.
                if (down && e.getRepeatCount() == 0) {
                    okDown = okHeld = false;
                    dropReorder();
                } else if (!down) {
                    okDown = okHeld = false;
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) {
                        cancelReorder(false);
                        click.move();
                    }
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    /** Swaps the lifted app with its neighbor; both slide from where they are to their new slots. */
    private void shiftReorder(int dx) {
        int i = shelfIndex, j = i + dx;
        if (j < 0 || j >= shelf.size()) return;
        HomeApps.Item it = shelf.get(i);
        shelf.set(i, shelf.get(j));
        shelf.set(j, it);
        Spring f = tileFocus[i];
        tileFocus[i] = tileFocus[j];
        tileFocus[j] = f;
        Spring s = tileSlide[i];
        tileSlide[i] = tileSlide[j];
        tileSlide[j] = s;
        float d = tileRects[i].left - tileRects[j].left;
        tileSlide[j].value += d;
        tileSlide[i].value -= d;
        if (tileShaders.length == shelf.size()) {
            LinearGradient g = tileShaders[i];
            tileShaders[i] = tileShaders[j];
            tileShaders[j] = g;
        }
        shelfIndex = liftIndex = j;
        if (cinematic()) gridOpen = j >= AppRows.COLS;
        reorderAnim = true;
        wake();
        retarget(false);
        click.move();
    }

    /** OK: drops the app where it is and saves the shelf's new order. */
    private void dropReorder() {
        if (!reordering) return;
        reordering = false;
        moveLift.target = 0;
        boolean changed = false;
        for (int i = 0; i < shelf.size() && !changed; i++) changed = shelf.get(i) != reorderOrigin.get(i);
        reorderOrigin = null;
        click.open();
        retarget(false);
        if (!changed) return;
        final List<String> order = new ArrayList<>();
        for (HomeApps.Item it : shelf) order.add(it.pkg);
        final Context c = getContext().getApplicationContext();
        LOADER.execute(() -> {
            // The saved list may hold more than the shelf shows (apps not installed, past the limit): the shown ones
            // take their new order in the same slots, the others stay where they were.
            List<String> all = HomeApps.shelfPackages(c), out = new ArrayList<>(all);
            int next = 0;
            for (int s = 0; s < out.size() && next < order.size(); s++) {
                if (order.contains(out.get(s))) out.set(s, order.get(next++));
            }
            if (next < order.size()) {
                out = new ArrayList<>(order);
                for (String p : all) if (!order.contains(p)) out.add(p);
            }
            final List<String> save = out;
            handler.post(() -> Prefs.setShelf(save));
        });
    }

    /** Back, or leaving the home screen: the original order comes back (sliding, unless `snap`). */
    private void cancelReorder(boolean snap) {
        if (!reordering && !reorderAnim) return;
        if (reordering) {
            reordering = false;
            moveLift.target = 0;
            int n = shelf.size();
            if (reorderOrigin != null && reorderOrigin.size() == n) {
                HomeApps.Item lifted = shelf.get(shelfIndex);
                Spring[] focus = new Spring[n], slide = new Spring[n];
                LinearGradient[] shaders = tileShaders.length == n ? new LinearGradient[n] : tileShaders;
                for (int a = 0; a < n; a++) {
                    int b = shelf.indexOf(reorderOrigin.get(a));
                    focus[a] = tileFocus[b];
                    slide[a] = tileSlide[b];
                    slide[a].value += tileRects[b].left - tileRects[a].left;
                    if (shaders != tileShaders) shaders[a] = tileShaders[b];
                }
                shelf = reorderOrigin;
                tileFocus = focus;
                tileSlide = slide;
                tileShaders = shaders;
                shelfIndex = liftIndex = shelf.indexOf(lifted);
                if (cinematic()) gridOpen = shelfIndex >= AppRows.COLS;
            }
            reorderOrigin = null;
            retarget(snap);
        }
        if (snap) {
            moveLift.snap(0);
            for (Spring s : tileSlide) s.snap(0);
            wiggle = 0;
            liftIndex = -1;
            reorderAnim = false;
            tilesDirty = true;
        } else {
            wake();
        }
    }

    /** One frame of the move: the slides, the lift and the wiggle. Returns true while any of them moves. */
    private boolean stepReorder(float dt, long up) {
        boolean moving = step(tileSlide, dt) | moveLift.step(dt);
        if (reordering || moveLift.value > 0.001f) {
            wiggle = WIGGLE_DEG * (float) Math.sin((up - reorderAt) * (2 * Math.PI / WIGGLE_MS));
            moving = true;
        } else {
            wiggle = 0;
        }
        reorderAnim = moving;
        return moving;
    }

    // MARK: - TalkBack: every reachable item as a virtual node (Spoken). Id = group * 1000 + index + 1.

    /** The drawer's weather (0) and quotes (1) cards: read by TalkBack, never focused by the remote. */
    private static final int GRID = 9, WIDGETS = 8, MENU_ITEMS = 10;

    private static int a11yId(int group, int index) {
        return group * 1000 + index + 1;
    }

    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() {
        return spoken;
    }

    private void a11yItems(List<Integer> out) {
        if (menuOpen) {
            for (int i = 0; i < menuOptions.length; i++) out.add(a11yId(MENU_ITEMS, i));
            return;
        }
        if (sheetOpen) {
            for (int i = 0; i < others.size(); i++) out.add(a11yId(GRID, i));
            return;
        }
        for (int i = picksMode() ? firstTab() : TABS; i < TABS + lightButtons.size(); i++) out.add(a11yId(Z_TOP, i));
        for (int i = 0; i < Math.min(Recs.MAX_SHOWN, cards.size()); i++) out.add(a11yId(Z_CARDS, i));
        if (continueMode()) for (int i = 0; i < watching.size(); i++) out.add(a11yId(Z_WATCH, i));
        if (!cinematic() || homeTab()) {
            int limit = gridOpen ? AppRows.COLS*AppRows.ROWS : shelfVisible;
            for (int i = shelfFirst; i < Math.min(shelf.size(), shelfFirst + limit); i++) out.add(a11yId(Z_SHELF, i));
        }
        for (int i = 0; i < drawerItems.size(); i++) out.add(a11yId(Z_DRAWER, i));
        if (drawerOpen && Prefs.weather()) out.add(a11yId(WIDGETS, 0));
        if (drawerOpen && Prefs.quotes() && HomeData.active().length > 0) out.add(a11yId(WIDGETS, 1));
    }

    private String a11yText(int id) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        switch (group) {
            case MENU_ITEMS:
                if (!menuOpen || i >= menuOptions.length) return "";
                return (i == 0 && pickMenu && menuPickItem != null ? menuPickItem.title + ". "
                        + (cinematic() ? cinema.pageDescription()+". " : "")
                        : i == 0 && menuItem != null ? menuItem.title + ". " : "") + menuOptions[i] + ", "
                        + Ui.trf("{i} of {n}", "i", i + 1, "n", menuOptions.length);
            case GRID:
                if (i >= others.size()) return "";
                return label(others, i) + ", " + Ui.trf("{i} of {n}", "i", i + 1, "n", others.size());
            case Z_TOP:
                if (i >= TABS) return label(lightButtons, i - TABS);
                return Ui.trf("{name}, tab {i} of {n}", "name", tabs()[i], "i", i + 1, "n", TABS);
            case Z_CARDS: return i < cards.size() ? pickText(cards.get(i)) : "";
            case Z_WATCH:
                if (i >= watching.size()) return "";
                WatchNext.Item it = watching.get(i);
                String left = timeLeft(it);
                return it.title + (it.episode != null ? ", " + it.episode : "") + (left != null ? ", " + left : "")
                        + (it.app != null && !it.app.isEmpty() ? ". " + Ui.trf("App: {app}", "app", it.app) : "");
            case Z_SHELF:
                if (reordering && i == shelfIndex) {
                    return Ui.trf("Moving {app}, position {n} of {total}",
                            "app", label(shelf, i), "n", i + 1, "total", shelf.size());
                }
                return label(shelf, i);
            case Z_DRAWER: return label(drawerItems, i);
            case WIDGETS: return i == 0 ? weatherText() : quotesText();
            default: return "";
        }
    }

    /**
     * Where the item is now. Items off screen (the closed drawer, the sheet's hidden rows, the top while the drawer is
     * open) get a thin strip at that edge, so TalkBack's arrows can still reach them; going there brings them in.
     */
    private boolean a11yBounds(int id, Rect out) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        float dy;
        switch (group) {
            case MENU_ITEMS:
                if (!menuOpen || i >= menuOptions.length) return false;
                menuRow(i, a11yRect);
                dy = 0;
                break;
            case GRID: {
                if (!sheetOpen || i >= others.size()) return false;
                float gridWidth = COLUMNS * GRID_W + (COLUMNS - 1) * GRID_GAP;
                float x = ((1920 - gridWidth) / 2 + (i % COLUMNS) * (GRID_W + GRID_GAP)) * k;
                float y = (GRID_TOP + (i / COLUMNS - scroll.target) * gridStride()) * k;
                a11yRect.set(x, y, x + GRID_W * k, y + GRID_H * k);
                dy = 0;
                break;
            }
            case Z_TOP:
                if (i >= TABS + lightButtons.size()) return false;
                a11yRect.set(topRects[i]);
                dy = (i < TABS ? heroLayer : status).getTranslationY();
                break;
            case Z_CARDS:
                if (i >= Math.min(Recs.MAX_SHOWN, cards.size())) return false;
                a11yRect.set(cardRects[i]);
                dy = heroLayer.getTranslationY();
                break;
            case Z_WATCH:
                if (i >= watching.size()) return false;
                watchRect(i, a11yRect);
                dy = heroLayer.getTranslationY();
                break;
            case Z_SHELF:
                if (i >= tileRects.length) return false;
                a11yRect.set(tileRects[i]);
                dy = tiles.getTranslationY();
                break;
            case Z_DRAWER:
                if (i >= drawerRects.length) return false;
                a11yRect.set(drawerRects[i]);
                dy = drawerOpen ? 0 : h;
                break;
            case WIDGETS:
                if (!drawerOpen) return false;
                a11yRect.set(i == 0 ? weatherCard : quotesCard);
                dy = 0;
                break;
            default:
                return false;
        }
        a11yRect.offset(0, dy);
        float edge = 24 * k;
        if (a11yRect.top >= h - edge) a11yRect.set(a11yRect.left, h - edge, a11yRect.right, h);
        else if (a11yRect.bottom <= edge) a11yRect.set(a11yRect.left, 0, a11yRect.right, edge);
        a11yRect.round(out);
        return out.width() > 0 && out.height() > 0;
    }

    /** What holding OK does on an item, TalkBack offers as a long click. */
    private boolean a11yHolds(int id) {
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        if (group == GRID) return canToggleShelf(i);
        if (group == Z_SHELF) {   // TalkBack's long click lifts the app, as holding OK does
            return !reordering && !menuOpen && !sheetOpen && shelf.size() > 1 && i < shelf.size()
                    && shelf.get(i).kind == HomeApps.APP && shelf.get(i).pkg != null;
        }
        return group == Z_WATCH && !menuOpen && continueMode() && i < watching.size();
    }

    private int a11yFocused() {
        if (menuOpen) return a11yId(MENU_ITEMS, menuIndex);
        if (sheetOpen) return others.isEmpty() ? -1 : a11yId(GRID, gridIndex);
        switch (zone) {
            case Z_TOP: return a11yId(Z_TOP, topIndex);
            case Z_CARDS: return cardIndex < cards.size() ? a11yId(Z_CARDS, cardIndex) : -1;
            case Z_WATCH: return watchIndex < watching.size() ? a11yId(Z_WATCH, watchIndex) : -1;
            case Z_SHELF: return shelf.isEmpty() ? -1 : a11yId(Z_SHELF, shelfIndex);
            case Z_DRAWER: return drawerItems.isEmpty() ? -1 : a11yId(Z_DRAWER, drawerIndex);
            case WIDGETS: return a11yId(WIDGETS, widgetIndex);
            default: return -1;
        }
    }

    /** The drawer's widgets that are on (0 weather, 1 quotes), with the drawer open. */
    private List<Integer> widgets() {
        List<Integer> out = new ArrayList<>();
        if (!drawerOpen) return out;
        if (Prefs.weather()) out.add(0);
        if (Prefs.quotes() && HomeData.active().length > 0) out.add(1);
        return out;
    }

    /**
     * The background is the focused pick's, as on Netflix and Prime Video: once the focus has rested on it BG_FOLLOW_MS,
     * so a quick run along the row fades once. Its backdrop is already in memory (this tab's picks all are).
     */
    private final Runnable bgFollow = new Runnable() {
        @Override public void run() {
            if (!running || !picksMode() || cards.isEmpty()) return;
            Recs.Pick pick = cards.get(Math.min(cardIndex, cards.size() - 1));
            recs.focused(pick);
            Backdrop b = recs.backdrop(pick);
            // Not built yet (updateCards shows it when it is), or already there: nothing to fade, no frame to draw
            if ((!cinematic() && b == null) || b == bgTo) return;
            showBackdrop(b);
            wake();
        }
    };

    /** A spoken-feedback service (TalkBack) is on. */
    private boolean talkBack() {
        AccessibilityManager am = (AccessibilityManager) getContext().getSystemService(Context.ACCESSIBILITY_SERVICE);
        return am != null && am.isEnabled()
                && !am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN).isEmpty();
    }

    /** TalkBack moved to an item: the remote's focus goes there (opening or closing the drawer on the way). */
    private void a11yFocus(int id) {
        wake();
        int group = (id - 1) / 1000, i = (id - 1) % 1000;
        if (menuOpen) {
            if (group == MENU_ITEMS && i < menuOptions.length && i != menuIndex) moveMenu(i - menuIndex);
            return;
        }
        if (group == GRID) {
            if (!sheetOpen || i >= others.size()) return;
            gridIndex = i;
            retargetGrid(false);
            gridDirty = true;
            click.move();
            return;
        }
        if (sheetOpen || reordering) return;
        switch (group) {
            case Z_DRAWER:
                if (i >= drawerItems.size()) return;
                if (!drawerOpen) openDrawer();
                drawerIndex = i;
                break;
            case WIDGETS:
                if (!widgets().contains(i)) return;
                widgetIndex = i;
                break;
            case Z_TOP:
                if (i >= TABS + lightButtons.size() || (i < TABS && !picksMode())) return;
                if (drawerOpen) closeDrawer();
                topIndex = i;
                if (i < TABS) selectTab(i);
                break;
            case Z_CARDS:
                if (i >= cards.size()) return;
                if (drawerOpen) closeDrawer();
                cardIndex = i;
                break;
            case Z_WATCH:
                if (i >= watching.size()) return;
                if (drawerOpen) closeDrawer();
                watchIndex = i;
                break;
            case Z_SHELF:
                if (i >= shelf.size()) return;
                if (drawerOpen) closeDrawer();
                shelfIndex = i;
                if (cinematic()) gridOpen = i >= AppRows.COLS;
                break;
            default:
                return;
        }
        zone = group;
        retarget(false);
        click.move();
    }

    private static String label(List<HomeApps.Item> list, int i) {
        return i >= 0 && i < list.size() && list.get(i).label != null ? list.get(i).label : "";
    }

    /** A recommendation: title, details and the app that plays it. */
    private static String pickText(Recs.Pick p) {
        if (p == null) return "";
        StringBuilder s = new StringBuilder(p.title == null ? "" : p.title);
        String meta = p.metaWithRating();
        if (meta != null && !meta.isEmpty()) s.append(", ").append(meta);
        String app = Recs.serviceName(p);
        if (app != null && !app.isEmpty()) s.append(". App: ").append(app);
        return s.toString();
    }

    /** The weather card as TalkBack reads it: what it shows, in the same words and units. */
    private String weatherText() {
        StringBuilder s = new StringBuilder(Prefs.city().isEmpty() ? Ui.tr("Weather") : Prefs.city());
        HomeData.Weather wx = data.weather;
        if (Double.isNaN(wx.temp)) return s.append(". ").append(Ui.tr("No weather data right now.")).toString();
        s.append(". ").append(HomeData.degrees(wx.temp)).append(", ").append(HomeData.condition(wx.code, wx.isDay)).append(". ")
                .append(Ui.trf("High {max}, low {min}.", "max", HomeData.degrees(wx.max), "min", HomeData.degrees(wx.min)));
        if (Prefs.forecast().equals("days") && !wx.days.isEmpty()) {   // as the card: the hours until there are days
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < wx.days.size() && i < 5; i++) {
                // "Monday: High 25°, low 18°; Tuesday: …": the whole day ("Sun" and "Sat" are words of their own), and
                // which number is the high (the sentence's own end dropped).
                String range = Ui.trf("High {max}, low {min}.", "max", HomeData.degrees(wx.dayMax.get(i)),
                        "min", HomeData.degrees(wx.dayMin.get(i))).replaceAll("[.。।]$", "");
                if (i > 0) list.append("; ");
                list.append(HomeData.weekdayName(wx.days.get(i))).append(": ").append(range);
            }
            s.append(' ').append(Ui.trf("Next days: {list}.", "list", list));
        } else if (!wx.hours.isEmpty()) {
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < wx.hours.size() && i < 6; i++) {
                if (i > 0) list.append(", ");
                list.append(HomeData.hour(wx.hours.get(i))).append(' ').append(HomeData.degrees(wx.hourTemp.get(i)));
            }
            s.append(' ').append(Ui.trf("Next hours: {list}.", "list", list));
        }
        if (wx.sunrise != 0) s.append(' ').append(Ui.trf("talkback|Sunrise {time}", "time", Ui.time(wx.sunrise))).append('.');
        if (wx.sunset != 0) s.append(' ').append(Ui.trf("Sunset {time}", "time", Ui.time(wx.sunset))).append('.');
        return s.toString();
    }

    /** The quotes card as TalkBack reads it: each coin with its price and 24 h change. */
    private String quotesText() {
        StringBuilder s = new StringBuilder(Ui.tr("Crypto"));
        String stale = HomeData.staleness(data.pricesAt, 5 * 60_000L);
        s.append(", ").append(stale.isEmpty() ? Ui.tr("24h change") : Ui.trf("quotes|{ago}", "ago", stale)).append('.');
        for (int i : HomeData.active()) {
            s.append(' ').append(HomeData.coinName(i)).append(' ').append(HomeData.brl(data.prices[i]));
            if (!Double.isNaN(data.changes[i])) s.append(", ").append(HomeData.change(data.changes[i]));
            s.append('.');
        }
        return s.toString();
    }

    // MARK: - Light design: title, tabs, cards and icon-only buttons

    private void layoutLight() {
        if (lTab == null) return;
        // Text tabs; the focus pill extends 26 px past the text (the first tab's text starts at the margin).
        boolean film = cinematic();
        float pad = (film ? 20 : 26) * k, tabTop = (film ? 50 : L_TABBAR_TOP) * k;
        float tabBottom = tabTop + (film ? 60 : L_TABBAR_H) * k;
        float x = film ? 90 * k : MARGIN * k - pad;
        lTab.setTextSize((film ? 31 : 30) * k);
        lTabOn.setTextSize((film ? 31 : 30) * k);
        lTab.setTextScaleX(1);
        lTabOn.setTextScaleX(1);
        float total = 0;
        for (int i=firstTab(); i<TABS; i++) total += Math.max(lTabOn.measureText(tabs()[i]),lTab.measureText(tabs()[i]));
        float room = (film ? 1110 : 1190) * k - (TABS-firstTab()) * (2 * pad + 4 * k);
        if (film && total > room && total < room*1.1f) {
            lTab.setTextScaleX(room/total);
            lTabOn.setTextScaleX(room/total);
        } else if (total > room) {
            lTab.setTextSize(lTab.getTextSize() * room / total);
            lTabOn.setTextSize(lTab.getTextSize());
        }
        for (int i = firstTab(); i < TABS; i++) {
            float tw = Math.max(lTabOn.measureText(tabs()[i]), lTab.measureText(tabs()[i]));
            topRects[i].set(x, tabTop, x + tw + 2 * pad, tabBottom);
            snap(topRects[i]);
            x = topRects[i].right + 4 * k;
        }
        // Personal: the search button closes the tab capsule, a round slot as tall as the bar.
        int first = 0;
        if (searchInPill()) {
            topRects[TABS].set(x, tabTop, x + (tabBottom - tabTop) + 8 * k, tabBottom);
            snap(topRects[TABS]);
            first = 1;
            Symbols.warm(getContext(), "search", (film ? 28 : 26) * k);
            Symbols.warm(getContext(), "search", (film ? 28 : 26) * k * 1.05f);
        }
        float b = L_BUTTON * k, right = CONTENT_R * k, cy = (film ? Cinema.CY : L_BUTTON_CY) * k;
        for (int i = lightButtons.size() - 1; i >= first; i--) {
            topRects[TABS + i].set(right - b, cy - b / 2, right, cy + b / 2);
            right -= b + L_BUTTON_GAP * k;
        }
        float top = L_CARDS_TOP * k, ch = L_CARD_H * k, g = L_CARD_GAP * k, left = MARGIN * k, tall = L_TALL_W * k;
        for (HomeApps.Item it : lightButtons) {
            Symbols.warm(getContext(), it.symbol, 27 * k);
            Symbols.warm(getContext(), it.symbol, 27 * k * 1.1f);
        }
        Symbols.warmWeather(getContext(), 40 * k);
        heroDirty = statusDirty = true;
        layoutCards();
    }

    /** Personal: the search button sits in the tab capsule (only where the tabs show; else it's a round button). */
    private boolean searchInPill() {
        return !lightButtons.isEmpty() && lightButtons.get(0).kind == HomeApps.SEARCH && picksMode();
    }

    /** The first round button's place in topRects (after the search in the capsule, if it's there). */
    private int firstRound() {
        return TABS + (searchInPill() ? 1 : 0);
    }

    /** The cards side by side: the focused one wide, the others tall, sliding as `cardOpen` moves. */
    private void layoutCards() {
        if (cinematic()) {
            for (int i = 0; i < cardRects.length; i++) {
                float x = (Gallery.ROW_LEFT + (i - cardScroll.value) * Gallery.STEP) * k;
                cardRects[i].set(x, Gallery.ROW_Y*k, x + Gallery.WIDTH*k, (Gallery.ROW_Y + Gallery.HEIGHT)*k);
            }
            return;
        }
        float top = L_CARDS_TOP * k, ch = L_CARD_H * k, g = L_CARD_GAP * k, tall = L_TALL_W * k;
        float wide = (CONTENT_R - MARGIN) * k - 2 * tall - 2 * g, x = MARGIN * k - cardScroll.value * (tall + g);
        for (int i = 0; i < Recs.MAX_SHOWN; i++) {
            float w = Math.max(tall * 0.5f, tall + (wide - tall) * cardOpen[i].value);
            cardRects[i].set(x, top, x + w, top + ch);
            snap(cardRects[i]);
            x += w + g;
        }
    }

    /** The current tab's cards and the background taken from the focused one. */
    private void updateCards() {
        // Cinema already draws into a hardware-accelerated display list. Rebuilding an extra 1920x790
        // texture on every step of a focus animation costs more than compositing the visible cards directly.
        int layer = Ui.LEGACY || cinematic() ? LAYER_TYPE_NONE : LAYER_TYPE_HARDWARE;
        if (heroLayer.getLayerType() != layer) heroLayer.setLayerType(layer, null);
        cardSlots = Prefs.cards();
        if (!picksMode()) {
            // No picks on screen: no cards, and the plain gradient behind, or with the clock your photo if there is one.
            if (!cards.isEmpty()) cards = new ArrayList<>();
            boolean own = clockMode() && Photos.on(getContext());
            Backdrop b = own ? Photos.backdrop(getContext(), ownReady) : null;
            if (b != null || !own) showBackdrop(b);
            heroDirty = true;
            return;
        }
        if (homeTab()) {
            queueBanner();
            // Prepare the first film as the list arrives, even before the first move to Movies.
            List<Recs.Pick> movies = recs.now("movie");
            for (int i = 0; i < Math.min(Gallery.VISIBLE, movies.size()); i++) recs.poster(movies.get(i));
            if (!movies.isEmpty() && banner == null) recs.backdrop(movies.get(0));
            cards = java.util.Collections.emptyList();
            cardIndex = extraCards = 0;
            if (bgTo != null) showBackdrop(null);
            heroDirty = true;
            return;
        }
        List<Recs.Pick> list = recs.now(TAB_KIND[tab]);
        boolean changed = !samePicks(list, cards);
        // A new list can contain the same ids with fresh labels, links or artwork.
        cards = list;
        extraCards = recs.nextCount(TAB_KIND[tab], cards.size());
        if (changed) {
            if (trailerFocus) focusTrailer(false);
            hideRowHint();
            warmedTab = null;
            cardIndex = rail.restore(tab, cards.size(), i -> Recs.key(cards.get(i)));
            if (zone == Z_CARDS && list.isEmpty()) {
                zone = cinematic() ? Z_TOP : Z_SHELF;
                topIndex = tab;
            }
            retarget(false);
        }
        bindCinema();
        warmRow();
        // Cinema loads thumbnails on entering a tab. Avoid ranking every other tab on the UI thread.
        if (!cinematic()) for (int t = 1; t < TAB_KIND.length; t++) {
            if (t == tab) continue;
            List<Recs.Pick> other = recs.now(TAB_KIND[t]);
            for (int i = 0; i < Math.min(6, other.size()); i++) {
                Recs.Pick p = other.get(i);
                if (p.detailed || !cinematic()) recs.poster(p);
            }
            if (!other.isEmpty()) recs.backdrop(other.get(0));
        }
        if (aimOpen(false)) wake();   // the open card's image may be here
        // Picks bring their own background; without them (no TMDB key), your photo if there is one.
        boolean own = !picksOn() && Photos.on(getContext());
        Recs.Pick active = cards.isEmpty() ? null : cards.get(Math.min(cardIndex,cards.size()-1));
        // Use a cached scene immediately. A tab crossed in less than FOLLOW_MS only needs its thumbnail.
        Backdrop b = own ? Photos.backdrop(getContext(), ownReady) : active == null ? null
                : cinematic() && changed && running ? recs.peekBackdrop(active) : recs.backdrop(active);
        if (b != null || (cinematic() && changed) || (cards.isEmpty() && !own)) showBackdrop(b);
        heroDirty = true;
        spoken.focusMoved();    // new picks under the focused card
    }

    /** Your photo's background is ready (or new photos came in): draw it. */
    private final Runnable ownReady = () -> {
        if (running) updatePicks();
    };

    // MARK: - Continue watching (Settings > Top of the screen)

    /** Picks need a TMDB key: without one, "picks" shows the clock, like "nothing". */
    private boolean picksMode() {
        return topMode.equals(Prefs.TOP_PICKS) && picksOn();
    }

    /** The clock, the date and the weather: nothing at the top, or picks without a TMDB key. */
    private boolean clockMode() {
        return !picksMode() && !continueMode();
    }

    private boolean continueMode() {
        return topMode.equals(Prefs.TOP_CONTINUE);
    }

    /** What the top shows now (from reload, off the main thread) and, for Continue Watching, its list. */
    private void setTopContent(String mode, List<WatchNext.Item> list, boolean allowed) {
        if (!hiddenNow.isEmpty()) {
            List<WatchNext.Item> shown = new ArrayList<>(list.size());
            for (WatchNext.Item it : list) if (!hiddenNow.contains(WatchNext.hideKey(it))) shown.add(it);
            list = shown;
        }
        boolean modeChanged = !mode.equals(topMode);
        boolean listChanged = !sameWatching(list, watching);
        // The permission (granted or taken back) and the first read change what an empty row says: redraw for those.
        boolean textChanged = allowed != watchAllowed || !watchLoaded && mode.equals(Prefs.TOP_CONTINUE);
        watchAllowed = allowed;
        if (mode.equals(Prefs.TOP_CONTINUE)) watchLoaded = true;
        if (!modeChanged && !listChanged) {
            if (textChanged) heroDirty = true;
            return;
        }
        topMode = mode;
        if (modeChanged) closeMenu(false);
        watching = list;
        watchTitles = null;
        watchIndex = Math.min(watchIndex, Math.max(0, list.size() - 1));
        boolean lost = zone == Z_WATCH && list.isEmpty() || !picksMode() && (zone == Z_CARDS || zone == Z_TOP && topIndex < TABS);
        if (modeChanged || lost) { zone = Z_SHELF; tab = topIndex = firstTab(); shelfIndex = 0; }
        if (modeChanged) {
            layoutShelf();
            platter.invalidate();
            layoutLight();   // personal: the search button moves between the tab capsule and the round ones
            updateCards();
            if (bgTo == null && bgFadeAt == 0) neutralGlass();   // the plain background depends on the mode too
            sky.invalidate();   // the background's gradient depends on the mode
        }
        retarget(modeChanged);
        heroDirty = true;
    }

    private static boolean sameWatching(List<WatchNext.Item> a, List<WatchNext.Item> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            WatchNext.Item x = a.get(i), y = b.get(i);
            // The episode and the link too: "S2 E6" becoming "S2 E7" keeps the title, often the picture and a 0 position.
            if (!x.pkg.equals(y.pkg) || !x.title.equals(y.title) || x.position != y.position || x.duration != y.duration
                    || !java.util.Objects.equals(x.episode, y.episode) || !java.util.Objects.equals(x.intent, y.intent)
                    || !java.util.Objects.equals(x.picture(), y.picture())) return false;
        }
        return true;
    }

    /** Card i's place on screen (without its focus growth), scrolled with the row. */
    private void watchRect(int i, RectF out) {
        float step = (WatchArt.W + WATCH_GAP) * k;
        float x = MARGIN * k + i * step - watchScroll.value * step, y = L_CARDS_TOP * k;
        out.set(x, y, x + WatchArt.W * k, y + WatchArt.H * k);
    }

    /** Each card's title and details line ("Netflix · S2 E5 · 23 min left"), cut to the card's width once per list. */
    private void prepareWatchTexts() {
        int n = watching.size();
        watchTitles = new String[n];
        watchMetas = new String[n];
        TextPaint tp = new TextPaint(lCardTitle), mp = new TextPaint(lCardMeta);
        float width = WatchArt.W * k;
        for (int i = 0; i < n; i++) {
            WatchNext.Item it = watching.get(i);
            watchTitles[i] = TextUtils.ellipsize(it.title, tp, width, TextUtils.TruncateAt.END).toString();
            StringBuilder meta = new StringBuilder(it.app == null ? "" : it.app);
            if (it.episode != null) meta.append(meta.length() > 0 ? " · " : "").append(it.episode);
            String left = timeLeft(it);
            if (left != null) meta.append(meta.length() > 0 ? " · " : "").append(left);
            watchMetas[i] = TextUtils.ellipsize(meta.toString(), mp, width, TextUtils.TruncateAt.END).toString();
        }
        watchTextsK = k;
        watchTextsGen = Ui.generation;
    }

    private static String timeLeft(WatchNext.Item it) {
        if (it.progress() < 0) return null;
        long min = Math.max(1, (it.duration - it.position) / 60_000);
        return min >= 60 ? Ui.trf("{h} h {m} min left", "h", min / 60, "m", min % 60) : Ui.trf("{n} min left", "n", min);
    }

    private void drawWatchRow(Canvas c) {
        if (watching.isEmpty()) {
            if (!watchLoaded) return;   // not read yet: saying "nothing" now could be wrong
            String text = watchAllowed ? Ui.tr("Nothing half-watched in your apps.")
                    : Ui.tr("Missing permission: pick Continue Watching again in Home Settings.");
            c.drawText(text, MARGIN * k, (L_CARDS_TOP + 60) * k, lCardMeta);
            return;
        }
        if (watchTitles == null || watchTextsK != k || watchTextsGen != Ui.generation) prepareWatchTexts();
        int top = -1;
        for (int i = 0; i < watching.size(); i++) if (watchFocus[i].value > 0.02f && (top < 0 || watchFocus[i].value > watchFocus[top].value)) top = i;
        // Cards scrolled past the left margin slide out under this edge instead of leaving a sliver there (the first
        // card's focus growth and shadow still fit).
        c.save();
        c.clipRect(watchLeftEdge(), 0, w, h);
        for (int i = 0; i < watching.size(); i++) if (i != top) drawWatchCard(c, i);
        if (top >= 0) drawWatchCard(c, top);
        c.restore();
    }

    private float watchLeftEdge() {
        return (MARGIN - 32) * k;
    }

    /** `ink`, or as much nearer black (light backgrounds) or white (dark ones) as it takes for 4.5:1 on `bg`. */
    private static int readable(int ink, int bg) {
        float lb = luminance(bg);
        int target = lb > 0.18f ? 0xFF000000 : 0xFFFFFFFF;   // either one reaches 4.5:1 on its side of 0.18
        for (int i = 0; i < 10; i++) {
            int c = blend(ink, target, i / 10f);
            float lc = luminance(blend(bg, c | 0xFF000000, (c >>> 24) / 255f));
            if ((Math.max(lb, lc) + 0.05f) / (Math.min(lb, lc) + 0.05f) >= 4.5f) return c;
        }
        return target;
    }

    /** Relative luminance (WCAG) of an opaque colour. */
    private static float luminance(int c) {
        return 0.2126f * linear((c >> 16) & 255) + 0.7152f * linear((c >> 8) & 255) + 0.0722f * linear(c & 255);
    }

    private static float linear(int v) {
        float x = v / 255f;
        return x <= 0.04045f ? x / 12.92f : (float) Math.pow((x + 0.055f) / 1.055f, 2.4);
    }

    /** Like a pick's card (same focus, shadow, sheen and rim), with the progress bar on the picture. */
    private void drawWatchCard(Canvas c, int i) {
        watchRect(i, cell);
        if (cell.left > w || cell.right <= watchLeftEdge()) return;   // scrolled off screen
        WatchNext.Item it = watching.get(i);
        float v = watchFocus[i].value, f = Ui.clamp(v), s = 1 + 0.05f * v;
        float bw = cell.width(), bh = cell.height(), r0 = 18 * k, r = r0 * s;
        float cx = cell.centerX(), cy = cell.centerY() - 6 * k * v, textLeft = cell.left, textTop = cell.bottom;
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (10 + 14 * f) * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.14f, 0.32f) + tone(0.2f, 0.28f) * f));
        shadows.drawCached(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        Bitmap img = watchArt.get(it.pictureUri, it.pictureKey, it.bannerKey, it.pkg);
        if (img != null) {
            roundImage(c, img, watchArt.shader(img), cell, r);
        } else {
            fill.setShader(null);
            fill.setColor(tone(0xFFDADADF, 0xFF2C2C2E));
            c.drawRoundRect(cell, r, r, fill);
        }
        float progress = it.progress();
        if (progress >= 0) {
            float inset = 16 * k * s, bar = 6 * k * s, bottom = cell.bottom - inset;
            fill.setShader(null);
            fill.setColor(0x73000000);
            tmp.set(cell.left + inset, bottom - bar, cell.right - inset, bottom);
            c.drawRoundRect(tmp, bar / 2, bar / 2, fill);
            fill.setColor(0xF2FFFFFF);
            tmp.right = tmp.left + Math.max(bar, tmp.width() * progress);
            c.drawRoundRect(tmp, bar / 2, bar / 2, fill);
        }
        if (f > 0.01f) {
            // Drawn at the card's resting size, scaled with it: the gradients are made once, not on every frame.
            if (watchSheen == null || watchShaderW != bw) {
                watchSheen = new LinearGradient(-bw / 2, -bh / 2, 0, bh / 2, 0x38FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
                watchRim = new LinearGradient(0, -bh / 2, 0, bh / 2, 0xE6FFFFFF, 0x59FFFFFF, Shader.TileMode.CLAMP);
                watchShaderW = bw;
            }
            int alpha = Math.round(255 * f);
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            sheen.setShader(watchSheen);
            sheen.setAlpha(alpha);
            c.drawRoundRect(tmp, r0, r0, sheen);
            sheen.setAlpha(255);
            rim.setShader(watchRim);
            rim.setAlpha(alpha);
            rim.setStrokeWidth(2.5f * k / s);
            c.drawRoundRect(tmp, r0, r0, rim);
            rim.setStrokeWidth(2.5f * k);
            rim.setAlpha(255);
            c.restore();
        }
        c.drawText(watchTitles[i], textLeft, textTop + 46 * k, lCardTitle);
        if (!watchMetas[i].isEmpty()) c.drawText(watchMetas[i], textLeft, textTop + 80 * k, lCardMeta);
    }

    /** Resumes it where you left it (the app's own link); if that link can't be used, the app itself. */
    private void openWatching(WatchNext.Item it) {
        Intent link = it.intent == null ? null : linkIntent(it.intent, it.pkg);
        if (link != null && link.resolveActivity(activity.getPackageManager()) != null) {
            try {
                activity.startActivity(link.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                AppLog.w("continue watching link: " + e.getMessage());
            }
        }
        if (!openApp(it)) showToast(Ui.trf("Couldn't open {app}.", "app", appName(it)));
    }

    /**
     * Another app wrote this link (#94's linkIntent, by @GizmoH2o): it only ever opens that app, never ours or a third
     * one, with no selector and no permissions handed along. Null if it can't be used.
     */
    private static Intent linkIntent(String uri, String pkg) {
        if (HomeMode.PKG.equals(pkg)) return null;
        Intent intent;
        try {
            intent = uri.startsWith("intent:") ? Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
                    : new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri));
        } catch (java.net.URISyntaxException | RuntimeException e) {   // a bad launchFlags= throws NumberFormatException
            AppLog.w("continue watching link: " + e.getMessage());
            return null;
        }
        if (intent.getComponent() != null && !intent.getComponent().getPackageName().equals(pkg)) return null;
        intent.setSelector(null);
        intent.setPackage(pkg);
        intent.setFlags(intent.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
        return intent;
    }

    /** The item's app by name, for a toast (its package if the name is unknown). */
    private static String appName(WatchNext.Item it) {
        return it.app != null && !it.app.isEmpty() ? it.app : it.pkg;
    }

    /** The item's app, from its start (guarded like HomeApps.open: a missing or refusing app shows a toast). */
    private boolean openApp(WatchNext.Item it) {
        Intent launch = HomeApps.launchIntent(activity.getPackageManager(), it.pkg);
        if (launch == null) return false;
        try {
            activity.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            AppLog.w("couldn't open " + it.pkg + ": " + e.getMessage());
            return false;
        }
    }

    // MARK: - Continue Watching: the menu of a held card

    private boolean canHold() {
        if (sheetOpen || drawerOpen || trailerFocus) return false;
        if (zone == Z_WATCH && continueMode() && watchIndex < watching.size()) return true;
        return zone == Z_CARDS && picksMode() && cardIndex < cards.size();
    }

    /** The focused card's menu (held OK, or TalkBack's long click). */
    private void showMenu() {
        if (menuOpen || !canHold() || menuTitlePaint == null) return;
        if (zone == Z_CARDS && picksMode() && cardIndex < cards.size()) {
            Recs.Pick held = cards.get(cardIndex);
            if (held.sport) showSportMenu(held);
            else showPickMenu(held);
            return;
        }
        menuItem = watching.get(watchIndex);
        menuPickItem = null;
        pickMenu = false;
        rentMenu = false;
        sportMenu = false;
        menuRight = null;
        menuBody.clear();
        menuWidth = MENU_W;
        menuOptions = new String[3];
        float width = (MENU_W - 2 * MENU_PAD) * k;
        String title = menuItem.title + (menuItem.episode != null ? " · " + menuItem.episode : "");
        menuTitle = TextUtils.ellipsize(title, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
        menuSub = menuItem.app == null ? "" : TextUtils.ellipsize(menuItem.app, new TextPaint(menuSubPaint), width,
                TextUtils.TruncateAt.END).toString();
        menuOptions[0] = Ui.tr("Hide from Continue Watching");
        menuOptions[1] = Ui.tr("Open the app");
        menuOptions[2] = Ui.tr("Cancel");
        layoutMenu();
        menuOpen = true;
        menuIndex = 0;
        menuPick.snap(0);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        click.open();
        spoken.focusMoved();
    }

    /** Quick details + trailer panel for a movie/show pick (hold OK or press Menu/Info on a card). */
    private void showPickMenu(Recs.Pick p) {
        if (menuOpen || p == null || menuTitlePaint == null) return;
        pickMenu = true;
        rentMenu = false;
        sportMenu = false;
        menuPickItem = p;
        menuItem = null;
        menuRight = null;
        menuWidth = RENT_MENU_W;
        float width = (menuWidth - 2 * MENU_PAD) * k;
        String heading = p.title + (p.year != null && !p.year.isEmpty() ? " (" + p.year + ")" : "");
        menuTitle = TextUtils.ellipsize(heading, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
        String sub = p.metaWithRating();
        menuSub = sub == null ? "" : TextUtils.ellipsize(sub, new TextPaint(menuSubPaint), width, TextUtils.TruncateAt.END).toString();
        menuBody.clear();
        fetchingSynopsis = p.overview == null || p.overview.isEmpty();
        if (!fetchingSynopsis) {
            if (!cinematic()) wrapLines(p.overview, menuSubPaint, width, 4, menuBody);
        } else {
            menuBody.add("Carregando sinopse...");
            recs.fetchOverview(p, () -> {
                if (!menuOpen || !pickMenu || menuPickItem != p) return;
                fetchingSynopsis = false;
                String h2 = p.title + (p.year != null && !p.year.isEmpty() ? " (" + p.year + ")" : "");
                menuTitle = TextUtils.ellipsize(h2, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
                menuBody.clear();
                if (!cinematic() && p.overview != null && !p.overview.isEmpty()) wrapLines(p.overview, menuSubPaint, width, 4, menuBody);
                layoutMenu();
                menuLayer.invalidate();
            });
        }
        String watchLabel = p.rental ? "Ver onde alugar / comprar" : "Onde assistir";
        menuOptions = cinematic() ? new String[] {watchLabel, recs.savedAction(p), "Fechar"}
                : new String[] {watchLabel, "Ver trailer", recs.savedAction(p), "Fechar"};
        if (!cinematic()) recs.trailer(p, key -> { });
        layoutMenu();
        menuOpen = true;
        menuIndex = 0;
        menuPick.snap(0);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        click.open();
        spoken.focusMoved();
    }

    private static void wrapLines(String text, Paint paint, float maxW, int maxLines, List<String> out) {
        if (text == null || text.isEmpty() || maxW <= 0) return;
        String[] words = text.trim().split("\\s+");
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            String candidate = line.length() == 0 ? w : line + " " + w;
            if (paint.measureText(candidate) <= maxW || line.length() == 0) {
                line.setLength(0);
                line.append(candidate);
            } else {
                if (out.size() == maxLines - 1) {
                    String last = line.toString();
                    while (last.length() > 1 && paint.measureText(last + "…") > maxW) last = last.substring(0, last.length() - 1);
                    out.add(last + "…");
                    return;
                }
                out.add(line.toString());
                line.setLength(0);
                line.append(w);
            }
        }
        if (line.length() > 0 && out.size() < maxLines) out.add(line.toString());
    }

    /** The panel, centered on the screen: title, subtitle, optional synopsis, and the options. */
    private void layoutMenu() {
        if (cinematic() && pickMenu && menuPickItem != null) {
            String fallback = fetchingSynopsis ? "Carregando sinopse…" : "Sinopse indisponível.";
            menuOptionsTop = cinema.preparePage(menuPickItem, recs.saved(menuPickItem), fallback);
            float width = 456*k;
            for (String option : menuOptions) width = Math.max(width, menuOptionPaint.measureText(option)+118*k);
            menuPanel.set(64*k,0,96*k+width,h);
            return;
        }
        float bodyH = menuBody.isEmpty() ? 0 : 14 + menuBody.size() * 34;
        float rows = (MENU_PAD + 34 + (menuSub.isEmpty() ? 0 : 38) + bodyH + 32 + (menuOptions.length - 1) * MENU_STEP + MENU_ROW + MENU_INSET) * k;
        float left = (w - menuWidth * k) / 2, top = (h - rows) / 2;
        menuPanel.set(left, top, left + menuWidth * k, top + rows);
        menuOptionsTop = top + (MENU_PAD + 34 + (menuSub.isEmpty() ? 0 : 38) + bodyH + 32) * k;
    }

    private void menuRow(int i, RectF out) {
        float y = menuOptionsTop + i * MENU_STEP * k;
        out.set(menuPanel.left + MENU_INSET * k, y, menuPanel.right - MENU_INSET * k, y + MENU_ROW * k);
    }

    private void closeMenu(boolean snap) {
        if (!menuOpen && !snap) return;
        boolean was = menuOpen;
        menuOpen = false;
        menu.target = 0;
        if (snap) {
            menu.snap(0);
            if (cinematic() && pickMenu) {
                sky.invalidate();
                motionDirty = true;
            }
            menuLayer.setVisibility(INVISIBLE);
        }
        menuLayer.invalidate();
        wake();
        if (was) spoken.focusMoved();
    }

    private boolean menuKey(KeyEvent e) {
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) moveMenu(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) moveMenu(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (down && e.getRepeatCount() == 0 && cinematic() && pickMenu
                        && cinema.changePage(e.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1)) {
                    menuLayer.invalidate();
                    click.move();
                    if (readerOn()) announceForAccessibility(cinema.pageDescription());
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (down) {
                    if (e.getRepeatCount() == 0) okDown = true;
                } else {
                    if (okDown && !e.isCanceled() && spoken.keyClick()) pickMenu();
                    okDown = false;
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (down) {
                    if (e.getRepeatCount() == 0) backDown = true;
                } else {
                    if (backDown && !e.isCanceled()) {
                        closeMenu(false);
                        click.move();
                    }
                    backDown = false;
                }
                return true;
            default:
                return false;
        }
    }

    private void moveMenu(int d) {
        int next = Math.max(0, Math.min(menuOptions.length - 1, menuIndex + d));
        if (next == menuIndex) return;
        menuIndex = next;
        menuPick.target = next;
        menuLayer.invalidate();
        wake();
        click.move();
        spoken.focusMoved();
    }

    private void toggleSaved(Recs.Pick p) {
        String message = recs.toggleSaved(p);
        updateCards();
        if (cards.isEmpty() && Recs.SAVED.equals(TAB_KIND[tab])) {
            zone = Z_TOP;
            topIndex = tab;
            retarget(false);
        }
        showToast(message);
        heroDirty = true;
        wake();
    }

    private void pickMenu() {
        WatchNext.Item it = menuItem;
        Recs.Pick pick = menuPickItem;
        boolean wasPick = pickMenu;
        int choice = menuIndex;
        closeMenu(false);
        if (wasPick) {
            if (cinematic() && choice > 0) choice++; // Trailer is on the card.
            if (pick == null) return;
            if (choice == 0) {
                if (pick.id > 0) {
                    openOptions(pick);
                } else if (pick.pkg != null) {
                    click.open();
                    HomeApps.Item app = HomeApps.app(pick.pkg, Recs.serviceName(pick), pick.link);
                    RectF r = cardIndex < cardRects.length ? cardRects[cardIndex] : menuPanel;
                    if (!HomeApps.open(activity, app, this, Math.round(r.left), Math.round(r.top), Math.round(r.width()), Math.round(r.height()))) {
                        showToast(Ui.trf("Couldn't open {app}.", "app", app.label));
                    }
                }
            } else if (choice == 1) {
                click.open();
                openTrailer(pick);
            } else if (choice == 2) {
                toggleSaved(pick);
            } else {
                click.move();
            }
            return;
        }
        if (sportMenu) {
            pickWatch(choice);
            return;
        }
        if (rentMenu) {
            pickOffer(choice);
            return;
        }
        if (it == null) return;
        if (choice == 0) {
            click.open();
            hideWatching(it);
        } else if (choice == 1) {
            click.open();
            if (openApp(it)) return;
            showToast(Ui.trf("Couldn't open {app}.", "app", appName(it)));
        } else {
            click.move();
        }
    }

    /** Remembered (Settings > Home Settings shows it again) and taken off the row now; the focus stays in place. */
    private void hideWatching(WatchNext.Item it) {
        String key = WatchNext.hideKey(it);
        Set<String> hidden = Prefs.watchHidden();
        hidden.add(key);
        Prefs.setWatchHidden(hidden);
        hiddenNow.add(key);
        List<WatchNext.Item> list = new ArrayList<>(watching.size());
        for (WatchNext.Item x : watching) if (!key.equals(WatchNext.hideKey(x))) list.add(x);
        watching = list;
        watchTitles = null;
        watchIndex = Math.min(watchIndex, Math.max(0, list.size() - 1));
        if (list.isEmpty() && zone == Z_WATCH) zone = Z_SHELF;
        retarget(false);
        heroDirty = true;
        showToast(Ui.tr("Hidden. Settings > Home Settings shows them again."));
    }

    /** Only while it shows (its layer is invisible otherwise); texts were cut to size when it opened. */
    private void drawDetails(Canvas c, float a) {
        c.save();
        c.translate(-36*k*(1-a),0);
        cinema.page(c,a);
        float pick = menuPick.value;
        menuRow(0, tmp);
        tmp.offset(0, pick*MENU_STEP*k);
        fill.setColor(Ui.alpha(palette().ink,a));
        c.drawRoundRect(tmp,38*k,38*k,fill);
        for (int i=0; i<menuOptions.length; i++) {
            menuRow(i,tmp);
            int color = Ui.alpha(blend(palette().ink,palette().onSelected,Ui.clamp(1-Math.abs(pick-i))),a);
            cinema.menuIcon(c,i == 0 ? 0 : i+1,tmp.left+42*k,tmp.centerY(),color);
            menuOptionPaint.setColor(color);
            c.drawText(menuOptions[i],tmp.left+82*k,tmp.centerY()+Ui.halfCap(menuOptionPaint),menuOptionPaint);
        }
        c.restore();
    }

    private void drawMenu(Canvas c) {
        float v = menu.value, a = Ui.clamp(v);
        if (a <= 0.004f) return;
        fill.setShader(null);
        if (cinematic() && pickMenu) {
            drawDetails(c,a);
            return;
        }
        fill.setColor(Ui.alpha(tone(0x38000000, 0x80000000), a));
        c.drawRect(screen, fill);
        float s = 0.92f + 0.08f * v, r = MENU_R * k;
        c.save();
        c.scale(s, s, menuPanel.centerX(), menuPanel.centerY());
        tmp.set(menuPanel);
        tmp.offset(0, 18 * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.22f, 0.5f) * a));
        shadows.draw(c, tmp, r, DEEP_BLUR * k, shadowDeep);
        fill.setColor(Ui.alpha(tone(0xFFFFFFFF, 0xFF2C2C2E), a));
        c.drawRoundRect(menuPanel, r, r, fill);
        border.setColor(Ui.alpha(tone(0x14000000, 0x1FFFFFFF), a));
        c.drawRoundRect(menuPanel, r, r, border);
        float x = menuPanel.left + MENU_PAD * k, y = menuPanel.top + (MENU_PAD + 34) * k;
        menuTitlePaint.setColor(Ui.alpha(tone(L_INK, WHITE), a));
        c.drawText(menuTitle, x, y, menuTitlePaint);
        if (!menuSub.isEmpty()) {
            menuSubPaint.setColor(Ui.alpha(tone(L_DIM, 0xFF98989D), a));
            c.drawText(menuSub, x, y + 38 * k, menuSubPaint);
        }
        if (!menuBody.isEmpty()) {
            menuSubPaint.setColor(Ui.alpha(tone(0xFF3A3A3C, 0xFFD1D1D6), a));
            float by = y + (menuSub.isEmpty() ? 42 : 82) * k;
            for (int i = 0; i < menuBody.size(); i++) {
                c.drawText(menuBody.get(i), x, by + i * 34 * k, menuSubPaint);
            }
        }
        // The focus pill slides between the options.
        float rowR = (MENU_R - MENU_INSET) * k, pick = menuPick.value;
        menuRow(0, tmp);
        tmp.offset(0, pick * MENU_STEP * k);
        fill.setColor(Ui.alpha(tone(L_INK, WHITE), a));
        c.drawRoundRect(tmp, rowR, rowR, fill);
        int ink = tone(L_INK, WHITE), onPill = tone(WHITE, L_INK);
        for (int i = 0; i < menuOptions.length; i++) {
            menuRow(i, tmp);
            float f = Ui.clamp(1 - Math.abs(pick - i));
            int base = i == 0 && !rentMenu && !pickMenu && !sportMenu ? tone(0xFFD70015, 0xFFFF6961) : ink;   // hiding is the destructive one: red
            menuOptionPaint.setColor(Ui.alpha(blend(base, onPill, f), a));
            c.drawText(menuOptions[i], tmp.left + 28 * k, tmp.centerY() + Ui.halfCap(menuOptionPaint), menuOptionPaint);
            if (menuRight != null && i < menuRight.length && !menuRight[i].isEmpty()) {
                c.drawText(menuRight[i], tmp.right - 28 * k - menuOptionPaint.measureText(menuRight[i]),
                        tmp.centerY() + Ui.halfCap(menuOptionPaint), menuOptionPaint);
            }
        }
        c.restore();
    }

    // MARK: - Where to watch (personal): OK on a movie, series or rental shows its apps, to watch, rent or buy

    private void openOptions(Recs.Pick p) {
        if (loadingOffers == p) return;
        loadingOffers = p;
        int request = ++offerRequest;
        heroDirty = true;
        click.open();
        recs.options(p, list -> {
            if (request != offerRequest) return;
            loadingOffers = null;
            heroDirty = true;
            wake();
            if (!running || zone != Z_CARDS || sheetOpen || drawerOpen || menuOpen) return;   // the person moved on
            if (cardIndex >= cards.size() || !Recs.key(cards.get(cardIndex)).equals(Recs.key(p))) return;   // to another card
            if (list == null) {
                showToast("Não consegui ver onde assistir. Tente de novo.");
                return;
            }
            showRentMenu(p, list);
        });
    }

    private void showRentMenu(Recs.Pick p, List<Recs.Offer> offers) {
        if (menuOpen || menuTitlePaint == null) return;
        if (offers.size() > 6) offers = offers.subList(0, 6);   // the panel fits the screen
        rentMenu = true;
        pickMenu = false;
        sportMenu = false;
        menuPickItem = null;
        menuBody.clear();
        rentPick = p;
        rentOffers = offers;
        menuItem = null;
        menuWidth = RENT_MENU_W;
        float width = (menuWidth - 2 * MENU_PAD) * k, row = (menuWidth - 2 * MENU_INSET - 56) * k;
        menuTitle = TextUtils.ellipsize(p.title, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
        menuSub = "Onde assistir";
        if (offers.isEmpty()) {
            menuBody.add(Ui.tr("No offers found on the services checked."));
            Recs.Offer search = new Recs.Offer();
            search.store = "YouTube";
            search.pkg = "com.google.android.youtube.tv";
            search.url = Recs.youtubeSearch(p);
            rentOffers = offers = java.util.Collections.singletonList(search);
        }
        int n = offers.size();
        menuOptions = new String[n + 2];
        menuRight = new String[n + 2];
        TextPaint fit = new TextPaint(menuOptionPaint);
        for (int i = 0; i < n; i++) {
            Recs.Offer o = offers.get(i);
            boolean pay = o.how.equals("Alugar") || o.how.equals("Comprar");
            menuRight[i] = pay ? o.prices : o.how;
            float room = Math.max(0, row - fit.measureText(menuRight[i]) - 32 * k);
            menuOptions[i] = TextUtils.ellipsize(o.how.isEmpty() ? Ui.tr("Search on YouTube") : (pay ? o.how : "Assistir") + " no " + o.store, fit, room, TextUtils.TruncateAt.END).toString();
        }
        menuOptions[n] = "Ver trailer";
        menuOptions[n + 1] = "Fechar";
        menuRight[n] = menuRight[n + 1] = "";
        recs.trailer(p, key -> { });   // found now, so it starts as soon as it's picked
        layoutMenu();
        menuOpen = true;
        menuIndex = 0;
        menuPick.snap(0);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        spoken.focusMoved();
    }

    /** The chosen place opens its app on the title's page (Prime Video's is looked up now), else the app's home. */
    private void pickOffer(int choice) {
        List<Recs.Offer> offers = rentOffers;
        Recs.Pick p = rentPick;
        if (offers == null || p == null || choice > offers.size()) {
            click.move();
            return;
        }
        click.open();
        if (choice == offers.size()) {
            openTrailer(p);
            return;
        }
        Recs.Offer o = offers.get(choice);
        if (o.pkg == null) {
            showToast(Ui.trf("{store} has no app on this TV.", "store", o.store));
            return;
        }
        resolveOffer(p, o, false);
    }

    private void resolveOffer(Recs.Pick p, Recs.Offer o, boolean hero) {
        int request = ++offerRequest;
        recs.titleLink(p, o, !hero, url -> {
            if (!running || request != offerRequest || sheetOpen || drawerOpen || menuOpen) return;
            if (hero ? zone != Z_HERO || currentPick() != p
                    : zone != Z_CARDS || cardIndex >= cards.size() || !Recs.key(cards.get(cardIndex)).equals(Recs.key(p))) return;
            openOffer(o, url);
        });
    }

    private void openOffer(Recs.Offer o, String url) {
        if (url == null) showToast("Sem link direto agora: abrindo o " + o.store + ".");
        AppLog.w("open " + o.store + ": " + (url == null ? "home" : "link"));
        HomeApps.Item it = HomeApps.app(o.pkg, o.store, url);
        if (!HomeApps.open(activity, it, this, w / 2, h / 2, 1, 1)) showToast(Ui.trf("Couldn't open {app}.", "app", o.store));
    }

    // MARK: - Sports (personal): OK on a game shows where it's on

    private void showSportMenu(Recs.Pick p) {
        if (menuOpen || p == null || menuTitlePaint == null) return;
        List<Sports.Watch> watch = p.watch == null ? new ArrayList<>() : p.watch;
        if (watch.size() > 7) watch = watch.subList(0, 7);   // the panel fits the screen
        sportMenu = true;
        rentMenu = false;
        pickMenu = false;
        menuPickItem = null;
        menuItem = null;
        sportPick = p;
        menuBody.clear();
        menuWidth = RENT_MENU_W;
        float width = (menuWidth - 2 * MENU_PAD) * k, row = (menuWidth - 2 * MENU_INSET - 56) * k;
        menuTitle = TextUtils.ellipsize(p.title, new TextPaint(menuTitlePaint), width, TextUtils.TruncateAt.END).toString();
        String sub = (p.live ? p.rating : p.when) + (watch.isEmpty() ? "" : " · Onde assistir");
        menuSub = TextUtils.ellipsize(sub == null ? "" : sub, new TextPaint(menuSubPaint), width, TextUtils.TruncateAt.END).toString();
        if (watch.isEmpty()) menuBody.add("A transmissão ainda não foi divulgada.");
        menuOptions = new String[watch.size() + 1];
        menuRight = new String[watch.size() + 1];
        TextPaint fit = new TextPaint(menuOptionPaint);
        for (int i = 0; i < watch.size(); i++) {
            Sports.Watch w = watch.get(i);
            menuRight[i] = w.note;
            float room = Math.max(0, row - fit.measureText(w.note) - 32 * k);
            menuOptions[i] = TextUtils.ellipsize(w.name, fit, room, TextUtils.TruncateAt.END).toString();
        }
        menuOptions[watch.size()] = watch.isEmpty() ? "Fechar" : Ui.tr("Cancel");
        menuRight[watch.size()] = "";
        layoutMenu();
        menuOpen = true;
        menuIndex = 0;
        menuPick.snap(0);
        menu.target = 1;
        menuLayer.setVisibility(VISIBLE);
        menuLayer.invalidate();
        wake();
        click.open();
        spoken.focusMoved();
    }

    /** Personal: whether a game can still be reminded of (not on yet), so it shows a bell and holding OK toggles it. */
    private boolean canRemind(Recs.Pick p) {
        return p != null && p.sport && !p.live && p.startMs > System.currentTimeMillis();
    }

    private static String calendarUid(Recs.Pick p) {
        return "fmtv-" + (p.nba ? "nba-" : "") + p.id + "-" + p.startMs / 60_000L;
    }

    private boolean inCalendar(Recs.Pick p) {
        if (calendarGames == null) {
            calendarGames = Prefs.calendarGames();
            long now = System.currentTimeMillis() / 60_000L;   // forget games long over (the uid ends with the kick-off minute)
            boolean pruned = calendarGames.removeIf(u -> {
                try { return Long.parseLong(u.substring(u.lastIndexOf('-') + 1)) < now - 24 * 60; } catch (Exception e) { return true; }
            });
            if (pruned) Prefs.setCalendarGames(calendarGames);
        }
        return calendarGames.contains(calendarUid(p));
    }

    /** Held OK on a game to come: into the owner's Apple Calendar (iCloud), alert 15 min before; held again, out of it. */
    private void toggleCalendar(Recs.Pick p) {
        click.open();
        if (!ICloudCalendar.configured()) {
            showToast("Calendário não configurado: falta a senha de app do iCloud.");
            return;
        }
        String uid = calendarUid(p), title = p.title;
        boolean adding = !inCalendar(p);
        setInCalendar(uid, adding);   // the bell changes at once; back if iCloud says no
        long start = p.startMs, end = start + (p.nba ? 150 : 120) * 60_000L;
        StringBuilder notes = new StringBuilder();
        if (p.when != null && p.when.contains(" · ")) notes.append(p.when.substring(0, p.when.indexOf(" · ")));
        if (p.watch != null && !p.watch.isEmpty()) {
            StringBuilder where = new StringBuilder();
            for (Sports.Watch w : p.watch) {
                if (where.indexOf(w.name) >= 0) continue;
                where.append(where.length() == 0 ? "" : ", ").append(w.name);
            }
            notes.append(notes.length() == 0 ? "" : "\n").append("Onde assistir: ").append(where);
        }
        new Thread(() -> {
            int r = adding ? ICloudCalendar.addEvent(uid, title, start, end, notes.toString(), 15) : ICloudCalendar.removeEvent(uid);
            post(() -> {
                if (r == ICloudCalendar.ADDED || r == ICloudCalendar.ALREADY) {
                    if (running) showToast("Lembrete ativado · alerta 15 min antes");
                } else if (r == ICloudCalendar.REMOVED) {
                    if (running) showToast("Lembrete desativado");
                } else {
                    setInCalendar(uid, !adding);
                    if (running) showToast(adding ? "Não consegui adicionar ao calendário." : "Não consegui tirar do calendário.");
                }
            });
        }, "calendar").start();
    }

    private void setInCalendar(String uid, boolean on) {
        if (calendarGames == null) calendarGames = Prefs.calendarGames();
        if (on ? calendarGames.add(uid) : calendarGames.remove(uid)) Prefs.setCalendarGames(calendarGames);
        heroDirty = true;
        invalidate();
        wake();
    }

    /** A bell in a 24-unit box, as SF Symbols' bell: a round dome, straight sides, a soft flare to the rim. */
    private static Path bellPath() {
        Path b = new Path();
        b.moveTo(12, 3.2f);
        b.cubicTo(8.6f, 3.2f, 6.4f, 5.8f, 6.4f, 9.2f);
        b.lineTo(6.4f, 13.4f);
        b.cubicTo(6.4f, 14.4f, 5.6f, 15.3f, 4.8f, 16f);
        b.cubicTo(4.2f, 16.5f, 4.5f, 17.5f, 5.3f, 17.5f);
        b.lineTo(18.7f, 17.5f);
        b.cubicTo(19.5f, 17.5f, 19.8f, 16.5f, 19.2f, 16f);
        b.cubicTo(18.4f, 15.3f, 17.6f, 14.4f, 17.6f, 13.4f);
        b.lineTo(17.6f, 9.2f);
        b.cubicTo(17.6f, 5.8f, 15.4f, 3.2f, 12, 3.2f);
        b.close();
        return b;
    }

    /** The bell's clapper: a half-round under its rim. */
    private static Path clapperPath() {
        Path b = new Path();
        b.moveTo(9.4f, 18.8f);
        b.cubicTo(9.7f, 20.2f, 10.7f, 21.1f, 12, 21.1f);
        b.cubicTo(13.3f, 21.1f, 14.3f, 20.2f, 14.6f, 18.8f);
        b.close();
        return b;
    }

    /** The chosen place: open TV (the antenna's live TV), or the app (YouTube on the channel or a search). */
    private void pickWatch(int choice) {
        Recs.Pick p = sportPick;
        List<Sports.Watch> watch = p == null || p.watch == null ? null : p.watch;
        if (watch == null || choice >= Math.min(7, watch.size())) {
            click.move();
            return;
        }
        Sports.Watch place = watch.get(choice);
        click.open();
        HomeApps.Item it;
        if (place.type == Sports.Watch.LIVE_TV) {
            it = HomeApps.action(HomeApps.LIVE_TV, HomeApps.TOP_LIVE, Ui.tr("Live TV"), "live_tv");
        } else if (place.type == Sports.Watch.APP && place.pkg != null && place.prime) {
            // Personal: straight to the game's page in Prime Video (looked up now, off the UI thread); its home if not found.
            showToast("Abrindo o jogo no Prime Video…");
            new Thread(() -> {
                String link = recs.sports.primeLink(p);
                post(() -> {
                    HomeApps.Item go = HomeApps.app(place.pkg, place.name, link);
                    if (!HomeApps.open(activity, go, this, w / 2, h / 2, 1, 1)) showToast("Não consegui abrir " + place.name + ".");
                });
            }, "prime-link").start();
            return;
        } else if (place.type == Sports.Watch.APP && place.pkg != null) {
            it = HomeApps.app(place.pkg, place.name, place.url);
        } else {
            showToast(place.name + " não tem app nesta TV.");
            return;
        }
        if (!HomeApps.open(activity, it, this, w / 2, h / 2, 1, 1)) showToast("Não consegui abrir " + place.name + ".");
    }

    /** Opens a YouTube search for the title's trailer on the TV (prefers YouTube TV app). */
    private void openTrailer(Recs.Pick p) {
        if (p == null || p.title == null) return;
        // Personal: straight to the trailer's video (TMDB knows it); a search only when it has none.
        recs.trailer(p, key -> {
            if (key == null) {
                searchTrailer(p);
                return;
            }
            try {
                TrailerActivity.open(activity, key, p.title);   // in the app: Back comes back to this card
            } catch (ActivityNotFoundException | SecurityException e) {
                openYouTube("https://www.youtube.com/watch?v=" + key);
            }
        });
    }

    private void openYouTube(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            intent.setPackage("com.google.android.youtube.tv");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            showToast("YouTube não encontrado na TV.");
        }
    }

    private void searchTrailer(Recs.Pick p) {
        String q = p.title + (p.year != null && !p.year.isEmpty() ? " " + p.year : "") + " trailer oficial";
        String url = "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(q);
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
            intent.setPackage("com.google.android.youtube.tv");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException e) {
            try {
                Intent fallback = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url));
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(fallback);
            } catch (ActivityNotFoundException | SecurityException e2) {
                showToast("YouTube não encontrado na TV.");
            }
        }
    }

    private void selectTab(int index) {
        if (index == tab) return;
        tab = index;
        statusDirty = true;
        sky.invalidate();
        endBumpAt = 0;
        openFor = null;
        java.util.Arrays.fill(cardBack, 0);
        aim(cardOpen, -1, true);
        updateCards();
        cardScroll.snap(rowOffset());
        layoutCards();
        heroDirty = true;
    }

    /**
     * Background: the focused card's photo, heavily blurred and almost white; without it, a light gradient. At night,
     * the same photo almost black (or a dark gradient), drawn on top during the transition.
     */
    private void drawLightSky(Canvas c) {
        long up = SystemClock.uptimeMillis();
        float e = bgFadeAt == 0 ? 1 : fadeEase(bgFadeAt, up);
        boolean fading = bgFadeAt != 0;
        // Drawer open: the background lightens (by day) or darkens (at night), as a filter on the drawing itself.
        android.graphics.ColorFilter v = veil(tone(0.32f, 0.42f) * Ui.clamp(drawer.value), blend(0xFFFFFFFF, 0xFF000000, night));
        if (bgTo == null || (fading && bgFrom == null)) {
            if (lightGradient == null) lightGradient = Ui.gradient(h, 0xFFF5F5F7, 0xFFE2E2E7);
            if (nightGradient == null) nightGradient = Ui.gradient(h, 0xFF1C1C1E, 0xFF0B0B0D);
            fill.setColorFilter(v);
            fill.setColor(0xFF000000);
            if (continueMode()) {
                drawTint(c);
            } else if (night < 0.999f) {
                fill.setShader(lightGradient);
                c.drawRect(screen, fill);
            }
            if (night > 0.001f && !continueMode()) {
                fill.setShader(nightGradient);
                fill.setAlpha(Math.round(255 * night));
                c.drawRect(screen, fill);
                fill.setAlpha(255);
            }
            fill.setShader(null);
            fill.setColorFilter(null);
        }
        imagePaint.setColorFilter(v);
        if (fading && bgFrom != null && bgTo != null && drawSkyMix(c, e)) {
            imagePaint.setColorFilter(null);
            return;
        }
        if (fading && bgFrom != null) drawLightImage(c, bgFrom, bgTo == null ? 1 - e : 1);
        if (bgTo != null) drawLightImage(c, bgTo, fading ? e : 1);
        imagePaint.setColorFilter(null);
    }

    // Personal: the swap from one photo to the next is blended here (the photos are 240×135) and drawn as one opaque
    // image, like a still background. On a TCL (Mali-G52) a still photo costs the GPU ~2 ms a frame, but two drawn one
    // over the other with transparency kept the GPU at 24 ms a frame for the whole 0.8 s of the swap (browsing quickly:
    // 11% of the frames late, 0.7% like this); blending them in an AGSL shader was worse. By day or by night (not in
    // between: two images each). The colour filter (the drawer's veil) is already on imagePaint.
    private Bitmap skyMix, skyMixA, skyMixB;
    private int[] skyPxA, skyPxB, skyPxOut;
    private int skyMixStep = -1;

    private Bitmap skyImage(Backdrop b) {
        if (night <= 0.001f) return b.lightImage;
        if (night >= 0.999f) return b.nightImage;
        return null;
    }

    private boolean drawSkyMix(Canvas c, float e) {
        Bitmap a = skyImage(bgFrom), b = skyImage(bgTo);
        if (a == null || b == null || a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) return false;
        int w = a.getWidth(), h = a.getHeight(), n = w * h;
        if (skyMix == null || skyMix.getWidth() != w || skyMix.getHeight() != h) {
            skyMix = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            skyPxA = new int[n];
            skyPxB = new int[n];
            skyPxOut = new int[n];
            skyMixA = skyMixB = null;
        }
        if (a != skyMixA || b != skyMixB) {
            a.getPixels(skyPxA, 0, w, 0, 0, w, h);
            b.getPixels(skyPxB, 0, w, 0, 0, w, h);
            skyMixA = a;
            skyMixB = b;
            skyMixStep = -1;
        }
        int step = Math.round(e * 255);   // 256 steps: the same frame twice is not blended again
        if (step != skyMixStep) {
            skyMixStep = step;
            int f = step, g = 255 - step;
            for (int i = 0; i < n; i++) {
                int x = skyPxA[i], y = skyPxB[i];
                int rb = (((x & 0xFF00FF) * g + (y & 0xFF00FF) * f) >>> 8) & 0xFF00FF;
                int gg = (((x & 0x00FF00) * g + (y & 0x00FF00) * f) >>> 8) & 0x00FF00;
                skyPxOut[i] = 0xFF000000 | rb | gg;
            }
            skyMix.setPixels(skyPxOut, 0, w, 0, 0, w, h);
        }
        imagePaint.setAlpha(255);
        c.drawBitmap(skyMix, null, screen, imagePaint);
        return true;
    }

    /** The card's colour as a pale tint by day, a deep one at night, with a fixed shade toward the bottom. */
    private void drawTint(Canvas c) {
        fill.setShader(null);
        fill.setColor(tintColor(blend(tintFrom, tintTo, Ui.clamp(tintMix.value))));
        c.drawRect(screen, fill);
        if (tintShade == null) tintShade = new LinearGradient(0, 0, 0, h, 0x00000000, 0x33000000, Shader.TileMode.CLAMP);
        fill.setShader(tintShade);
        c.drawRect(screen, fill);
        fill.setShader(null);
    }

    /** The colour to ease toward: the focused card's (or the last one focused), once its picture is in. */
    private void updateTint() {
        if (!continueMode() || watching.isEmpty()) {
            if (tinted) {
                tinted = false;
                tintFrom = tintTo = TINT_WAIT;
                tintMix.snap(1);
                sky.invalidate();
                platter.invalidate();
                if (bgTo == null && bgFadeAt == 0) neutralGlass();
            }
            return;
        }
        WatchNext.Item it = watching.get(Math.min(watchIndex, watching.size() - 1));
        Integer color = watchArt.color(it.pictureKey, it.bannerKey);
        if (color == null || tinted && color == tintTo) return;
        // The first colour eases in from TINT_WAIT like any other change: no jump when the pictures arrive.
        tinted = true;
        tintFrom = blend(tintFrom, tintTo, Ui.clamp(tintMix.value));
        tintTo = color;
        tintMix.snap(0);
        tintMix.target = 1;
        easeGlass();
        sky.invalidate();
        platter.invalidate();
        drawerDirty = heroDirty = true;
        wake();
    }

    /**
     * The glass eases from the old tint to the new one with the background: both as images, blended by the doFrame
     * (Android 13+, where the glass reads them). Before that, the glass is a flat fill of glassLight(), which already
     * follows the tint: no images to fill on every move.
     */
    private void easeGlass() {
        if (bgTo != null || bgFadeAt != 0 || Build.VERSION.SDK_INT < 33) return;
        if (tintGlassPx == null) tintGlassPx = new int[Backdrop.GW * Backdrop.GH];
        plainImage(neutralGlassPx, Backdrop.GW, Backdrop.GH, tintFrom);
        plainImage(tintGlassPx, Backdrop.GW, Backdrop.GH, tintTo);
        scene.setGlassImages(neutralGlassPx, tintGlassPx);
        scene.setGlassMix(0);
        plainImage(neutralFrostPx, Backdrop.FW, Backdrop.FH, tintTo);   // the drawer's glass: closed while the row moves
        scene.setFrost(neutralFrostPx);
        nightPair = false;
        glassEasing = true;
    }

    private void drawLightImage(Canvas c, Backdrop b, float alpha) {
        if (night < 0.999f || b.nightImage == null) drawImage(c, b.lightImage, alpha);
        if (night > 0.001f) drawImage(c, b.nightImage, alpha * night);
    }

    private void drawLightTop(Canvas c) {
        applyTone();
        if (clockMode()) {
            titleRight = 0;
            drawClock(c);
            if (HomeData.coinCount() > 0 || playingTab != null) drawQuotes(c);
            return;
        }
        // Personal: a greeting for the time of day; the date and the weather are on the right, beside the clock.
        if (cinematic()) {
            titleRight = 0;
            lTab.setColor(tone(0xff373737,0xffeaeaea));
            if (!homeTab()) cinema.details(c, zone == Z_CARDS, trailerFocus, trailerLoading, rowHint);
        } else {
            String hello = picksMode() ? greeting() : Ui.tr("Continue Watching");
            c.drawText(hello, MARGIN * k - Ui.leftBearing(lTitle, hello), L_TITLE_BASE * k, lTitle);
            titleRight = MARGIN * k + lTitle.measureText(hello);
        }
        if (!picksMode()) {
            if (continueMode()) drawWatchRow(c);
            if (HomeData.coinCount() > 0 || playingTab != null) drawQuotes(c);
            return;
        }
        float selectedFocus = Ui.clamp(topFocus[tab].value);
        boolean activePill = cinematic() && (zone != Z_TOP || topIndex == tab);
        if (cinematic()) {
            // The selected tab stays visible while browsing the row below it.
            if (activePill) {
                fill.setShader(null);
                fill.setColor(palette().ink);
                c.drawRoundRect(topRects[tab],30*k,30*k,fill);
            }
        } else if (TABS > 0 && topRects[firstTab()].width() > 0) {
            float pad = 6 * k;
            float capRight = searchInPill() ? topRects[TABS].right : topRects[TABS - 1].right;
            tmp.set(topRects[firstTab()].left - pad, topRects[firstTab()].top - pad, capRight + pad, topRects[firstTab()].bottom + pad);
            float rr = tmp.height() / 2;
            tmp.offset(0, 4 * k);
            shadowDeep.setColor(Ui.alpha(0xFF000000, tone(0.06f, 0.1f)));   // personal: softer at night
            shadows.drawCached(c, tmp, rr, DEEP_BLUR * k, shadowDeep);
            tmp.offset(0, -4 * k);
            fill.setShader(null);
            fill.setColor(tone(0x8CFFFFFF, 0x17FFFFFF));
            c.drawRoundRect(tmp, rr, rr, fill);
            rim.setShader(null);
            rim.setColor(tone(0x14000000, 0x12FFFFFF));
            rim.setStrokeWidth(1.5f * k);
            tmp.inset(0.75f * k, 0.75f * k);
            c.drawRoundRect(tmp, rr, rr, rim);
            rim.setStrokeWidth(2.5f * k);
            RectF r = topRects[tab];
            float pr = r.height() / 2;
            fill.setColor(Ui.alpha(tone(0x14000000, 0x1CFFFFFF), 1 - selectedFocus));
            if (selectedFocus < 0.99f) c.drawRoundRect(r, pr, pr, fill);
        }
        for (int i = firstTab(); i < TABS; i++) {
            RectF r = topRects[i];
            // Let the previous capsule settle as the new one rises, without sampling the whole layer.
            float focus = Ui.clamp(topFocus[i].value);
            if (focus > 0.01f) {
                float s = 1 + 0.05f * focus;
                cell.set(r.centerX() - r.width() * s / 2, r.centerY() - r.height() * s / 2,
                        r.centerX() + r.width() * s / 2, r.centerY() + r.height() * s / 2);
                float rr = cell.height() / 2;
                if (focus > 0.01f) {
                    tmp.set(cell);
                    tmp.offset(0, 8 * k * focus);
                    shadow.setColor(Ui.alpha(0xFF000000, tone(0.22f, 0.4f) * focus));
                    if (cinematic()) shadows.drawCached(c, tmp, 30*k, SHADOW_BLUR*k, shadow);
                    else shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
                }
                fill.setShader(null);
                fill.setColor(Ui.alpha(cinematic() ? palette().ink : WHITE, focus));
                c.drawRoundRect(cell, rr, rr, fill);
            }
            Paint p = i == tab ? lTabOn : lTab;
            int ink = p.getColor();
            p.setColor(activePill && i == tab ? palette().onSelected : blend(i == tab ? tone(L_INK, WHITE) : ink, cinematic() ? palette().onSelected : L_INK, focus));
            c.drawText(tabs()[i], r.centerX() - p.measureText(tabs()[i]) / 2, r.centerY() + Ui.halfCap(p), p);
            p.setColor(ink);
        }
        if (searchInPill()) {   // personal: the magnifier at the capsule's end, with the tabs' white focus pill
            RectF r = topRects[TABS];
            float f = Ui.clamp(topFocus[TABS].value), s = 1 + 0.05f * f;
            cell.set(r.centerX() - r.width() * s / 2, r.centerY() - r.height() * s / 2,
                    r.centerX() + r.width() * s / 2, r.centerY() + r.height() * s / 2);
            float rr = cell.height() / 2;
            if (f > 0.01f) {
                tmp.set(cell);
                tmp.offset(0, 8 * k * f);
                shadow.setColor(Ui.alpha(0xFF000000, tone(0.22f, 0.4f) * f));
                if (cinematic()) shadows.drawCached(c, tmp, 30*k, SHADOW_BLUR*k, shadow);
                else shadows.draw(c, tmp, rr, SHADOW_BLUR * k, shadow);
                fill.setShader(null);
                fill.setColor(Ui.alpha(cinematic() ? palette().ink : WHITE, f));
                c.drawRoundRect(cell, rr, rr, fill);
            }
            Symbols.draw(getContext(), c, "search", cell.centerX(), cell.centerY(), (cinematic() ? 28 : 26) * k * s, blend(lTab.getColor(), cinematic() ? palette().onSelected : L_INK, f));
        }
        if (homeTab()) return;
        layoutCards();
        if (cinematic()) {
            c.save();
            c.clipRect((Gallery.ROW_LEFT-18)*k,690*k,(Gallery.ROW_RIGHT+18)*k,978*k);
            for (int i = 0; i < cards.size(); i++) if (i != cardIndex) drawCinemaCard(c, i);
            if (cardIndex < cards.size()) drawCinemaCard(c, cardIndex);
            c.restore();

            if (playingTab != null) drawQuotes(c);
            return;
        }
        if (cards.isEmpty() && Recs.SAVED.equals(TAB_KIND[tab])) {
            c.drawText(Ui.tr("None yet."), MARGIN * k, 427 * k, lCardTitle);
            return;
        }
        int top = -1;
        // The others aren't drawn: at 3, no card peeks in at the right edge (personal: extra pages add theirs).
        int slots = Math.min(Recs.MAX_SHOWN, Math.max(cardSlots, cards.size()));
        for (int i = 0; i < slots; i++) if (cardFocus[i].value > 0.02f && (top < 0 || cardFocus[i].value > cardFocus[top].value)) top = i;
        for (int i = 0; i < slots; i++) if (i != top) drawLightCard(c, i);
        if (top >= 0) drawLightCard(c, top);
        if (HomeData.coinCount() > 0 || playingTab != null) drawQuotes(c);
    }

    private void drawCinemaCard(Canvas c, int i) {
        RectF base = cardRects[i];
        if (base.right < (Gallery.ROW_LEFT-18)*k || base.left > (Gallery.ROW_RIGHT+18)*k) return;
        float f = Ui.clamp(cardFocus[i].value);
        Recs.Pick p = cards.get(i);
        cell.set(base);
        cell.inset(-7 * k * f, -4 * k * f);
        float radius = 23 * k;
        Backdrop wide = recs.peekBackdrop(p);
        Recs.Poster poster = recs.peekPoster(p);
        float alpha = i == cardIndex ? 1 : .94f;
        if (wide != null && wide.wide != null && (p.sport || poster == null)) {
            coverImage(c, wide.wide, wide.wideShader, cell, radius, alpha);
        } else if (poster != null) {
            coverImage(c, poster.bitmap, poster.shader, cell, radius, alpha);
        } else {
            fill.setShader(null);
            fill.setColor(palette().surface);
            c.drawRoundRect(cell, radius, radius, fill);
        }
        cinema.outline(c, cell, radius, f);
        if (p.sport && p.rating != null) drawGameBadge(c, p, 1, true);
        cinema.caption(c, base, cell, i, f, i == cardIndex);
        if (loadingOffers == p) drawPosition(c, cell, 1, true);
    }

    /** Use the same game times and calendar state in both layouts. Cinema already shows the full score above. */
    private void drawGameBadge(Canvas c, Recs.Pick p, float a, boolean compact) {
        float padX = 12 * k, ph = (compact ? 31 : 34) * k, inset = (compact ? 10 : 14) * k;
        // The fullest label that fits the card: "AO VIVO  103–85 · 4º Q 7:27", "103–85 · 4º Q 7:27", "103–85 · 4º Q".
        String label = compact && p.live ? "AO VIVO" : p.rating;
        float room = cell.width() - 2 * inset - 2 * padX;
        if (lBadge.measureText(label) > room && p.ratingShort != null) label = p.ratingShort;
        if (lBadge.measureText(label) > room && p.ratingTiny != null) label = p.ratingTiny;
        float pw = lBadge.measureText(label) + 2 * padX;
        tmp.set(cell.left + inset, cell.top + inset, cell.left + inset + pw, cell.top + inset + ph);
        fill.setShader(null);
        fill.setColor(Ui.alpha(p.live ? 0xFFE5242B : 0xB3000000, a));
        c.drawRoundRect(tmp, ph / 2, ph / 2, fill);
        lBadge.setColor(Ui.alpha(WHITE, a));
        c.drawText(label, tmp.left + padX, tmp.centerY() + Ui.halfCap(lBadge), lBadge);
        if (canRemind(p) && cell.width() - 2 * inset > pw + ph + 8 * k) {   // personal: the reminder's bell, top right
            boolean on = inCalendar(p);
            float bx = cell.right - inset - ph, by = cell.top + inset;
            tmp.set(bx, by, bx + ph, by + ph);
            fill.setColor(Ui.alpha(on ? WHITE : 0xB3000000, a));   // the time label's smoke; lit, white like a focused button
            c.drawRoundRect(tmp, ph / 2, ph / 2, fill);
            c.save();
            float u = ph * 0.62f / 24f;
            c.translate(tmp.centerX() - 12 * u, tmp.centerY() - 12 * u);
            c.scale(u, u);
            int ink = Ui.alpha(on ? 0xFF000000 : WHITE, a);
            fill.setColor(ink);
            c.drawPath(bellClapper, fill);
            if (on) {
                c.drawPath(bell, fill);
            } else {
                rim.setShader(null);
                rim.setColor(ink);
                rim.setStrokeWidth(1.7f);
                rim.setStrokeJoin(Paint.Join.ROUND);
                c.drawPath(bell, rim);
                rim.setStrokeJoin(Paint.Join.MITER);
                rim.setStrokeWidth(2.5f * k);
            }
            c.restore();
        }
    }

    /** A compact position indicator on the focused picture. Smaller ends mean there are more titles beyond them. */
    private void drawPosition(Canvas c, RectF frame, float opacity, boolean pending) {
        int count = cards.size();
        if (count < 2 && !pending) return;
        int visible = pending ? 3 : Math.min(count, 7);
        int first = CardRail.windowStart(cardIndex, count, visible);
        float right = frame.right - 18 * k, y = frame.bottom - 34 * k;
        float width = (visible * 18 + (pending ? 14 : 30)) * k;
        railPaint.setColor(Ui.alpha(0xA6111116, opacity));
        c.drawRoundRect(right - width, y - 16 * k, right, y + 16 * k, 16 * k, 16 * k, railPaint);
        float x = right - width + 16 * k;
        for (int n = 0; n < visible; n++) {
            int i = first + n;
            boolean active = !pending && i == cardIndex;
            boolean edge = (n == 0 && first > 0) || (n == visible - 1 && i < count - 1);
            float radius = !pending && edge && !active ? 2.6f * k : 4 * k;
            railPaint.setColor(Ui.alpha(active || pending ? 0xFFFFFFFF : 0x88FFFFFF, opacity));
            if (active) {
                c.drawRoundRect(x - radius, y - radius, x + 16 * k + radius, y + radius, radius, radius, railPaint);
                x += 16 * k;
            } else c.drawCircle(x, y, radius, railPaint);
            x += 18 * k;
        }
    }

    /** Bom dia (5–12 h), Boa tarde (12–18 h), Boa noite: in Porto Alegre's time, like the clock. */
    private String greeting() {
        int hour = greetingHour;
        if (hour >= 5 && hour < 12) return Ui.tr("Good morning");
        return hour >= 12 && hour < 18 ? Ui.tr("Good afternoon") : Ui.tr("Good evening");
    }

    private boolean picksOn() {
        return Recs.hasKey(getContext());
    }

    private void drawClock(Canvas c) {
        float x = MARGIN * k;
        c.drawText(dateText, x - Ui.leftBearing(lDate, dateText), L_DATE_BASE * k, lDate);
        c.drawText(clockText, x - Ui.leftBearing(lClock, clockText), L_CLOCK_BASE * k, lClock);
        HomeData.Weather wx = data.weather;
        if (!Prefs.weather() || Double.isNaN(wx.temp)) return;
        if (data.weatherAt != weatherLineAt || Prefs.version != weatherLinePrefs || !Ui.language.equals(weatherLineLanguage)) {
            weatherLineAt = data.weatherAt;
            weatherLinePrefs = Prefs.version;
            weatherLineLanguage = Ui.language;
            weatherLine = HomeData.degrees(wx.temp) + "  " + HomeData.condition(wx.code, wx.isDay) + "   "
                    + HomeData.highLow(wx, "  ");
        }
        float size = 40 * k, base = L_WEATHER_BASE * k;
        String symbol = Symbols.weather(wx.code, wx.isDay);
        float sw = Symbols.width(getContext(), symbol, size);
        Symbols.draw(getContext(), c, symbol, x + sw / 2, base - Ui.halfCap(lWeather), size, lWeather.getColor());
        c.drawText(weatherLine, x + sw + 16 * k, base, lWeather);
    }

    /**
     * Recommendation card: the title's photo (already at the focused card size, so it stays sharp), rounded corners and
     * a soft shadow; when focused, it rises and lights up its border (personal: no growing, so the open card keeps to the
     * margins; its width already marks it). Below it, the title (and on the large
     * card, genre · runtime · service).
     */
    private void drawLightCard(Canvas c, int i) {
        RectF base = cardRects[i];
        if (base.right < 0 || base.left > getWidth()) return;   // slid off screen
        Recs.Pick p = i < cards.size() ? cards.get(i) : null;
        float v = cardFocus[i].value, f = Ui.clamp(v), s = 1;
        float bw = base.width(), bh = base.height(), r0 = 18 * k;
        float cx = base.centerX(), cy = base.centerY() - 6 * k * v;
        cell.set(cx - bw * s / 2, cy - bh * s / 2, cx + bw * s / 2, cy + bh * s / 2);
        float r = r0 * s;
        boolean peeking = base.left > (CONTENT_R - 100) * k;
        float edgeAlpha = peeking ? 0.62f : 1f;
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
        tmp.offset(0, (10 + 14 * f) * k);
        shadowDeep.setColor(Ui.alpha(0xFF000000, (tone(0.14f, 0.32f) + tone(0.2f, 0.28f) * f) * edgeAlpha));
        shadows.drawCached(c, tmp, r0, DEEP_BLUR * k, shadowDeep);
        c.restore();
        Backdrop b = recs.peekBackdrop(p);
        Bitmap img = b == null ? null : b.wide;
        Recs.Poster poster = recs.peekPoster(p);
        float open = Ui.clamp(cardOpen[i].value);
        if (poster != null) {   // narrow: the poster; as the card widens the backdrop fades in over it
            float want = img == null ? 0 : Ui.clamp((open - 0.04f) / 0.4f);
            float back = cardBack[i] = Math.min(want, cardBack[i] + frameDt / BACK_FADE);
            if (back < want) {
                heroDirty = true;
                wake();
            }
            if (back < 0.999f) coverImage(c, poster.bitmap, poster.shader, cell, r, edgeAlpha);   // not once the backdrop covers it
            if (back > 0.001f) coverImage(c, img, b.wideShader, cell, r, back * edgeAlpha);
        } else if (img != null) {
            coverImage(c, img, b.wideShader, cell, r, edgeAlpha);
        } else {
            fill.setShader(null);
            fill.setColor(Ui.alpha(tone(0xFFDADADF, 0xFF2C2C2E), edgeAlpha));
            c.drawRoundRect(cell, r, r, fill);
        }
        if (f > 0.01f) {
            imageMatrix.setScale(bw, bh);
            lightSheen.setLocalMatrix(imageMatrix);
            lightRim.setLocalMatrix(imageMatrix);
            int alpha = Math.round(255 * f);
            c.save();
            c.translate(cx, cy);
            c.scale(s, s);
            tmp.set(-bw / 2, -bh / 2, bw / 2, bh / 2);
            sheen.setShader(lightSheen);
            sheen.setAlpha(alpha);
            c.drawRoundRect(tmp, r0, r0, sheen);
            sheen.setAlpha(255);
            rim.setShader(lightRim);
            rim.setAlpha(alpha);
            rim.setStrokeWidth(2.5f * k / s);
            c.drawRoundRect(tmp, r0, r0, rim);
            rim.setStrokeWidth(2.5f * k);
            rim.setAlpha(255);
            c.restore();
        }
        if (p != null && p.sport && p.rating != null) drawGameBadge(c, p, edgeAlpha, false);
        if (p != null && i == cardIndex && open > 0.5f && f > 0.1f) {
            drawPosition(c, cell, f * smoothstep(0.5f, 1, open), p == loadingOffers);
        }
        // The cards peeking in at the sides show only their image: their text would start off screen.
        if (p == null || base.left < 0 || base.left > (CONTENT_R - 100) * k) return;
        // Personal: rating pill beside the title when the whole title fits with it; else first on the details line.
        String name = p.title == null ? "" : p.title;
        float titleW = lCardTitle.measureText(name);
        String badgeText = p.sport ? null : p.rating;   // personal (Apple look): a plain outlined label; games have theirs on the picture
        float badgePadX = 11 * k, badgeH = 30 * k;
        float badgeW = badgeText == null ? 0 : lBadge.measureText(badgeText) + 2 * badgePadX;
        boolean beside = badgeText != null && titleW + 16 * k + badgeW <= bw;
        if (titleW > bw) {
            fitPaint.set(lCardTitle);
            name = TextUtils.ellipsize(name, fitPaint, bw, TextUtils.TruncateAt.END).toString();
        }
        c.drawText(name, base.left, base.bottom + 46 * k, lCardTitle);
        if (beside) {
            float bx = base.left + titleW + 16 * k;
            float bcy = base.bottom + 46 * k - Ui.halfCap(lCardTitle);
            tmp.set(bx, bcy - badgeH / 2, bx + badgeW, bcy + badgeH / 2);
            float br = 7 * k;
            fill.setShader(null);
            if (p.live) {   // personal: a game on now, in red
                fill.setColor(0xFFE5242B);
                c.drawRoundRect(tmp, br, br, fill);
                lBadge.setColor(WHITE);
            } else {
                fill.setColor(tone(0x0A000000, 0x14FFFFFF));
                c.drawRoundRect(tmp, br, br, fill);
                rim.setShader(null);
                rim.setColor(tone(0x3D000000, 0x59FFFFFF));
                rim.setStrokeWidth(1.5f * k);
                tmp.inset(0.75f * k, 0.75f * k);
                c.drawRoundRect(tmp, br, br, rim);
                rim.setStrokeWidth(2.5f * k);
                lBadge.setColor(tone(0xFF48484A, 0xFFD1D1D6));
            }
            c.drawText(badgeText, bx + badgePadX, bcy + Ui.halfCap(lBadge), lBadge);
        }
        if (open <= 0.02f) return;
        String meta = beside || p.sport ? p.meta : p.metaWithRating();
        if (meta != null && !meta.isEmpty()) {
            fitPaint.set(lCardMeta);
            int a = lCardMeta.getAlpha();
            lCardMeta.setAlpha(Math.round(a * open));
            c.drawText(TextUtils.ellipsize(meta, fitPaint, bw, TextUtils.TruncateAt.END).toString(), base.left, base.bottom + 80 * k, lCardMeta);
            lCardMeta.setAlpha(a);
        }
    }

    /**
     * The round buttons (Live TV, HDMI Inputs and Settings by default): icon-only glass circles (light by day, smoked at
     * night); the focused one turns white with a dark icon (the tvOS focus) and its name appears at their left. Above
     * them, the clock (personal), except where the big one already shows the time.
     */
    private void drawLightButtons(Canvas c) {
        applyTone();
        if (cinematic()) {
            int first = firstRound() - TABS;
            float right = lightButtons.size() > first ? topRects[firstRound()].left - 34 * k : CONTENT_R * k;
            String tip = null;
            for (int i = first; i < lightButtons.size(); i++) {
                HomeApps.Item item = lightButtons.get(i);
                RectF r = topRects[TABS + i];
                float f = Ui.clamp(topFocus[TABS + i].value);
                if (f > 0.5f) tip = item.label;
                fill.setShader(null);
                fill.setColor(blend(palette().surface, palette().ink, f));
                c.drawCircle(r.centerX(), r.centerY(), (26 + 3 * f) * k, fill);
                Symbols.draw(getContext(), c, item.symbol, r.centerX(), r.centerY(), 22 * k,
                        blend(palette().ink, palette().onSelected, f));
            }
            cinema.status(c, right, topClockText, data.weather, sleepText, tip);
            return;
        }
        boolean showClock = !clockMode();
        float clockLeft = CONTENT_R * k - (showClock ? lTopClock.measureText(topClockText) : 0);
        if (showClock) c.drawText(topClockText, clockLeft, L_TITLE_BASE * k, lTopClock);
        float metaLeft = clockLeft;
        if (showClock) {
            // Personal: the date over the weather, a small stack right-aligned against the clock (as complications sit
            // beside the time on a watch face), spanning the digits' height, with a hairline between them.
            HomeData.Weather wx = data.weather;
            boolean weather = Prefs.weather() && !Double.isNaN(wx.temp);
            if (weather && (wx != captionWeather || Prefs.version != captionPrefs || !Ui.language.equals(captionLanguage))) {
                captionWeather = wx;
                captionPrefs = Prefs.version;
                captionLanguage = Ui.language;
                weatherCaption = HomeData.condition(wx.code, wx.isDay) + "  " + HomeData.degrees(wx.temp);
            }
            float capTop = L_TITLE_BASE * k - 2 * Ui.halfCap(lTopClock);
            float right = clockLeft - 22 * k;
            line.setColor(tone(0x26000000, 0x33FFFFFF));
            line.setStrokeWidth(1.5f * k);
            c.drawLine(right, capTop - 2 * k, right, L_TITLE_BASE * k + 2 * k, line);
            right -= 22 * k;
            float top = capTop + 2 * Ui.halfCap(lTopMeta), bottom = L_TITLE_BASE * k, stackLeft = right;
            if (!dateText.isEmpty()) {
                lTopMeta.setColor(tone(L_INK, WHITE));
                float dw = lTopMeta.measureText(dateText);
                c.drawText(dateText, right - dw, weather ? top : (top + bottom) / 2, lTopMeta);
                stackLeft = Math.min(stackLeft, right - dw);
                lTopMeta.setColor(tone(L_DIM, 0xFF98989D));
            }
            if (weather) {
                float tw = lTopMeta.measureText(weatherCaption);
                c.drawText(weatherCaption, right - tw, bottom, lTopMeta);
                float iconSize = 28 * k;
                String sym = Symbols.weather(wx.code, wx.isDay);
                float sw = Symbols.width(getContext(), sym, iconSize);
                Symbols.draw(getContext(), c, sym, right - tw - 10 * k - sw / 2, bottom - Ui.halfCap(lTopMeta), iconSize, lTopMeta.getColor());
                stackLeft = Math.min(stackLeft, right - tw - 10 * k - sw);
            }
            metaLeft = stackLeft;   // the sleep timer's line goes left of the stack
        }
        for (int i = firstRound() - TABS; i < lightButtons.size(); i++) {
            HomeApps.Item it = lightButtons.get(i);
            RectF r = topRects[TABS + i];
            float f = Ui.clamp(topFocus[TABS + i].value), s = 1 + 0.1f * f, rad = r.width() / 2 * s;
            cell.set(r.centerX() - rad, r.centerY() - rad, r.centerX() + rad, r.centerY() + rad);
            tmp.set(cell);
            tmp.offset(0, (6 + 8 * f) * k);
            shadow.setColor(Ui.alpha(0xFF000000, tone(0.1f, 0.14f) + tone(0.14f, 0.2f) * f));
            shadows.draw(c, tmp, rad, SHADOW_BLUR * k, shadow);
            scene.liquid(c, cell, rad, tone(glassLight(), SMOKE), tone(0.55f, 0.5f), tone(0.02f, 0.01f), 12 * k, 8 * k,
                    tone(0.6f, 0.22f), (1 - f) * tone(1f, 0.75f));
            if (f > 0.01f) {
                fill.setShader(null);
                fill.setColor(Ui.alpha(0xFFFFFFFF, f));
                c.drawCircle(cell.centerX(), cell.centerY(), rad, fill);
            }
            Symbols.draw(getContext(), c, it.symbol, cell.centerX(), cell.centerY(), 21 * k * s,
                    blend(tone(L_INK, 0xEBFFFFFF), L_INK, f));
            if (f > 0.01f) {
                String label = it.label;
                float x = topRects[firstRound()].left - 28 * k - lTip.measureText(label) / 2;
                lTip.setAlpha(Math.round(255 * f));
                c.drawText(label, x, r.centerY() + Ui.halfCap(lTip), lTip);
            }
        }
        if (sleepText.isEmpty()) return;
        float right = metaLeft - 28 * k, cy = (L_TITLE_BASE - 28) * k;
        float tw = lQuote.measureText(sleepText), size = lQuote.getTextSize();
        c.drawText(sleepText, right - tw, cy + Ui.halfCap(lQuote), lQuote);
        Symbols.draw(getContext(), c, "bedtime", right - tw - size * 0.9f, cy, size, lQuote.getColor());
    }

    private boolean moveLight(int dx, int dy) {
        if (cinematic() && zone == Z_SHELF) {
            if (dy < 0 && shelfIndex < AppRows.COLS) {
                if (gridOpen) gridOpen = false;
                else { zone = Z_TOP; topIndex = 0; }
            } else {
                int next = AppRows.move(shelfIndex, shelf.size(), dx, dy);
                if (next == shelfIndex) return true;
                shelfIndex = next;
                gridOpen = next >= AppRows.COLS;
            }
            retarget(false);
            click.move();
            return true;
        }
        switch (zone) {
            case Z_SHELF:
                // Up from an empty shelf too: move()'s older zones (the hero, the corner capsule) aren't drawn any more.
                if (dy >= 0) return false;
                if (!picksMode()) {
                    // No tabs or picks: up goes to what you were watching, or to the corner buttons.
                    if (continueMode() && !watching.isEmpty()) {
                        zone = Z_WATCH;
                    } else if (!lightButtons.isEmpty()) {
                        zone = Z_TOP;
                        topIndex = TABS;
                    } else {
                        return true;
                    }
                    break;
                }
                if (cards.isEmpty()) {
                    if (!picksOn() && lightButtons.isEmpty()) return true;   // no tabs and no buttons above
                    zone = Z_TOP;
                    topIndex = picksMode() ? tab : TABS;
                } else {
                    zone = Z_CARDS;
                    if (!cinematic()) cardIndex = nearest(cardRects, cards.size(), shelf.isEmpty() ? w / 2f : tileRects[shelfIndex].centerX());
                }
                break;
            case Z_CARDS:
                if (dx > 0 && cardIndex == cards.size() - 1) {
                    endOfCards();
                    return true;
                }
                if (dx != 0) {
                    int next = Math.max(0, Math.min(cards.size() - 1, cardIndex + dx));
                    if (next == cardIndex) return true;
                    endBumpAt = 0;
                    cardIndex = next;
                } else if (dy < 0) {
                    zone = Z_TOP;
                    topIndex = tab;     // as on Apple TV: moving up to the tabs focuses the selected tab
                } else {
                    if (cinematic()) return true;
                    zone = Z_SHELF;
                    if (!cinematic() && !shelf.isEmpty()) shelfIndex = nearest(tileRects, tileRects.length, cardRects[cardIndex].centerX());
                }
                break;
            case Z_WATCH:
                if (dx != 0) {
                    int next = Math.max(0, Math.min(watching.size() - 1, watchIndex + dx));
                    if (next == watchIndex) return true;
                    watchIndex = next;
                } else if (dy < 0) {
                    if (lightButtons.isEmpty()) return true;
                    zone = Z_TOP;
                    topIndex = TABS;
                } else {
                    zone = Z_SHELF;
                }
                break;
            case Z_TOP:
                if (dx != 0 && !picksMode() && topIndex + dx < TABS) return true;   // no tabs to the left
                if (dy > 0 && !picksMode()) {
                    zone = continueMode() && !watching.isEmpty() ? Z_WATCH : Z_SHELF;
                    break;
                }
                if (dx != 0) {
                    int next = Math.max(picksMode() ? firstTab() : TABS, Math.min(TABS - 1 + lightButtons.size(), topIndex + dx));
                    if (next == topIndex) return true;
                    topIndex = next;
                    if (topIndex < TABS) selectTab(topIndex);   // like Apple TV tabs: focusing a tab selects it
                } else if (dy > 0) {
                    if (cards.isEmpty()) {
                        if (cinematic() && !homeTab()) return true;
                        zone = Z_SHELF;
                    } else {
                        zone = Z_CARDS;
                        if (!cinematic() && (topIndex != tab || !rail.visited(tab))) {
                            cardIndex = nearest(cardRects, cards.size(), topRects[topIndex].centerX());
                        }
                    }
                } else if (topIndex < TABS && !lightButtons.isEmpty()) {
                    topIndex = TABS;   // up from the tabs reaches the corner buttons without walking the row
                } else {
                    return true;
                }
                break;
            default:
                return false;
        }
        retarget(false);
        click.move();
        return true;
    }

    private static int nearest(RectF[] rects, int count, float x) {
        int best = 0;
        float bestDistance = Float.MAX_VALUE;
        for (int i = 0; i < Math.min(count, rects.length); i++) {
            float d = Math.abs(rects[i].centerX() - x);
            if (d < bestDistance) {
                bestDistance = d;
                best = i;
            }
        }
        return best;
    }

    // MARK: - Helpers

    /** Rounds a shape's edges to whole pixels (crisp at rest; a scale animation moves them again). */
    private static void snap(RectF r) {
        r.set(Math.round(r.left), Math.round(r.top), Math.round(r.right), Math.round(r.bottom));
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Ui.clamp((x - e0) / (e1 - e0));
        return t * t * (3 - 2 * t);
    }

    private static int blend(int a, int b, float f) {
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        return (Math.round(aa + (ba - aa) * f) << 24) | (Math.round(ar + (br - ar) * f) << 16)
                | (Math.round(ag + (bg - ag) * f) << 8) | Math.round(ab + (bb - ab) * f);
    }
}

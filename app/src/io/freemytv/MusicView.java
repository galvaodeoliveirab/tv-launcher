package io.freemytv;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.*;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Personal: a record player on a walnut sideboard, playing what the TV's Spotify plays. The disc turns at 33⅓ while there is
 * music; the needle stands where the track is; a new track lifts the arm and changes the sleeve. Down opens the crates.
 *
 * What is playing comes from Spotify's media session on the TV (and from the account when the session can't be read); the
 * crates and starting a record come from the account (Spotify).
 */
final class MusicView extends View {
    // The scene, in 1920 × 1080 units.
    private static final float DX = 520, DY = 505, DISC = 352, LABEL = 122;      // the disc
    private static final float AX = 925, AY = 185, ARM = 478, REST = 62;         // the arm: pivot, length, degrees off the disc
    private static final float SX = 1440, SY = 385, SLEEVE = 520;                // the sleeve
    private static final int CREAM = 0xFFF5E8CC, DIM = 0xFFD2BC94;
    private static final float RPM = 360f * (100f / 3) / 60;                     // degrees a second

    private final Activity activity;
    private final Spotify spotify;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor(), pictures = Executors.newFixedThreadPool(2);
    private final Click click;
    private final MediaSessionManager sessions;
    private final Map<String, Bitmap> art = new LinkedHashMap<String, Bitmap>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) { return size() > 28; }
    };
    private final Map<String, Long> asked = new HashMap<>();

    // What's on
    private MediaController controller;
    private boolean reading;                  // the session can be read
    private String track = "", title = "", by = "", artKey = "", elsewhere = "";
    private Bitmap cover, coverOld;
    private boolean playing;
    private long at, atTime, length;
    // Moving parts
    private float angle, speed, arm = REST, swap = 1, crateIn;
    private long swapAt, lastFrame, lastKey;
    private boolean running;
    // The crates
    private List<Spotify.Crate> crates = new ArrayList<>();
    private int crate;
    private int[] index = new int[8];
    private float scroll;
    private boolean open;
    private String notice = "";
    private long noticeUntil;
    private boolean loading, polling;
    private static final String LIMITED = "Spotify temporariamente indisponível. Seus discos salvos continuam aqui.";
    private static final int[] SLEEVE_BANDS = {0xFFE9A23B, 0xFFD9653B, 0xFF9E3B2C};
    private String displayTitle, displayBy, displayTime, displayDevice;
    private long displaySecond = -1, displayLength;
    private float displaySize;
    private int starting;

    private Bitmap table, disc, labelDisc;
    private Bitmap labelOf;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), bmp = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG),
            line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint type = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final RectF r = new RectF();
    private final Typeface serif;

    private final MediaController.Callback onSession = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState s) { readSession(); }
        @Override public void onMetadataChanged(MediaMetadata m) { readSession(); }
        @Override public void onSessionDestroyed() { watch(); }
    };
    private final MediaSessionManager.OnActiveSessionsChangedListener onSessions = list -> watch();
    private final Runnable poll = this::poll;

    MusicView(Activity a) {
        super(a);
        activity = a;
        spotify = new Spotify(a);
        click = new Click(a);
        sessions = a.getSystemService(MediaSessionManager.class);
        Typeface f;
        try {
            f = Typeface.createFromAsset(a.getAssets(), "fonts/DMSerifDisplay-Regular.ttf");
        } catch (RuntimeException e) {
            f = Typeface.SERIF;
        }
        serif = f;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        crates = spotify.saved();
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    // MARK: - Life

    void resume() {
        running = true;
        lastFrame = 0;
        Prefs.setMusic(true);
        listen(true);
        if (Spotify.linked()) refreshLibrary();
        main.removeCallbacks(poll);
        main.post(poll);
        requestFocus();
        invalidate();
    }

    private void listen(boolean ask) {
        try {
            sessions.addOnActiveSessionsChangedListener(onSessions, NowPlaying.component(getContext()), main);
            reading = true;
            watch();
        } catch (SecurityException e) {
            reading = false;
            if (!ask) return;
            HomeMode.nowPlayingAccess(getContext());   // allowed through the app's own ADB, as the Now Playing widget
            main.postDelayed(() -> { if (running && !reading) listen(false); }, 5000);
        }
    }

    void pause() {
        running = false;
        main.removeCallbacks(poll);
        if (reading) sessions.removeOnActiveSessionsChangedListener(onSessions);
        reading = false;
        if (controller != null) controller.unregisterCallback(onSession);
        controller = null;
        awake(false);
    }

    void destroy() {
        main.removeCallbacksAndMessages(null);
        click.release();
        net.shutdownNow();
        pictures.shutdownNow();
    }

    private void awake(boolean on) {
        if (on) activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // MARK: - What's playing

    /** Follows Spotify's session; any other music app's while Spotify has none. */
    private void watch() {
        if (!running || !reading) return;
        MediaController best = null;
        try {
            for (MediaController c : sessions.getActiveSessions(NowPlaying.component(getContext()))) {
                if (c.getPackageName().equals(Spotify.APP)) { best = c; break; }
            }
        } catch (SecurityException e) {
            reading = false;
        }
        if (best != null && controller != null && best.getSessionToken().equals(controller.getSessionToken())) {
            readSession();
            return;
        }
        if (controller != null) controller.unregisterCallback(onSession);
        controller = best;
        if (controller != null) {
            controller.registerCallback(onSession, main);
            readSession();
        }
    }

    private boolean sessionOn() {
        if (controller == null) return false;
        PlaybackState s = controller.getPlaybackState();
        int st = s == null ? PlaybackState.STATE_NONE : s.getState();
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_PAUSED || st == PlaybackState.STATE_BUFFERING
                || st == PlaybackState.STATE_CONNECTING || st == PlaybackState.STATE_SKIPPING_TO_NEXT || st == PlaybackState.STATE_SKIPPING_TO_PREVIOUS;
    }

    private void readSession() {
        if (controller == null || !running || !sessionOn()) return;
        MediaMetadata m = controller.getMetadata();
        PlaybackState s = controller.getPlaybackState();
        if (m == null || s == null) return;
        boolean on = s.getState() != PlaybackState.STATE_PAUSED;
        long pos = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING && s.getLastPositionUpdateTime() > 0) {
            pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        }
        String name = text(m, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
        String who = text(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        String url = text(m, MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_ART_URI);
        if (url.isEmpty()) url = text(m, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
        Bitmap b = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (b == null) b = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
        elsewhere = "";
        set(name + "|" + who, name, who, url, b, on, pos, m.getLong(MediaMetadata.METADATA_KEY_DURATION));
    }

    private static String text(MediaMetadata m, String first, String second) {
        String s = m.getString(first);
        if (s == null || s.isEmpty()) s = m.getString(second);
        return s == null ? "" : s;
    }

    private void set(String id, String name, String who, String url, Bitmap given, boolean on, long pos, long len) {
        if (!id.equals(track)) {
            boolean first = track.isEmpty();
            track = id;
            if (!first) {   // the arm goes up, the sleeve changes
                swapAt = SystemClock.uptimeMillis();
                coverOld = cover;
                swap = 0;
            }
            title = name;
            displayTitle = null;
            by = who;
            cover = null;
            artKey = "";
        }
        playing = on;
        at = pos;
        atTime = SystemClock.elapsedRealtime();
        length = len;
        starting = 0;
        if (cover == null || cover == given) {
            if (url.startsWith("https://")) {
                artKey = url;
                Bitmap b = picture(url, Math.round(SLEEVE));
                if (b != null) cover = b;
            }
            if (cover == null && given != null) cover = given;
        }
        awake(on);
        setContentDescription(name + ". " + who);
        invalidate();
    }

    private long position() {
        long p = playing ? at + SystemClock.elapsedRealtime() - atTime : at;
        return length > 0 ? Math.max(0, Math.min(length, p)) : Math.max(0, p);
    }

    /** The account's own word, only when the TV's session says nothing: every 5 s, 15 s when nothing plays. */
    private void poll() {
        if (!running) return;
        main.removeCallbacks(poll);
        if (reading && controller == null) watch();
        // A stale remote session must not keep the panel on indefinitely after a network loss.
        if (playing && !sessionOn() && SystemClock.elapsedRealtime() - atTime >= 45_000) pauseRemote();
        if (!Spotify.linked() || sessionOn()) {
            main.postDelayed(poll, 5000);
            return;
        }
        if (polling) return;
        if (spotify.retryIn() > 0) {
            main.postDelayed(poll, Math.min(spotify.retryIn(), 60_000));
            return;
        }
        polling = true;
        net.execute(() -> {
            Spotify.Now n = null;
            boolean answered = false;
            String error = null;
            try {
                n = spotify.now("");
                answered = true;
            } catch (Spotify.Limited e) {
                error = LIMITED;
            } catch (Spotify.Unlinked e) {
                error = "A conta do Spotify precisa ser ligada de novo no computador.";
            } catch (IOException e) {
                AppLog.w("spotify: " + e.getClass().getSimpleName());
            }
            Spotify.Now now = n;
            boolean confirmed = answered;
            String say = error;
            main.post(() -> {
                polling = false;
                if (!running) return;
                if (say != null) say(say, 8000);
                if (now != null && !sessionOn()) {
                    elsewhere = now.playing ? now.device : "";
                    set(now.title + "|" + now.by, now.title, now.by, now.art, null, now.playing, now.at, now.length);
                } else if ((confirmed || say != null) && now == null && !sessionOn() && playing) {
                    pauseRemote();
                }
                main.removeCallbacks(poll);
                main.postDelayed(poll, now != null && now.playing ? 5000 : 15000);
            });
        });
    }

    private void pauseRemote() {
        at = position();
        playing = false;
        elsewhere = "";
        awake(false);
        invalidate();
    }

    // MARK: - Crates

    private void refreshLibrary() {
        if (loading || !crates.isEmpty() && spotify.libraryFresh()) return;
        if (spotify.retryIn() > 0) {
            if (open || crates.isEmpty()) say(LIMITED, 5000);
            return;
        }
        loading = true;
        net.execute(() -> {
            List<Spotify.Crate> got = null;
            String error = null;
            try {
                got = spotify.library();
            } catch (Spotify.Limited e) {
                error = LIMITED;
            } catch (Spotify.Unlinked e) {
                error = "A conta do Spotify precisa ser ligada de novo no computador.";
            } catch (IOException e) {
                AppLog.w("spotify library: " + e.getClass().getSimpleName());
                error = "Não consegui ler sua biblioteca agora.";
            }
            List<Spotify.Crate> list = got;
            String why = error;
            main.post(() -> {
                loading = false;
                if (list != null) {
                    crates = list;
                    crate = Math.min(crate, Math.max(0, crates.size() - 1));
                    for (int i = 0; i < crates.size() && i < index.length; i++) index[i] = Math.min(index[i], Math.max(0, crates.get(i).discs.size() - 1));
                } else if (crates.isEmpty() || LIMITED.equals(why)) {
                    say(why, 8000);
                }
                invalidate();
            });
        });
    }

    private Spotify.Crate here() { return crates.isEmpty() ? null : crates.get(crate); }

    private Spotify.Disc chosen() {
        Spotify.Crate c = here();
        return c == null || c.discs.isEmpty() ? null : c.discs.get(Math.min(index[crate], c.discs.size() - 1));
    }

    /**
     * Puts a record on: on this TV's Spotify when it's awake; else Spotify is opened on the record (it wakes up and plays
     * there), and Back comes to the record player.
     */
    private void putOn(Spotify.Disc d) {
        say("Colocando “" + d.title + "”…", 15000);
        starting++;
        int token = starting;
        net.execute(() -> {
            String error = null;
            boolean asleep = false;
            try {
                String tv = spotify.tv();
                if (tv == null) asleep = true;
                else spotify.play(d.uri, tv);
            } catch (Spotify.Limited e) {
                error = LIMITED;
            } catch (Spotify.Unlinked e) {
                error = "A conta do Spotify precisa ser ligada de novo no computador.";
            } catch (IOException e) {
                AppLog.w("spotify play: " + e.getClass().getSimpleName());
                error = "HTTP 403".equals(e.getMessage()) ? "O Spotify não deixou tocar (precisa ser Premium)." : "Não consegui tocar agora.";
            }
            String why = error;
            boolean wake = asleep;
            main.post(() -> {
                if (!running) return;
                if (wake) wake(d);
                else if (why != null) say(why, 6000);
                else {
                    open = false;
                    main.removeCallbacks(poll);
                    main.postDelayed(poll, 1500);
                    main.postDelayed(() -> { if (starting == token || starting == 0) notice = ""; invalidate(); }, 4000);
                }
                invalidate();
            });
        });
    }

    private void wake(Spotify.Disc d) {
        if (controller != null && !Spotify.LIKED.equals(d.uri)) {   // its session takes the record without showing the app
            controller.getTransportControls().playFromUri(android.net.Uri.parse(d.uri), null);
            main.postDelayed(() -> { if (running && !playing) openSpotify(d); }, 5000);
            open = false;
            return;
        }
        openSpotify(d);
    }

    private void openSpotify(Spotify.Disc d) {
        Intent i = Spotify.LIKED.equals(d.uri) ? HomeApps.launchIntent(activity.getPackageManager(), Spotify.APP)
                : new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(d.uri)).setPackage(Spotify.APP);
        try {
            if (i == null) throw new ActivityNotFoundException();
            open = false;
            notice = "";
            activity.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (ActivityNotFoundException | SecurityException e) {
            say("Não achei o Spotify nesta TV.", 6000);
        }
    }

    private void command(String what) {
        MediaController c = sessionOn() ? controller : null;
        if (c != null) {
            MediaController.TransportControls t = c.getTransportControls();
            switch (what) {
                case "next": t.skipToNext(); break;
                case "previous": t.skipToPrevious(); break;
                case "pause": t.pause(); break;
                default: t.play();
            }
            return;
        }
        if (!Spotify.linked() || track.isEmpty()) return;
        net.execute(() -> {
            try {
                switch (what) {
                    case "next": spotify.next(); break;
                    case "previous": spotify.previous(); break;
                    case "pause": spotify.pause(); break;
                    default: spotify.resume();
                }
            } catch (IOException e) {
                if (e instanceof Spotify.Limited) main.post(() -> { if (running) say(LIMITED, 5000); });
                AppLog.w("spotify " + what + ": " + e.getClass().getSimpleName());
            }
            main.postDelayed(poll, 700);
        });
    }

    private void say(String s, long ms) {
        notice = s;
        noticeUntil = SystemClock.uptimeMillis() + ms;
        setContentDescription(s);
        invalidate();
    }

    // MARK: - Keys

    boolean onKey(KeyEvent e) {
        int key = e.getKeyCode();
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER;
        boolean known = ok || key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT || key == KeyEvent.KEYCODE_DPAD_UP
                || key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_BACK && open;
        if (!known) return false;   // the media keys reach Spotify's session by themselves
        if (e.getAction() != KeyEvent.ACTION_DOWN) return true;
        lastKey = SystemClock.uptimeMillis();
        if (ok && e.getRepeatCount() > 0) return true;
        if (open) {
            Spotify.Crate c = here();
            switch (key) {
                case KeyEvent.KEYCODE_BACK: open = false; break;
                case KeyEvent.KEYCODE_DPAD_LEFT: if (c != null && index[crate] > 0) { index[crate]--; click.move(); } break;
                case KeyEvent.KEYCODE_DPAD_RIGHT: if (c != null && index[crate] < c.discs.size() - 1) { index[crate]++; click.move(); } break;
                case KeyEvent.KEYCODE_DPAD_DOWN: if (crate < crates.size() - 1) { crate++; scroll = index[crate]; click.move(); } break;
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (crate > 0) { crate--; scroll = index[crate]; click.move(); } else open = false;
                    break;
                default: {
                    Spotify.Disc d = chosen();
                    if (d != null) { click.open(); putOn(d); }
                }
            }
            describe();
        } else {
            switch (key) {
                case KeyEvent.KEYCODE_DPAD_LEFT: if (e.getRepeatCount() == 0) { click.move(); command("previous"); } break;
                case KeyEvent.KEYCODE_DPAD_RIGHT: if (e.getRepeatCount() == 0) { click.move(); command("next"); } break;
                case KeyEvent.KEYCODE_DPAD_DOWN: openCrates(); break;
                case KeyEvent.KEYCODE_DPAD_UP: break;
                default:
                    click.open();
                    if (track.isEmpty()) openCrates(); else command(playing ? "pause" : "play");
            }
        }
        invalidate();
        return true;
    }

    private void openCrates() {
        open = true;
        scroll = index[crate];
        click.open();
        if (Spotify.linked()) refreshLibrary();
        describe();
    }

    private void describe() {
        Spotify.Disc d = open ? chosen() : null;
        if (d != null) setContentDescription(d.title + ". " + d.by);
    }

    // MARK: - Pictures

    /** The picture from memory, or null: it's looked for on disk, then on Spotify's image server. */
    private Bitmap picture(String url, int size) {
        if (url == null || !url.startsWith("https://")) return null;
        String name = size + url;
        Bitmap b = art.get(name);
        if (b != null) return b;
        long now = SystemClock.uptimeMillis();
        Long last = asked.get(name);
        if (last != null && now - last < 15_000) return null;
        asked.put(name, now);
        File dir = new File(getContext().getCacheDir(), "discs");
        pictures.execute(() -> {
            Bitmap got = null;
            File f = new File(dir, Integer.toHexString(url.hashCode()) + "_" + url.length());
            try {
                if (!f.exists()) download(url, f);
                Bitmap full = BitmapFactory.decodeFile(f.getPath());
                if (full == null) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    f.setLastModified(System.currentTimeMillis());
                    int side = Math.min(full.getWidth(), full.getHeight());
                    Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                    int l = (full.getWidth() - side) / 2, t = (full.getHeight() - side) / 2;
                    new Canvas(out).drawBitmap(full, new Rect(l, t, l + side, t + side), new Rect(0, 0, size, size), bmpPaint());
                    got = out;
                }
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                AppLog.w("disc picture: " + e.getClass().getSimpleName());
            }
            Bitmap done = got;
            if (done != null) main.post(() -> {
                art.put(name, done);
                if (url.equals(artKey)) cover = done;
                invalidate();
            });
        });
        return null;
    }

    private static Paint bmpPaint() { return new Paint(Paint.FILTER_BITMAP_FLAG); }

    private static void download(String url, File f) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        File part = new File(f.getPath() + "." + Thread.currentThread().getId() + ".part");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
            byte[] b = new byte[16384];
            int n, total = 0;
            while ((n = in.read(b)) > 0) {
                if ((total += n) > 8_000_000) throw new IOException("too big");
                out.write(b, 0, n);
            }
        } finally {
            c.disconnect();
        }
        if (!part.renameTo(f)) throw new IOException("save");
        File[] all = f.getParentFile().listFiles();
        if (all != null && all.length > 220) {   // the oldest go
            Arrays.sort(all, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
            //noinspection ResultOfMethodCallIgnored
            for (int i = 0; i < all.length - 180; i++) all[i].delete();
        }
    }

    // MARK: - The scene, painted once

    private void paintScene() {
        Bitmap b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        p.setShader(new LinearGradient(0, 0, 1920, 1080, 0xFF6E4226, 0xFF4A2917, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 1920, 1080, p);
        p.setShader(null);
        Random rnd = new Random(5);
        Paint grain = new Paint(Paint.ANTI_ALIAS_FLAG);
        grain.setStyle(Paint.Style.STROKE);
        for (int i = 0; i < 260; i++) {   // the walnut's grain
            float y = rnd.nextFloat() * 1080, amp = 3 + rnd.nextFloat() * 9, len = 500 + rnd.nextFloat() * 500;
            grain.setStrokeWidth(.8f + rnd.nextFloat() * 2.2f);
            grain.setColor((rnd.nextInt(3) == 0 ? 0x18E0A66A : 0x1E1E0D05) & 0xFFFFFFFF);
            Path q = new Path();
            q.moveTo(-20, y);
            for (int x = 0; x <= 1960; x += 40) q.lineTo(x, y + (float) Math.sin(x / len + i) * amp + (float) Math.sin(x / 97.0 + i * 2) * 1.4f);
            c.drawPath(q, grain);
        }
        for (int x = 640; x < 1920; x += 640) {   // boards
            p.setColor(0x33140803);
            c.drawRect(0, x / 640f * 360 - 2, 1920, x / 640f * 360 + 1, p);
        }
        p.setShader(new RadialGradient(1330, 120, 1350, 0x50FFC98A, 0x00FFC98A, Shader.TileMode.CLAMP));   // the lamp
        c.drawRect(0, 0, 1920, 1080, p);
        p.setShader(new RadialGradient(960, 480, 1250, new int[] {0, 0, 0xA0100603}, new float[] {0, .55f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, 1920, 1080, p);
        p.setShader(null);

        // The player's body (opaque before each shader: a shader takes the paint's alpha)
        p.setMaskFilter(new BlurMaskFilter(34, BlurMaskFilter.Blur.NORMAL));
        p.setColor(0x99000000);
        c.drawRoundRect(84, 92, 1046, 952, 34, 34, p);
        p.setMaskFilter(null);
        p.setColor(0xFF000000);   // a shader takes the paint\'s alpha
        p.setShader(new LinearGradient(70, 70, 1030, 930, 0xFFE9DDC2, 0xFFC7B592, Shader.TileMode.CLAMP));
        c.drawRoundRect(70, 70, 1030, 930, 30, 30, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(0x66FFFFFF);
        c.drawRoundRect(73, 73, 1027, 927, 28, 28, p);
        p.setColor(0x40513A1E);
        c.drawRoundRect(88, 88, 1012, 912, 22, 22, p);
        p.setStyle(Paint.Style.FILL);
        // The platter
        p.setColor(0x55000000);
        c.drawCircle(DX + 4, DY + 10, DISC + 26, p);
        p.setColor(0xFF000000);   // a shader takes the paint\'s alpha
        p.setShader(new SweepGradient(DX, DY, new int[] {0xFF8F8D88, 0xFFE9E7E1, 0xFF84827D, 0xFFDAD8D2, 0xFF8F8D88}, null));
        c.drawCircle(DX, DY, DISC + 20, p);
        p.setShader(null);
        p.setColor(0xFF24211F);
        c.drawCircle(DX, DY, DISC + 8, p);
        // The arm's base and the knobs
        p.setColor(0x44000000);
        c.drawCircle(AX + 4, AY + 8, 62, p);
        p.setColor(0xFF000000);   // a shader takes the paint\'s alpha
        p.setShader(new LinearGradient(AX - 60, AY - 60, AX + 60, AY + 60, 0xFFF5F2EA, 0xFF97928A, Shader.TileMode.CLAMP));
        c.drawCircle(AX, AY, 60, p);
        p.setShader(null);
        p.setColor(0xFF2B2725);
        c.drawCircle(AX, AY, 45, p);
        knob(c, p, 150, 862);
        knob(c, p, 232, 862);
        TextPaint t = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        t.setTypeface(Ui.semibold);
        t.setTextSize(17);
        t.setLetterSpacing(.14f);
        t.setColor(0xFF6B563A);
        c.drawText("33⅓", 284, 868, t);
        t.setTextAlign(Paint.Align.RIGHT);
        t.setTypeface(serif);
        t.setLetterSpacing(0);
        t.setTextSize(30);
        c.drawText("Alta fidelidade", 985, 886, t);
        table = Backdrop.gpu(b);

        int s = Math.round(DISC * 2) + 4;
        Bitmap d = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas q = new Canvas(d);
        float m = s / 2f;
        p.setColor(0xFF121110);
        q.drawCircle(m, m, DISC, p);
        p.setStyle(Paint.Style.STROKE);
        for (float g = LABEL + 12; g < DISC - 6; g += 2.6f) {   // grooves; a track's gap now and then
            boolean gap = ((int) ((g - LABEL) / 2.6f)) % 19 == 0;
            p.setStrokeWidth(gap ? 2.4f : .9f);
            p.setColor(gap ? 0xFF050505 : ((int) g) % 3 == 0 ? 0xFF2B2927 : 0xFF1E1C1B);
            q.drawCircle(m, m, g, p);
        }
        p.setStrokeWidth(3);
        p.setColor(0xFF2E2B29);
        q.drawCircle(m, m, DISC - 2, p);
        p.setStyle(Paint.Style.FILL);
        // Light on the grooves: still, as the lamp is
        p.setColor(0xFF000000);   // a shader takes the paint\'s alpha
        p.setShader(new SweepGradient(m, m, new int[] {0x00FFFFFF, 0x00FFFFFF, 0x3CFFE9C8, 0x00FFFFFF, 0x00FFFFFF, 0x00FFFFFF, 0x30FFE9C8, 0x00FFFFFF, 0x00FFFFFF},
                new float[] {0, .05f, .12f, .19f, .5f, .56f, .62f, .68f, 1}));
        q.drawCircle(m, m, DISC - 2, p);
        p.setShader(null);
        disc = Backdrop.gpu(d);
    }

    private static void knob(Canvas c, Paint p, float x, float y) {
        p.setColor(0x44000000);
        c.drawCircle(x + 2, y + 5, 29, p);
        p.setColor(0xFF000000);   // a shader takes the paint\'s alpha
        p.setShader(new LinearGradient(x - 28, y - 28, x + 28, y + 28, 0xFFF3EFE6, 0xFF8E8980, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, 28, p);
        p.setShader(null);
        p.setColor(0xFF3A332C);
        c.drawRect(x - 2, y - 24, x + 2, y - 6, p);
    }

    /** The disc's label: the cover, round, or plain paper; made once per cover. */
    private void paintLabel() {
        if (labelDisc != null && labelOf == cover) return;
        labelOf = cover;
        int s = Math.round(LABEL * 2);
        Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        if (cover != null) {
            Bitmap soft = cover.getConfig() == Bitmap.Config.HARDWARE ? cover.copy(Bitmap.Config.ARGB_8888, false) : cover;
            BitmapShader sh = new BitmapShader(soft, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            Matrix mx = new Matrix();
            float k = s / (float) Math.min(soft.getWidth(), soft.getHeight());
            mx.setScale(k, k);
            sh.setLocalMatrix(mx);
            p.setShader(sh);
        } else {
            p.setColor(0xFFD9653B);
        }
        c.drawCircle(s / 2f, s / 2f, s / 2f, p);
        p.setShader(null);
        if (cover == null) {
            p.setColor(CREAM);
            c.drawRect(s * .2f, s * .3f, s * .8f, s * .33f, p);
            c.drawRect(s * .28f, s * .68f, s * .72f, s * .7f, p);
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(0x66000000);
        c.drawCircle(s / 2f, s / 2f, s / 2f - 2, p);
        c.drawCircle(s / 2f, s / 2f, 30, p);
        labelDisc = b;
    }

    // MARK: - Drawing

    private static float ease(float v, float to, float dt, float k) {
        float n = to + (v - to) * (float) Math.exp(-dt * k);
        return Math.abs(n - to) < .001f ? to : n;
    }

    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float dt = lastFrame == 0 ? .016f : Math.min(.05f, (now - lastFrame) / 1000f);
        lastFrame = now;
        if (table == null) paintScene();
        paintLabel();
        boolean on = playing;
        speed = ease(speed, on ? 1 : 0, dt, on ? 1.6f : 1.1f);
        angle = (angle + RPM * speed * dt) % 360;
        boolean lifted = now - swapAt < 1300;
        float progress = length > 0 ? Ui.clamp(position() / (float) length) : .05f;
        float to = REST;
        if (!track.isEmpty() && !lifted) {
            float radius = (DISC - 16) + (LABEL + 22 - (DISC - 16)) * progress;
            float d = (float) Math.hypot(DX - AX, DY - AY);
            double cos = (d * d + ARM * ARM - radius * radius) / (2 * d * ARM);
            to = (float) Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, cos))));
        }
        arm = ease(arm, to, dt, 2.4f);
        swap = ease(swap, 1, dt, 3.2f);
        crateIn = ease(crateIn, open ? 1 : 0, dt, 9);
        scroll = ease(scroll, index[crate], dt, 11);
        if (!notice.isEmpty() && now > noticeUntil) notice = "";

        c.save();
        c.scale(getWidth() / 1920f, getHeight() / 1080f);
        c.drawBitmap(table, 0, 0, null);
        c.drawBitmap(disc, DX - disc.getWidth() / 2f, DY - disc.getHeight() / 2f, null);
        c.save();
        c.rotate(angle, DX, DY);
        c.drawBitmap(labelDisc, DX - LABEL, DY - LABEL, bmp);
        line.setStrokeWidth(2);   // a dusty streak shows the turning
        line.setColor(0x16FFFFFF);
        r.set(DX - 300, DY - 300, DX + 300, DY + 300);
        c.drawArc(r, 20, 34, false, line);
        r.set(DX - 218, DY - 218, DX + 218, DY + 218);
        c.drawArc(r, 200, 22, false, line);
        c.restore();
        fill.setColor(0xFFE5E1D8);
        c.drawCircle(DX, DY, 7, fill);
        sleeve(c);
        words(c, progress);
        arm(c);
        if (crateIn > .004f) crates(c);
        if (crateIn < .5f) hints(c, now);
        if (!notice.isEmpty()) notice(c);
        c.restore();

        boolean busy = on || speed > .002f || Math.abs(arm - to) > .02f || swap < 1 || crateIn != (open ? 1 : 0) || scroll != index[crate] || lifted;
        if (running && busy) postInvalidateOnAnimation();
        else if (running && (!notice.isEmpty() || now - lastKey < 9000)) postInvalidateDelayed(500);
    }

    private void arm(Canvas c) {
        float base = (float) Math.toDegrees(Math.atan2(DY - AY, DX - AX));
        c.save();
        c.translate(AX, AY);
        c.rotate(base - arm);
        line.setColor(0x50000000);
        line.setStrokeWidth(13);
        c.drawLine(10, 16, ARM - 40, 18, line);
        line.setColor(0xFF8F8A82);   // counterweight
        line.setStrokeWidth(36);
        line.setStrokeCap(Paint.Cap.BUTT);
        c.drawLine(-92, 0, -46, 0, line);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setColor(0xFFB9B4AB);
        line.setStrokeWidth(13);
        c.drawLine(-60, 0, ARM - 44, 0, line);
        line.setColor(0xFFF4F0E7);
        line.setStrokeWidth(5);
        c.drawLine(-56, -3, ARM - 48, -3, line);
        c.save();
        c.translate(ARM - 44, 0);
        c.rotate(14);
        fill.setColor(0xFF2A2624);
        c.drawRoundRect(-8, -15, 56, 15, 6, 6, fill);
        fill.setColor(0xFFD9653B);
        c.drawRect(30, -15, 38, 15, fill);
        c.restore();
        fill.setColor(0xFFCFCABF);
        c.drawCircle(0, 0, 27, fill);
        fill.setColor(0xFF3A3531);
        c.drawCircle(0, 0, 10, fill);
        c.restore();
    }

    private void sleeve(Canvas c) {
        float h = SLEEVE / 2;
        c.save();
        c.translate(SX, SY);
        c.rotate(2.2f);
        fill.setColor(0x55000000);
        c.drawRect(-h + 12, -h + 16, h + 14, h + 18, fill);
        fill.setColor(0xFF2A1A12);
        c.drawRect(-h, -h, h, h, fill);
        r.set(-h, -h, h, h);
        Bitmap now = cover, before = coverOld;
        if (swap < 1 && before != null) c.drawBitmap(before, null, r, bmp);
        if (now != null) {
            bmp.setAlpha(Math.round(255 * (before == null ? 1 : swap)));
            c.drawBitmap(now, null, r, bmp);
            bmp.setAlpha(255);
        } else if (before == null || swap > .6f) {
            blank(c, h);
        }
        line.setStrokeWidth(2);
        line.setColor(0x40FFFFFF);
        c.drawRect(-h + 1, -h + 1, h - 1, h - 1, line);
        fill.setColor(0x26000000);   // the worn ring a record leaves
        line.setStrokeWidth(5);
        line.setColor(0x14FFFFFF);
        c.drawCircle(0, 0, h * .9f, line);
        c.restore();
        if (swap >= 1) coverOld = null;
    }

    private void blank(Canvas c, float h) {
        fill.setColor(0xFF2F5D57);
        c.drawRect(-h, -h, h, h, fill);
        for (int i = 0; i < 3; i++) {
            fill.setColor(SLEEVE_BANDS[i]);
            c.drawRect(-h, h * (.25f + i * .18f), h, h * (.43f + i * .18f), fill);
        }
        fill.setColor(CREAM);
        c.drawCircle(h * .3f, -h * .2f, h * .34f, fill);
    }

    private void words(Canvas c, float progress) {
        float x = 1180, w = 640;
        type.setTextAlign(Paint.Align.LEFT);
        type.setTypeface(serif);
        if (displayTitle == null) {
            String name = track.isEmpty() ? "Nenhum disco na vitrola" : title;
            type.setTextSize(58);
            while (type.getTextSize() > 40 && type.measureText(name) > w) type.setTextSize(type.getTextSize() - 3);
            displaySize = type.getTextSize();
            displayTitle = TextUtils.ellipsize(name, type, w, TextUtils.TruncateAt.END).toString();
            type.setTypeface(Ui.medium);
            type.setTextSize(31);
            String who = track.isEmpty() ? "Aperte para baixo e escolha um" : by;
            displayBy = TextUtils.ellipsize(who, type, w, TextUtils.TruncateAt.END).toString();
            type.setTypeface(serif);
        }
        type.setTextSize(displaySize);
        type.setColor(CREAM);
        c.drawText(displayTitle, x, 752, type);
        type.setTypeface(Ui.medium);
        type.setTextSize(31);
        type.setColor(DIM);
        c.drawText(displayBy, x, 804, type);
        if (track.isEmpty() || length <= 0) return;
        type.setTextSize(25);
        type.setColor(0xFFB79C70);
        long elapsed = position();
        if (displaySecond != elapsed / 1000 || displayLength != length || !elsewhere.equals(displayDevice)) {
            displaySecond = elapsed / 1000;
            displayLength = length;
            displayDevice = elsewhere;
            String time = clock(elapsed) + "  /  " + clock(length);
            if (!elsewhere.isEmpty()) time += "   ·   tocando em " + elsewhere;
            displayTime = TextUtils.ellipsize(time, type, w, TextUtils.TruncateAt.END).toString();
        }
        c.drawText(displayTime, x, 856, type);
        // A quiet playback indicator, with no extra animation callback.
        fill.setColor(0x34F5E8CC);
        c.drawRoundRect(x, 882, x + w, 888, 3, 3, fill);
        if (progress > 0) {
            fill.setColor(0xFFE2BB80);
            c.drawRoundRect(x, 882, x + Math.max(6, w * progress), 888, 3, 3, fill);
        }
    }

    private static String clock(long ms) { return String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60); }

    private void hints(Canvas c, long now) {
        float a = Ui.clamp((8500 - (now - lastKey)) / 900f);
        if (track.isEmpty()) a = 1;
        if (a <= 0) return;
        type.setTypeface(Ui.medium);
        type.setTextSize(25);
        type.setColor(Ui.alpha(DIM, a * (1 - crateIn * 2)));
        c.drawText("OK toca e pausa   ·   ◀ ▶ muda a faixa   ·   ▼ caixa de discos", 72, 1024, type);
    }

    private void notice(Canvas c) {
        type.setTypeface(Ui.medium);
        type.setTextSize(28);
        String t = TextUtils.ellipsize(notice, type, 1300, TextUtils.TruncateAt.END).toString();
        float w = type.measureText(t) / 2 + 36;
        fill.setColor(0xF0201209);
        c.drawRoundRect(960 - w, 28, 960 + w, 92, 12, 12, fill);
        type.setColor(CREAM);
        type.setTextAlign(Paint.Align.CENTER);
        c.drawText(t, 960, 70, type);
        type.setTextAlign(Paint.Align.LEFT);
    }

    /** The crates, at the bottom: flip through the sleeves. */
    private void crates(Canvas c) {
        float top = 1080 - 560 * crateIn;
        fill.setColor(0x70000000);
        c.drawRect(0, top - 10, 1920, top, fill);
        fill.setColor(0xFF2B1910);
        c.drawRect(0, top, 1920, 1080, fill);
        fill.setColor(0xFF8A5A33);
        c.drawRect(0, top, 1920, top + 12, fill);
        if (crates.isEmpty()) {
            type.setTypeface(serif);
            type.setTextSize(48);
            type.setColor(CREAM);
            boolean linked = Spotify.linked();
            c.drawText(linked ? (loading ? "Buscando seus discos…" : "A caixa está vazia") : "Falta ligar sua conta do Spotify", 72, top + 170, type);
            type.setTypeface(Ui.medium);
            type.setTextSize(29);
            type.setColor(DIM);
            c.drawText(linked ? "Salve álbuns ou playlists no Spotify e eles aparecem aqui."
                    : "Isso se faz uma vez no computador. Enquanto isso, o que tocar no Spotify da TV aparece na vitrola.", 72, top + 226, type);
            return;
        }
        Spotify.Crate here = here();
        float x = 72;
        for (int i = 0; i < crates.size(); i++) {   // the dividers' tabs
            boolean on = i == crate;
            type.setTypeface(on ? Ui.semibold : Ui.medium);
            type.setTextSize(27);
            type.setColor(on ? CREAM : 0xFF9C8460);
            String n = crates.get(i).name;
            c.drawText(n, x, top + 62, type);
            float w = type.measureText(n);
            if (on) {
                fill.setColor(0xFFD9653B);
                c.drawRect(x, top + 76, x + w, top + 81, fill);
            }
            x += w + 54;
        }
        float size = 300, gap = 206, cy = top + 270;
        int near = Math.round(scroll);
        for (int step = 6; step >= 0; step--) for (int s = -1; s <= 1; s += 2) {   // far ones first
            int i = near + step * s;
            if (step == 0 && s > 0 || i < 0 || i >= here.discs.size()) continue;
            float off = i - scroll, abs = Math.abs(off), k = 1 - .26f * Math.min(1, abs);
            float px = 960 + Math.signum(off) * (Math.min(1, abs) * 270 + Math.max(0, abs - 1) * gap);
            float hw = size * k / 2;
            if (px + hw < 0 || px - hw > 1920) continue;
            fill.setColor(0x66000000);
            c.drawRect(px - hw + 8, cy - hw + 10, px + hw + 10, cy + hw + 12, fill);
            r.set(px - hw, cy - hw, px + hw, cy + hw);
            Spotify.Disc d = here.discs.get(i);
            Bitmap b = picture(d.art, 300);
            if (b != null) c.drawBitmap(b, null, r, bmp);
            else {
                c.save();
                c.translate(px, cy);
                blank(c, hw);
                c.restore();
            }
            float dim = .5f * Math.min(1, abs);
            if (dim > .02f) {
                fill.setColor(Ui.alpha(0xFF1A0E07, dim));
                c.drawRect(r, fill);
            }
            if (abs < .5f) {
                line.setStrokeWidth(6);
                line.setColor(Ui.alpha(CREAM, 1 - abs * 2));
                c.drawRect(r.left - 5, r.top - 5, r.right + 5, r.bottom + 5, line);
            }
        }
        Spotify.Disc d = chosen();
        if (d == null) return;
        type.setTextAlign(Paint.Align.CENTER);
        type.setTypeface(serif);
        type.setTextSize(42);
        type.setColor(CREAM);
        c.drawText(TextUtils.ellipsize(d.title, type, 1300, TextUtils.TruncateAt.END).toString(), 960, top + 488, type);
        type.setTypeface(Ui.medium);
        type.setTextSize(26);
        type.setColor(DIM);
        c.drawText(TextUtils.ellipsize(d.by, type, 1100, TextUtils.TruncateAt.END).toString(), 960, top + 526, type);
        type.setTextAlign(Paint.Align.LEFT);
    }
}

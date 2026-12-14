package io.freemytv;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Personal: the house's smart lamps in the drawer's Devices card, ahead of the Bluetooth devices. Lamps come from
 * config.properties (tuya_N_name, _id, _key, _ip → Config.TUYA) and are grouped by room: "Cozinha1" and "Cozinha2"
 * are one item, "Cozinha", that OK turns on or off together. Held OK gives presets (Scene). Talks to them on the home
 * network only (Tuya), one request at a time, never on the UI thread.
 */
final class Casa {
    private Casa() {}

    // Tuya lamp data points (category "dj", v2): on, mode, brightness 10-1000, white warm(0)-cold(1000), colour HSV.
    private static final String ON = "20", MODE = "21", BRIGHT = "22", TEMP = "23", COLOUR = "24";

    static final class Lamp {
        final String name, id, key, ip;
        volatile boolean on, known, reachable;
        volatile int bright = 1000, temp = 1000, hue;   // bright 10-1000 (V in colour mode), temp 0 warm-1000 cold, hue 0-360
        volatile String mode = "white";

        Lamp(String name, String id, String key, String ip) {
            this.name = name;
            this.id = id;
            this.key = key;
            this.ip = ip;
        }
    }

    static final class Room {
        final String name;
        final List<Lamp> lamps = new ArrayList<>();
        volatile boolean busy;
        // Slider edits: the newest command waits here while one is being sent (only the last one matters).
        JSONObject pending;
        boolean sending;
        long editedAt;

        Room(String name) { this.name = name; }

        Lamp first() { return lamps.get(0); }

        /** Brightness 10-1000 of the first lamp (the sliders move all lamps of a room together). */
        int bright() { return first().bright; }

        /**
         * The colour slider, 0-1000: 0-300 white from warm to cold, 300-1000 the hues from red round to red.
         */
        int colour() {
            Lamp l = first();
            return "colour".equals(l.mode) ? 300 + Math.round(l.hue * 700 / 360f) : Math.round(l.temp * 300 / 1000f);
        }

        /** ARGB of the light now (for the bulb, the knob and the brightness bar). */
        int argb() { return Casa.argb(colour()); }

        boolean on() {
            for (Lamp l : lamps) if (l.on) return true;
            return false;
        }

        boolean known() {
            for (Lamp l : lamps) if (l.known) return true;
            return false;
        }

        boolean reachable() {
            for (Lamp l : lamps) if (l.reachable) return true;
            return false;
        }

        /** 0-100: the brightest lamp that's on. */
        int percent() {
            int best = 0;
            for (Lamp l : lamps) if (l.on) best = Math.max(best, l.bright);
            return Math.round(best / 10f);
        }

        /** The room's chip on the Casa card: "Cozinha · 80%". */
        String chip() {
            if (busy || !known()) return name;
            if (!reachable()) return name + " · sem resposta";
            return on() ? name + " · " + percent() + "%" : name + " · apagada";
        }

        String status() {
            if (busy) return "…";
            if (!known()) return "Procurando…";
            if (!reachable()) return "Sem resposta";
            return on() ? "Acesa · " + percent() + "%" : "Apagada";
        }
    }

    /** A preset from the held-OK menu. */
    static final class Scene {
        final String label;
        final JSONObject dps;

        Scene(String label, JSONObject dps) {
            this.label = label;
            this.dps = dps;
        }
    }

    interface Listener { void onCasa(); }

    /** ARGB of a point on the colour slider: warm white (2700 K) to cold white (6500 K), then the hue circle. */
    static int argb(int c) {
        if (c <= 300) {
            float t = c / 300f;
            int r = Math.round(255 + (214 - 255) * t), g = Math.round(178 + (228 - 178) * t), b = Math.round(102 + (255 - 102) * t);
            return 0xFF000000 | r << 16 | g << 8 | b;
        }
        return android.graphics.Color.HSVToColor(new float[] {(c - 300) * 360f / 700f, 0.85f, 1f});
    }

    /** The data points for a brightness (10-1000) and a colour slider position (0-1000), lamp on. */
    static JSONObject setting(int bright, int colour) {
        bright = Math.max(10, Math.min(1000, bright));
        colour = Math.max(0, Math.min(1000, colour));
        if (colour <= 300) return white(bright, Math.round(colour * 1000 / 300f));
        return Casa.colour(Math.round((colour - 300) * 360 / 700f) % 360, 1000, bright);
    }

    /**
     * A slider moved: the room's lamps show it at once (on screen), and the newest value goes out as soon as the
     * previous one has landed, so holding ◀ ▶ doesn't queue dozens of commands. Reads them back after a pause.
     */
    static void adjust(Room r, int bright, int colour, Listener l) {
        JSONObject dps = setting(bright, colour);
        bright = Math.max(10, Math.min(1000, bright));
        colour = Math.max(0, Math.min(1000, colour));
        for (Lamp lamp : r.lamps) {
            lamp.on = true;
            lamp.bright = bright;
            if (colour <= 300) {
                lamp.mode = "white";
                lamp.temp = Math.round(colour * 1000 / 300f);
            } else {
                lamp.mode = "colour";
                lamp.hue = Math.round((colour - 300) * 360 / 700f) % 360;
            }
        }
        boolean start;
        synchronized (r) {
            r.pending = dps;
            r.editedAt = SystemClock.elapsedRealtime();
            start = !r.sending;
            if (start) r.sending = true;
        }
        if (l != null) l.onCasa();
        if (!start) return;
        SENDER.execute(() -> {
            while (true) {
                JSONObject next;
                synchronized (r) {
                    next = r.pending;
                    r.pending = null;
                    if (next == null) {
                        r.sending = false;
                        break;
                    }
                }
                sendAll(r, next);
            }
            MAIN.postDelayed(() -> refresh(l, 0), 2500);
        });
    }

    /** One command to every lamp of the room at the same time. */
    private static void sendAll(Room r, JSONObject dps) {
        List<java.util.concurrent.Future<?>> sent = new ArrayList<>();
        for (Lamp lamp : r.lamps) {
            sent.add(LAMPS.submit(() -> {
                try {
                    Tuya.control(lamp.ip, lamp.id, lamp.key, dps);
                    lamp.reachable = true;
                } catch (IOException e) {
                    AppLog.w("casa: " + lamp.name + ": " + e.getMessage());
                }
            }));
        }
        for (java.util.concurrent.Future<?> f : sent) {
            try { f.get(); } catch (Exception ignored) { }
        }
    }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService SENDER = Executors.newSingleThreadExecutor();
    private static final ExecutorService LAMPS = Executors.newFixedThreadPool(3);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static List<Room> rooms;
    private static boolean refreshing;
    private static long refreshedAt;

    static synchronized List<Room> rooms() {
        if (rooms == null) rooms = parse(Config.TUYA);
        return rooms;
    }

    /** "name|id|key|ip;…" → rooms in the order they first appear; a name's trailing digits pick its room. */
    private static List<Room> parse(String spec) {
        Map<String, Room> byName = new LinkedHashMap<>();
        if (spec != null) {
            for (String entry : spec.split(";")) {
                String[] f = entry.split("\\|", -1);
                if (f.length != 4 || f[1].isEmpty() || f[2].length() != 16 || f[3].isEmpty()) continue;
                String room = f[0].replaceAll("[\\s_-]*\\d+$", "").trim();
                if (room.isEmpty()) room = "Luzes";
                Room r = byName.get(room);
                if (r == null) byName.put(room, r = new Room(room));
                r.lamps.add(new Lamp(f[0], f[1], f[2], f[3]));
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(byName.values()));
    }

    private static final List<Scene> SCENES = buildScenes();

    /** The presets beside the rooms on the Casa card (one list: the card reads it while drawing). */
    static List<Scene> scenes() { return SCENES; }

    private static List<Scene> buildScenes() {
        List<Scene> s = new ArrayList<>();
        s.add(new Scene("Dia", white(1000, 600)));
        s.add(new Scene("Aconchegante", white(550, 0)));
        s.add(new Scene("Meia-luz", white(150, 0)));
        s.add(new Scene("Cinema", colour(28, 1000, 110)));
        return Collections.unmodifiableList(s);
    }

    private static JSONObject white(int bright, int temp) {
        try {
            return new JSONObject().put(ON, true).put(MODE, "white").put(BRIGHT, bright).put(TEMP, temp);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject colour(int h, int s, int v) {
        try {
            return new JSONObject().put(ON, true).put(MODE, "colour")
                    .put(COLOUR, String.format(java.util.Locale.ROOT, "%04x%04x%04x", h, s, v));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Reads every lamp again (skipped while one is under way or if read in the last `minAgeMs`). */
    static void refresh(Listener l, long minAgeMs) {
        if (rooms().isEmpty()) return;
        synchronized (Casa.class) {
            if (refreshing || SystemClock.elapsedRealtime() - refreshedAt < minAgeMs) return;
            refreshing = true;
        }
        WORKER.execute(() -> {
            try {
                for (Room r : rooms()) {
                    // A slider moved in the last 2 s: what's on screen is newer than what the lamps would say.
                    if (r.sending || SystemClock.elapsedRealtime() - r.editedAt < 2000) continue;
                    for (Lamp lamp : r.lamps) read(lamp);
                }
            } finally {
                synchronized (Casa.class) {
                    refreshing = false;
                    refreshedAt = SystemClock.elapsedRealtime();
                }
                notify(l);
            }
        });
    }

    /** OK on a room: all its lamps off if any is on, else all on. */
    static void toggle(Room r, Listener l) {
        try {
            apply(r, new JSONObject().put(ON, !r.on()), l);
        } catch (JSONException ignored) { }
    }

    static void apply(Room r, JSONObject dps, Listener l) {
        if (r.busy) return;
        r.busy = true;
        notify(l);
        WORKER.execute(() -> {
            try {
                sendAll(r, dps);
                SystemClock.sleep(300);   // the lamps report their new state a moment after the command
                for (Lamp lamp : r.lamps) read(lamp);
            } finally {
                r.busy = false;
                notify(l);
            }
        });
    }

    private static void read(Lamp lamp) {
        try {
            JSONObject dps = Tuya.query(lamp.ip, lamp.id, lamp.key);
            lamp.on = dps.optBoolean(ON, lamp.on);
            lamp.mode = dps.optString(MODE, lamp.mode);
            lamp.temp = dps.optInt(TEMP, lamp.temp);
            if ("colour".equals(lamp.mode)) {
                String hsv = dps.optString(COLOUR, "");
                if (hsv.length() == 12) {
                    lamp.hue = Integer.parseInt(hsv.substring(0, 4), 16);
                    lamp.bright = Integer.parseInt(hsv.substring(8), 16);
                }
            } else {
                lamp.bright = dps.optInt(BRIGHT, lamp.bright);
            }
            lamp.reachable = true;
        } catch (IOException | RuntimeException e) {
            lamp.reachable = false;
            AppLog.w("casa: " + lamp.name + ": " + e.getMessage());
        }
        lamp.known = true;
    }

    private static void notify(Listener l) {
        if (l != null) MAIN.post(l::onCasa);
    }
}

package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Personal: the Spotify account behind the record player: the library (what's in the crates) and starting it on this TV.
 * Spotify's Web API with the owner's own client ID (config.properties) and PKCE, no secret. Every call blocks: never on the
 * UI thread. Tokens are never logged.
 */
final class Spotify {
    static final String APP = "com.spotify.tv.android";

    /** A record in a crate: an album, a playlist, or the liked songs. */
    static final class Disc {
        String uri, title, by, art;
    }

    static final class Crate {
        final String name;
        final List<Disc> discs = new ArrayList<>();

        Crate(String name) { this.name = name; }
    }

    /** What the account is playing, wherever it is. */
    static final class Now {
        String uri, title, by, art, device;
        boolean playing, here;
        long at, length;
    }

    /** The account must be linked again on the computer (tools/spotify_login.py): Spotify's tokens last 6 months. */
    static final class Unlinked extends IOException {
        Unlinked() { super("account not linked"); }
    }

    private static final String API = "https://api.spotify.com/v1", TOKEN = "https://accounts.spotify.com/api/token";
    static final String LIKED = "liked";

    private final SharedPreferences store;
    private String access;
    private long expires;
    private static final long LIBRARY_AGE = 5 * 60_000L;

    static final class Limited extends IOException {
        Limited() { super("HTTP 429"); }
    }

    long retryIn() {
        return Math.max(0, store.getLong("retryAt", 0) - System.currentTimeMillis());
    }

    private void checkLimit(HttpURLConnection c, int code) throws Limited {
        if (code != 429) return;
        long delay = ServicePolicy.retryDelay(c.getHeaderField("Retry-After"), 60_000);
        long now = System.currentTimeMillis();
        store.edit().putLong("retryAt", now + Math.min(delay, Long.MAX_VALUE - now)).apply();
        throw new Limited();
    }

    boolean libraryFresh() {
        return ServicePolicy.fresh(System.currentTimeMillis(), store.getLong("libraryAt", 0), LIBRARY_AGE);
    }

    Spotify(Context c) {
        store = c.getSharedPreferences("spotify", Context.MODE_PRIVATE);
        if (!Config.SPOTIFY_REFRESH.equals(store.getString("seed", ""))) {   // linked again on the computer
            store.edit().clear().putString("seed", Config.SPOTIFY_REFRESH).putString("refresh", Config.SPOTIFY_REFRESH).apply();
        }
    }

    static boolean linked() {
        return !Config.SPOTIFY_CLIENT.isEmpty() && !Config.SPOTIFY_REFRESH.isEmpty();
    }

    private synchronized String token() throws IOException {
        if (access != null && System.currentTimeMillis() < expires) return access;
        String refresh = store.getString("refresh", "");
        if (!linked() || refresh.isEmpty()) throw new Unlinked();
        HttpURLConnection c = (HttpURLConnection) new URL(TOKEN).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] body = ("grant_type=refresh_token&client_id=" + Config.SPOTIFY_CLIENT + "&refresh_token="
                    + URLEncoder.encode(refresh, "UTF-8")).getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = c.getOutputStream()) { out.write(body); }
            int code = c.getResponseCode();
            checkLimit(c, code);
            if (code == 400 || code == 401) throw new Unlinked();
            if (code != 200) throw new IOException("token HTTP " + code);
            JSONObject o = new JSONObject(read(c.getInputStream()));
            String next = o.optString("refresh_token", "");
            if (!next.isEmpty() && !next.equals(refresh)) store.edit().putString("refresh", next).commit();   // it rotates: lost, it's unlinked
            expires = System.currentTimeMillis() + (o.optLong("expires_in", 3600) - 120) * 1000;
            access = o.getString("access_token");
            return access;
        } catch (JSONException e) {
            throw new IOException("token answer");
        } finally {
            c.disconnect();
        }
    }

    private JSONObject call(String method, String path, JSONObject body) throws IOException {
        try {
            return request(method, path, body);
        } catch (Unauthorized e) {
            // Retry a read once with a fresh token. Never replay a playback command.
            if (!method.equals("GET")) throw e;
            return request(method, path, body);
        }
    }

    private static final class Unauthorized extends IOException {
        Unauthorized() { super("HTTP 401"); }
    }

    private JSONObject request(String method, String path, JSONObject body) throws IOException {
        if (retryIn() > 0) throw new Limited();
        HttpURLConnection c = (HttpURLConnection) new URL(API + path).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestProperty("Authorization", "Bearer " + token());
            if (!method.equals("GET")) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                byte[] b = (body == null ? "" : body.toString()).getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream out = c.getOutputStream()) { out.write(b); }
            }
            int code = c.getResponseCode();
            checkLimit(c, code);
            if (code == 401) {
                synchronized (this) { access = null; }
                throw new Unauthorized();
            }
            if (code == 204 || code == 202) return new JSONObject();
            if (code >= 300) throw new IOException("HTTP " + code);
            String text = read(c.getInputStream()).trim();
            return text.startsWith("{") ? new JSONObject(text) : new JSONObject();
        } catch (JSONException e) {
            throw new IOException("Invalid Spotify response");
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16384];
            int n;
            while ((n = s.read(buffer)) > 0) {
                if (out.size() + n > 4 * 1024 * 1024) throw new IOException("Oversized Spotify response");
                out.write(buffer, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    // MARK: - The crates

    /** The last library read, at once (empty crates before the first). */
    List<Crate> saved() {
        List<Crate> out = new ArrayList<>();
        try {
            JSONArray all = new JSONArray(store.getString("library", "[]"));
            for (int i = 0; i < all.length(); i++) {
                JSONObject o = all.getJSONObject(i);
                Crate crate = new Crate(o.getString("name"));
                JSONArray discs = o.getJSONArray("discs");
                for (int d = 0; d < discs.length(); d++) {
                    JSONArray f = discs.getJSONArray(d);
                    crate.discs.add(disc(f.getString(0), f.getString(1), f.getString(2), f.getString(3)));
                }
                out.add(crate);
            }
        } catch (JSONException e) {
            out.clear();
        }
        return out;
    }

    /** Played lately, playlists, saved albums. A part that fails keeps the others. */
    List<Crate> library() throws IOException {
        Crate lately = new Crate("Tocados há pouco"), lists = new Crate("Minhas playlists"), albums = new Crate("Meus álbuns");
        IOException failed = null;
        try {
            Set<String> seen = new HashSet<>();
            JSONArray items = array(call("GET", "/me/player/recently-played?limit=50", null), "items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject album = items.optJSONObject(i) == null ? null : items.optJSONObject(i).optJSONObject("track");
                album = album == null ? null : album.optJSONObject("album");
                if (album == null || !seen.add(album.optString("uri"))) continue;
                lately.discs.add(album(album));
            }
        } catch (Unlinked e) {
            throw e;
        } catch (IOException e) {
            failed = e;
        }
        try {
            lists.discs.add(disc(LIKED, "Músicas curtidas", "Sua coleção", ""));
            JSONArray items = array(call("GET", "/me/playlists?limit=50", null), "items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject p = items.optJSONObject(i);
                if (p == null) continue;
                JSONObject owner = p.optJSONObject("owner");
                lists.discs.add(disc(p.optString("uri"), p.optString("name"), owner == null ? "" : owner.optString("display_name"), art(p)));
            }
        } catch (Unlinked e) {
            throw e;
        } catch (IOException e) {
            failed = e;
        }
        try {
            JSONArray items = array(call("GET", "/me/albums?limit=50", null), "items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject album = items.optJSONObject(i) == null ? null : items.optJSONObject(i).optJSONObject("album");
                if (album != null) albums.discs.add(album(album));
            }
        } catch (Unlinked e) {
            throw e;
        } catch (IOException e) {
            failed = e;
        }
        List<Crate> out = new ArrayList<>();
        for (Crate c : new Crate[] {lately, lists, albums}) if (!c.discs.isEmpty()) out.add(c);
        if (failed != null) {
            // A partial response must not replace the last complete library.
            if (out.isEmpty() || !saved().isEmpty() || failed instanceof Limited
                    || lately.discs.isEmpty() && albums.discs.isEmpty() && lists.discs.size() < 2) throw failed;
            return out;
        }
        try {
            JSONArray all = new JSONArray();
            for (Crate c : out) {
                JSONArray discs = new JSONArray();
                for (Disc d : c.discs) discs.put(new JSONArray().put(d.uri).put(d.title).put(d.by).put(d.art));
                all.put(new JSONObject().put("name", c.name).put("discs", discs));
            }
            store.edit().putString("library", all.toString()).putLong("libraryAt", System.currentTimeMillis()).apply();
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static JSONArray array(JSONObject o, String name) {
        JSONArray a = o.optJSONArray(name);
        return a == null ? new JSONArray() : a;
    }

    private static Disc album(JSONObject a) {
        return disc(a.optString("uri"), a.optString("name"), artists(a), art(a));
    }

    private static Disc disc(String uri, String title, String by, String art) {
        Disc d = new Disc();
        d.uri = uri;
        d.title = title;
        d.by = by;
        d.art = art;
        return d;
    }

    private static String artists(JSONObject o) {
        JSONArray a = array(o, "artists");
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null) b.append(b.length() == 0 ? "" : ", ").append(x.optString("name"));
        }
        return b.toString();
    }

    /** The biggest picture (they come largest first). */
    private static String art(JSONObject o) {
        JSONObject first = array(o, "images").optJSONObject(0);
        return first == null ? "" : first.optString("url", "");
    }

    // MARK: - Playing

    Now now(String tv) throws IOException {
        JSONObject o = call("GET", "/me/player", null);
        JSONObject t = o.optJSONObject("item");
        if (t == null) return null;
        Now n = new Now();
        n.uri = t.optString("uri");
        n.title = t.optString("name");
        n.by = artists(t);
        JSONObject album = t.optJSONObject("album");
        n.art = album == null ? "" : art(album);
        n.playing = o.optBoolean("is_playing");
        n.at = o.optLong("progress_ms");
        n.length = t.optLong("duration_ms");
        JSONObject d = o.optJSONObject("device");
        n.device = d == null ? "" : d.optString("name");
        n.here = d != null && d.optString("id").equals(tv);
        return n;
    }

    /** This TV among the account's devices, or null: its Spotify isn't awake. */
    String tv() throws IOException {
        JSONArray a = array(call("GET", "/me/player/devices", null), "devices");
        String found = null;
        for (int i = 0; i < a.length(); i++) {
            JSONObject d = a.optJSONObject(i);
            if (d == null || d.optBoolean("is_restricted") || !"TV".equalsIgnoreCase(d.optString("type"))) continue;
            if (found == null || d.optBoolean("is_active")) found = d.optString("id");
        }
        return found;
    }

    void play(String uri, String device) throws IOException {
        try {
            JSONObject body = new JSONObject();
            if (LIKED.equals(uri)) {
                JSONArray items = array(call("GET", "/me/tracks?limit=50", null), "items"), uris = new JSONArray();
                for (int i = 0; i < items.length(); i++) {
                    JSONObject t = items.optJSONObject(i) == null ? null : items.optJSONObject(i).optJSONObject("track");
                    if (t != null) uris.put(t.optString("uri"));
                }
                body.put("uris", uris);
            } else {
                body.put("context_uri", uri);
            }
            call("PUT", "/me/player/play?device_id=" + URLEncoder.encode(device, "UTF-8"), body);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    void resume() throws IOException { call("PUT", "/me/player/play", null); }
    void pause() throws IOException { call("PUT", "/me/player/pause", null); }
    void next() throws IOException { call("POST", "/me/player/next", null); }
    void previous() throws IOException { call("POST", "/me/player/previous", null); }
}

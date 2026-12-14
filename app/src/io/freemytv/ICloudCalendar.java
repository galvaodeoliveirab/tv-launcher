package io.freemytv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Personal: puts an event in the owner's Apple Calendar through iCloud's CalDAV, with an app-specific password
 * (appleid.apple.com > Sign-In and Security > App-Specific Passwords) in config.properties: icloud_user,
 * icloud_app_password and, optionally, icloud_calendar (the calendar's name; else Casa/Home, else the first one).
 *
 * CalDAV needs PROPFIND, which HttpURLConnection refuses, so this speaks HTTP/1.1 itself over TLS (small bodies,
 * Connection: close). Every call blocks: never on the UI thread. The password never goes to the log.
 */
final class ICloudCalendar {
    private ICloudCalendar() {}

    static final int ADDED = 0, ALREADY = 1, NOT_SET = 2, FAILED = 3;

    private static final String ROOT = "https://caldav.icloud.com/";
    private static volatile String calendarUrl;   // found once per run

    static boolean configured() {
        return !Config.ICLOUD_USER.isEmpty() && !Config.ICLOUD_PASSWORD.isEmpty();
    }

    /** A game as an event, its alarm {@code alarmMin} minutes before. The uid makes adding it twice harmless. */
    static int addEvent(String uid, String title, long startMs, long endMs, String notes, int alarmMin) {
        if (!configured()) return NOT_SET;
        try {
            String cal = calendar();
            if (cal == null) return FAILED;
            String safe = uid.replaceAll("[^A-Za-z0-9_-]", "-");
            String ics = ics(safe + "@io.freemytv", title, startMs, endMs, notes, alarmMin);
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Content-Type", "text/calendar; charset=utf-8");
            h.put("If-None-Match", "*");
            Response r = request("PUT", cal + safe + ".ics", h, ics);
            if (r.code == 201 || r.code == 204) return ADDED;
            if (r.code == 412) return ALREADY;
            AppLog.w("calendar: PUT " + r.code);
            if (r.code == 404 || r.code == 403) calendarUrl = null;   // the calendar went away: look again next time
            return FAILED;
        } catch (Exception e) {
            AppLog.w("calendar: " + e.getClass().getSimpleName());
            return FAILED;
        }
    }

    static final int REMOVED = 4;

    /** Takes the event out again; one already gone counts as removed. */
    static int removeEvent(String uid) {
        if (!configured()) return NOT_SET;
        try {
            String cal = calendar();
            if (cal == null) return FAILED;
            Response r = request("DELETE", cal + uid.replaceAll("[^A-Za-z0-9_-]", "-") + ".ics", new LinkedHashMap<>(), "");
            if (r.code == 200 || r.code == 204 || r.code == 404) return REMOVED;
            AppLog.w("calendar: DELETE " + r.code);
            return FAILED;
        } catch (Exception e) {
            AppLog.w("calendar: " + e.getClass().getSimpleName());
            return FAILED;
        }
    }

    /** The calendar's collection URL (ends with /): principal → calendar home → its calendars. */
    private static String calendar() throws IOException {
        String found = calendarUrl;
        if (found != null) return found;
        Response r = propfind(ROOT, "0", "<d:current-user-principal/>");
        String principal = href(between(r.body, "current-user-principal"));
        if (principal == null) { AppLog.w("calendar: no principal (" + r.code + ")"); return null; }
        String pUrl = resolve(ROOT, principal);
        r = propfind(pUrl, "0", "<c:calendar-home-set/>");
        String home = href(between(r.body, "calendar-home-set"));
        if (home == null) { AppLog.w("calendar: no home (" + r.code + ")"); return null; }
        String hUrl = resolve(pUrl, home);
        r = propfind(hUrl, "1", "<d:displayname/><d:resourcetype/><c:supported-calendar-component-set/>");
        List<String[]> cals = new ArrayList<>();   // {name, href}
        Matcher m = Pattern.compile("<(?:\\w+:)?response\\b.*?</(?:\\w+:)?response>", Pattern.DOTALL).matcher(r.body);
        while (m.find()) {
            String block = m.group();
            if (!Pattern.compile("<(?:\\w+:)?calendar\\b[^>]*/?>").matcher(block).find()) continue;
            if (!block.contains("VEVENT")) continue;
            Matcher n = Pattern.compile("<(?:\\w+:)?displayname[^>]*>([^<]*)<").matcher(block);
            String name = n.find() ? unxml(n.group(1)).trim() : "";
            String h = href(block);
            if (h != null) cals.add(new String[] {name, resolve(hUrl, h)});
        }
        String want = Config.ICLOUD_CALENDAR;
        String pick = null;
        for (String[] c : cals) if (!want.isEmpty() && c[0].equalsIgnoreCase(want)) pick = c[1];
        // A missing named calendar must not silently redirect a write to a different one.
        if (!want.isEmpty() && pick == null) return null;
        if (pick == null) for (String[] c : cals) {
            if (c[0].equalsIgnoreCase("Casa") || c[0].equalsIgnoreCase("Home") || c[0].equalsIgnoreCase("Calendário")) { pick = c[1]; break; }
        }
        if (pick == null && !cals.isEmpty()) pick = cals.get(0)[1];
        if (pick == null) { AppLog.w("calendar: no calendar (" + r.code + ")"); return null; }
        if (!pick.endsWith("/")) pick += "/";
        calendarUrl = pick;
        return pick;
    }

    private static Response propfind(String url, String depth, String props) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Depth", depth);
        h.put("Content-Type", "application/xml; charset=utf-8");
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><d:propfind xmlns:d=\"DAV:\" "
                + "xmlns:c=\"urn:ietf:params:xml:ns:caldav\"><d:prop>" + props + "</d:prop></d:propfind>";
        return request("PROPFIND", url, h, body);
    }

    // MARK: - iCalendar

    static String ics(String uid, String title, long startMs, long endMs, String notes, int alarmMin) {
        SimpleDateFormat utc = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        utc.setTimeZone(TimeZone.getTimeZone("UTC"));
        StringBuilder s = new StringBuilder();
        line(s, "BEGIN:VCALENDAR");
        line(s, "VERSION:2.0");
        line(s, "PRODID:-//TV Launcher//Esportes//PT");
        line(s, "CALSCALE:GREGORIAN");
        line(s, "BEGIN:VEVENT");
        line(s, "UID:" + uid);
        line(s, "DTSTAMP:" + utc.format(new Date()));
        line(s, "DTSTART:" + utc.format(new Date(startMs)));
        line(s, "DTEND:" + utc.format(new Date(endMs)));
        line(s, "SUMMARY:" + esc(title));
        if (notes != null && !notes.isEmpty()) line(s, "DESCRIPTION:" + esc(notes));
        line(s, "BEGIN:VALARM");
        line(s, "ACTION:DISPLAY");
        line(s, "DESCRIPTION:" + esc(title));
        line(s, "TRIGGER:-PT" + alarmMin + "M");
        line(s, "END:VALARM");
        line(s, "END:VEVENT");
        line(s, "END:VCALENDAR");
        return s.toString();
    }

    private static String esc(String v) {
        return v.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\r", "").replace("\n", "\\n");
    }

    /** One content line, folded at 75 octets (RFC 5545) without splitting a character. */
    private static void line(StringBuilder s, String v) {
        int octets = 0;
        for (int i = 0; i < v.length(); ) {
            int cp = v.codePointAt(i), n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (octets + n > 74) { s.append("\r\n "); octets = 1; }
            s.appendCodePoint(cp);
            octets += n;
            i += Character.charCount(cp);
        }
        s.append("\r\n");
    }

    // MARK: - HTTP over TLS

    private static final class Response {
        int code;
        String body = "";
        String location;
    }

    private static Response request(String method, String url, Map<String, String> headers, String body) throws IOException {
        for (int hop = 0; hop < 4; hop++) {
            Response r = once(method, url, headers, body);
            if ((r.code == 301 || r.code == 302 || r.code == 307 || r.code == 308) && r.location != null) {
                url = resolve(url, r.location);
                continue;
            }
            return r;
        }
        throw new IOException("too many redirects");
    }

    private static Response once(String method, String url, Map<String, String> headers, String body) throws IOException {
        URI u = URI.create(url);
        if (!ServicePolicy.calendarEndpoint(u)) throw new IOException("Unexpected calendar destination");
        int port = 443;
        String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String auth = Base64.getEncoder().encodeToString(
                (Config.ICLOUD_USER + ":" + Config.ICLOUD_PASSWORD).getBytes(StandardCharsets.UTF_8));
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(u.getHost()).append("\r\n");
        head.append("Authorization: Basic ").append(auth).append("\r\n");
        head.append("User-Agent: FreeMyTV\r\n");
        head.append("Connection: close\r\n");
        head.append("Content-Length: ").append(payload.length).append("\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        head.append("\r\n");
        try (Socket tcp = new Socket()) {
            tcp.connect(new InetSocketAddress(u.getHost(), port), 8000);
            SSLSocketFactory tls = (SSLSocketFactory) SSLSocketFactory.getDefault();
            try (SSLSocket s = (SSLSocket) tls.createSocket(tcp, u.getHost(), port, true)) {
                s.setSoTimeout(15_000);
                s.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(u.getHost(), s.getSession())) {
                    throw new IOException("Calendar certificate mismatch");
                }
                return exchange(s, head, payload);
            }
        }
    }

    private static Response exchange(Socket s, StringBuilder head, byte[] payload) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write(head.toString().getBytes(StandardCharsets.UTF_8));
        out.write(payload);
        out.flush();
        InputStream in = s.getInputStream();
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) {
            all.write(buf, 0, n);
            if (all.size() > 4_000_000) throw new IOException("Oversized calendar response");
        }
        return parse(all.toByteArray());
    }

    private static Response parse(byte[] raw) throws IOException {
        int split = -1;
        for (int i = 0; i + 3 < raw.length; i++) {
            if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') { split = i; break; }
        }
        if (split < 0) throw new IOException("no response");
        String[] lines = new String(raw, 0, split, StandardCharsets.ISO_8859_1).split("\r\n");
        Response r = new Response();
        String[] status = lines[0].split(" ");
        r.code = status.length > 1 ? Integer.parseInt(status[1]) : 0;
        boolean chunked = false;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c < 0) continue;
            String k = lines[i].substring(0, c).trim().toLowerCase(Locale.US), v = lines[i].substring(c + 1).trim();
            if (k.equals("location")) r.location = v;
            if (k.equals("transfer-encoding") && v.toLowerCase(Locale.US).contains("chunked")) chunked = true;
        }
        int from = split + 4;
        byte[] body;
        if (chunked) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int p = from;
            while (p < raw.length) {
                int eol = p;
                while (eol + 1 < raw.length && !(raw[eol] == '\r' && raw[eol + 1] == '\n')) eol++;
                String size = new String(raw, p, eol - p, StandardCharsets.ISO_8859_1).split(";")[0].trim();
                int n = size.isEmpty() ? 0 : Integer.parseInt(size, 16);
                if (n == 0) break;
                p = eol + 2;
                b.write(raw, p, Math.min(n, raw.length - p));
                p += n + 2;
            }
            body = b.toByteArray();
        } else {
            body = java.util.Arrays.copyOfRange(raw, from, raw.length);
        }
        r.body = new String(body, StandardCharsets.UTF_8);
        return r;
    }

    // MARK: - XML bits (namespace prefixes vary, so by local name)

    private static String between(String xml, String tag) {
        Matcher m = Pattern.compile("<(?:\\w+:)?" + tag + "\\b[^>]*>(.*?)</(?:\\w+:)?" + tag + ">", Pattern.DOTALL).matcher(xml);
        return m.find() ? m.group(1) : "";
    }

    private static String href(String xml) {
        Matcher m = Pattern.compile("<(?:\\w+:)?href[^>]*>\\s*([^<\\s]+)\\s*<").matcher(xml == null ? "" : xml);
        return m.find() ? unxml(m.group(1)) : null;
    }

    private static String unxml(String v) {
        return v.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    private static String resolve(String base, String ref) {
        return URI.create(base).resolve(ref).toString();
    }
}

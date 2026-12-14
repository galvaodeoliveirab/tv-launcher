package io.freemytv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Personal: the page a phone opens from the search screen's QR code, to type there instead of with the remote:
 * http://<the TV's home-network address>:<a free port>/<a random token>. Each search sent goes to the TV and the page
 * comes back ready for the next one. Only while the search screen shows, 15 minutes at most; it listens only on the
 * home network's address (KeyPage.lanAddress), plain HTTP as KeyPage.
 */
final class TypePage {
    /** Called on the page's own threads, never the UI's. */
    interface Listener {
        void typed(String text);
    }

    private static final long OPEN_FOR = 15 * 60_000L;
    private static final int MAX_HEAD = 8192, MAX_BODY = 2048, MAX_REQUESTS = 300, MAX_ANSWERING = 4;
    private static final long READ_FOR_NS = 15_000_000_000L;

    final String url;
    private final ServerSocket server;
    private final String path;
    private final Listener listener;
    private final AtomicInteger answering = new AtomicInteger();
    private volatile boolean closed;

    TypePage(InetAddress lan, Listener listener) throws IOException {
        this.listener = listener;
        byte[] random = new byte[12];
        new SecureRandom().nextBytes(random);
        path = "/" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        server = new ServerSocket(0, 4, lan);
        url = "http://" + lan.getHostAddress() + ":" + server.getLocalPort() + path;
        Thread t = new Thread(this::serve, "TypePage");
        t.setDaemon(true);
        t.start();
    }

    void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    private void serve() {
        long until = System.nanoTime() + OPEN_FOR * 1_000_000L;
        int requests = 0;
        try {
            while (!closed) {
                long left = (until - System.nanoTime()) / 1_000_000L;
                if (left <= 0 || requests >= MAX_REQUESTS) break;
                server.setSoTimeout((int) Math.min(left, 30_000));
                Socket socket;
                try {
                    socket = server.accept();
                } catch (SocketTimeoutException e) {
                    continue;
                }
                requests++;
                if (answering.incrementAndGet() > MAX_ANSWERING) {
                    answering.decrementAndGet();
                    socket.close();
                    continue;
                }
                Thread t = new Thread(() -> answer(socket), "TypePage answer");
                t.setDaemon(true);
                t.start();
            }
        } catch (IOException e) {
            if (!closed) AppLog.w("type page: " + e.getMessage());
        } finally {
            close();
        }
    }

    private void answer(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(10_000);
            handle(s.getInputStream(), s.getOutputStream(), System.nanoTime() + READ_FOR_NS);
        } catch (IOException | RuntimeException e) {
            // A phone that went away midway. Nothing may escape this thread (:home's watchdog).
        } finally {
            answering.decrementAndGet();
        }
    }

    private void handle(InputStream in, OutputStream out, long deadline) throws IOException {
        String head = readHead(in, deadline);
        if (head == null) return;
        String[] line = head.substring(0, Math.max(0, head.indexOf("\r\n"))).split(" ");
        String method = line.length > 1 ? line[0] : "", target = line.length > 1 ? line[1] : "";
        int query = target.indexOf('?');
        if (query >= 0) target = target.substring(0, query);
        if (!target.equals(path)) {
            respond(out, "404 Not Found", "Not found".getBytes(StandardCharsets.UTF_8), "text/plain; charset=utf-8");
            return;
        }
        if (method.equals("GET") || method.equals("HEAD")) {
            respond(out, "200 OK", method.equals("HEAD") ? new byte[0] : page(null), "text/html; charset=utf-8");
            return;
        }
        if (!method.equals("POST")) {
            respond(out, "405 Method Not Allowed", new byte[0], "text/plain; charset=utf-8");
            return;
        }
        int length = contentLength(head);
        if (length < 0 || length > MAX_BODY) {
            respond(out, "413 Payload Too Large", new byte[0], "text/plain; charset=utf-8");
            return;
        }
        byte[] body = new byte[length];
        for (int n = 0; n < length; ) {
            int got = in.read(body, n, length - n);
            if (got < 0 || System.nanoTime() > deadline) throw new IOException("cut short");
            n += got;
        }
        String text = field(new String(body, StandardCharsets.US_ASCII), "q").trim();
        if (text.length() > 120) text = text.substring(0, 120);
        if (!closed && !text.isEmpty()) listener.typed(text);
        respond(out, "200 OK", page(closed ? null : text), "text/html; charset=utf-8");
    }

    private static String readHead(InputStream in, long deadline) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0, b;
        while (matched < 4 && (b = in.read()) >= 0) {
            if (head.size() >= MAX_HEAD || System.nanoTime() > deadline) return null;
            head.write(b);
            matched = (b == '\r' && (matched == 0 || matched == 2)) || (b == '\n' && (matched == 1 || matched == 3)) ? matched + 1
                    : b == '\r' ? 1 : 0;
        }
        return matched == 4 ? head.toString(StandardCharsets.ISO_8859_1.name()) : null;
    }

    private static int contentLength(String head) {
        for (String h : head.split("\r\n")) {
            int colon = h.indexOf(':');
            if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                try {
                    return Integer.parseInt(h.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static String field(String form, String name) {
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (IllegalArgumentException | java.io.UnsupportedEncodingException e) {
                    return "";
                }
            }
        }
        return "";
    }

    private static void respond(OutputStream out, String status, byte[] body, String type) throws IOException {
        String head = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff"
                + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    /** The field (sent: what went to the TV, above it). */
    private byte[] page(String sent) {
        StringBuilder b = new StringBuilder(2048)
                .append("<!doctype html><html lang=pt-BR><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\">")
                .append("<title>Buscar na TV</title><style>")
                .append("body{margin:0 auto;max-width:34em;padding:24px;font:17px/1.5 system-ui,-apple-system,sans-serif;background:#1c1c1e;color:#f5f5f7}")
                .append("h1{font-size:24px}input{box-sizing:border-box;width:100%;font:20px system-ui,sans-serif;padding:14px;border-radius:12px;border:0}")
                .append("button{display:block;box-sizing:border-box;width:100%;margin:14px 0;padding:14px;border:0;border-radius:12px;")
                .append("background:#f5f5f7;color:#1c1c1e;font:600 17px system-ui,sans-serif}.ok{color:#7ee08a}.s{color:#98989d;font-size:15px}</style>")
                .append("<h1>Buscar na TV</h1>");
        if (sent != null) b.append("<p class=ok>Enviado: “").append(esc(sent)).append("”. Veja na TV.</p>");
        b.append("<form method=post action=\"").append(path).append("\">")
                .append("<input name=q autofocus required maxlength=120 autocomplete=off placeholder=\"Filme ou série\" enterkeyhint=search>")
                .append("<button>Buscar</button></form>")
                .append("<p class=s>Funciona enquanto a tela de busca estiver aberta na TV.</p></html>");
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&#39;"); break;
                default: b.append(ch);
            }
        }
        return b.toString();
    }
}

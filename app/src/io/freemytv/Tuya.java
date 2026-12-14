package io.freemytv;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Personal: talks to a Tuya Wi-Fi device (the kitchen's Intelbras EWS 410 lamps, via Smart Life) on the home network,
 * protocol 3.5, without the cloud. One short connection per call: port 6668, a session key agreed from two random
 * nonces and the device's local key, then one command. Frames are AES-GCM (12-byte IV, 16-byte tag) with bytes 4-17 of
 * the header as associated data. Ported from tinytuya (MIT).
 */
final class Tuya {
    private Tuya() {}

    private static final int PORT = 6668, TIMEOUT_MS = 2500;
    private static final int NEG_START = 3, NEG_RESP = 4, NEG_FINISH = 5, CONTROL_NEW = 13, QUERY_NEW = 16;
    private static final byte[] VERSION_HEADER = new byte[15];   // "3.5" and 12 zero bytes, before a command's JSON
    private static final SecureRandom RANDOM = new SecureRandom();

    static {
        VERSION_HEADER[0] = '3';
        VERSION_HEADER[1] = '.';
        VERSION_HEADER[2] = '5';
    }

    /** The device's data points now ({"20": true, "22": 1000, …}). */
    static JSONObject query(String ip, String id, String localKey) throws IOException {
        try (Session s = new Session(ip, localKey)) {
            s.send(QUERY_NEW, "{}".getBytes(StandardCharsets.UTF_8), false);
            for (int i = 0; i < 4; i++) {
                JSONObject dps = dps(s.read());
                if (dps != null) return dps;
            }
            throw new IOException("no status");
        }
    }

    /** Sets data points (several at once, as the app does: on, mode, brightness and warmth together). */
    static void control(String ip, String id, String localKey, JSONObject dps) throws IOException {
        try (Session s = new Session(ip, localKey)) {
            JSONObject body = new JSONObject();
            body.put("protocol", 5);
            body.put("t", System.currentTimeMillis() / 1000);
            body.put("data", new JSONObject().put("dps", dps));
            s.send(CONTROL_NEW, body.toString().getBytes(StandardCharsets.UTF_8), true);
            s.read();   // the device's acknowledgement (its new state follows; the next query reads it)
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** The "dps" in a reply (at the top, or under "data"), skipping a return code or version header before the JSON. */
    private static JSONObject dps(byte[] payload) {
        int start = 0;
        while (start < payload.length && payload[start] != '{') start++;
        if (start >= payload.length) return null;
        try {
            JSONObject o = new JSONObject(new String(payload, start, payload.length - start, StandardCharsets.UTF_8));
            if (o.has("dps")) return o.getJSONObject("dps");
            JSONObject data = o.optJSONObject("data");
            return data != null && data.has("dps") ? data.getJSONObject("dps") : null;
        } catch (JSONException e) {
            return null;
        }
    }

    private static final class Session implements AutoCloseable {
        private final Socket socket = new Socket();
        private final DataInputStream in;
        private final OutputStream out;
        private final byte[] realKey;
        private byte[] key;
        private int seq = 1;

        Session(String ip, String localKey) throws IOException {
            realKey = localKey.getBytes(StandardCharsets.UTF_8);
            key = realKey;
            try {
                socket.connect(new InetSocketAddress(ip, PORT), TIMEOUT_MS);
                socket.setSoTimeout(TIMEOUT_MS);
                socket.setTcpNoDelay(true);
                in = new DataInputStream(socket.getInputStream());
                out = socket.getOutputStream();
                negotiate();
            } catch (IOException | RuntimeException e) {
                close();
                throw e instanceof IOException ? (IOException) e : new IOException(e);
            }
        }

        /** Both sides prove they hold the local key (HMACs of each other's nonce), then the session key is derived. */
        private void negotiate() throws IOException {
            byte[] local = new byte[16];
            RANDOM.nextBytes(local);
            send(NEG_START, local, false);
            byte[] reply = read();
            byte[] want = hmac(realKey, local);
            // The remote nonce and its HMAC of ours; some firmwares put a 4-byte return code first.
            int at = -1;
            for (int off : new int[] {0, 4}) {
                if (reply.length >= off + 48 && MessageDigest.isEqual(slice(reply, off + 16, 32), want)) at = off;
            }
            if (at < 0) throw new IOException("wrong local key");
            byte[] remote = slice(reply, at, 16);
            send(NEG_FINISH, hmac(realKey, remote), false);
            byte[] mixed = new byte[16];
            for (int i = 0; i < 16; i++) mixed[i] = (byte) (local[i] ^ remote[i]);
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(realKey, "AES"), new GCMParameterSpec(128, slice(local, 0, 12)));
                key = slice(c.doFinal(mixed), 0, 16);
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
        }

        void send(int cmd, byte[] payload, boolean versionHeader) throws IOException {
            byte[] raw = payload;
            if (versionHeader) {
                raw = new byte[VERSION_HEADER.length + payload.length];
                System.arraycopy(VERSION_HEADER, 0, raw, 0, VERSION_HEADER.length);
                System.arraycopy(payload, 0, raw, VERSION_HEADER.length, payload.length);
            }
            ByteBuffer header = ByteBuffer.allocate(18);
            header.putInt(0x6699).putShort((short) 0).putInt(seq++).putInt(cmd).putInt(raw.length + 12 + 16);
            byte[] h = header.array();
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            byte[] sealed;
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
                c.updateAAD(h, 4, 14);
                sealed = c.doFinal(raw);   // ciphertext + tag
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            ByteArrayOutputStream frame = new ByteArrayOutputStream(18 + 12 + sealed.length + 4);
            frame.write(h);
            frame.write(iv);
            frame.write(sealed);
            frame.write(new byte[] {0, 0, (byte) 0x99, 0x66});
            out.write(frame.toByteArray());
            out.flush();
        }

        /** The next frame's decrypted payload. */
        byte[] read() throws IOException {
            byte[] h = new byte[18];
            in.readFully(h);
            ByteBuffer b = ByteBuffer.wrap(h);
            if (b.getInt() != 0x6699) throw new IOException("bad frame");
            b.getShort();
            b.getInt();   // sequence
            b.getInt();   // command
            int length = b.getInt();
            if (length < 28 || length > 8192) throw new IOException("bad length " + length);
            byte[] body = new byte[length + 4];   // IV, ciphertext, tag, suffix
            in.readFully(body);
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, slice(body, 0, 12)));
                c.updateAAD(h, 4, 14);
                return c.doFinal(body, 12, length - 12);
            } catch (GeneralSecurityException e) {
                throw new IOException("can't decrypt (wrong key?)");
            }
        }

        @Override public void close() {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private static byte[] hmac(byte[] key, byte[] data) throws IOException {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    private static byte[] slice(byte[] a, int from, int n) {
        byte[] r = new byte[n];
        System.arraycopy(a, from, r, 0, n);
        return r;
    }
}

package io.freemytv;

import java.net.URI;
import java.util.Locale;

/** Rules shared by the network workers, with explicit clocks for offline tests. */
final class ServicePolicy {
    private ServicePolicy() {}

    static boolean calendarEndpoint(URI uri) {
        String host = uri.getHost();
        return "https".equalsIgnoreCase(uri.getScheme()) && host != null
                && host.toLowerCase(Locale.ROOT).endsWith(".icloud.com")
                && uri.getRawUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443)
                && uri.getRawFragment() == null && uri.getRawQuery() == null;
    }

    static boolean fresh(long now, long savedAt, long lifetime) {
        return savedAt > 0 && now >= savedAt && now - savedAt < lifetime;
    }

    static long retryDelay(String seconds, long fallback) {
        try {
            long delay = Long.parseLong(seconds == null ? "" : seconds.trim());
            if (delay > 0 && delay <= Long.MAX_VALUE / 1000) return delay * 1000;
        } catch (NumberFormatException ignored) {}
        return fallback;
    }
}

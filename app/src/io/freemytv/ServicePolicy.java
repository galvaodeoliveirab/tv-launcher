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

    static boolean liveScore(long now, long checked, String state, String status) {
        return fresh(now, checked, 120_000L) && !"post".equals(state)
                && ("in".equals(state) || status.contains("HALFTIME"));
    }

    static boolean nearGame(long now, long start) {
        return start - 5 * 60_000L <= now && now < start + 4 * 3600_000L;
    }

    static long offerLifetime(boolean priced, boolean empty) {
        if (empty) return 6 * 3600_000L;
        return (priced ? 1 : 7) * 24 * 3600_000L;
    }

    static long retryDelay(String seconds, long fallback) {
        try {
            long delay = Long.parseLong(seconds == null ? "" : seconds.trim());
            if (delay > 0 && delay <= Long.MAX_VALUE / 1000) return delay * 1000;
        } catch (NumberFormatException ignored) {}
        return fallback;
    }
}

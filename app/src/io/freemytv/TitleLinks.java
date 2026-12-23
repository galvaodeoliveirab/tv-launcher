package io.freemytv;

import java.net.URI;

final class TitleLinks {
    private TitleLinks() {}

    static String serviceName(String lower) {
        if (lower.equals("appletv") || lower.equals("appletv+")) return "apple tv";
        if (lower.equals("amazon prime") || lower.equals("amazon prime video")) return "prime video";
        return lower;
    }

    static boolean primeDetail(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url);
            if (!"https".equals(uri.getScheme()) || !"app.primevideo.com".equals(uri.getHost())
                    || !"/detail".equals(uri.getPath()) || uri.getRawQuery() == null) return false;
            for (String part : uri.getRawQuery().split("&")) {
                if (part.startsWith("gti=") && part.length() > 4) return true;
            }
        } catch (IllegalArgumentException ignored) {
            // Look up a fresh page for malformed catalogue links.
        }
        return false;
    }
}

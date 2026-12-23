package io.freemytv;

import java.util.List;

/** A banner may name a service only when the catalogue links the film to that app. */
final class BannerPolicy {
    private BannerPolicy() {}
    static String match(String pkg, String primary, List<String[]> offers) {
        if (pkg == null || pkg.isEmpty()) return null;
        if (pkg.equals(primary)) return "";
        if (offers == null) return null;
        String paid = null;
        for (String[] offer : offers) {
            if (offer == null || offer.length < 3 || !pkg.equals(offer[2])) continue;
            if ("Assinatura".equals(offer[1]) || "Grátis".equals(offer[1])
                    || "Grátis com anúncios".equals(offer[1])) return "";
            if ("Alugar".equals(offer[1]) || "Comprar".equals(offer[1])) paid = offer[1];
        }
        return paid;
    }
}

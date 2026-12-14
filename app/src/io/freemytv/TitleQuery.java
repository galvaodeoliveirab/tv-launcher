package io.freemytv;

import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Title searches only. Keep the literal query, even if the first word looks like an article. */
final class TitleQuery {
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");
    private static final Pattern ARTICLE = Pattern.compile("^(?:o|a|os|as|um|uma|uns|umas|the|an) +");
    private final String literal, bare;
    private final String[] terms;
    private final int[] next;

    TitleQuery(String input) {
        String text = SPACES.matcher(input).replaceAll(" ").trim().toLowerCase(Locale.ROOT);
        String tail = ARTICLE.matcher(text).replaceFirst("");
        literal = SearchSpec.fold(text);
        String key = SearchSpec.fold(tail);
        boolean expand = !tail.equals(text) && key.replace(" ", "").length() >= 3;
        bare = expand ? key : literal;
        // Stable results from the shorter search win ties within each relevance tier.
        terms = expand ? new String[]{tail, text} : new String[]{text};
        next = new int[terms.length];
        java.util.Arrays.fill(next, 1);
    }

    boolean expanded() { return terms.length > 1; }

    boolean matches(String title) {
        if (literal.isEmpty()) return true;
        String folded = SearchSpec.fold(title);
        return folded.contains(literal) || (expanded() && (" " + folded).contains(" " + bare));
    }

    int relevance(String title) {
        if (!expanded()) return 0;
        String folded = SearchSpec.fold(title);
        if (folded.equals(literal)) return 0;
        if (folded.equals(bare)) return 1;
        String name = ARTICLE.matcher(folded).replaceFirst("");
        if (name.startsWith(bare + " ")) return 2;
        if ((" " + name + " ").contains(" " + bare + " ")) return 3;
        return 4;
    }

    // Give each spelling one leading slot, only for a clear title match.
    // Leave ties in TMDB order. The same work may appear in both lists.
    int leadRank(String term, int rank) {
        if (expanded()) {
            if (term.equals(terms[1]) && rank == 0) return -2;
            if (term.equals(terms[0]) && (rank == 1 || rank == 2)) return -1;
        }
        return rank;
    }

    interface Load {
        /** Add matching results to the caller's map. Return true on this term's last page. */
        boolean read(String text, int page) throws Exception;
    }

    /** Keep independent cursors. A temporary error on one spelling must not discard the other's hits. */
    boolean readMore(BooleanSupplier current, Load load) throws Exception {
        boolean gotPage = false;
        Exception failure = null;
        for (int i = 0; i < terms.length; i++) {
            if (next[i] == 0) continue;
            if (!current.getAsBoolean()) return false;
            try {
                boolean last = load.read(terms[i], next[i]);
                next[i] = last ? 0 : next[i] + 1;
                gotPage = true;
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception ex) {
                failure = ex;
            }
        }
        if (!gotPage && failure != null) throw failure;
        for (int page : next) if (page != 0) return true;
        return false;
    }
}

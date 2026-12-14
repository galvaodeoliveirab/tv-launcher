package io.freemytv;

/** Position in each tab for this visit to Home. A refresh can reorder the titles under the focus. */
final class CardRail {
    private final String[] last;
    private final int[] index;

    CardRail(int tabs) {
        last = new String[tabs];
        index = new int[tabs];
    }

    void remember(int tab, int position, String key) {
        index[tab] = position;
        last[tab] = key;
    }

    void reset() {
        java.util.Arrays.fill(last, null);
        java.util.Arrays.fill(index, 0);
    }

    boolean visited(int tab) { return last[tab] != null; }

    int restore(int tab, int count, java.util.function.IntFunction<String> key) {
        if (count == 0 || last[tab] == null) return 0;
        int fallback = Math.min(index[tab], count - 1);
        if (last[tab].equals(key.apply(fallback))) return fallback;
        for (int i = 0; i < count; i++) if (last[tab].equals(key.apply(i))) return i;
        return fallback;
    }

    /** Leave the last page full, keeping two cards visible to the left of focus when possible. */
    static int firstVisible(int position, int count, int visible) {
        return Math.max(0, Math.min(position - Math.min(2, visible - 1), count - visible));
    }

    static int windowStart(int position, int count, int window) {
        return Math.max(0, Math.min(position - window / 2, count - window));
    }
}

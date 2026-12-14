package io.freemytv;

/** The view tree stays bounded while the user can keep paging and re-visit earlier results. */
final class ResultWindow {
    static final int SIZE = 40;
    int start, end;

    int select(int position, int size) {
        int index = Math.max(0, Math.min(position, size - 1));
        start = (index / SIZE) * SIZE;
        end = Math.min(start + SIZE, size);
        return index - start;
    }

    String label(int total) {
        if (total <= SIZE) return "";
        return (start + 1) + "–" + end + " de ";
    }
}

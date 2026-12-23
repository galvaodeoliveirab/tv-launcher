package io.freemytv;

/** Five apps across, three visible rows when expanded. Never wrap at a row edge. */
final class AppRows {
    static final int COLS = Gallery.VISIBLE, ROWS = 3;
    static final float WIDTH = Gallery.WIDTH, HEIGHT = Gallery.HEIGHT, STRIDE = 258;
    static final float REST = 773, OPEN = 208;
    private AppRows() {}

    static int move(int i, int count, int dx, int dy) {
        if (count == 0) return 0;
        int row = i / COLS, next = i + dx;
        if (dx != 0) return next >= 0 && next < count && next / COLS == row ? next : i;
        if (row + dy < 0 || (row + dy) * COLS >= count) return i;
        return Math.min(count - 1, i + dy * COLS);
    }

    static int first(int i, int count, int previous) {
        int row = i / COLS, last = Math.max(0, (count + COLS - 1) / COLS - ROWS);
        return Math.min(last, Math.max(row - ROWS + 1, Math.min(previous, row)));
    }
}

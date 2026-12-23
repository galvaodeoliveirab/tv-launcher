package io.freemytv;

/** Logical coordinates at 1920 x 1080. Shared by rendering and the thumbnail cache. */
final class Gallery {
    private Gallery() {}

    static final int VISIBLE = 5;
    static final float LEFT = 80, RIGHT = 1840;
    static final float GAP = 30, WIDTH = 310, HEIGHT = 168;
    static final float ROW_LEFT = (1920 - VISIBLE*WIDTH - (VISIBLE-1)*GAP)/2;
    static final float ROW_RIGHT = 1920 - ROW_LEFT;
    static final float STEP = WIDTH + GAP, ROW_Y = 725;
    static final float ART_LEFT = 880, ART_TOP = 180, ART_BOTTOM = 640;
    static final float COLUMN = ART_LEFT - LEFT - 62, CENTER = (ART_TOP + ART_BOTTOM) / 2;

    // Keep the video and any subtitles encoded into its margins entirely on screen.
    static final float VIDEO_WIDTH = RIGHT - ART_LEFT;
    static final float VIDEO_HEIGHT = VIDEO_WIDTH * 9f / 16;
    static final float VIDEO_TOP = CENTER - VIDEO_HEIGHT / 2;

    static float actionOffset(int titles, int lines) {
        return 80 + (titles - 1) * 71 + 49 + (lines == 0 ? 0 : 53 + (lines - 1) * 37) + 80;
    }

    // Reserve all four menu actions and the same safe margins on each page.
    static final int LINE = 35, MENU = 316;
    static int bodyHeight(int titles, int lines) {
        return titles * 74 + 54 + lines * LINE + 63;
    }

    static int pageSize(int titles) {
        return Math.max(1, (1080 - 2 * 60 - MENU - bodyHeight(titles, 0)) / LINE);
    }

    /** Avoid a last page with only a word or two, keeping whole lines. */
    static int linesPerPage(int titles, int lines) {
        int limit = pageSize(titles);
        int pages = Math.max(1,(lines+limit-1)/limit);
        return Math.max(1,(lines+pages-1)/pages);
    }
}

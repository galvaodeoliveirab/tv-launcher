package io.freemytv;

/** The view tree stays bounded while the user can keep paging and re-visit earlier results. */
final class ResultWindow {
    static final int SIZE = 40;
    // Keep the adjacent screen of posters on the rail when recycling distant cards.
    private static final int OVERLAP = 8;
    int start, end;

    int select(int position, int size) {
        int index = Math.max(0, Math.min(position, size - 1));
        if (size <= SIZE) start = 0;
        else if (index >= end) start = Math.max(0, index - OVERLAP);
        else if (index < start) start = Math.max(0, index + OVERLAP + 1 - SIZE);
        start = Math.min(start, Math.max(0, size - SIZE));
        end = Math.min(start + SIZE, size);
        return index - start;
    }

    enum Right { LOADED, FETCH, STAY }

    Right atRightEdge(int total, boolean more, boolean busy, int repeats) {
        if (end < total) return Right.LOADED;
        if (total > 0 && more && !busy && repeats == 0) return Right.FETCH;
        return Right.STAY;
    }
}

package io.freemytv;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** The RF number is a pair of integers. 4.10 follows 4.9, not 4.1. */
final class AirLineup {
    static final class Channel {
        final long id;
        final String number, name;
        final int major, minor;

        Channel(long id, String number, String name) {
            this.id = id;
            this.number = number.trim().replace('-', '.');
            this.name = name == null || name.trim().isEmpty() ? "Canal " + this.number : name.trim();
            int dot = this.number.indexOf('.');
            major = parse(dot < 0 ? this.number : this.number.substring(0, dot));
            minor = dot < 0 ? 0 : parse(this.number.substring(dot+1));
        }

        String key() { return number + "/" + name; }
        static int compare(Channel a, Channel b) {
            int order = Integer.compare(a.major, b.major);
            if (order == 0) order = Integer.compare(a.minor, b.minor);
            return order != 0 ? order : Long.compare(a.id, b.id);
        }
    }

    private static int parse(String number) {
        try { return Integer.parseInt(number); }
        catch (NumberFormatException invalid) { return Integer.MAX_VALUE; }
    }

    static final class Show {
        final long start, end;
        final String title, description;
        Show(long start, long end, String title, String description) {
            this.start = start;
            this.end = end;
            this.title = title;
            this.description = description == null ? "" : description.trim();
        }
        float progress(long now) {
            if (end <= start) return 0;
            return Math.min(1, Math.max(0, (float)(now-start)/(end-start)));
        }
    }

    static final class Schedule {
        Show current, next;
        void add(Show show, long now) {
            if (show.end <= now || show.start >= show.end || show.title == null || show.title.trim().isEmpty()) return;
            if (show.start <= now) {
                if (current == null || show.start > current.start) current = show;
            } else if (next == null || show.start < next.start) next = show;
        }
    }

    final List<Channel> all, visible = new ArrayList<>();
    final Set<String> stars;
    int index;
    boolean filtered;

    AirLineup(List<Channel> stations, Set<String> favorites, String last) {
        all = new ArrayList<>(stations);
        all.sort(Channel::compare);
        stars = favorites;
        rebuild(false, last);
    }

    Channel selected() { return visible.isEmpty() ? null : visible.get(index); }
    boolean favorite(Channel channel) { return stars.contains(channel.key()); }

    void rebuild(boolean onlyStars, String keep) {
        visible.clear();
        if (onlyStars) for (Channel c : all) if (favorite(c)) visible.add(c);
        filtered = !visible.isEmpty();
        if (!filtered) visible.addAll(all);
        index = Math.min(index, Math.max(0, visible.size()-1));
        for (int i=0; i<visible.size(); i++) if (visible.get(i).key().equals(keep)) {
            index = i;
            return;
        }
    }

    void move(int delta) {
        if (!visible.isEmpty()) index = Math.floorMod(index+delta, visible.size());
    }

    void toggleStar() {
        Channel c = selected();
        if (c == null) return;
        if (!stars.add(c.key())) stars.remove(c.key());
        if (filtered) rebuild(true, c.key());
    }

    // A plain number goes to its first subchannel. Explicit subchannels must match exactly.
    boolean jump(String number) {
        int major = parse(number);
        for (Channel c : all) {
            if (number.equals(c.number) || (major != Integer.MAX_VALUE && major == c.major)) {
                rebuild(filtered && favorite(c), c.key());
                return true;
            }
        }
        return false;
    }
}

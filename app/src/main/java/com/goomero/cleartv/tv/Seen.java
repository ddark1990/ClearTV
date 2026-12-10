package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A service's local seen-history for recommendations: how often a video, title or channel was put in front of the
 * viewer (and whether it was watched), with the time of the last one. {@link #pressure} turns that into a number
 * that fades with time, so rows lead with things not shown lately and older ones come back after a few days.
 * Keys are short strings chosen by the caller ("v:" + video id, "c:" + channel key, "t:" + title key). Plain Java
 * (no Android) so the JVM tests cover it; stored as one text value in the service's preferences.
 */
final class Seen {
    static final class Entry {
        int shown;
        long last;
        boolean watched;
    }

    /** Knobs: shown-pressure half-life, the extra for a watch, and the cap on one key's shown count. */
    static final class Tune {
        double halfLifeHours = 36;
        double watched = 1.5;
        int maxShown = 4;
        /** Kept entries (oldest dropped first). */
        int max = 900;
    }

    private final Map<String, Entry> map = new LinkedHashMap<>(64, 0.75f, true);
    final Tune tune;

    Seen(Tune tune) {
        this.tune = tune == null ? new Tune() : tune;
    }

    /** Parses {@link #serialize()}'s text; a damaged line is skipped. */
    static Seen parse(String text, Tune tune) {
        Seen s = new Seen(tune);
        if (text == null || text.isEmpty()) return s;
        for (String line : text.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 3 || f[0].isEmpty()) continue;
            try {
                Entry e = new Entry();
                e.shown = Integer.parseInt(f[1]);
                e.last = Long.parseLong(f[2]);
                e.watched = f.length > 3 && "w".equals(f[3]) && !channelKey(f[0]);
                s.map.put(f[0], e);
            } catch (NumberFormatException ignored) {
                // skip the line
            }
        }
        return s;
    }

    /** One line per key, least recently touched first, at most {@link Tune#max} lines. */
    synchronized String serialize() {
        StringBuilder b = new StringBuilder();
        int skip = Math.max(0, map.size() - tune.max), i = 0;
        for (Map.Entry<String, Entry> me : map.entrySet()) {
            if (i++ < skip) continue;
            String k = me.getKey();
            if (k.indexOf('\t') >= 0 || k.indexOf('\n') >= 0) continue;
            Entry e = me.getValue();
            b.append(k).append('\t').append(e.shown).append('\t').append(e.last);
            if (e.watched) b.append("\tw");
            b.append('\n');
        }
        return b.toString();
    }

    synchronized int size() {
        return map.size();
    }

    /** The key was put in front of the viewer at {@code now} (ms). */
    synchronized void shown(String key, long now) {
        if (key == null || key.isEmpty()) return;
        Entry e = map.get(key);
        if (e == null) {
            e = new Entry();
            map.put(key, e);
        }
        e.shown = Math.min(tune.maxShown, e.shown + 1);
        e.last = Math.max(e.last, now);
        trim();
    }

    /** The key was watched. A channel key ({@code c:}) is never a watch: one video must not bury its creator. */
    synchronized void watched(String key, long now) {
        if (key == null || key.isEmpty() || channelKey(key)) return;
        Entry e = map.get(key);
        if (e == null) {
            e = new Entry();
            map.put(key, e);
        }
        e.watched = true;
        e.last = Math.max(e.last, now);
        trim();
    }

    synchronized boolean known(String key) {
        return key != null && map.containsKey(key);
    }

    synchronized boolean wasWatched(String key) {
        if (channelKey(key)) return false;
        Entry e = key == null ? null : map.get(key);
        return e != null && e.watched;
    }

    /** Channel keys ({@code c:}) record that a row showed the channel. A watch never sticks to them. */
    static boolean channelKey(String key) {
        return key != null && key.startsWith("c:");
    }

    /**
     * How strongly to push the key down: its shown count halved every {@link Tune#halfLifeHours} since it was last
     * shown, plus {@link Tune#watched} when it was watched (that part does not fade). 0 for a key never seen.
     */
    synchronized double pressure(String key, long now) {
        Entry e = key == null ? null : map.get(key);
        if (e == null) return 0;
        double hours = Math.max(0, now - e.last) / 3_600_000.0;
        double p = e.shown * Math.pow(0.5, hours / Math.max(0.1, tune.halfLifeHours));
        if (e.watched && !channelKey(key)) p += tune.watched;
        return p;
    }

    private void trim() {
        if (map.size() <= tune.max + 64) return;
        Iterator<String> it = map.keySet().iterator();
        while (map.size() > tune.max && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /** A score after the key's pressure: {@code score / (1 + strength * pressure)} (positive scores only shrink). */
    static double damp(double score, double pressure, double strength) {
        double d = 1 + Math.max(0, strength) * Math.max(0, pressure);
        return score >= 0 ? score / d : score * d;
    }

    /**
     * A repeatable number in [0, 1) for {@code key} on visit {@code visit}: the same visit always gives the same
     * order, the next visit shuffles near-equal scores differently.
     */
    static double jitter(String key, long visit) {
        long h = 1125899906842597L ^ (visit * 0x9E3779B97F4A7C15L);
        for (int i = 0; i < key.length(); i++) h = 31 * h + key.charAt(i);
        h ^= (h >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        h *= 0xc4ceb9fe1a85ec53L;
        h ^= (h >>> 33);
        return (h >>> 11) / (double) (1L << 53);
    }

    /** What {@link #order} needs from an element. */
    interface Keyed<T> {
        String key(T x);

        double score(T x);
    }

    /**
     * Sorts a copy of {@code items}: each score damped by its key's pressure and spread by up to {@code spread}
     * (0.3 = +-15 %) of random-looking jitter for this visit. Ties keep their input order.
     */
    <T> List<T> order(List<T> items, final Keyed<T> k, final long now, final double strength, final double spread, final long visit) {
        final List<T> out = new ArrayList<>(items);
        final Map<T, Double> sc = new java.util.IdentityHashMap<>();
        final Map<T, Integer> pos = new java.util.IdentityHashMap<>();
        for (int i = 0; i < out.size(); i++) {
            T x = out.get(i);
            String key = k.key(x);
            double s = k.score(x);
            s = damp(s, pressure(key, now), strength);
            s *= 1 + spread * (jitter(key == null ? "" : key, visit) - 0.5);
            sc.put(x, s);
            pos.put(x, i);
        }
        Collections.sort(out, new Comparator<T>() {
            @Override
            public int compare(T a, T b) {
                int c = Double.compare(sc.get(b), sc.get(a));
                return c != 0 ? c : Integer.compare(pos.get(a), pos.get(b));
            }
        });
        return out;
    }
}

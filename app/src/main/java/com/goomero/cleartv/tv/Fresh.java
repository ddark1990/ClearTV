package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ranking helpers for YouTube rows. A shelf moves videos the viewer already watched (and a few tiles that led the
 * last visit) to the back. A candidate's score comes from how many independent co-watch lists name it, whether its
 * length matches the seed, and whether it has a real audience, with a small freshness bump only when that audience
 * is already there. No topic list is kept: the caller decides which videos are candidates.
 */
final class Fresh {
    private static final Pattern AGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s+(minute|hour|day|week|month|year)s?\\s+ago", Pattern.CASE_INSENSITIVE);
    private static final Pattern VIEWS = Pattern.compile(
            "(\\d+(?:[.,]\\d+)?)\\s*([KMB])?\\s+views?\\b", Pattern.CASE_INSENSITIVE);
    /** "3:20", "42:15" or "1:18:04" on a tile's badge. */
    private static final Pattern CLOCK = Pattern.compile("(?:(\\d+):)?(\\d{1,2}):(\\d{2})");

    /** Knobs for {@link #tune}. Defaults match the bundled config. */
    static final class Tune {
        double boost = 1;
        /** Taken off a channel that led the previous visit, so the next one is not the same row. */
        double penalty = 0.8;
        /** No freshness bonus below this descriptor match, when a descriptor was used. */
        double minMatch = 0.22;
        /** True when {@code Group.match} was filled by a descriptor. */
        boolean haveMatch;
        double recentDays = 14, monthDays = 45;
        /** Uploads below this count are treated as spam or reuploads. */
        long spamViews = 500;
        /** A recent upload needs at least this many views before freshness helps it. */
        long tractionViews = 10_000;
        /** Views per day a recent upload needs, on top of {@link #tractionViews}, to earn the freshness bump. */
        double velocityPerDay = 200;
    }

    private Fresh() {}

    /**
     * Days since upload, from a tile's second line ("3 days ago", "2 weeks ago", "6 hours ago"), or -1 when it
     * doesn't say. The newest mention wins.
     */
    static double ageDays(String subtitle) {
        if (subtitle == null || subtitle.isEmpty()) return -1;
        Matcher m = AGE.matcher(subtitle);
        double best = -1;
        while (m.find()) {
            double n;
            try {
                n = Double.parseDouble(m.group(1));
            } catch (NumberFormatException e) {
                continue;
            }
            String unit = m.group(2).toLowerCase(Locale.ROOT);
            double days;
            if (unit.startsWith("minute")) days = n / (24 * 60);
            else if (unit.startsWith("hour")) days = n / 24;
            else if (unit.startsWith("day")) days = n;
            else if (unit.startsWith("week")) days = n * 7;
            else if (unit.startsWith("month")) days = n * 30;
            else days = n * 365;
            if (best < 0 || days < best) best = days;
        }
        return best;
    }

    /** View count from a second line ("1.7K views", "15 views"), or -1 when it doesn't say. */
    static long viewCount(String subtitle) {
        if (subtitle == null || subtitle.isEmpty()) return -1;
        Matcher m = VIEWS.matcher(subtitle);
        if (!m.find()) return -1;
        double n;
        try {
            n = Double.parseDouble(m.group(1).replace(",", ""));
        } catch (NumberFormatException e) {
            return -1;
        }
        String u = m.group(2);
        if (u != null && !u.isEmpty()) {
            char c = u.charAt(0);
            if (c == 'K' || c == 'k') n *= 1_000;
            else if (c == 'M' || c == 'm') n *= 1_000_000;
            else n *= 1_000_000_000L;
        }
        return n < 0 ? -1 : (long) n;
    }

    /** Length in seconds from a badge ("42:15", "1:18:04", "3:20"), or -1 when it is not a clock. */
    static long durationSec(String badge) {
        if (badge == null || badge.isEmpty()) return -1;
        Matcher m = CLOCK.matcher(badge);
        if (!m.find()) return -1;
        long hours = m.group(1) == null ? 0 : Long.parseLong(m.group(1));
        long mins = Long.parseLong(m.group(2));
        long secs = Long.parseLong(m.group(3));
        if (m.group(1) == null && mins > 59) return -1;
        long total = hours * 3600 + mins * 60 + secs;
        return total > 0 ? total : -1;
    }

    /**
     * How well {@code candSec} matches the format of {@code seedSec}. A long seed (15 minutes or more) wants
     * another long video and loses short clips. A short seed wants a short or mid-length video. Unknown lengths
     * add nothing.
     */
    static double durationAffinity(long seedSec, long candSec) {
        if (seedSec <= 0 || candSec <= 0) return 0;
        if (seedSec >= 15 * 60) {
            if (candSec < 3 * 60) return -1.3;
            if (candSec >= 15 * 60 && candSec <= 90 * 60) return 1.0;
            if (candSec >= 8 * 60 && candSec <= 120 * 60) return 0.35;
            return -0.2;
        }
        if (seedSec <= 6 * 60) {
            if (candSec <= 12 * 60) return 0.6;
            if (candSec >= 40 * 60) return -0.5;
            return 0.1;
        }
        double ratio = candSec / (double) seedSec;
        if (ratio >= 0.4 && ratio <= 2.5) return 0.5;
        if (candSec < 3 * 60 && seedSec > 8 * 60) return -0.8;
        return 0;
    }

    /** Extra score when the same video shows up on more than one independent co-watch list. */
    static double coWatchBoost(int lists) {
        if (lists >= 3) return 1.6;
        if (lists >= 2) return 0.8;
        return 0;
    }

    /**
     * Reorders {@code items} in place: videos whose id is in {@code seen} move to the end, and each part keeps its
     * order. When every video was already seen, the row rotates by {@code rotate} places so the same video does not
     * lead every visit. Returns how many videos moved back, or the rotate distance when the whole row was seen.
     */
    static int demote(List<Item> items, Set<String> seen, int rotate) {
        if (items == null || items.size() < 2) return 0;
        List<Item> fresh = new ArrayList<>(), old = new ArrayList<>();
        for (Item it : items) {
            if (it != null && seen != null && seen.contains(it.id)) old.add(it);
            else fresh.add(it);
        }
        if (fresh.isEmpty()) {
            if (old.size() < 2) return 0;
            int r = Math.floorMod(rotate, old.size());
            if (r == 0) return 0;
            Collections.rotate(old, -r);
            items.clear();
            items.addAll(old);
            return r;
        }
        if (old.isEmpty()) return 0;
        items.clear();
        items.addAll(fresh);
        items.addAll(old);
        return old.size();
    }

    /**
     * Which videos to expand into a co-watch. The newest watch is always included; the rest rotate so two visits
     * do not ask for the same set. With no watches, seeds come from the page, starting at {@code visit}.
     */
    static List<Item> pickSeeds(List<Item> personal, List<Item> pageVideos, int visit, int n) {
        List<Item> out = new ArrayList<>();
        if (n <= 0) return out;
        if (personal != null && !personal.isEmpty()) {
            out.add(personal.get(0));
            int span = personal.size() - 1;
            if (n > 1 && span > 0) {
                int start = Math.floorMod(visit, span);
                for (int k = 0; k < span && out.size() < n; k++) {
                    Item extra = personal.get(1 + (start + k) % span);
                    if (extra != null && extra.id != null && !extra.id.equals(personal.get(0).id)) out.add(extra);
                }
            }
            return out;
        }
        if (pageVideos == null || pageVideos.isEmpty()) return out;
        Set<String> ids = new HashSet<>();
        for (int k = 0; k < pageVideos.size() && out.size() < n; k++) {
            Item it = pageVideos.get(Math.floorMod(visit + k, pageVideos.size()));
            if (it != null && it.id != null && ids.add(it.id)) out.add(it);
        }
        return out;
    }

    /**
     * Audience and a small freshness bump. A few hundred views count down. A real audience counts up on a log
     * scale, and a large audience is not punished. A recent upload gets a bump only when it already has traction
     * (views and views per day). Unknown views add nothing.
     */
    static double signal(double ageDays, long views, Tune t) {
        if (t == null || views < 0) return 0;
        double s;
        if (views < t.spamViews) s = -1.2;
        else s = Math.max(0, Math.min(1.5, (Math.log10(Math.max(1, views)) - 3.2) * 0.55));
        if (ageDays >= 0 && ageDays <= t.monthDays && views >= t.tractionViews) {
            double perDay = views / Math.max(1.0, ageDays);
            if (perDay >= t.velocityPerDay) s += ageDays <= t.recentDays ? 0.45 : 0.2;
        }
        return s;
    }

    /**
     * Adds the freshness bonus (when the channel is on-topic, or when no descriptor ran) and subtracts
     * {@link Tune#penalty} for channels in {@code shown}, then sorts again. Best-matching video's second line is
     * the one that counts.
     */
    static void tune(List<Similar.Group> groups, Set<String> shown, Tune t) {
        if (groups == null || groups.isEmpty() || t == null) return;
        for (Similar.Group g : groups) {
            double age = -1;
            long views = -1;
            int n = Math.min(4, g.items.size());
            for (int i = 0; i < n; i++) {
                String sub = g.items.get(i).subtitle;
                if (age < 0) age = ageDays(sub);
                if (views < 0) views = viewCount(sub);
            }
            if (!t.haveMatch || g.match >= t.minMatch) g.score += t.boost * signal(age, views, t);
            if (shown != null && shown.contains(g.key)) g.score -= t.penalty;
        }
        Collections.sort(groups, new Comparator<Similar.Group>() {
            @Override
            public int compare(Similar.Group a, Similar.Group b) {
                int c = Double.compare(b.score, a.score);
                return c != 0 ? c : Integer.compare(a.first, b.first);
            }
        });
    }
}

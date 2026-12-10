package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * How YouTube Home is laid out for one visit. YouTube's own order is the backbone. A video shown once sits behind
 * videos not yet shown. A video shown twice, or watched, stays behind the visible front, and the shelf loads its
 * next page when that front cannot be filled with videos not yet shown. A short related strip may add a few titles
 * from recent watches, with a cap so one watch cannot fill it.
 */
final class HomeFeed {
    /** After this many placements on a visible front, a video no longer belongs there. */
    static final int HIDE_AFTER = 2;
    /** A YouTube row with fewer videos than this is hidden rather than shown as a stub. */
    static final int MIN_ROW = 3;
    /** The first this many tiles of Recommended show at most one video from a subject or a channel. */
    static final int TIGHT = 4;
    /** Format words that mark a row the way a topic shelf does, folded onto one spelling. */
    private static final Map<String, String> FORMAT = new HashMap<String, String>();
    private static final Set<String> GENERIC = new HashSet<String>();

    static {
        String[][] forms = {
                {"ambience", "ambience"}, {"ambiance", "ambience"}, {"ambient", "ambience"},
                {"sleep", "sleep"}, {"sleeping", "sleep"}, {"asleep", "sleep"},
                {"rain", "rain"}, {"rainy", "rain"},
                {"fireplace", "fireplace"}, {"asmr", "asmr"},
                {"meditation", "meditation"}, {"meditative", "meditation"}
        };
        for (String[] f : forms) FORMAT.put(f[0], f[1]);
        String[] generic = {"night", "music", "video", "hours", "hour", "relax", "relaxing", "cozy", "sound", "sounds",
                "forest", "winter", "morning", "tavern", "water", "wind", "dark", "light", "long", "live", "stream",
                "official", "full", "with", "from", "that", "this", "your", "game", "play", "gameplay", "hd", "hours"};
        for (String g : generic) GENERIC.add(g);
    }

    /** A twice-shown video the final pass had to move off a visible slot. */
    static final class Sticky {
        final String id;
        final int count;
        /** Which assembly path had left it on screen: {@code lead-fill} or {@code row-fill}. */
        final String path;

        Sticky(String id, int count, String path) {
            this.id = id;
            this.count = count;
            this.path = path;
        }
    }

    /** A subject that did not fit on Recommended, kept as its own row. */
    static final class Topic {
        final String title;
        final List<Item> items;

        Topic(String title, List<Item> items) {
            this.title = title;
            this.items = items;
        }
    }

    private HomeFeed() {}

    static int times(Map<String, Integer> counts, String id) {
        if (counts == null || id == null) return 0;
        Integer n = counts.get(id);
        return n == null ? 0 : n;
    }

    /** Record one more placement for each id. Recent ids stay at the end of a linked map. */
    static void note(Map<String, Integer> counts, List<String> ids) {
        if (counts == null || ids == null) return;
        for (String id : ids) {
            if (id == null || id.isEmpty()) continue;
            int n = times(counts, id) + 1;
            counts.remove(id);
            counts.put(id, n);
        }
    }

    /** Drop the oldest entries until {@code counts} fits {@code cap}. */
    static void trim(Map<String, Integer> counts, int cap) {
        if (counts == null || cap <= 0 || counts.size() <= cap) return;
        java.util.Iterator<String> it = counts.keySet().iterator();
        while (counts.size() > cap && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /**
     * The shelf cannot fill {@code window} video slots with videos that have not been shown and were not watched,
     * so it should load its next page before ordering.
     */
    static boolean needsPage(List<Item> items, Map<String, Integer> counts, Set<String> watched, int window) {
        if (items == null || window <= 0) return false;
        int fresh = 0;
        for (Item it : items) {
            if (!video(it)) continue;
            if (watched != null && watched.contains(it.id)) continue;
            if (times(counts, it.id) == 0) fresh++;
            if (fresh >= window) return false;
        }
        return true;
    }

    /**
     * YouTube's order, in three groups: never shown, shown once, then shown {@link #HIDE_AFTER} times or watched.
     * Returns how many videos left the first group.
     */
    static int arrange(List<Item> items, Map<String, Integer> counts, Set<String> watched) {
        if (items == null || items.size() < 2) return 0;
        List<Item> fresh = new ArrayList<Item>(), once = new ArrayList<Item>(), buried = new ArrayList<Item>();
        for (Item it : items) {
            if (it == null) continue;
            boolean seenWatch = video(it) && watched != null && watched.contains(it.id);
            int n = video(it) ? times(counts, it.id) : 0;
            if (!video(it) || (n == 0 && !seenWatch)) fresh.add(it);
            else if (n >= HIDE_AFTER || seenWatch) buried.add(it);
            else once.add(it);
        }
        int moved = once.size() + buried.size();
        if (moved == 0) return 0;
        items.clear();
        items.addAll(fresh);
        items.addAll(once);
        items.addAll(buried);
        return moved;
    }

    /**
     * Visible order for every YouTube shelf. Never-shown videos stay in YouTube's order and fill the on-screen
     * window first, including tails of other shelves and {@code extra}. A video shown {@link #HIDE_AFTER} times,
     * or watched, is not placed in that window. Returns how many already-shown videos were kept off the front.
     */
    static int refill(List<List<Item>> shelves, List<Item> extra, Map<String, Integer> counts, Set<String> watched, int window) {
        if (shelves == null || window <= 0) return 0;
        int n = shelves.size();
        List<List<Item>> fresh = new ArrayList<List<Item>>();
        List<List<Item>> once = new ArrayList<List<Item>>();
        List<List<Item>> hide = new ArrayList<List<Item>>();
        for (int s = 0; s < n; s++) {
            List<Item> shelf = shelves.get(s);
            List<Item> f = new ArrayList<Item>(), o = new ArrayList<Item>(), h = new ArrayList<Item>();
            if (shelf != null) for (Item it : shelf) {
                if (it == null) continue;
                if (!video(it)) {
                    f.add(it);
                    continue;
                }
                boolean seenWatch = watched != null && watched.contains(it.id);
                int c = times(counts, it.id);
                if (c >= HIDE_AFTER || seenWatch) h.add(it);
                else if (c == 0) f.add(it);
                else o.add(it);
            }
            fresh.add(f);
            once.add(o);
            hide.add(h);
        }
        List<Item> pool0 = new ArrayList<Item>(), pool1 = new ArrayList<Item>();
        for (int s = 0; s < n; s++) {
            List<Item> f = fresh.get(s);
            for (int i = window; i < f.size(); i++) if (video(f.get(i))) pool0.add(f.get(i));
        }
        if (extra != null) for (Item it : extra) {
            if (!video(it)) continue;
            if (watched != null && watched.contains(it.id)) continue;
            int c = times(counts, it.id);
            if (c >= HIDE_AFTER) continue;
            (c == 0 ? pool0 : pool1).add(it);
        }
        int offFront = 0;
        Set<String> used = new HashSet<String>();
        List<List<Item>> fronts = new ArrayList<List<Item>>();
        for (int s = 0; s < n; s++) {
            List<Item> front = new ArrayList<Item>();
            take(front, fresh.get(s), used, window);
            take(front, pool0, used, window);
            int beforeOnce = front.size();
            take(front, once.get(s), used, window);
            take(front, pool1, used, window);
            offFront += front.size() - beforeOnce;
            for (Item it : hide.get(s)) offFront++;
            fronts.add(front);
        }
        // Fresh supply ran out. Each row yields to its own once-shown, then its own least-recently shown,
        // before it is dropped. Another row's videos are not pulled up ahead of those.
        for (int s = 0; s < n; s++) {
            List<Item> own = new ArrayList<Item>();
            List<Item> watchedOwn = new ArrayList<Item>();
            own.addAll(once.get(s));
            for (Item it : hide.get(s)) {
                if (watched != null && it != null && watched.contains(it.id)) watchedOwn.add(it);
                else own.add(it);
            }
            sortLeastRecent(own, counts);
            sortLeastRecent(watchedOwn, counts);
            // Once-shown may fill a short row. Twice-shown may not, while any shelf still has a video
            // that has never been shown: that video belongs in the hole, not this repeat.
            List<Item> onceOwn = new ArrayList<Item>();
            List<Item> hideOwn = new ArrayList<Item>();
            for (Item it : own) {
                if (times(counts, it.id) >= HIDE_AFTER) hideOwn.add(it);
                else onceOwn.add(it);
            }
            int target = s == 0 ? window : MIN_ROW;
            take(fronts.get(s), onceOwn, used, target);
            if (!freshUnused(fresh, used)) take(fronts.get(s), hideOwn, used, target);
            if (s == 0 && videos(fronts.get(s)) < MIN_ROW && !freshUnused(fresh, used))
                take(fronts.get(s), watchedOwn, used, MIN_ROW);
        }
        // The first screen is never left shorter than a row further down.
        balanceLead(fronts, window);
        // Tails are claimed only after every shelf has had a chance to borrow.
        List<Item> stubs = new ArrayList<Item>();
        for (int s = 0; s < n; s++) {
            List<Item> out = new ArrayList<Item>(fronts.get(s));
            for (Item it : fresh.get(s)) if (it != null && it.id != null && used.add(it.id)) out.add(it);
            // The rest of the shelf stays on it so scrolling right still reaches those videos.
            // guard() moves a twice-shown video back out of the visible window when a never-shown one can take the slot.
            for (Item it : once.get(s)) if (it != null && it.id != null && used.add(it.id)) out.add(it);
            for (Item it : hide.get(s)) if (it != null && it.id != null && used.add(it.id)) out.add(it);
            // A short video row is a stub. A row of channels, playlists, or movie shelves is still a row.
            // The lead row is kept even when it is short: an empty first screen is worse than a short one.
            if (s != 0 && videos(out) < MIN_ROW && !opens(out)) {
                for (Item it : out) if (video(it)) stubs.add(it);
                out.clear();
            }
            List<Item> dest = shelves.get(s);
            if (dest == null) continue;
            dest.clear();
            dest.addAll(out);
        }
        if (n > 0 && shelves.get(0) != null && videos(shelves.get(0)) < window) {
            Set<String> have = new HashSet<String>();
            for (Item it : shelves.get(0)) if (it != null && it.id != null) have.add(it.id);
            for (Item it : stubs) if (it.id != null && have.add(it.id) && videos(shelves.get(0)) < window)
                shelves.get(0).add(it);
        }
        return offFront;
    }

    /** Fewer showings first, and within that the one noted longest ago (a linked map's earlier keys). */
    static void sortLeastRecent(List<Item> items, final Map<String, Integer> counts) {
        final Map<String, Integer> age = new HashMap<String, Integer>();
        final Map<String, Integer> snap = new HashMap<String, Integer>();
        if (counts != null) {
            int i = 0;
            for (String id : counts.keySet()) {
                age.put(id, i++);
                snap.put(id, counts.get(id));
            }
        }
        java.util.Collections.sort(items, new java.util.Comparator<Item>() {
            @Override
            public int compare(Item a, Item b) {
                if (a == b) return 0;
                if (a == null) return 1;
                if (b == null) return -1;
                int ca = snap.containsKey(a.id) ? snap.get(a.id) : 0;
                int cb = snap.containsKey(b.id) ? snap.get(b.id) : 0;
                int c = Integer.compare(ca, cb);
                if (c != 0) return c;
                int aa = age.containsKey(a.id) ? age.get(a.id) : -1;
                int bb = age.containsKey(b.id) ? age.get(b.id) : -1;
                c = Integer.compare(aa, bb);
                if (c != 0) return c;
                String ia = a.id, ib = b.id;
                if (ia == null || ib == null) return ia == ib ? 0 : (ia == null ? -1 : 1);
                return ia.compareTo(ib);
            }
        });
    }

    /** A score order that stays a total order when scores tie or are NaN. */
    static int compareScore(double a, double b, String idA, String idB) {
        int c = Double.compare(a, b);
        if (c != 0) return c;
        if (idA == null || idB == null) return idA == idB ? 0 : (idA == null ? -1 : 1);
        return idA.compareTo(idB);
    }

    private static boolean freshUnused(List<List<Item>> fresh, Set<String> used) {
        if (fresh == null) return false;
        for (List<Item> shelf : fresh) {
            if (shelf == null) continue;
            for (Item it : shelf) if (video(it) && it.id != null && !used.contains(it.id)) return true;
        }
        return false;
    }

    /**
     * Last step, every rendered row. A video already shown {@link #HIDE_AFTER} times does not keep a visible slot
     * while a never-shown video sits past the fold. Returns the ones this step had to move, with the path that
     * had left them on screen ({@code lead-fill} or {@code row-fill}).
     */
    static List<Sticky> guard(List<List<Item>> shelves, Map<String, Integer> counts, Set<String> watched, int window) {
        List<Sticky> moved = new ArrayList<Sticky>();
        if (shelves == null || window <= 0) return moved;
        int swaps = 0;
        while (swaps < 64) {
            boolean did = false;
            int n = shelves.size();
            for (int s = 0; s < n && !did; s++) {
                List<Item> shelf = shelves.get(s);
                if (shelf == null) continue;
                int lim = Math.min(window, shelf.size());
                for (int pos = 0; pos < lim && !did; pos++) {
                    Item it = shelf.get(pos);
                    if (!repeat(it, counts, watched)) continue;
                    int[] loc = tailUnseen(shelves, window, counts, watched);
                    if (loc == null) continue;
                    List<Item> from = shelves.get(loc[0]);
                    Item repl = from.remove(loc[1]);
                    shelf.set(pos, repl);
                    from.add(Math.min(window, from.size()), it);
                    moved.add(new Sticky(it.id, times(counts, it.id), s == 0 ? "lead-fill" : "row-fill"));
                    did = true;
                    swaps++;
                }
            }
            if (!did) break;
        }
        return moved;
    }

    private static boolean repeat(Item it, Map<String, Integer> counts, Set<String> watched) {
        if (!video(it)) return false;
        if (watched != null && watched.contains(it.id)) return true;
        return times(counts, it.id) >= HIDE_AFTER;
    }

    /** A never-shown video past the on-screen window, as shelf index and position. */
    private static int[] tailUnseen(List<List<Item>> shelves, int window, Map<String, Integer> counts, Set<String> watched) {
        for (int s = 0; s < shelves.size(); s++) {
            List<Item> shelf = shelves.get(s);
            if (shelf == null) continue;
            for (int i = window; i < shelf.size(); i++) {
                Item it = shelf.get(i);
                if (unseen(it, counts, watched)) return new int[]{s, i};
            }
        }
        return null;
    }

    private static boolean unseenLeft(List<List<Item>> shelves, Set<String> used, Map<String, Integer> counts, Set<String> watched) {
        if (shelves == null) return false;
        for (List<Item> shelf : shelves) {
            if (shelf == null) continue;
            for (Item it : shelf) {
                if (!video(it) || it.id == null || used.contains(it.id)) continue;
                if (unseen(it, counts, watched)) return true;
            }
        }
        return false;
    }

    /** Move videos up from the fullest lower row until the lead is not shorter than any of them. */
    private static void balanceLead(List<List<Item>> fronts, int window) {
        if (fronts == null || fronts.isEmpty() || fronts.get(0) == null) return;
        List<Item> lead = fronts.get(0);
        while (videos(lead) < window) {
            int leadN = videos(lead);
            int best = -1, bestN = leadN;
            for (int s = 1; s < fronts.size(); s++) {
                int c = videos(fronts.get(s));
                if (c > bestN) {
                    best = s;
                    bestN = c;
                }
            }
            if (best < 0) break;
            Item moved = null;
            List<Item> from = fronts.get(best);
            for (int i = from.size() - 1; i >= 0; i--) {
                if (video(from.get(i))) {
                    moved = from.remove(i);
                    break;
                }
            }
            if (moved == null) break;
            lead.add(moved);
        }
    }

    private static int videos(List<Item> items) {
        int n = 0;
        if (items != null) for (Item it : items) if (video(it)) n++;
        return n;
    }

    /** A channel, playlist, or browse tile the viewer can open. */
    private static boolean opens(List<Item> items) {
        if (items == null) return false;
        for (Item it : items) {
            if (it == null || video(it) || it.id == null || it.id.isEmpty()) continue;
            return true;
        }
        return false;
    }

    private static void take(List<Item> front, List<Item> src, Set<String> used, int window) {
        if (src == null) return;
        for (Item it : src) {
            if (front.size() >= window) return;
            if (it == null) continue;
            if (it.id != null && !it.id.isEmpty() && !used.add(it.id)) continue;
            front.add(it);
        }
    }

    /**
     * Log lines for every shelf's on-screen front. Split so one line stays within a log buffer. No titles.
     */
    static List<String> frontLog(int visit, List<String> kinds, List<List<Item>> shelves, Map<String, Integer> counts, int window) {
        List<String> lines = new ArrayList<String>();
        StringBuilder b = new StringBuilder();
        b.append("home front: visit=").append(visit);
        int shelfN = shelves == null ? 0 : shelves.size();
        for (int s = 0; s < shelfN; s++) {
            List<Item> items = shelves.get(s);
            String kind = kinds != null && s < kinds.size() && kinds.get(s) != null ? kinds.get(s) : "yt";
            int pos = 0;
            if (items != null) for (Item it : items) {
                if (!video(it)) continue;
                if (pos >= window) break;
                String piece = " s" + s + kind + "#" + pos + " " + it.id + " c" + times(counts, it.id);
                if (b.length() + piece.length() > 3500) {
                    lines.add(b.toString());
                    b = new StringBuilder();
                    b.append("home front: visit=").append(visit);
                }
                b.append(piece);
                pos++;
            }
        }
        if (b.length() > ("home front: visit=" + visit).length()) lines.add(b.toString());
        return lines;
    }

    /** The first {@code window} video ids, which is the part of a shelf actually on screen. */
    static List<String> frontIds(List<Item> items, int window) {
        List<String> out = new ArrayList<String>();
        if (items == null || window <= 0) return out;
        for (Item it : items) {
            if (out.size() >= window) break;
            if (video(it)) out.add(it.id);
        }
        return out;
    }

    /**
     * One related strip. {@code groups} are already on-subject lists, newest watch first. Takes turns across groups
     * and stops at {@code perGroup} from any one group. Ids in {@code skip} (shown, watched, or already on the page)
     * are left out.
     */
    static List<Item> strip(List<List<Item>> groups, Set<String> skip, int max, int perGroup) {
        List<Item> out = new ArrayList<Item>();
        if (groups == null || max <= 0 || perGroup <= 0) return out;
        int n = groups.size();
        int[] at = new int[n];
        int[] took = new int[n];
        Set<String> used = new HashSet<String>();
        boolean progressed = true;
        while (out.size() < max && progressed) {
            progressed = false;
            for (int g = 0; g < n && out.size() < max; g++) {
                if (took[g] >= perGroup) continue;
                List<Item> list = groups.get(g);
                if (list == null) continue;
                while (at[g] < list.size()) {
                    Item it = list.get(at[g]++);
                    if (!video(it) || !used.add(it.id)) continue;
                    if (skip != null && skip.contains(it.id)) continue;
                    took[g]++;
                    out.add(it);
                    progressed = true;
                    break;
                }
            }
        }
        return out;
    }

    /** Share of {@code next} whose ids are not in {@code previous}. 1 when there is no previous front. */
    static double newShare(List<String> previous, List<String> next) {
        if (next == null || next.isEmpty()) return 0;
        Set<String> prev = new HashSet<String>();
        if (previous != null) for (String id : previous) if (id != null) prev.add(id);
        int fresh = 0;
        for (String id : next) if (id != null && !prev.contains(id)) fresh++;
        return fresh / (double) next.size();
    }

    /** Largest share of one label among {@code labels}. */
    static double maxShare(List<String> labels) {
        if (labels == null || labels.isEmpty()) return 0;
        Map<String, Integer> counts = new HashMap<String, Integer>();
        int n = 0;
        for (String label : labels) {
            if (label == null || label.isEmpty()) continue;
            n++;
            Integer c = counts.get(label);
            counts.put(label, c == null ? 1 : c + 1);
        }
        int top = 0;
        for (Integer c : counts.values()) if (c > top) top = c;
        return n == 0 ? 0 : top / (double) n;
    }

    /**
     * The first shelf is Recommended. Its first four tiles take at most one video from a subject or a channel, and
     * its first {@code window} tiles take at most two. The rest of that subject becomes {@link Topic} rows. Backfill
     * comes from later shelves in their own order. Nothing is dropped.
     */
    static List<Topic> vary(List<List<Item>> shelves, int window) {
        return vary(shelves, null, null, null, window);
    }

    /**
     * {@code counts} and {@code watched} are the same freshness rules as {@link #refill}. Videos not yet shown are
     * taken from every shelf before a video that was already shown. {@code keepShort}[i] is set when that shelf
     * still has another page: it is not borrowed down to a stub, and it is not removed.
     */
    static List<Topic> vary(List<List<Item>> shelves, Map<String, Integer> counts, Set<String> watched,
                            boolean[] keepShort, int window) {
        List<Topic> out = new ArrayList<Topic>();
        if (shelves == null || shelves.isEmpty() || window <= 0) return out;
        List<Item> lead = shelves.get(0);
        if (lead == null) return out;
        Map<String, Integer> freq = wordFreq(lead);
        List<Item> front = new ArrayList<Item>();
        Map<String, Integer> subjects = new HashMap<String, Integer>();
        Map<String, Integer> channels = new HashMap<String, Integer>();
        Set<String> used = new HashSet<String>();
        Set<String> cappedSubject = new HashSet<String>();
        Set<String> cappedChannel = new HashSet<String>();
        int[] left = new int[shelves.size()];
        for (int s = 0; s < shelves.size(); s++) left[s] = videos(shelves.get(s));
        // Never-shown videos across every shelf, then videos already shown, so a buried tile does not jump the queue.
        // A video shown twice or more stays off the front while any never-shown video is still unused.
        fillVaried(shelves, true, front, subjects, channels, used, cappedSubject, cappedChannel, freq, counts, watched, keepShort, left, window);
        if (!unseenLeft(shelves, used, counts, watched))
            fillVaried(shelves, false, front, subjects, channels, used, cappedSubject, cappedChannel, freq, counts, watched, keepShort, left, window);
        List<Item> tail = new ArrayList<Item>();
        Map<String, List<Item>> spill = new LinkedHashMap<String, List<Item>>();
        Map<String, List<Item>> byChannel = new LinkedHashMap<String, List<Item>>();
        Map<String, String> channelName = new HashMap<String, String>();
        for (Item it : lead) {
            if (it == null) continue;
            if (!video(it)) {
                tail.add(it);
                continue;
            }
            if (it.id != null && used.contains(it.id) && containsItem(front, it.id)) continue;
            String sub = subjectKey(it, freq);
            String ch = channelKey(it);
            if (sub != null && cappedSubject.contains(sub)) addTo(spill, sub, it);
            else if (ch != null && cappedChannel.contains(ch)) {
                addTo(byChannel, ch, it);
                if (it.channel != null && it.channel.title != null) channelName.put(ch, it.channel.title.trim());
            }
            else tail.add(it);
        }
        for (Map.Entry<String, List<Item>> e : spill.entrySet()) {
            if (e.getValue().size() < MIN_ROW) tail.addAll(e.getValue());
            else out.add(new Topic(heading(e.getKey(), e.getValue()), e.getValue()));
        }
        for (Map.Entry<String, List<Item>> e : byChannel.entrySet()) {
            if (e.getValue().size() < MIN_ROW) tail.addAll(e.getValue());
            else {
                String name = channelName.containsKey(e.getKey()) ? channelName.get(e.getKey()) : heading(e.getKey(), e.getValue());
                out.add(new Topic(heading(name, e.getValue()), e.getValue()));
            }
        }
        List<Item> rebuilt = new ArrayList<Item>();
        rebuilt.addAll(front);
        rebuilt.addAll(tail);
        lead.clear();
        lead.addAll(rebuilt);
        for (int s = 1; s < shelves.size(); s++) {
            List<Item> shelf = shelves.get(s);
            if (shelf == null) continue;
            List<Item> keep = new ArrayList<Item>();
            for (Item it : shelf) {
                if (it != null && it.id != null && used.contains(it.id) && containsItem(front, it.id)) continue;
                keep.add(it);
            }
            boolean retain = keepShort != null && s < keepShort.length && keepShort[s];
            if (!retain && videos(keep) < MIN_ROW && !opens(keep)) {
                for (Item it : keep) if (video(it)) lead.add(it);
                keep.clear();
            }
            shelf.clear();
            shelf.addAll(keep);
        }
        return out;
    }

    private static void fillVaried(List<List<Item>> shelves, boolean wantFresh, List<Item> front,
                                   Map<String, Integer> subjects, Map<String, Integer> channels, Set<String> used,
                                   Set<String> cappedSubject, Set<String> cappedChannel, Map<String, Integer> freq,
                                   Map<String, Integer> counts, Set<String> watched, boolean[] keepShort, int[] left, int window) {
        List<Item> deferred = new ArrayList<Item>();
        for (int round = 0; round < 2 && front.size() < window; round++) {
            int shelfN = round == 0 ? shelves.size() : 1;
            for (int s = 0; s < shelfN && front.size() < window; s++) {
                List<Item> scan = round == 0 ? shelves.get(s) : deferred;
                int origin = round == 0 ? s : 0;
                if (scan == null) continue;
                for (int i = 0; i < scan.size() && front.size() < window; i++) {
                    Item it = scan.get(i);
                    if (!video(it) || it.id == null || used.contains(it.id)) continue;
                    if (wantFresh != unseen(it, counts, watched)) continue;
                    if (origin > 0 && keepShort != null && origin < keepShort.length && keepShort[origin]
                            && left[origin] <= MIN_ROW) continue;
                    String sub = subjectKey(it, freq);
                    String ch = channelKey(it);
                    int cap = front.size() < TIGHT ? 1 : 2;
                    if (over(sub, subjects, cap) || over(ch, channels, cap)) {
                        if (over(sub, subjects, cap) && sub != null) cappedSubject.add(sub);
                        if (over(ch, channels, cap) && ch != null) cappedChannel.add(ch);
                        if (round == 0 && origin == 0) deferred.add(it);
                        continue;
                    }
                    used.add(it.id);
                    front.add(it);
                    bump(sub, subjects);
                    bump(ch, channels);
                    if (origin > 0 && origin < left.length) left[origin]--;
                }
            }
        }
    }

    /** Not yet shown and not watched. With no history, every video counts as unseen. */
    private static boolean unseen(Item it, Map<String, Integer> counts, Set<String> watched) {
        if (counts == null && watched == null) return true;
        if (watched != null && it.id != null && watched.contains(it.id)) return false;
        return times(counts, it.id) == 0;
    }

    /** A game or franchise word repeated on the shelf, plus a format word such as ambience or sleep. */
    static String subjectKey(Item it, Map<String, Integer> freq) {
        if (it == null || it.title == null) return null;
        String franchise = null;
        int best = 1;
        String format = null;
        for (String w : words(it.title)) {
            String form = FORMAT.get(w);
            if (form != null) {
                if (format == null) format = form;
                continue;
            }
            if (w.length() < 5 || GENERIC.contains(w)) continue;
            int n = freq == null || !freq.containsKey(w) ? 0 : freq.get(w);
            if (n >= 2 && (franchise == null || n > best || (n == best && w.length() > franchise.length()))) {
                franchise = w;
                best = n;
            }
        }
        if (franchise != null && format != null) return franchise + " " + format;
        if (franchise != null) return franchise;
        return format;
    }

    private static Map<String, Integer> wordFreq(List<Item> items) {
        Map<String, Integer> freq = new HashMap<String, Integer>();
        if (items == null) return freq;
        for (Item it : items) {
            if (!video(it) || it.title == null) continue;
            Set<String> once = new HashSet<String>();
            for (String w : words(it.title)) {
                if (w.length() < 5 || FORMAT.containsKey(w) || GENERIC.contains(w) || !once.add(w)) continue;
                freq.put(w, (freq.containsKey(w) ? freq.get(w) : 0) + 1);
            }
        }
        return freq;
    }

    private static String channelKey(Item it) {
        if (it == null || it.channel == null || it.channel.title == null) return null;
        String n = it.channel.title.trim();
        if (n.isEmpty() || n.equalsIgnoreCase("Channel")) return null;
        return n.toLowerCase(Locale.ROOT);
    }

    private static String heading(String key, List<Item> items) {
        int sp = key.indexOf(' ');
        String h = sp < 0 ? titleCase(key) : titleCase(key.substring(0, sp)) + " " + key.substring(sp + 1);
        if (items != null) for (Item it : items) {
            if (it != null && it.title != null && it.title.equalsIgnoreCase(h)) {
                h = titleCase(sp < 0 ? key : key.substring(0, sp));
                break;
            }
        }
        return h;
    }

    private static String titleCase(String phrase) {
        StringBuilder b = new StringBuilder();
        for (String w : phrase.split(" ")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0)));
            if (w.length() > 1) b.append(w.substring(1));
        }
        return b.toString();
    }

    private static List<String> words(String title) {
        List<String> out = new ArrayList<String>();
        if (title == null) return out;
        String s = title.toLowerCase(Locale.ROOT);
        StringBuilder w = new StringBuilder();
        for (int i = 0; i <= s.length(); i++) {
            char c = i == s.length() ? ' ' : s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) w.append(c);
            else if (w.length() > 0) {
                out.add(w.toString());
                w.setLength(0);
            }
        }
        return out;
    }

    private static boolean over(String key, Map<String, Integer> counts, int cap) {
        if (key == null) return false;
        Integer n = counts.get(key);
        return n != null && n >= cap;
    }

    private static void bump(String key, Map<String, Integer> counts) {
        if (key == null) return;
        Integer n = counts.get(key);
        counts.put(key, n == null ? 1 : n + 1);
    }

    private static void addTo(Map<String, List<Item>> map, String key, Item it) {
        List<Item> list = map.get(key);
        if (list == null) {
            list = new ArrayList<Item>();
            map.put(key, list);
        }
        list.add(it);
    }

    private static boolean containsItem(List<Item> items, String id) {
        for (Item it : items) if (it != null && id.equals(it.id)) return true;
        return false;
    }

    private static boolean video(Item it) {
        return it != null && it.id != null && !it.id.isEmpty()
                && (it.kind == Item.VIDEO || it.kind == Item.LIVE);
    }
}

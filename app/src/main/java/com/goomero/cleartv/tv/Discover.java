package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Picks the next videos inside an interest the viewer already has. A related list is one recommendation response,
 * not a measured audience overlap, and a second copy of that response is not new evidence. Views are not treated
 * as quality. The row stays on the subject (shared title words with the seeds) and drops videos already shown,
 * already watched, duplicate uploads of the same title, and short clips when the seeds are long. It does not fill
 * the row once those are gone.
 */
final class Discover {
    private static final Set<String> DROP = new HashSet<String>();
    private static final String[] DROP_WORDS = {
            "official", "video", "videos", "lyric", "lyrics", "audio", "hd", "hq", "4k", "full",
            "topic", "visualizer", "remix", "remaster", "remastered", "extended", "version",
            "the", "and", "for", "with", "from", "that", "this", "your", "you", "game", "play", "gameplay"
    };

    static {
        for (String w : DROP_WORDS) DROP.add(w);
    }

    private Discover() {}

    /** One video as it appeared in one related-list response. */
    static final class Offer {
        Item item;
        /** Which response it came from. Two offers with this key are the same response, not two sources. */
        String listKey = "";
        /** The seed this response was expanded from, so two seeds of one interest are not two franchises. */
        String seedWork = "";
        int position;
    }

    /** What {@link #choose} kept, and why the rest were not used. Counts only: no titles. */
    static final class Result {
        final List<Item> videos = new ArrayList<Item>();
        int candidates, dupes, shorts, offFocus, blocked;
        boolean shortSupply;

        int kept() {
            return videos.size();
        }
    }

    /** Identity of a title after decorations ("official video", "lyrics") are removed. */
    static String workKey(String title) {
        StringBuilder b = new StringBuilder();
        for (String t : words(title)) {
            if (DROP.contains(t)) continue;
            if (b.length() > 0) b.append(' ');
            b.append(t);
        }
        return b.toString();
    }

    /** Words that can tie a video to the seed's subject. Short and generic words are left out. */
    static Set<String> tokens(String title) {
        Set<String> out = new LinkedHashSet<String>();
        for (String t : words(title)) {
            if (t.length() >= 4 && !DROP.contains(t)) out.add(t);
        }
        return out;
    }

    static Set<String> focusOf(List<String> titles) {
        Set<String> out = new LinkedHashSet<String>();
        if (titles == null) return out;
        for (String t : titles) out.addAll(phrases(t));
        return out;
    }

    /** Adjacent word pairs from a title. A single word, however long, is not a phrase. */
    static List<String> phrases(String title) {
        List<String> parts = phraseWords(title);
        List<String> out = new ArrayList<String>();
        for (int i = 0; i + 1 < parts.size(); i++) out.add(parts.get(i) + " " + parts.get(i + 1));
        return out;
    }

    /**
     * Searches for a thin related list: adjacent long words from the title, longest first, so a name in the
     * middle ("resident evil") is asked before a looser pair at the start. Words that only became neighbors
     * because a short word between them was dropped are not a search.
     */
    static List<String> titleQueries(String title, int n) {
        List<String> words = words(title);
        List<String> pairs = new ArrayList<String>();
        for (int i = 0; i + 1 < words.size(); i++) {
            if (words.get(i).length() < 4 || words.get(i + 1).length() < 4) continue;
            pairs.add(words.get(i) + " " + words.get(i + 1));
        }
        java.util.Collections.sort(pairs, new java.util.Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return b.length() - a.length();
            }
        });
        if (n > 0 && pairs.size() > n) return new ArrayList<String>(pairs.subList(0, n));
        return pairs;
    }

    /**
     * One subject the viewer already has. Seeds join this only when they share a distinctive word.
     * A nature title does not join a game title.
     */
    static final class Interest {
        final Set<String> focus = new LinkedHashSet<String>();
        final List<String> titles = new ArrayList<String>();
        /** The first seed title, used only as this subject's own focus, never mixed with another. */
        String label = "";

        boolean matches(String title) {
            return onFocus(focus, title);
        }
    }

    /**
     * Groups seed titles. The first seed of a subject stays first. Two seeds are the same subject only when they
     * share a distinctive word, so a later visit cannot spend one subject's row on another subject's words.
     */
    static List<Interest> interests(List<String> seedTitles) {
        List<Interest> out = new ArrayList<Interest>();
        if (seedTitles == null) return out;
        for (String title : seedTitles) {
            if (title == null || title.trim().isEmpty()) continue;
            Interest join = null;
            for (Interest in : out) {
                if (onFocus(in.focus, title)) { join = in; break; }
            }
            if (join == null) {
                join = new Interest();
                join.label = title.trim();
                out.add(join);
            }
            join.titles.add(title);
            join.focus.addAll(phrases(title));
        }
        return out;
    }

    /**
     * Same subject only when {@code title} repeats a two-word phrase from {@code focus}. One shared word is not
     * evidence, including a long generic word. An empty focus matches nothing.
     */
    static boolean onFocus(Set<String> focus, String title) {
        if (focus == null || focus.isEmpty() || title == null) return false;
        String joined = " " + join(phraseWords(title)) + " ";
        for (String p : focus) {
            if (p.indexOf(' ') < 0) continue;
            if (joined.contains(" " + p + " ")) return true;
        }
        return false;
    }

    /**
     * A short name for a row, or empty when the videos do not repeat a short phrase from the seed. Never the
     * seed's full title. One shared word is not a name.
     */
    static String conciseName(List<String> seedTitles, List<String> acceptedTitles) {
        if (seedTitles == null || acceptedTitles == null) return "";
        String best = null;
        int bestCount = 0;
        int bestMin = -1;
        for (String seed : seedTitles) {
            for (String p : phrases(seed)) {
                if (p.length() > 28) continue;
                int n = 0;
                for (String a : acceptedTitles) if (a != null && onFocus(java.util.Collections.singleton(p), a)) n++;
                if (n < 2) continue;
                int min = minWord(p);
                boolean better = best == null || n > bestCount || (n == bestCount && min > bestMin)
                        || (n == bestCount && min == bestMin && p.length() < best.length());
                if (better) {
                    best = p;
                    bestCount = n;
                    bestMin = min;
                }
            }
        }
        return best == null ? "" : titleCase(best);
    }

    /** "New for you" or "Channels for you", plus a short name only when {@link #conciseName} has one. */
    static String rowLabel(String kind, String name) {
        if (name == null || name.isEmpty()) return kind;
        return kind + " · " + name;
    }

    /**
     * What this request can actually support about a subject. A two-word phrase from the seed, a game or topic the
     * video is linked to, or one content word that this seed's own related list repeats. A single shared word with
     * no list behind it is not evidence. {@code pairA}/{@code pairB} are set when two neighboring words are both
     * repeated: a title must carry both, so a shared surname is not the whole name.
     */
    static final class Subject {
        final Set<String> phrases = new LinkedHashSet<String>();
        final Set<String> cardEntities = new LinkedHashSet<String>();
        final Set<String> listEntities = new LinkedHashSet<String>();
        String pairA = "";
        String pairB = "";

        boolean hasEntity() {
            return !cardEntities.isEmpty() || !listEntities.isEmpty() || !pairA.isEmpty();
        }
    }

    /**
     * Subject evidence for {@code seedTitles} against the titles in that seed's own related lists. {@code topics}
     * are linked games or topics (a "Fallout 4" card), not the soundtrack. Common words the descriptor already
     * drops never become an entity. A word becomes a list entity only when it is among the seed's words and this
     * list repeats it (at least 3 titles and at least a quarter of the list, and at least two thirds of the most
     * repeated seed word).
     */
    static Subject evidence(List<String> seedTitles, List<String> listTitles, List<String> topics) {
        Subject s = new Subject();
        List<String> order = new ArrayList<String>();
        Set<String> seedWords = new LinkedHashSet<String>();
        if (seedTitles != null) for (String t : seedTitles) {
            if (t == null) continue;
            s.phrases.addAll(phrases(t));
            for (String w : contentWords(t)) {
                order.add(w);
                seedWords.add(w);
            }
        }
        if (topics != null) for (String t : topics) for (String w : contentWords(t)) s.cardEntities.add(w);
        Map<String, Integer> df = new HashMap<String, Integer>();
        int n = 0;
        if (listTitles != null) for (String t : listTitles) {
            if (t == null || t.isEmpty()) continue;
            n++;
            Set<String> once = new HashSet<String>(contentWords(t));
            for (String w : once) if (seedWords.contains(w)) df.put(w, (df.containsKey(w) ? df.get(w) : 0) + 1);
        }
        int bar = Math.max(3, (n * 25 + 99) / 100);
        int top = 0;
        for (String w : seedWords) top = Math.max(top, df.containsKey(w) ? df.get(w) : 0);
        Set<String> strong = new LinkedHashSet<String>();
        for (String w : seedWords) {
            int c = df.containsKey(w) ? df.get(w) : 0;
            if (c >= bar && c * 3 >= top * 2) strong.add(w);
        }
        String[] pair = bestPair(order, strong, df);
        if (pair != null) {
            s.pairA = pair[0];
            s.pairB = pair[1];
            for (String w : strong) if (!w.equals(pair[0]) && !w.equals(pair[1])) s.listEntities.add(w);
        } else {
            s.listEntities.addAll(strong);
        }
        return s;
    }

    /**
     * A hit from a search for {@code query} (a name taken from the opened video's title). It is on that subject
     * when the title contains the phrase, every word of it, or one distinctive word (at least six letters), such as
     * "resident" or "wartime". A short word on its own, such as "evil" or "farm", does not.
     */
    static boolean searchHit(String query, String title) {
        if (query == null || title == null || query.trim().isEmpty()) return false;
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (onFocus(java.util.Collections.singleton(q), title)) return true;
        Set<String> words = tokens(title);
        List<String> parts = new ArrayList<String>();
        for (String w : tokens(q)) parts.add(w);
        if (parts.isEmpty()) return false;
        boolean all = true;
        boolean franchise = false;
        for (String w : parts) {
            if (!words.contains(w)) all = false;
            else if (w.length() >= 6) franchise = true;
        }
        return all || franchise;
    }

    /** Same subject: a seed phrase, a linked game or topic, or a word this list actually repeats. */
    static boolean onSubject(Subject s, String title) {
        if (s == null || title == null) return false;
        if (onFocus(s.phrases, title)) return true;
        Set<String> words = new HashSet<String>(contentWords(title));
        for (String e : s.cardEntities) if (words.contains(e)) return true;
        if (!s.pairA.isEmpty()) return words.contains(s.pairA) && words.contains(s.pairB);
        for (String e : s.listEntities) if (words.contains(e)) return true;
        return false;
    }

    /**
     * On-subject videos to expand next. {@code visit} slides the window through the list so a later visit asks for
     * neighbors that were not expanded last time, still inside the same subject. Ids in {@code skip} (already
     * expanded, shown, or the seed) are left out.
     */
    static List<Item> expandFrom(List<Item> list, Set<String> focus, Set<String> skip, int visit, int take) {
        return expandFrom(list, phraseSubject(focus), skip, visit, take);
    }

    static List<Item> expandFrom(List<Item> list, Subject subject, Set<String> skip, int visit, int take) {
        List<Item> on = new ArrayList<Item>();
        if (list == null || take <= 0) return on;
        for (Item x : list) {
            if (x == null || x.id == null || x.id.isEmpty()) continue;
            if (skip != null && skip.contains(x.id)) continue;
            if (!onSubject(subject, x.title)) continue;
            on.add(x);
        }
        List<Item> out = new ArrayList<Item>();
        if (on.isEmpty()) return out;
        int start = Math.floorMod(visit, on.size());
        for (int i = 0; i < on.size() && out.size() < take; i++) out.add(on.get((start + i) % on.size()));
        return out;
    }

    /** Appends ids the viewer was actually shown. The oldest fall off at {@code cap}. Order is kept. */
    static List<String> remember(List<String> prior, List<String> shown, int cap) {
        List<String> out = new ArrayList<String>();
        Set<String> have = new HashSet<String>();
        if (prior != null) for (String s : prior) if (s != null && !s.isEmpty() && have.add(s)) out.add(s);
        if (shown != null) for (String s : shown) if (s != null && !s.isEmpty() && have.add(s)) out.add(s);
        if (cap > 0 && out.size() > cap) out = new ArrayList<String>(out.subList(out.size() - cap, out.size()));
        return out;
    }

    /**
     * The row. {@code shownIds} and {@code shownWorks} were already put in front. {@code watched} finished.
     * {@code seedSec} is the typical length of the seeds, or &lt;= 0 when unknown. A long seed does not take a clip.
     */
    static Result choose(List<Offer> offers, Set<String> focus, long seedSec,
                         Set<String> blockIds, Set<String> shownIds, Set<String> watchedIds, Set<String> shownWorks,
                         int max, int perChannel) {
        return choose(offers, phraseSubject(focus), seedSec, blockIds, shownIds, watchedIds, shownWorks, max, perChannel);
    }

    static Result choose(List<Offer> offers, Subject subject, long seedSec,
                         Set<String> blockIds, Set<String> shownIds, Set<String> watchedIds, Set<String> shownWorks,
                         int max, int perChannel) {
        if (subject == null) subject = new Subject();
        Result r = new Result();
        Map<String, Acc> byId = new HashMap<String, Acc>();
        if (offers != null) for (Offer o : offers) {
            if (o == null || o.item == null || o.item.id == null || o.item.id.isEmpty()) continue;
            r.candidates++;
            Acc a = byId.get(o.item.id);
            if (a == null) {
                a = new Acc();
                a.item = o.item;
                a.position = o.position;
                a.dur = Fresh.durationSec(o.item.badge);
                byId.put(o.item.id, a);
            } else if (o.position < a.position) {
                a.position = o.position;
                a.item = o.item;
                if (a.dur <= 0) a.dur = Fresh.durationSec(o.item.badge);
            }
            if (o.seedWork != null && !o.seedWork.isEmpty()) a.seeds.add(o.seedWork);
            if (o.listKey != null && !o.listKey.isEmpty()) a.lists.add(o.listKey);
        }
        final boolean strict = subject.hasEntity();
        Map<String, Set<String>> anchored = new HashMap<String, Set<String>>();
        if (!strict) for (Acc a : byId.values()) {
            if (!onSubject(subject, a.item.title)) continue;
            String ch = channel(a.item);
            for (String list : a.lists) {
                Set<String> have = anchored.get(list);
                if (have == null) {
                    have = new HashSet<String>();
                    anchored.put(list, have);
                }
                have.add(ch);
            }
        }
        Map<String, Acc> byWork = new HashMap<String, Acc>();
        for (Acc a : byId.values()) {
            String id = a.item.id;
            if (contains(blockIds, id) || contains(watchedIds, id) || contains(shownIds, id)) {
                r.blocked++;
                continue;
            }
            String work = workKey(a.item.title);
            if (contains(shownWorks, work)) {
                r.blocked++;
                continue;
            }
            if (!onSubject(subject, a.item.title) && (strict || !anchoredTo(anchored, a))) {
                r.offFocus++;
                continue;
            }
            if (seedSec >= 15 * 60 && a.dur > 0 && a.dur < 3 * 60) {
                r.shorts++;
                continue;
            }
            Acc prev = byWork.get(work);
            if (prev == null) byWork.put(work, a);
            else {
                r.dupes++;
                if (betterCopy(seedSec, a, prev)) byWork.put(work, a);
            }
        }
        List<Acc> ranked = new ArrayList<Acc>(byWork.values());
        for (Acc a : ranked) a.score = score(seedSec, a);
        java.util.Collections.sort(ranked, new java.util.Comparator<Acc>() {
            @Override
            public int compare(Acc x, Acc y) {
                int c = Double.compare(y.score, x.score);
                if (c != 0) return c;
                return Integer.compare(x.position, y.position);
            }
        });
        Map<String, Integer> per = new HashMap<String, Integer>();
        int limit = max <= 0 ? 12 : max;
        int each = perChannel <= 0 ? 2 : perChannel;
        for (Acc a : ranked) {
            if (r.videos.size() >= limit) break;
            String ch = channel(a.item);
            int n = per.containsKey(ch) ? per.get(ch) : 0;
            if (n >= each) continue;
            per.put(ch, n + 1);
            r.videos.add(a.item);
        }
        r.shortSupply = r.videos.size() < Math.min(4, limit);
        return r;
    }

    private static boolean betterCopy(long seedSec, Acc a, Acc b) {
        double da = Fresh.durationAffinity(seedSec, a.dur);
        double db = Fresh.durationAffinity(seedSec, b.dur);
        if (da != db) return da > db;
        if (a.dur != b.dur) return a.dur > b.dur;
        return a.position < b.position;
    }

    /** List place, length, and a small note when two different seeds' lists both named it. Not a view count. */
    private static double score(long seedSec, Acc a) {
        double place = 1.0 / (1 + 0.08 * Math.max(0, a.position));
        double len = Fresh.durationAffinity(seedSec, a.dur);
        double agree = a.seeds.size() >= 2 ? 0.25 : 0;
        return place + len + agree;
    }

    private static String channel(Item x) {
        if (x.channel != null && x.channel.id != null && x.channel.id.startsWith("UC")) return x.channel.id;
        if (x.channel != null && x.channel.title != null && !x.channel.title.isEmpty())
            return x.channel.title.toLowerCase(Locale.ROOT).trim();
        return x.id;
    }

    private static Subject phraseSubject(Set<String> focus) {
        Subject s = new Subject();
        if (focus != null) for (String p : focus) if (p != null && p.indexOf(' ') >= 0) s.phrases.add(p);
        return s;
    }

    /** Content words, using the same common-word filter as the descriptor. Not a new topic list. */
    private static List<String> contentWords(String title) {
        List<String> out = new ArrayList<String>();
        for (List<String> p : Descriptor.phrases(title)) {
            for (String w : p) if (w.length() >= 4) out.add(w);
        }
        return out;
    }

    private static String[] bestPair(List<String> order, Set<String> strong, Map<String, Integer> df) {
        String[] best = null;
        int bestMin = -1;
        for (int i = 0; i + 1 < order.size(); i++) {
            String a = order.get(i), b = order.get(i + 1);
            if (a.equals(b) || !strong.contains(a) || !strong.contains(b)) continue;
            int m = Math.min(df.get(a), df.get(b));
            if (m > bestMin) {
                bestMin = m;
                best = new String[]{a, b};
            }
        }
        return best;
    }

    /** Another upload from a channel that already matched a phrase in the same list. */
    private static boolean anchoredTo(Map<String, Set<String>> anchored, Acc a) {
        String ch = channel(a.item);
        for (String list : a.lists) {
            Set<String> have = anchored.get(list);
            if (have != null && have.contains(ch)) return true;
        }
        return false;
    }

    private static List<String> phraseWords(String title) {
        List<String> parts = new ArrayList<String>();
        for (String t : words(title)) if (t.length() >= 4 || digits(t)) parts.add(t);
        return parts;
    }

    private static boolean digits(String t) {
        if (t.isEmpty()) return false;
        for (int i = 0; i < t.length(); i++) if (t.charAt(i) < '0' || t.charAt(i) > '9') return false;
        return true;
    }

    private static String join(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append(' ');
            b.append(p);
        }
        return b.toString();
    }

    private static int minWord(String phrase) {
        int min = Integer.MAX_VALUE;
        for (String w : phrase.split(" ")) if (w.length() < min) min = w.length();
        return min;
    }

    private static String titleCase(String phrase) {
        StringBuilder b = new StringBuilder();
        for (String w : phrase.split(" ")) {
            if (b.length() > 0) b.append(' ');
            if (w.isEmpty()) continue;
            b.append(Character.toUpperCase(w.charAt(0)));
            if (w.length() > 1) b.append(w.substring(1));
        }
        return b.toString();
    }

    private static boolean contains(Set<String> set, String s) {
        return set != null && s != null && !s.isEmpty() && set.contains(s);
    }

    private static List<String> words(String title) {
        List<String> out = new ArrayList<String>();
        if (title == null || title.isEmpty()) return out;
        String s = title.toLowerCase(Locale.ROOT).replaceAll("\\([^)]*\\)", " ").replaceAll("\\[[^\\]]*\\]", " ");
        StringBuilder w = new StringBuilder();
        for (int i = 0; i <= s.length(); i++) {
            char c = i == s.length() ? ' ' : s.charAt(i);
            if (c >= 'a' && c <= 'z' || c >= '0' && c <= '9') w.append(c);
            else if (w.length() > 0) {
                out.add(w.toString());
                w.setLength(0);
            }
        }
        return out;
    }

    private static final class Acc {
        Item item;
        int position = Integer.MAX_VALUE;
        long dur = -1;
        double score;
        final Set<String> seeds = new HashSet<String>();
        final Set<String> lists = new HashSet<String>();
    }
}

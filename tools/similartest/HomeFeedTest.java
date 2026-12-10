package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Repeated Home visits: YouTube's own shelves move forward, and one watch cannot fill the screen.
 * Prints the before/after shares. No network.
 */
public final class HomeFeedTest {
    private static int failed;

    static void check(boolean ok, String what) {
        if (!ok) {
            failed++;
            System.out.println("FAIL " + what);
        }
    }

    static Item video(String id) {
        return new Item(Item.VIDEO, id, id, "", "", "20:00", "");
    }

    static List<Item> row(String prefix, int from, int count) {
        List<Item> out = new ArrayList<Item>();
        for (int i = 0; i < count; i++) out.add(video(prefix + (from + i)));
        return out;
    }

    static List<String> ids(List<Item> items, int n) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < items.size() && out.size() < n; i++) out.add(items.get(i).id);
        return out;
    }

    /** The old Home: a 12-wide subject row in front, and YouTube's shelf left where it was. */
    static void before() {
        List<String> fallout = new ArrayList<String>();
        for (int i = 0; i < 20; i++) fallout.add("f" + i);
        List<String> youtube = new ArrayList<String>();
        for (int i = 0; i < 6; i++) youtube.add("y" + i);
        List<String> visit1 = new ArrayList<String>(fallout.subList(0, 12));
        visit1.addAll(youtube);
        Set<String> marked = new HashSet<String>(fallout.subList(0, 8));
        List<String> visit2 = new ArrayList<String>();
        for (String id : fallout) if (!marked.contains(id) && visit2.size() < 12) visit2.add(id);
        visit2.addAll(youtube);
        double fresh = HomeFeed.newShare(visit1, visit2);
        int ytNew = 0;
        for (String id : youtube) if (!visit1.contains(id)) ytNew++;
        System.out.println(String.format(java.util.Locale.ROOT,
                "before: next-visit new %.0f%%, youtube shelf new %d/%d, top row one subject 100%%",
                fresh * 100, ytNew, youtube.size()));
        check(ytNew == 0, "the old youtube shelf does not move");
        check(visit2.subList(0, 12).size() == 12, "the old top row is still one subject");
    }

    static int index(List<Item> items, String id) {
        for (int i = 0; i < items.size(); i++) if (id.equals(items.get(i).id)) return i;
        return -1;
    }

    /** Six shelves, four visits, the same saved counts (a restart). One repeat starts on a later shelf. */
    static void wholeFront() {
        final int window = 6;
        final String bib = "bib";
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        List<String> previous = null;
        boolean bibOnFirstVisit = false;
        List<List<Item>> groups = Arrays.asList(row("fallout", 0, 20), row("cyber", 0, 10), row("nature", 0, 10));
        Set<String> stripSkip = new HashSet<String>();
        for (int visit = 1; visit <= 4; visit++) {
            List<List<Item>> shelves = new ArrayList<List<Item>>();
            int paged = 0, laterPaged = 0;
            for (int s = 0; s < 6; s++) {
                List<Item> items = incoming(s, visit, bib);
                if (HomeFeed.needsPage(items, counts, null, window)) {
                    items.addAll(row("s" + s + "v" + visit + "p", 0, 8));
                    paged++;
                    if (s >= 3) laterPaged++;
                }
                HomeFeed.arrange(items, counts, null);
                shelves.add(items);
            }
            List<String> front = new ArrayList<String>();
            int laterNew = 0, laterN = 0;
            for (int s = 0; s < shelves.size(); s++) {
                List<String> ids = HomeFeed.frontIds(shelves.get(s), window);
                front.addAll(ids);
                if (previous != null && s >= 3) {
                    for (String id : ids) {
                        laterN++;
                        if (!previous.contains(id)) laterNew++;
                    }
                }
            }
            int bibAt = index(shelves.get(0), bib);
            if (visit == 1) bibOnFirstVisit = front.contains(bib);
            if (previous != null) {
                double fresh = HomeFeed.newShare(previous, front);
                System.out.println(String.format(java.util.Locale.ROOT,
                        "front: visit %d new %.0f%% (%d/%d), later shelves new %d/%d, paged %d (later %d), sticky index %d%s",
                        visit, fresh * 100, (int) Math.round(fresh * front.size()), front.size(),
                        laterNew, laterN, paged, laterPaged, bibAt, visit == 4 ? " restart" : ""));
                check(fresh >= 0.75, "the whole front is mostly new on visit " + visit + ": " + fresh);
                check(laterN > 0 && laterNew * 4 >= laterN * 3, "shelves past the old window stay fresh");
                check(bibAt >= window, "a repeat leaves the visible front, index " + bibAt);
                check(laterPaged == 3, "Thrillers, Uploaded and Action are paged");
            } else {
                System.out.println("front: visit 1 tiles " + front.size() + ", sticky on screen " + bibOnFirstVisit);
            }
            List<Item> strip = HomeFeed.strip(groups, stripSkip, 6, 2);
            int fallout = 0;
            for (Item it : strip) if (it.id.startsWith("fallout")) fallout++;
            check(fallout <= 2, "one watch still adds at most two related tiles");
            for (Item it : strip) stripSkip.add(it.id);
            HomeFeed.note(counts, front);
            previous = front;
        }
        check(bibOnFirstVisit, "the repeat is on screen the first time, on a later shelf");

        Map<String, Integer> once = new LinkedHashMap<String, Integer>();
        once.put(bib, 1);
        List<Item> shifted = new ArrayList<Item>();
        shifted.add(video(bib));
        shifted.add(video("n0"));
        shifted.add(video("n1"));
        shifted.add(video("n2"));
        check(HomeFeed.needsPage(shifted, once, null, window), "three new tiles cannot fill the front");
        HomeFeed.arrange(shifted, once, null);
        int slot = index(shifted, bib);
        System.out.println("without a next page the repeat only slides to index " + slot);
        check(slot == 3, "without paging a repeat stays on screen at index " + slot);
    }

    /** YouTube's answer for one shelf. After the first visit, Recommended puts the same repeat first. */
    static List<Item> incoming(int shelf, int visit, String bib) {
        if (shelf == 0 && visit > 1) {
            List<Item> items = new ArrayList<Item>();
            items.add(video(bib));
            items.add(video("r" + visit + "a"));
            items.add(video("r" + visit + "b"));
            items.add(video("r" + visit + "c"));
            items.addAll(row("rec", 0, 8));
            return items;
        }
        if (shelf == 0) return row("rec", 0, 8);
        List<Item> items = row("s" + shelf + "-", 0, 8);
        if (shelf == 3 && visit == 1) items.set(0, video(bib));
        return items;
    }

    /**
     * YouTube sends the same short shelves again, with no new continuation, and moves a repeat to the top.
     * Reordering inside that list leaves it on screen. Filling the screen from other shelves' tails does not.
     */
    static void resend() {
        final int window = 4;
        Pass oldWay = play(false, window);
        System.out.println(String.format(java.util.Locale.ROOT,
                "resend before: visit2 %.0f%%, visit3 %.0f%%, visit4 %.0f%%, sticky on front %d visits, last index %d",
                oldWay.fresh[0] * 100, oldWay.fresh[1] * 100, oldWay.fresh[2] * 100, oldWay.painVisits, oldWay.painLast));
        check(oldWay.painVisits > 2 || oldWay.fresh[2] < 0.8, "the old reorder still fails the way the TV did");
        Pass neu = play(true, window);
        System.out.println(String.format(java.util.Locale.ROOT,
                "resend after: visit2 %.0f%%, visit3 %.0f%%, visit4 %.0f%%, sticky on front %d visits, max times any tile %d",
                neu.fresh[0] * 100, neu.fresh[1] * 100, neu.fresh[2] * 100, neu.painVisits, neu.maxTimes));
        check(neu.fresh[0] >= 0.8 && neu.fresh[1] >= 0.8 && neu.fresh[2] >= 0.8, "each visit stays mostly new, including after a restart");
        check(neu.painVisits <= 2, "the sticky video leaves the front after two showings");
        check(neu.maxTimes <= 2, "no tile stays on the visible front more than twice");
        List<List<Item>> one = new ArrayList<List<Item>>();
        one.add(row("long", 0, 20));
        HomeFeed.refill(one, null, new LinkedHashMap<String, Integer>(), null, 6);
        check(one.get(0).size() == 20, "a long shelf keeps the videos past the front: " + one.get(0).size());
        check("long0".equals(one.get(0).get(0).id) && "long19".equals(one.get(0).get(19).id),
                "the tail stays in YouTube's order");
        List<List<Item>> borrow = new ArrayList<List<Item>>();
        borrow.add(row("donor", 0, 20));
        List<Item> spent = new ArrayList<Item>();
        for (int i = 0; i < 6; i++) spent.add(video("old" + i));
        Map<String, Integer> twice = new LinkedHashMap<String, Integer>();
        for (Item it : spent) twice.put(it.id, HomeFeed.HIDE_AFTER);
        borrow.add(spent);
        HomeFeed.refill(borrow, null, twice, null, 6);
        check(borrow.get(1).size() >= 6, "a spent shelf borrows fresh videos instead of disappearing: " + borrow.get(1).size());
        check(borrow.get(1).get(0).id.startsWith("donor"), "the borrowed front is a fresh video");
        check(borrow.get(0).size() == 14, "the donor keeps the videos that were not borrowed: " + borrow.get(0).size());
    }

    /** Later rows, short stubs, and one watch's strip, which the first log window did not cover. */
    static void laterRows() {
        List<List<Item>> many = new ArrayList<List<Item>>();
        List<String> kinds = new ArrayList<String>();
        for (int s = 0; s < 8; s++) {
            many.add(row("g" + s + "-", 0, 6));
            kinds.add("yt");
        }
        StringBuilder all = new StringBuilder();
        for (String line : HomeFeed.frontLog(9, kinds, many, new LinkedHashMap<String, Integer>(), 6)) all.append(line);
        check(all.indexOf("s7yt#0") >= 0, "the log includes the eighth shelf, past the old 24-item cap");

        List<List<Item>> stub = new ArrayList<List<Item>>();
        stub.add(row("lead", 0, 6));
        stub.add(row("stub", 0, 2));
        HomeFeed.refill(stub, null, new LinkedHashMap<String, Integer>(), null, 6);
        check(stub.get(1).isEmpty(), "a lower row of two videos is hidden");
        check(stub.get(0).size() >= 6, "the lead row stays: " + stub.get(0).size());
        List<Item> channels = new ArrayList<Item>();
        for (int i = 0; i < 4; i++) channels.add(new Item(Item.CHANNEL, "UC" + i, "c" + i, "Channel", "", "", ""));
        List<List<Item>> ch = new ArrayList<List<Item>>();
        ch.add(channels);
        HomeFeed.refill(ch, null, new LinkedHashMap<String, Integer>(), null, 6);
        check(ch.get(0).size() == 4, "a channel row stays: " + ch.get(0).size());
        List<Item> browse = new ArrayList<Item>();
        browse.add(video("one"));
        browse.add(video("two"));
        browse.add(new Item(Item.PAGE, "MVmovies", "Movies", "", "", "", ""));
        browse.add(new Item(Item.PAGE, "VLlist", "Playlist", "", "", "", ""));
        List<List<Item>> mix = new ArrayList<List<Item>>();
        mix.add(browse);
        HomeFeed.refill(mix, null, new LinkedHashMap<String, Integer>(), null, 6);
        check(mix.get(0).size() == 4, "browse tiles keep the row: " + mix.get(0).size());
        List<Item> spentRow = row("old", 0, 6);
        Map<String, Integer> twice = new LinkedHashMap<String, Integer>();
        for (Item it : spentRow) twice.put(it.id, HomeFeed.HIDE_AFTER);
        check(HomeFeed.needsPage(spentRow, twice, null, 6), "a row of repeats still asks for its next page");

        List<Item> strip = HomeFeed.strip(Arrays.asList(row("re", 0, 5)), null, 6, 2);
        check(strip.size() == 2, "one watch puts two tiles on New for you, not " + strip.size());

        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        boolean third = false;
        for (int visit = 1; visit <= 3; visit++) {
            List<Item> topic = row("t", 0, 6);
            topic.set(0, video("dawn"));
            List<List<Item>> page = new ArrayList<List<Item>>();
            page.add(row("fresh" + visit + "-", 0, 12));
            page.add(topic);
            HomeFeed.refill(page, null, counts, null, 6);
            List<String> front = new ArrayList<String>();
            for (List<Item> shelf : page) front.addAll(HomeFeed.frontIds(shelf, 6));
            if (visit == 3) third = front.contains("dawn");
            HomeFeed.note(counts, front);
        }
        check(!third, "a topic-row lead is off the front on its third showing when another row has new videos");

        Map<String, Integer> starved = new LinkedHashMap<String, Integer>();
        List<Item> recommended = row("rec", 0, 6);
        for (Item it : recommended) starved.put(it.id, HomeFeed.HIDE_AFTER);
        List<Item> music = row("music", 0, 6);
        for (Item it : music) starved.put(it.id, 1);
        List<List<Item>> thin = new ArrayList<List<Item>>();
        thin.add(new ArrayList<Item>(recommended));
        thin.add(new ArrayList<Item>(music));
        HomeFeed.refill(thin, null, starved, null, 6);
        List<List<Item>> spentTail = new ArrayList<List<Item>>();
        spentTail.add(row("lead", 0, 6));
        List<Item> buried = row("old", 0, 20);
        Map<String, Integer> buriedCounts = new LinkedHashMap<String, Integer>();
        for (Item it : buried) buriedCounts.put(it.id, HomeFeed.HIDE_AFTER);
        spentTail.add(new ArrayList<Item>(buried));
        HomeFeed.refill(spentTail, null, buriedCounts, null, 6);
        check(spentTail.get(1).size() == 20, "a spent lower row keeps the videos past the fallback front: "
                + spentTail.get(1).size());
        check("old19".equals(spentTail.get(1).get(spentTail.get(1).size() - 1).id),
                "scrolling the spent row still reaches its last video");
        check(HomeFeed.frontIds(thin.get(0), 6).size() >= 6, "a spent Recommended row stays full: "
                + HomeFeed.frontIds(thin.get(0), 6).size());
        check(!HomeFeed.frontIds(thin.get(0), 6).contains("music0"),
                "a lower row shown last visit does not slide up onto Recommended");

        List<List<Item>> onlyLower = new ArrayList<List<Item>>();
        onlyLower.add(new ArrayList<Item>());
        onlyLower.add(row("lower", 0, 6));
        HomeFeed.refill(onlyLower, null, new LinkedHashMap<String, Integer>(), null, 6);
        check(HomeFeed.frontIds(onlyLower.get(0), 6).size() >= HomeFeed.frontIds(onlyLower.get(1), 6).size(),
                "the first screen is not shorter than a lower row");
        check(!HomeFeed.frontIds(onlyLower.get(0), 6).isEmpty(), "the first screen is not empty");
    }

    /** YouTube puts six videos of one subject at the front of Recommended. */
    static void variety() {
        String[] places = {"Whiterun Tavern", "Rainy Night", "Anga's Mill", "High Hrothgar", "Windhelm", "Cozy Fireplace"};
        List<Item> lead = new ArrayList<Item>();
        for (int i = 0; i < places.length; i++) {
            Item v = new Item(Item.VIDEO, "sky" + i, "Skyrim Ambience | " + places[i], "Chan" + i, "", "3:00:00", "");
            v.channel = new Item(Item.CHANNEL, "UC" + i, "Chan" + i, "Channel", "", "", "");
            lead.add(v);
        }
        List<Item> other = new ArrayList<Item>();
        String[] rest = {"Harbor Lights", "City Walk", "Train Ride", "Market Day", "Ocean Dock", "Pasta Night", "Bridge Tour", "Hill Road"};
        for (int i = 0; i < rest.length; i++) {
            Item v = new Item(Item.VIDEO, "o" + i, rest[i], "Other" + i, "", "20:00", "");
            v.channel = new Item(Item.CHANNEL, "UO" + i, "Other" + i, "Channel", "", "", "");
            other.add(v);
        }
        List<List<Item>> shelves = new ArrayList<List<Item>>();
        shelves.add(lead);
        shelves.add(other);
        List<HomeFeed.Topic> topics = HomeFeed.vary(shelves, 6);
        int sky4 = 0, sky6 = 0;
        for (int i = 0; i < lead.size() && i < 6; i++) {
            if (lead.get(i).title.toLowerCase(java.util.Locale.ROOT).contains("skyrim")) {
                sky6++;
                if (i < 4) sky4++;
            }
        }
        check(sky4 <= 1, "the first four Recommended tiles include one Skyrim video, not " + sky4);
        check(sky6 <= 2, "the first six Recommended tiles include at most two Skyrim videos, not " + sky6);
        check(lead.size() >= 6, "Recommended is backfilled to a full front: " + lead.size());
        check(topics.size() == 1, "the overflow is one topic row, not " + topics.size());
        if (!topics.isEmpty()) {
            check(topics.get(0).items.size() >= 3, "the overflow keeps the other Skyrim videos");
            check(topics.get(0).title.equals("Skyrim ambience"), "the heading is the subject, not a video title: " + topics.get(0).title);
            for (Item it : topics.get(0).items) check(!topics.get(0).title.equals(it.title), "the heading is not a copied title");
        }
        List<Item> same = new ArrayList<Item>();
        String[] clips = {"Harbor Lights", "Pasta Night", "Train Ride", "Market Day", "Ocean Dock", "Bridge Tour"};
        for (int i = 0; i < clips.length; i++) {
            Item v = new Item(Item.VIDEO, "c" + i, clips[i], "Sleep Radio", "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCsleep", "Sleep Radio", "Channel", "", "", "");
            same.add(v);
        }
        List<Item> more = new ArrayList<Item>();
        for (int i = 0; i < rest.length; i++) {
            Item v = new Item(Item.VIDEO, "m" + i, rest[i], "Other" + i, "", "20:00", "");
            v.channel = new Item(Item.CHANNEL, "UM" + i, "Other" + i, "Channel", "", "", "");
            more.add(v);
        }
        List<List<Item>> byChan = new ArrayList<List<Item>>();
        byChan.add(same);
        byChan.add(more);
        List<HomeFeed.Topic> chanTopics = HomeFeed.vary(byChan, 6);
        int chan4 = 0, chan6 = 0;
        for (int i = 0; i < same.size() && i < 6; i++) {
            if (same.get(i).channel != null && "Sleep Radio".equals(same.get(i).channel.title)) {
                chan6++;
                if (i < 4) chan4++;
            }
        }
        check(chan4 <= 1, "the first four tiles include one video from that channel, not " + chan4);
        check(chan6 <= 2, "the first six tiles include at most two from that channel, not " + chan6);
        boolean named = false;
        for (HomeFeed.Topic t : chanTopics) if ("Sleep Radio".equals(t.title)) named = true;
        check(named, "the channel overflow uses the channel name");

        // Buried videos on Recommended must not jump ahead of fresh videos on the next shelf.
        List<Item> buriedLead = new ArrayList<Item>();
        Map<String, Integer> seen = new LinkedHashMap<String, Integer>();
        for (int i = 0; i < 6; i++) {
            Item v = new Item(Item.VIDEO, "f" + i, "Fresh clip " + i, "One Channel", "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCone", "One Channel", "Channel", "", "", "");
            buriedLead.add(v);
        }
        for (int i = 0; i < 6; i++) {
            Item v = new Item(Item.VIDEO, "old" + i, "Older clip " + i, "Old" + i, "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCold" + i, "Old" + i, "Channel", "", "", "");
            buriedLead.add(v);
            seen.put(v.id, HomeFeed.HIDE_AFTER);
        }
        List<Item> freshNext = new ArrayList<Item>();
        for (int i = 0; i < 6; i++) {
            Item v = new Item(Item.VIDEO, "n" + i, "Next clip " + i, "Next" + i, "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCn" + i, "Next" + i, "Channel", "", "", "");
            freshNext.add(v);
        }
        List<List<Item>> freshShelves = new ArrayList<List<Item>>();
        freshShelves.add(buriedLead);
        freshShelves.add(freshNext);
        HomeFeed.vary(freshShelves, seen, null, null, 6);
        int oldOnFront = 0;
        for (int i = 0; i < buriedLead.size() && i < 6; i++) if (buriedLead.get(i).id.startsWith("old")) oldOnFront++;
        check(oldOnFront == 0, "already-shown videos stay off the front while a later shelf has new ones: " + oldOnFront);

        // A lower shelf that still has another page is not borrowed away.
        List<Item> again = new ArrayList<Item>();
        for (int i = 0; i < 6; i++) {
            Item v = new Item(Item.VIDEO, "a" + i, "Skyrim Ambience | Place " + i, "Chan" + i, "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCa" + i, "Chan" + i, "Channel", "", "", "");
            again.add(v);
        }
        List<Item> paged = new ArrayList<Item>();
        for (int i = 0; i < 6; i++) {
            Item v = new Item(Item.VIDEO, "p" + i, "Paged clip " + i, "Page" + i, "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCp" + i, "Page" + i, "Channel", "", "", "");
            paged.add(v);
        }
        List<List<Item>> pagedShelves = new ArrayList<List<Item>>();
        pagedShelves.add(again);
        pagedShelves.add(paged);
        HomeFeed.vary(pagedShelves, null, null, new boolean[]{false, true}, 6);
        check(paged.size() >= HomeFeed.MIN_ROW, "a shelf with another page keeps a row: " + paged.size());
    }

    /** Ties, equal ages, and NaN scores still sort as a total order. */
    static void sortContract() {
        List<Item> tied = new ArrayList<Item>();
        tied.add(video("b"));
        tied.add(null);
        tied.add(video("a"));
        tied.add(video("a"));
        tied.add(video("c"));
        Map<String, Integer> same = new LinkedHashMap<String, Integer>();
        same.put("b", 4);
        same.put("a", 4);
        same.put("c", 4);
        HomeFeed.sortLeastRecent(tied, same);
        check(tied.get(0) != null && "b".equals(tied.get(0).id), "equal counts keep the one noted longest ago first");
        check(tied.get(tied.size() - 1) == null, "a missing tile sorts last");
        int nan = HomeFeed.compareScore(Double.NaN, Double.NaN, "b", "a");
        int back = HomeFeed.compareScore(Double.NaN, Double.NaN, "a", "b");
        check(nan > 0 && back < 0 && nan == -back, "NaN scores still tie-break by id");
        check(HomeFeed.compareScore(Double.NaN, 1, "a", "b") > 0, "NaN sorts after a real score");
        check(HomeFeed.compareScore(1, Double.NaN, "b", "a") < 0, "a real score sorts before NaN");
        Integer[] idx = {0, 1, 2, 3};
        final double[] sc = {Double.NaN, 1, Double.NaN, 2};
        final String[] ids = {"b", "a", "a", "c"};
        java.util.Arrays.sort(idx, new java.util.Comparator<Integer>() {
            @Override
            public int compare(Integer i, Integer j) {
                return HomeFeed.compareScore(sc[i], sc[j], ids[i], ids[j]);
            }
        });
        check(idx.length == 4, "a sort with ties and NaN finishes");
    }

    /** A video already shown many times stays off the front while any unseen video remains. */
    static void stickyCounts() {
        Item bib = new Item(Item.VIDEO, "Yu2YZlNlovA", "Biblically Accurate Fallout", "Yu", "", "10:00", "");
        bib.channel = new Item(Item.CHANNEL, "UCyu", "Yu", "Channel", "", "", "");
        Item pain = new Item(Item.VIDEO, "x-_ZKcoivZE", "Pain of Command", "Em", "", "10:00", "");
        pain.channel = new Item(Item.CHANNEL, "UCem", "Em", "Channel", "", "", "");
        List<Item> lead = new ArrayList<Item>();
        lead.add(bib);
        lead.add(pain);
        for (int i = 0; i < 4; i++) {
            Item v = new Item(Item.VIDEO, "n" + i, "New clip " + i, "N" + i, "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCn" + i, "N" + i, "Channel", "", "", "");
            lead.add(v);
        }
        List<Item> more = new ArrayList<Item>();
        for (int i = 0; i < 6; i++) {
            Item v = new Item(Item.VIDEO, "m" + i, "More clip " + i, "M" + i, "", "10:00", "");
            v.channel = new Item(Item.CHANNEL, "UCm" + i, "M" + i, "Channel", "", "", "");
            more.add(v);
        }
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        counts.put(bib.id, 14);
        counts.put(pain.id, 19);
        List<List<Item>> shelves = new ArrayList<List<Item>>();
        shelves.add(lead);
        shelves.add(more);
        HomeFeed.refill(shelves, null, counts, null, 6);
        HomeFeed.vary(shelves, counts, null, null, 6);
        List<String> front = HomeFeed.frontIds(shelves.get(0), 6);
        check(!front.contains(bib.id), "a video shown 14 times stays off the front");
        check(!front.contains(pain.id), "a video shown 19 times stays off the front");
    }

    /**
     * YouTube puts the same video first on every visit. With other never-shown videos available, it is on the
     * visible front at most twice.
     */
    static void resendSameFirst() {
        String sticky = "5VGsMlLTJM4";
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        int shown = 0;
        for (int visit = 1; visit <= 8; visit++) {
            // Recommended is already a full row of new videos. A lower row opens with the same repeat
            // and only two others, while a third row still has new videos past the fold.
            List<Item> lead = row("r" + visit + "-", 0, 6);
            List<Item> lower = new ArrayList<Item>();
            lower.add(video(sticky));
            lower.addAll(row("a" + visit + "-", 0, 2));
            List<Item> tail = row("b" + visit + "-", 0, 12);
            List<List<Item>> shelves = new ArrayList<List<Item>>();
            shelves.add(lead);
            shelves.add(lower);
            shelves.add(tail);
            HomeFeed.refill(shelves, null, counts, null, 6);
            HomeFeed.vary(shelves, counts, null, null, 6);
            List<HomeFeed.Sticky> moved = HomeFeed.guard(shelves, counts, null, 6);
            List<String> front = HomeFeed.frontIds(shelves.get(0), 6);
            boolean onFront = front.contains(sticky);
            for (List<Item> shelf : shelves) if (HomeFeed.frontIds(shelf, 6).contains(sticky)) onFront = true;
            if (onFront) shown++;
            if (visit >= 3) check(!onFront, "visit " + visit + " still shows the repeat");
            List<String> noted = new ArrayList<String>();
            for (List<Item> shelf : shelves) noted.addAll(HomeFeed.frontIds(shelf, 6));
            HomeFeed.note(counts, noted);
        }
        check(shown <= 2, "the same first video is on a visible front at most twice across 8 visits, not " + shown);
        List<Item> planted = new ArrayList<Item>();
        planted.add(video(sticky));
        planted.addAll(row("f", 0, 8));
        Map<String, Integer> plantedCounts = new LinkedHashMap<String, Integer>();
        plantedCounts.put(sticky, 5);
        List<List<Item>> one = new ArrayList<List<Item>>();
        one.add(planted);
        List<HomeFeed.Sticky> stepped = HomeFeed.guard(one, plantedCounts, null, 6);
        check(!HomeFeed.frontIds(one.get(0), 6).contains(sticky), "a planted repeat leaves the visible window");
        check(stepped.size() == 1 && "lead-fill".equals(stepped.get(0).path) && stepped.get(0).count == 5,
                "the check records the path that left the repeat on screen");
    }

    static final class Pass {
        final double[] fresh = new double[3];
        int painVisits, painLast = -1, maxTimes;
    }

    static Pass play(boolean refill, int window) {
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        Map<String, Integer> onFront = new HashMap<String, Integer>();
        List<String> previous = null;
        Pass pass = new Pass();
        List<Item> related = row("rel", 0, 24);
        int relAt = 0;
        for (int visit = 1; visit <= 4; visit++) {
            List<List<Item>> shelves = new ArrayList<List<Item>>();
            for (int s = 0; s < 5; s++) {
                List<Item> incoming = s < 3 ? row("s" + s + "-", 0, 6) : row("s" + s + "-", 0, 20);
                if (s == 0 && visit > 1) incoming = painFirst(incoming);
                shelves.add(incoming);
            }
            List<Item> extra = new ArrayList<Item>();
            for (int k = 0; k < 4 && relAt < related.size(); k++) extra.add(related.get(relAt++));
            if (refill) HomeFeed.refill(shelves, extra, counts, null, window);
            else for (List<Item> shelf : shelves) HomeFeed.arrange(shelf, counts, null);
            List<String> front = new ArrayList<String>();
            for (List<Item> shelf : shelves) front.addAll(HomeFeed.frontIds(shelf, window));
            boolean pain = false;
            for (String id : front) {
                if ("s0-0".equals(id)) pain = true;
                onFront.put(id, onFront.containsKey(id) ? onFront.get(id) + 1 : 1);
            }
            if (pain) pass.painVisits++;
            if (previous != null) pass.fresh[visit - 2] = HomeFeed.newShare(previous, front);
            pass.painLast = index(shelves.get(0), "s0-0");
            HomeFeed.note(counts, front);
            previous = front;
        }
        int max = 0;
        for (Integer n : onFront.values()) if (n > max) max = n;
        pass.maxTimes = max;
        return pass;
    }

    static List<Item> painFirst(List<Item> incoming) {
        Item pain = null;
        List<Item> rest = new ArrayList<Item>();
        for (Item it : incoming) {
            if ("s0-0".equals(it.id)) pain = it;
            else rest.add(it);
        }
        List<Item> out = new ArrayList<Item>();
        if (pain != null) out.add(pain);
        out.addAll(rest);
        return out;
    }

    public static void main(String[] args) {
        before();
        wholeFront();
        resend();
        laterRows();
        variety();
        sortContract();
        stickyCounts();
        resendSameFirst();
        check(HomeFeed.newShare(null, Arrays.asList("a")) == 1, "a first visit is all new");
        check(HomeFeed.maxShare(Arrays.asList("a", "a", "b")) > 0.6, "max share sees the repeated label");
        if (failed > 0) {
            System.out.println(failed + " FAILED");
            System.exit(1);
        }
        System.out.println("home feed ok");
    }
}

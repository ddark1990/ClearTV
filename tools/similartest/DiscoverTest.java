package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Focused discovery: same subject, new videos, no duplicate uploads, no short filler. No network. */
public final class DiscoverTest {
    private static int failed;

    static void check(boolean ok, String what) {
        if (!ok) {
            failed++;
            System.out.println("FAIL " + what);
        }
    }

    static Item video(String id, String title, String channel, String badge) {
        Item x = new Item(Item.VIDEO, id, title, channel + " · 100K views · 1 year ago", "", badge, "");
        x.channel = new Item(Item.CHANNEL, "UC" + channel.replace(' ', '_'), channel, "Channel", "", "", "");
        return x;
    }

    static Discover.Offer offer(Item item, String list, String seed, int pos) {
        Discover.Offer o = new Discover.Offer();
        o.item = item;
        o.listKey = list;
        o.seedWork = seed;
        o.position = pos;
        return o;
    }

    public static void main(String[] a) {
        check(Discover.searchHit("resident evil", "Resident Evil 4 Remake"), "a search hit that says the phrase stays");
        check(Discover.searchHit("resident evil", "The Resident Evil of it all"), "the phrase can sit inside a longer title");
        check(Discover.searchHit("wartime farm", "Wartime Farm Part 2"), "a later episode of the searched series stays");
        check(Discover.searchHit("resident evil", "Resident Evil Clones Vol 3"), "franchise words from the search are enough");
        check(!Discover.searchHit("resident evil", "CNBC Markets Today"), "a channel with neither word is not a search hit");
        check(!Discover.searchHit("wartime farm", "Farm Simulator 2026"), "a short word on its own is not the series");
        List<String> queries = Discover.titleQueries("The Wild World of Resident Evil Clones: Vol 9", 2);
        check(queries.size() == 2 && queries.get(0).equals("resident evil"),
                "a thin related list searches the longest name in the title: " + queries);
        check(Discover.titleQueries("Wartime Farm", 2).equals(java.util.Collections.singletonList("wartime farm")),
                "a two-word title is the search");
        check(Discover.workKey("Harbor Lights (Official Video)").equals(Discover.workKey("Harbor Lights")),
                "decorations do not make a second song: " + Discover.workKey("Harbor Lights (Official Video)"));
        check(Discover.workKey("Harbor Lights").equals("harbor lights"), "work key");
        check(!Discover.workKey("Fallout 4 lore").equals(Discover.workKey("Fallout New Vegas")),
                "two videos in one interest stay different works");

        Set<String> fallout = Discover.focusOf(Arrays.asList("Fallout 4 lore explained"));
        check(Discover.onFocus(fallout, "Fallout 4 hidden quests"), "a repeated phrase stays");
        check(!Discover.onFocus(fallout, "Fallout New Vegas story"), "the word fallout alone is not the phrase");
        check(!Discover.onFocus(fallout, "Planet Earth forests"), "another interest is not pulled in");
        check(!Discover.onFocus(fallout, "Resident Evil village"), "a different series is not the same focus");

        long hour = 51 * 60;
        Item doc = video("doc11111111", "Fallout 4 lore documentary", "Long Docs", "48:10");
        Item clip = video("clip1111111", "Fallout 4 plants", "Clip Channel", "0:15");
        Item copy = video("copy1111111", "Fallout 4 lore documentary (Official Video)", "Reupload", "47:02");
        Item other = video("nature11111", "Planet Earth forests", "Nature Desk", "52:00");
        Item watched = video("seen1111111", "Fallout 4 power armor", "Lore Desk", "40:00");
        List<Discover.Offer> offers = new ArrayList<Discover.Offer>();
        offers.add(offer(clip, "L1", "fallout", 0));
        offers.add(offer(doc, "L1", "fallout", 5));
        offers.add(offer(copy, "L1", "fallout", 1));
        offers.add(offer(copy, "L1", "fallout", 2));
        offers.add(offer(other, "L1", "fallout", 3));
        offers.add(offer(watched, "L1", "fallout", 4));
        Set<String> watchedIds = new HashSet<String>(Arrays.asList("seen1111111"));
        Discover.Result first = Discover.choose(offers, fallout, hour, null, null, watchedIds, null, 12, 2);
        check(first.videos.size() == 1 && first.videos.get(0).id.equals("doc11111111"),
                "the long on-topic video leads, not the clip or the reupload: " + ids(first.videos));
        check(first.dupes >= 1, "the second upload is one work");
        check(first.shorts >= 1, "the clip is not used to fill");
        check(first.offFocus >= 1, "the other subject is left out");
        check(first.blocked >= 1, "the watched video is left out");

        Set<String> shown = new HashSet<String>(Arrays.asList("doc11111111"));
        Set<String> works = new HashSet<String>(Arrays.asList(Discover.workKey(doc.title)));
        Item deeper = video("deep1111111", "Fallout 4 hidden quests", "Lore Desk", "36:20");
        List<Discover.Offer> again = new ArrayList<Discover.Offer>(offers);
        again.add(offer(deeper, "L2", "fallout vegas", 8));
        Discover.Result second = Discover.choose(again, fallout, hour, null, shown, watchedIds, works, 12, 2);
        check(!ids(second.videos).contains("doc11111111") && !ids(second.videos).contains("copy1111111"),
                "the next visit does not repeat the video or its other upload");
        check(second.videos.size() == 1 && second.videos.get(0).id.equals("deep1111111"),
                "a different video in the same interest is the new supply: " + ids(second.videos));

        List<Discover.Offer> onlyClip = new ArrayList<Discover.Offer>();
        onlyClip.add(offer(clip, "L1", "fallout", 0));
        Discover.Result thin = Discover.choose(onlyClip, fallout, hour, null, null, null, null, 12, 2);
        check(thin.videos.isEmpty() && thin.shortSupply, "a clip is not padded in when nothing stronger is left");

        List<Item> column = Arrays.asList(
                video("a1111111111", "Fallout 4 intro", "A", "20:00"),
                video("b1111111111", "Fallout 4 radio", "B", "30:00"),
                video("c1111111111", "Cooking pasta", "C", "30:00"),
                video("d1111111111", "Fallout 4 settlement", "D", "25:00"));
        List<Item> hop0 = Discover.expandFrom(column, fallout, new HashSet<String>(Arrays.asList("a1111111111")), 0, 2);
        List<Item> hop1 = Discover.expandFrom(column, fallout, new HashSet<String>(Arrays.asList("a1111111111")), 1, 2);
        check(hop0.size() == 2 && !hop0.get(0).id.equals("c1111111111"), "expansion stays on the subject");
        check(!hop0.get(0).id.equals(hop1.get(0).id), "the next visit expands a later neighbor: " + hop0.get(0).id + " / " + hop1.get(0).id);

        List<String> memory = Discover.remember(null, Arrays.asList("a", "b"), 3);
        memory = Discover.remember(memory, Arrays.asList("b", "c", "d"), 3);
        check(memory.equals(Arrays.asList("b", "c", "d")), "impressions accumulate and the oldest fall off: " + memory);

        Set<String> nature = Discover.focusOf(Arrays.asList("Planet Earth night forests"));
        Item night = video("night111111", "Planet Earth night forests", "Nature Desk", "58:00");
        List<Discover.Offer> natureOffers = new ArrayList<Discover.Offer>();
        natureOffers.add(offer(doc, "N", "planet", 0));
        natureOffers.add(offer(night, "N", "planet", 4));
        Discover.Result natureRow = Discover.choose(natureOffers, nature, hour, null, null, null, null, 12, 2);
        check(natureRow.videos.size() == 1 && natureRow.videos.get(0).id.equals("night111111"),
                "a nature interest keeps its own video: " + ids(natureRow.videos));

        // The regression: three watches are not one subject. After the Fallout video is shown, that subject's
        // next video is still Fallout. The nature and building videos stay in their own rows.
        List<String> mixed = Arrays.asList(
                "Fallout 4 lore explained", "Planet Earth oceans", "I Built a clan base");
        List<Discover.Interest> subjects = Discover.interests(mixed);
        check(subjects.size() == 3, "mixed history is three subjects, not one vocabulary: " + subjects.size());
        check(Discover.interests(Arrays.asList("Fallout 4 lore explained", "Fallout New Vegas story")).size() == 2,
                "the word fallout alone does not merge two titles");
        check(Discover.interests(Arrays.asList("Fallout 4 lore explained", "Fallout 4 secret bunkers")).size() == 1,
                "a repeated phrase stays one subject");
        Item vegas = video("vegas111111", "Fallout 4 secret story", "Long Docs", "48:10");
        Item quests = video("quest111111", "Fallout 4 hidden quests", "Lore Desk", "36:20");
        Item forests = video("forest11111", "Planet Earth night forests", "Nature Desk", "58:00");
        Item built = video("built111111", "I Built a clan base as a solo", "Base Desk", "55:15");
        Item orcas = video("orcas111111", "The Only Animals That Make Orcas Run Away", "Blue Desk", "34:23");
        Item bake = video("bake1111111", "Unrelated baking tutorial", "Kitchen", "40:00");
        List<Discover.Offer> mix = new ArrayList<Discover.Offer>();
        mix.add(offer(vegas, "F", "fallout", 1));
        mix.add(offer(quests, "F", "fallout", 6));
        mix.add(offer(forests, "N", "planet", 0));
        mix.add(offer(built, "B", "built", 0));
        mix.add(offer(orcas, "N", "planet", 2));
        mix.add(offer(bake, "N", "planet", 4));
        long longForm = 51 * 60;
        Discover.Result falloutVisit = Discover.choose(mix, subjects.get(0).focus, longForm, null, null, null, null, 12, 2);
        check(falloutVisit.videos.size() >= 1 && falloutVisit.videos.get(0).id.equals("vegas111111"),
                "the Fallout row leads with Fallout: " + ids(falloutVisit.videos));
        check(!ids(falloutVisit.videos).contains("forest11111") && !ids(falloutVisit.videos).contains("built111111")
                        && !ids(falloutVisit.videos).contains("orcas111111"),
                "the Fallout row does not take nature or building videos");
        Set<String> saw = new HashSet<String>(Arrays.asList("vegas111111"));
        Set<String> sawWork = new HashSet<String>(Arrays.asList(Discover.workKey(vegas.title)));
        Discover.Result falloutNext = Discover.choose(mix, subjects.get(0).focus, longForm, null, saw, null, sawWork, 12, 2);
        check(falloutNext.videos.size() == 1 && falloutNext.videos.get(0).id.equals("quest111111"),
                "after that Fallout video is shown, the row stays on Fallout: " + ids(falloutNext.videos));
        Discover.Result earthRow = Discover.choose(mix, subjects.get(1).focus, longForm, null, null, null, null, 12, 2);
        check(earthRow.videos.size() == 1 && earthRow.videos.get(0).id.equals("forest11111"),
                "the nature row keeps its own video and drops the orca title that shares no word: " + ids(earthRow.videos));
        Discover.Result baseRow = Discover.choose(mix, subjects.get(2).focus, longForm, null, null, null, null, 12, 2);
        check(baseRow.videos.size() == 1 && baseRow.videos.get(0).id.equals("built111111"),
                "the building row is only the building video: " + ids(baseRow.videos));

        // A short common word is not a subject. These are the shapes that leaked into labeled rows.
        Set<String> gate = Discover.focusOf(Arrays.asList("Why were you guys gate keeping single AC"));
        Item bruce = video("bruce111111", "When Hollywood Legends Were Asked About Bruce Lee", "Talk Desk", "17:24");
        Item stars = video("stars111111", "They All Knew They Were Scared", "Saga Desk", "23:12");
        Item schools = video("school11111", "Fallout's Schools Were Worse", "Game Desk", "1:23:36");
        Item keeping = video("keep1111111", "Still gate keeping that single AC unit", "Build Desk", "28:10");
        List<Discover.Offer> gateOffers = new ArrayList<Discover.Offer>();
        gateOffers.add(offer(bruce, "G", "gate", 0));
        gateOffers.add(offer(stars, "G", "gate", 1));
        gateOffers.add(offer(schools, "G", "gate", 2));
        gateOffers.add(offer(keeping, "G", "gate", 5));
        Discover.Result gateRow = Discover.choose(gateOffers, gate, longForm, null, null, null, null, 12, 2);
        check(gateRow.videos.size() == 1 && gateRow.videos.get(0).id.equals("keep1111111"),
                "the gate row keeps the related video only: " + ids(gateRow.videos));
        check(Discover.interests(Arrays.asList(
                "Why were you guys gate keeping single AC", "They All Knew They Were Scared")).size() == 2,
                "were does not merge two subjects");

        Set<String> murphy = Discover.focusOf(Arrays.asList("Brittany Murphy doing Luanne's voice"));
        Item murphyDoc = video("murphy11111", "Bizarre details about Brittany Murphy", "Show Desk", "20:17");
        Item hanson = video("hanson11111", "4 Things I'm Doing Immediately", "Advice Desk", "8:43");
        List<Discover.Offer> talk = new ArrayList<Discover.Offer>();
        talk.add(offer(hanson, "M", "murphy", 0));
        talk.add(offer(murphyDoc, "M", "murphy", 3));
        Discover.Result murphyRow = Discover.choose(talk, murphy, 20 * 60, null, null, null, null, 12, 2);
        check(murphyRow.videos.size() == 1 && murphyRow.videos.get(0).id.equals("murphy11111"),
                "a name match stays and a title that only shares doing does not: " + ids(murphyRow.videos));

        Set<String> spine = Discover.focusOf(Arrays.asList("Tightest spine in the world get cracked"));
        check(!Discover.onFocus(spine, "Jim Carrey Impressions That BROKE The World"),
                "world alone is not the spine subject");
        check(!Discover.onFocus(gate, "single player campaign"), "single alone is not the subject");
        check(!Discover.onFocus(Discover.focusOf(Arrays.asList("The scariest things in Fallout")), "Things I learned today"),
                "things alone is not the subject");
        check(!Discover.onFocus(murphy, "Murphy's law of home repair"), "murphy alone is not the name");
        check(!Discover.onFocus(Discover.focusOf(Arrays.asList("The creepiest and scariest things in Fallout")),
                "Vault Tec dark experiment"), "different wording with no shared phrase stays out");

        Item anchor = video("anchor11111", "Still gate keeping that single AC unit", "UCBuild", "28:10");
        anchor.channel = new Item(Item.CHANNEL, "UCBuildDesk1", "Build Desk", "Channel", "", "", "");
        Item sibling = video("sibling1111", "A different wording from the same creator", "UCBuild", "22:00");
        sibling.channel = anchor.channel;
        Item stranger = video("stranger111", "When Hollywood Legends Were Asked About Bruce Lee", "Talk Desk", "17:24");
        List<Discover.Offer> anchored = new ArrayList<Discover.Offer>();
        anchored.add(offer(anchor, "G", "gate", 1));
        anchored.add(offer(sibling, "G", "gate", 2));
        anchored.add(offer(stranger, "G", "gate", 0));
        Discover.Result anchoredRow = Discover.choose(anchored, gate, longForm, null, null, null, null, 12, 2);
        check(ids(anchoredRow.videos).contains("anchor11111") && ids(anchoredRow.videos).contains("sibling1111"),
                "another video from a matched channel in the same list stays: " + ids(anchoredRow.videos));
        check(!ids(anchoredRow.videos).contains("stranger111"), "a different channel does not ride along");

        List<String> named = Arrays.asList(
                "Bizarre details about Brittany Murphy", "Brittany Murphy interview extra");
        check(Discover.conciseName(Arrays.asList("Brittany Murphy doing Luanne's voice"), named).equals("Brittany Murphy"),
                "a repeated name is a short label");
        check(Discover.conciseName(Arrays.asList("Why were you guys gate keeping single AC"),
                Arrays.asList("When Hollywood Legends Were Asked About Bruce Lee")).isEmpty(),
                "one shared short word does not become the label");
        check(Discover.rowLabel("New for you", "").equals("New for you"), "plain video label");
        check(Discover.rowLabel("Channels for you", "").equals("Channels for you"), "plain channel label");
        check(Discover.rowLabel("New for you", "Brittany Murphy").equals("New for you · Brittany Murphy"),
                "short name is separate from the label");
        check(!Discover.rowLabel("New for you", "Brittany Murphy").contains("doing Luanne"),
                "the row does not copy the source title");

        // A franchise name the related list repeats is evidence. One generic word is not, even when it is long.
        String falloutSeed = "The creepiest and scariest things in Fallout";
        List<String> falloutColumn = Arrays.asList(
                "Fallout mysterious disappearances",
                "Fallout New Vegas secrets",
                "Another insane Fallout 3 iceberg",
                "The diseases of Fallout",
                "Every Fallout creature explained",
                "Why every Fallout vault is evil",
                "Things I learned today",
                "Dogma");
        Discover.Subject falloutEv = Discover.evidence(Arrays.asList(falloutSeed), falloutColumn, Arrays.asList("Fallout 4"));
        int franchise = 0, phraseFranchise = 0, generic = 0;
        Set<String> phraseOnly = Discover.focusOf(Arrays.asList(falloutSeed));
        for (String t : falloutColumn) {
            boolean franchiseTitle = t.toLowerCase(java.util.Locale.ROOT).contains("fallout");
            if (franchiseTitle && Discover.onSubject(falloutEv, t)) franchise++;
            if (franchiseTitle && Discover.onFocus(phraseOnly, t)) phraseFranchise++;
            if (!franchiseTitle && Discover.onSubject(falloutEv, t)) generic++;
        }
        check(franchise == 6 && generic == 0, "list-repeated franchise kept, generic titles dropped: " + franchise + "/" + generic);
        check(phraseFranchise < franchise, "a two-word gate drops franchise titles this list supports: " + phraseFranchise);
        check(!Discover.onSubject(falloutEv, "Tremors"), "an unrelated movie is not the franchise");
        List<Discover.Offer> supply = new ArrayList<Discover.Offer>();
        int p = 0;
        for (String t : falloutColumn) if (t.toLowerCase(java.util.Locale.ROOT).contains("fallout"))
            supply.add(offer(video("fall" + p + "1111111", t, "Desk " + p, "40:00"), "F", "fallout", p++));
        supply.add(offer(video("things11111", "Things I learned today", "List Desk", "20:00"), "F", "fallout", 10));
        supply.add(offer(video("dogma111111", "Dogma", "Film Desk", "2:09:00"), "F", "fallout", 11));
        Discover.Result visitA = Discover.choose(supply, falloutEv, 100 * 60, null, null, null, null, 12, 2);
        check(visitA.videos.size() >= 4 && !ids(visitA.videos).contains("things11111") && !ids(visitA.videos).contains("dogma111111"),
                "the row has franchise supply and not the generic titles: " + ids(visitA.videos));
        List<String> front = new ArrayList<String>();
        for (int i = 0; i < visitA.videos.size() && i < 2; i++) front.add(visitA.videos.get(i).id);
        Discover.Result visitB = Discover.choose(supply, falloutEv, 100 * 60, null, new HashSet<String>(front), null, null, 12, 2);
        check(!visitB.videos.isEmpty() && !ids(visitB.videos).contains(front.get(0)),
                "a later visit still has supply and does not repeat the shown video: " + ids(visitB.videos));
        check(!ids(visitB.videos).contains("things11111"), "the later visit does not fill with a generic title");

        List<String> nameList = Arrays.asList(
                "Bizarre details about Brittany Murphy",
                "Brittany Murphy interview",
                "Brittany Murphy on set",
                "Remembering Brittany Murphy",
                "Brittany Murphy last role",
                "Murphy's law of home repair");
        Discover.Subject nameEv = Discover.evidence(Arrays.asList("Brittany Murphy doing Luanne's voice"), nameList, null);
        check(Discover.onSubject(nameEv, "Bizarre details about Brittany Murphy"), "the full name stays");
        check(!Discover.onSubject(nameEv, "Murphy's law of home repair"), "the surname alone stays out when the list repeats the full name");
        check(!Discover.onSubject(nameEv, "4 Things I'm Doing Immediately"), "doing stays out");

        List<String> spineList = Arrays.asList(
                "Tightest spine cracked again",
                "Spine injury after the lift",
                "How a spine crack happens",
                "Spine recovery after training",
                "Jim Carrey Impressions That BROKE The World");
        Discover.Subject spineEv = Discover.evidence(Arrays.asList("Tightest spine in the world get cracked"), spineList, null);
        check(Discover.onSubject(spineEv, "Spine recovery after training"), "the repeated subject word stays");
        check(!Discover.onSubject(spineEv, "Jim Carrey Impressions That BROKE The World"),
                "world is not the subject when the list repeats spine");

        if (failed > 0) {
            System.out.println(failed + " FAILED");
            System.exit(1);
        }
        System.out.println("discover ok");
    }

    private static String ids(List<Item> items) {
        StringBuilder b = new StringBuilder();
        for (Item it : items) {
            if (b.length() > 0) b.append(',');
            b.append(it.id);
        }
        return b.toString();
    }
}

package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Seen-history checks: pressure fades, watched sticks, round trip, and rows that change from visit to visit. */
public final class SeenTest {
    private static int failed;

    static void check(boolean ok, String what) {
        if (!ok) {
            failed++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] a) {
        long h = 3_600_000L, t = 1_000_000_000_000L;
        Seen s = new Seen(null);
        check(s.pressure("c:x", t) == 0, "unknown key has no pressure");
        s.shown("c:x", t);
        check(Math.abs(s.pressure("c:x", t) - 1) < 1e-9, "shown once");
        check(Math.abs(s.pressure("c:x", t + 36 * h) - 0.5) < 1e-9, "half after the half-life");
        for (int i = 0; i < 10; i++) s.shown("c:x", t);
        check(s.pressure("c:x", t) <= 4 + 1e-9, "shown count capped");
        s.watched("v:w", t);
        check(s.wasWatched("v:w") && s.pressure("v:w", t + 1000 * h) >= 1.5 - 1e-9, "watched does not fade");
        check(Seen.damp(2, 1, 1) == 1 && Seen.damp(-2, 1, 1) == -4, "damp");
        check(Seen.jitter("k", 1) == Seen.jitter("k", 1) && Seen.jitter("k", 1) != Seen.jitter("k", 2), "jitter repeatable");

        Seen back = Seen.parse(s.serialize() + "bad line\n", null);
        check(back.size() == 2 && back.wasWatched("v:w") && back.known("c:x"), "round trip: " + back.size());

        Seen.Tune small = new Seen.Tune();
        small.max = 5;
        Seen capped = new Seen(small);
        for (int i = 0; i < 100; i++) capped.shown("k" + i, t + i);
        check(capped.size() <= 5 + 64, "trimmed");
        check(Seen.parse(capped.serialize(), small).size() <= 5, "serialize keeps the newest");

        // twenty channels, best first; each visit shows the first eight. The next visit must lead with others.
        final List<String> chans = new ArrayList<>();
        for (int i = 0; i < 20; i++) chans.add("c" + i);
        Seen hist = new Seen(null);
        Seen.Keyed<String> k = new Seen.Keyed<String>() {
            @Override
            public String key(String x) {
                return "c:" + x;
            }

            @Override
            public double score(String x) {
                return 1.0 / (1 + 0.08 * chans.indexOf(x));
            }
        };
        Set<String> prev = null;
        Set<String> everShown = new HashSet<>();
        for (int visit = 0; visit < 4; visit++) {
            long now = t + visit * 2 * h;
            List<String> order = hist.order(chans, k, now, 1.5, 0.3, visit);
            Set<String> front = new HashSet<>(order.subList(0, 8));
            if (prev != null) {
                Set<String> same = new HashSet<>(front);
                same.retainAll(prev);
                check(same.size() <= 3, "visit " + visit + " repeats " + same.size() + " of 8: " + order.subList(0, 8));
            }
            for (String c : front) hist.shown("c:" + c, now);
            everShown.addAll(front);
            prev = front;
        }
        check(everShown.size() >= 16, "four visits show most channels: " + everShown.size());

        // a watch never sticks to a channel, including one saved by an older build
        Seen w = new Seen(null);
        w.watched("c:c0", t);
        check(!w.wasWatched("c:c0") && w.pressure("c:c0", t) < 1, "a channel watch does not stick");
        List<String> o = w.order(chans, k, t, 1.5, 0, 0);
        check(o.get(0).equals("c0"), "a watched channel still leads: " + o.subList(0, 3));
        Seen old = Seen.parse("c:c0\t2\t" + t + "\tw\nv:clip\t0\t" + t + "\tw\n", null);
        check(!old.wasWatched("c:c0") && old.wasWatched("v:clip"), "legacy channel watch is dropped");
        check(Math.abs(old.pressure("c:c0", t) - 2) < 1e-9, "legacy channel pressure is only from being shown");

        if (failed > 0) {
            System.out.println(failed + " seen check(s) failed");
            System.exit(1);
        }
        System.out.println("SeenTest: all checks passed");
    }
}

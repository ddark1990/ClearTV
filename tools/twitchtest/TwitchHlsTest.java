package com.goomero.cleartv.tv;

import java.util.List;

/** Standalone unit tests for TwitchHls ad detection, variant selection, and sequence renumbering. */
public final class TwitchHlsTest {
    private static int passed, failed;

    private static void check(boolean ok, String label) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label);
        }
    }

    private static String sampleMaster() {
        return "#EXTM3U\n"
                + "#EXT-X-TWITCH-INFO:NODE=\"video-edge-1\"\n"
                + "#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"chunked\",NAME=\"1080p60 (source)\",AUTOSELECT=YES,DEFAULT=YES\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8555877,RESOLUTION=1920x1080,CODECS=\"avc1.64002A,mp4a.40.2\",VIDEO=\"chunked\",FRAME-RATE=60.000\n"
                + "https://video-weaver.jfk04.hls.ttvnw.net/v1/playlist/source.m3u8\n"
                + "#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"720p60\",NAME=\"720p60\",AUTOSELECT=YES,DEFAULT=YES\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=3423000,RESOLUTION=1280x720,CODECS=\"avc1.4D4020,mp4a.40.2\",VIDEO=\"720p60\",FRAME-RATE=60.000\n"
                + "https://video-weaver.jfk04.hls.ttvnw.net/v1/playlist/720p.m3u8\n"
                + "#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"360p30\",NAME=\"360p\",AUTOSELECT=YES,DEFAULT=YES\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=630000,RESOLUTION=640x360,CODECS=\"avc1.4D401E,mp4a.40.2\",VIDEO=\"360p30\",FRAME-RATE=30.000\n"
                + "https://video-weaver.jfk04.hls.ttvnw.net/v1/playlist/360p.m3u8\n";
    }

    private static String sampleCleanMedia(long seq, String mapUrl, String segPrefix) {
        return "#EXTM3U\n"
                + "#EXT-X-VERSION:6\n"
                + "#EXT-X-TARGETDURATION:6\n"
                + "#EXT-X-MEDIA-SEQUENCE:" + seq + "\n"
                + "#EXT-X-DATERANGE:ID=\"playlist-session-1\",CLASS=\"twitch-session\",START-DATE=\"2026-12-24T23:37:11Z\"\n"
                + "#EXT-X-DATERANGE:ID=\"source-1\",CLASS=\"twitch-stream-source\",START-DATE=\"2026-12-24T23:36:41Z\"\n"
                + "#EXT-X-DATERANGE:ID=\"trigger-1\",CLASS=\"twitch-trigger\",START-DATE=\"2026-12-24T23:36:41Z\"\n"
                + "#EXT-X-MAP:URI=\"" + mapUrl + "\"\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-24T23:36:41.000Z\n"
                + "#EXTINF:2.000,live\n"
                + "https://cdn.hls.ttvnw.net/" + segPrefix + "_" + seq + ".m4s\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-24T23:36:43.000Z\n"
                + "#EXTINF:2.000,live\n"
                + "https://cdn.hls.ttvnw.net/" + segPrefix + "_" + (seq + 1) + ".m4s\n"
                + "#EXT-X-TWITCH-PREFETCH:https://cdn.hls.ttvnw.net/prefetch.m4s\n";
    }

    private static String sampleAdMedia(long seq) {
        return "#EXTM3U\n"
                + "#EXT-X-VERSION:6\n"
                + "#EXT-X-TARGETDURATION:6\n"
                + "#EXT-X-MEDIA-SEQUENCE:" + seq + "\n"
                + "#EXT-X-DATERANGE:ID=\"stitched-ad-1798155446\",CLASS=\"twitch-stitched-ad\",DURATION=30.235\n"
                + "#EXT-X-MAP:URI=\"https://cdn.hls.ttvnw.net/ad_init.mp4\"\n"
                + "#EXTINF:2.000,Amazon|2474283100495.0\n"
                + "https://cdn.hls.ttvnw.net/ad_1.m4s\n"
                + "#EXTINF:2.000,live\n"
                + "https://cdn.hls.ttvnw.net/live_2.m4s\n";
    }

    public static void main(String[] args) {
        // 1. Ad detection & no false positives on normal live playlists (including twitch-trigger)
        String clean = sampleCleanMedia(8093, "https://cdn.hls.ttvnw.net/init1080.mp4", "main");
        check(!TwitchHls.hasStitchedAd(clean), "clean playlist with twitch-trigger must not trigger ad detection");
        check(TwitchHls.matchedAdSignifiers(clean).isEmpty(), "clean playlist has 0 matched signifiers");

        String ad = sampleAdMedia(8095);
        check(TwitchHls.hasStitchedAd(ad), "stitched-ad playlist must trigger ad detection");
        List<String> sigs = TwitchHls.matchedAdSignifiers(ad);
        check(sigs.contains("stitched-ad") && sigs.contains("Amazon|"), "matched signifiers include stitched-ad and Amazon|");

        check(TwitchHls.hasStitchedAd("#EXTM3U\n#EXT-X-CUE-OUT:30\n"), "EXT-X-CUE-OUT detected");
        check(TwitchHls.hasStitchedAd("#EXTM3U\n#EXT-X-DATERANGE:CLASS=\"twitch-maf-ad\"\n"), "twitch-maf-ad detected");
        check(TwitchHls.hasStitchedAd("#EXTM3U\nhttps://x.ttvnw.net/adsquared/1.ts\n"), "/adsquared/ detected");

        // 2. Master playlist parsing & rewriting
        List<TwitchHls.Variant> vars = TwitchHls.parseMasterVariants(sampleMaster());
        check(vars.size() == 3, "parsed 3 variants");
        check(vars.get(0).width == 1920 && vars.get(0).height == 1080, "variant 0 is 1920x1080");
        check(vars.get(2).height == 360, "variant 2 is 360p");
        check(TwitchHls.pickBestVariant(vars, 720).height == 720, "pickBestVariant(720) picks 720p");
        check(TwitchHls.pickBestVariant(vars, 1080).height == 1080, "pickBestVariant(1080) picks 1080p");
        check(TwitchHls.pickBestVariant(vars, 0).height == 1080, "pickBestVariant(0) picks highest");

        String rewrittenMaster = TwitchHls.rewriteMaster(sampleMaster(), "http://127.0.0.1:45678");
        check(rewrittenMaster.contains("http://127.0.0.1:45678/media/0.m3u8"), "master rewrites variant 0");
        check(rewrittenMaster.contains("http://127.0.0.1:45678/media/2.m3u8"), "master rewrites variant 2");
        check(!rewrittenMaster.contains("video-weaver.jfk04"), "original variant URLs removed from rewritten master");

        // 3. Ad stripping fallback
        String stripped = TwitchHls.stripAdSegments(ad);
        check(stripped != null && !stripped.contains("ad_1.m4s") && stripped.contains("live_2.m4s"),
                "stripAdSegments removes ad segment and keeps live segment");

        // 4. Stateful PlaylistRewriter: monotonic media-sequence + discontinuity + EXT-X-MAP across main -> backup -> main
        TwitchHls.PlaylistRewriter rw = new TwitchHls.PlaylistRewriter();
        String p1 = rw.rewrite(sampleCleanMedia(8093, "https://cdn/main_init.mp4", "main"), "main");
        check(p1.contains("#EXT-X-MEDIA-SEQUENCE:8093"), "initial seq is 8093");
        check(!p1.contains("#EXT-X-DISCONTINUITY"), "no discontinuity on initial poll");
        check(!p1.contains("EXT-X-TWITCH-PREFETCH"), "prefetch lines stripped");

        // Switch to backup whose native sequence is LOWER (e.g. 5000) — must stay monotonic (> 8093) with discontinuity + new MAP
        String p2 = rw.rewrite(sampleCleanMedia(5000, "https://cdn/bkp_init.mp4", "bkp"), "autoplay@android");
        check(rw.lastOutSeq() == 8093, "backup switch keeps the previous window start 8093 so playlists overlap (got " + rw.lastOutSeq() + ")");
        check(p2.contains("#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"https://cdn/bkp_init.mp4\""),
                "discontinuity followed by backup EXT-X-MAP");

        // Next poll on same backup (seq 5001 -> out 8095), discontinuity rolled off -> DISCONTINUITY-SEQUENCE increments to 1
        String p3 = rw.rewrite(sampleCleanMedia(5001, "https://cdn/bkp_init.mp4", "bkp"), "autoplay@android");
        check(rw.lastOutSeq() == 8094, "backup continues monotonically to 8094");
        check(rw.discontinuitySeq() == 1 && p3.contains("#EXT-X-DISCONTINUITY-SEQUENCE:1"),
                "discontinuity sequence advances to 1 once discontinuity rolls off");
        check(!p3.contains("#EXT-X-DISCONTINUITY\n"), "no duplicate discontinuity tag on steady backup poll");

        // Return to main (seq 8110 -> out 8110 >= 8096), emits discontinuity + main MAP
        String p4 = rw.rewrite(sampleCleanMedia(8110, "https://cdn/main_init.mp4", "main"), "main");
        check(rw.lastOutSeq() == 8094, "return to main overlaps the backup window start 8094 (got " + rw.lastOutSeq() + ")");
        check(p4.contains("#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"https://cdn/main_init.mp4\""),
                "return to main emits discontinuity + main EXT-X-MAP");

        // Recovery classification
        check(TwitchHls.isRecoverableLiveError(1002, null, null), "behind live window is recoverable");
        check(TwitchHls.isRecoverableLiveError(2000, new java.io.IOException(new PlaylistStuckException()),
                "http://127.0.0.1:9/media/0.m3u8"), "stuck playlist is recoverable");
        check(TwitchHls.isRecoverableLiveError(2004, new java.io.IOException("http 404"),
                "http://127.0.0.1:9/media/0.m3u8"), "proxy I/O error is recoverable");
        check(!TwitchHls.isRecoverableLiveError(2004, new java.io.IOException("http 404"),
                "https://video.example/live.m3u8"), "remote I/O error is not auto-recovered");
        check(!TwitchHls.isRecoverableLiveError(4001, new IllegalStateException("decoder"),
                "http://127.0.0.1:9/media/0.m3u8"), "decoder error is not auto-recovered");
        TwitchHls.LiveRecoveryBudget budget = new TwitchHls.LiveRecoveryBudget();
        int granted = 0;
        for (int i = 0; i < 8; i++) if (budget.tryAcquire()) granted++;
        check(granted == 5, "recovery budget allows 5 retries");
        String proxyUrl = "http://127.0.0.1:9/media/0.m3u8";
        check(TwitchHls.isRecoverableLiveError(1000, new RuntimeException("Unexpected runtime error"), proxyUrl),
                "unspecified runtime error on live Twitch proxy is recoverable");
        check(TwitchHls.isRecoverableLiveError(3002, null, proxyUrl) && TwitchHls.isRecoverableLiveError(3001, null, proxyUrl),
                "malformed manifest/container on live Twitch proxy is recoverable");
        check(!TwitchHls.isRecoverableLiveError(1000, new RuntimeException("x"), "https://video.example/live.m3u8"),
                "unspecified error outside the proxy is not auto-recovered");
        TwitchHls.LiveRecoveryBudget windowed = new TwitchHls.LiveRecoveryBudget();
        int inWindow = 0;
        for (int i = 0; i < 7; i++) if (windowed.tryAcquire(1000 + i)) inWindow++;
        check(inWindow == 5, "windowed budget allows 5 retries inside 60 s");
        check(windowed.tryAcquire(1000 + 61_000), "windowed budget refills after 60 s");

        String allAds = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n"
                + "#EXTINF:2.000,Amazon|Ad\nhttps://cdn/adsquared/a.ts\n"
                + "#EXTINF:2.000,Amazon|Ad\nhttps://cdn/adsquared/b.ts\n";
        check(TwitchHls.stripAdSegments(allAds) == null, "all-ad playlist strips to null, not empty");
        String mixed = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:10\n"
                + "#EXTINF:2.000,live\nhttps://cdn/live.ts\n"
                + "#EXTINF:2.000,Amazon|Ad\nhttps://cdn/adsquared/a.ts\n";
        // all backups ad-laden: stripped fallback served through the rewriter stays a valid media playlist
        String adBreak = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:500\n"
                + "#EXTINF:2.000,live\nhttps://cdn/live500.ts\n"
                + "#EXT-X-DISCONTINUITY\n#EXTINF:2.000,Amazon|stitched-ad\nhttps://cdn/adsquared/a.ts\n"
                + "#EXTINF:2.000,twitch-stitched\nhttps://cdn/adsquared/b.ts\n"
                + "#EXT-X-DISCONTINUITY\n#EXTINF:2.000,live\nhttps://cdn/live503.ts\n";
        String fallback = TwitchHls.stripAdSegments(adBreak);
        TwitchHls.PlaylistRewriter frw = new TwitchHls.PlaylistRewriter();
        frw.rewrite("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:499\n#EXTINF:2.000,live\nhttps://cdn/live499.ts\n", "main");
        String served = frw.rewrite(fallback, "stripped");
        check(validMediaPlaylist(served), "all-backups-ad fallback is a valid media playlist");
        check(!TwitchHls.hasStitchedAd(fallback) && fallback.contains("live500.ts") && fallback.contains("live503.ts"),
                "all-backups-ad fallback keeps live segments and drops ads");
        check(TwitchHls.segmentCount(fallback) == 2 && served.contains("live499.ts"),
                "2-segment stripped fallback holds the last clean playlist instead");
        String served2 = frw.rewrite(TwitchHls.stripAdSegments(adBreak.replace("500", "501")), "stripped");
        check(validMediaPlaylist(served2) && mediaSeq(served2) >= mediaSeq(served), "fallback reload keeps media sequence monotonic");
        String mixedStripped = TwitchHls.stripAdSegments(mixed);
        check(mixedStripped != null && TwitchHls.segmentCount(mixedStripped) == 1, "mixed playlist keeps the clean segment");
        check(mixedStripped != null && mixedStripped.contains("#EXT-X-TARGETDURATION:"), "stripped playlist keeps target duration");


        // Multi-poll ad break: leading ad segments drop off one by one; surviving live segments must keep
        // the same output media-sequence numbers on every poll (no renumbering -> no replay/stall).
        TwitchHls.PlaylistRewriter mrw = new TwitchHls.PlaylistRewriter();
        mrw.rewrite(liveWin(100, 0, 6), "main");
        long[] seen = new long[4];
        for (int poll = 0; poll < 4; poll++) {
            String raw = leadingAds(200 + poll, Math.max(0, 3 - poll), 300, 3 + poll);
            String st = TwitchHls.stripAdSegments(raw);
            String out = mrw.rewrite(st, "stripped");
            seen[poll] = seqOfUri(out, "https://cdn/live300.ts");
            check(validMediaPlaylist(out) && !TwitchHls.hasStitchedAd(out), "stripped poll " + poll + " is a clean valid playlist");
        }
        // the same live segment must keep the same media-sequence number on every poll
        check(seen[0] >= 0 && seen[1] == seen[0] && seen[2] == seen[0] && seen[3] == seen[0],
                "stripped fallback keeps segment numbering stable across polls (" + seen[0] + "," + seen[1] + "," + seen[2] + "," + seen[3] + ")");
        String leadStripped = TwitchHls.stripAdSegments(leadingAds(200, 3, 300, 3));
        check(mediaSeq(leadStripped) == 203, "strip keeps original sequence of first live segment (got " + mediaSeq(leadStripped) + ")");

        // Pinned backup across several polls: sequence advances by one per poll, no extra discontinuity,
        // and returning to main starts after the last backup segment served.
        TwitchHls.PlaylistRewriter prw = new TwitchHls.PlaylistRewriter();
        prw.rewrite(liveWin(1000, 0, 5), "main");
        long prevStart = -1;
        boolean pinnedOk = true;
        for (int poll = 0; poll < 5; poll++) {
            String out = prw.rewrite(liveWin(40 + poll, 0, 5), "site@ps4");
            long st = mediaSeq(out);
            if (poll == 0) {
                if (st != 1000) pinnedOk = false;
                if (!out.contains("#EXT-X-DISCONTINUITY")) pinnedOk = false;
            } else {
                if (st != prevStart + 1) pinnedOk = false;
                if (out.contains("#EXT-X-DISCONTINUITY\n") && poll > 1) pinnedOk = false;
            }
            prevStart = st;
        }
        check(pinnedOk, "pinned backup stays continuous: entry aligned to previous window start, +1 per poll, single discontinuity");
        String back = prw.rewrite(liveWin(1030, 0, 5), "main");
        check(mediaSeq(back) == prevStart && back.contains("#EXT-X-DISCONTINUITY"),
                "return to main overlaps the last backup window and marks a discontinuity (got " + mediaSeq(back) + ", backup start " + prevStart + ")");


        // 14-segment backup -> 11-segment stripped: window end must not move backwards.
        TwitchHls.PlaylistRewriter srw = new TwitchHls.PlaylistRewriter();
        srw.rewrite(liveWin(1000, 0, 14), "main");
        String b14 = srw.rewrite(liveWin(50, 0, 14), "site@ps4");
        long prevEnd = mediaSeq(b14) + TwitchHls.segmentCount(b14) - 1;
        String st11 = srw.rewrite(liveWin(2000, 0, 11), "stripped");
        long end11 = mediaSeq(st11) + TwitchHls.segmentCount(st11) - 1;
        check(TwitchHls.segmentCount(b14) == 14 && TwitchHls.segmentCount(st11) == 11, "backup has 14 segments and stripped has 11");
        check(end11 >= prevEnd, "14 -> 11 segment switch keeps window end >= previous end (" + end11 + " >= " + prevEnd + ")");
        String st11b = srw.rewrite(liveWin(2001, 0, 10), "stripped");
        long end10 = mediaSeq(st11b) + TwitchHls.segmentCount(st11b) - 1;
        check(end10 >= end11, "shrinking stripped window on the same source keeps end monotonic (" + end10 + " >= " + end11 + ")");

        // Stripped playlists with 0, 1 or 2 live segments hold the last clean playlist.
        TwitchHls.PlaylistRewriter hrw = new TwitchHls.PlaylistRewriter();
        String cleanHeld = hrw.rewrite(liveWin(300, 0, 14), "site@ps4");
        long heldEnd = mediaSeq(cleanHeld) + TwitchHls.segmentCount(cleanHeld) - 1;
        for (int n = 0; n <= 2; n++) {
            String tiny = n == 0 ? null : liveWin(400, 0, n);
            check(TwitchHls.holdLastCleanInsteadOfStripped(tiny), "stripped with " + n + " segments is held");
            String servedTiny = tiny == null ? hrw.lastGoodPlaylist() : hrw.rewrite(tiny, "stripped");
            long e = mediaSeq(servedTiny) + TwitchHls.segmentCount(servedTiny) - 1;
            check(servedTiny.equals(cleanHeld) && e >= heldEnd, "stripped with " + n + " segments serves last clean playlist unchanged");
        }
        check(!TwitchHls.holdLastCleanInsteadOfStripped(liveWin(400, 0, 3)), "stripped with 3 segments is served");

        // Probe cooldown: no full probe within 7 s after every backup was ad-laden.
        check(!TwitchHls.probeCoolingDown(10_000, 0, 7_000), "no cooldown before any probe exhaustion");
        check(TwitchHls.probeCoolingDown(10_000, 4_000, 7_000), "cooldown active 6 s after exhaustion");
        check(!TwitchHls.probeCoolingDown(11_000, 4_000, 7_000), "cooldown over after 7 s");


        // PROGRAM-DATE-TIME parsing
        long t0 = TwitchHls.parsePdtMs("#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:12.345Z");
        check(t0 == 1798171812345L, "PDT parses ISO UTC with millis (got " + t0 + ")");
        check(TwitchHls.parsePdtMs("#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:12Z") == t0 - 345, "PDT parses without fraction");
        check(TwitchHls.parsePdtMs("#EXT-X-PROGRAM-DATE-TIME:2026-12-24T22:10:12.345-06:00") == t0, "PDT parses timezone offset");
        check(TwitchHls.parsePdtMs(null) == -1 && TwitchHls.parsePdtMs("#EXT-X-PROGRAM-DATE-TIME:bad") == -1, "bad PDT returns -1");

        // main -> backup aligned by PDT: backup window starts 4 s earlier than main's end -> drop 2 segments
        TwitchHls.PlaylistRewriter arw = new TwitchHls.PlaylistRewriter();
        String mainA = pdtWin(1000, 0, 6, 0);            // segments start 0,2,4,6,8,10 s; ends 12 s
        arw.rewrite(mainA, "main");
        long mainEnd = arw.lastEndPdtMs();
        String bkpA = pdtWin(50, 0, 12, -4000);            // starts 4 s before main start: -4..10 s
        String outA = arw.rewrite(bkpA, "popout@web");
        long endA = mediaSeq(outA) + TwitchHls.segmentCount(outA) - 1;
        check(arw.lastAlignDropped() == 8, "backup drops 8 already-played segments by PDT (got " + arw.lastAlignDropped() + ")");
        check(Math.abs(arw.lastAlignDeltaMs()) <= 500, "first backup segment starts within 500 ms of main end (delta " + arw.lastAlignDeltaMs() + ")");
        check(endA >= 1005, "aligned main->backup keeps outEnd monotonic (" + endA + ")");
        check(outA.contains("#EXT-X-DISCONTINUITY"), "aligned switch marks a discontinuity");
        // backup -> main aligned
        String mainB = pdtWin(1006, 0, 10, 12000);         // continues from 12 s
        String outB = arw.rewrite(mainB, "main");
        long endB = mediaSeq(outB) + TwitchHls.segmentCount(outB) - 1;
        check(arw.lastAlignDropped() >= 0, "backup->main uses PDT alignment");
        check(endB >= endA, "aligned backup->main keeps outEnd monotonic (" + endB + " >= " + endA + ")");
        check(mainEnd > 0, "main end PDT tracked");

        // missing PDT falls back to existing windowing
        TwitchHls.PlaylistRewriter nrw = new TwitchHls.PlaylistRewriter();
        nrw.rewrite(liveWin(100, 0, 6), "main");
        String noPdt = nrw.rewrite(liveWin(40, 0, 6), "popout@web");
        check(nrw.lastAlignDropped() == -1 && mediaSeq(noPdt) == 100, "missing PDT falls back to overlapping window start");

        // clean primary selection
        check(TwitchHls.useCleanPrimary(false, false, false, 1080, 1080), "clean alternate at same quality becomes primary");
        check(!TwitchHls.useCleanPrimary(true, false, false, 1080, 1080), "subscriber-only keeps signed-in primary");
        check(!TwitchHls.useCleanPrimary(false, true, false, 1080, 1080), "failed alternate keeps signed-in primary");
        check(!TwitchHls.useCleanPrimary(false, false, true, 1080, 1080), "ad-laden alternate keeps signed-in primary");
        check(!TwitchHls.useCleanPrimary(false, false, false, 720, 1080), "alternate missing top quality keeps signed-in primary");

        // pre-warm fast path
        check(TwitchHls.prewarmDecision(true, false, false) == TwitchHls.PREWARM_USE, "clean pre-warmed backup is used without cold probe");
        check(TwitchHls.prewarmDecision(true, false, true) == TwitchHls.PREWARM_PROBE, "ad-laden pre-warmed backup falls back to probe");
        check(TwitchHls.prewarmDecision(true, true, false) == TwitchHls.PREWARM_PROBE, "failed pre-warmed backup falls back to probe");
        check(TwitchHls.prewarmDecision(false, false, false) == TwitchHls.PREWARM_PROBE, "no pre-warmed backup falls back to probe");

        // split view audio modes
        int m = TwitchHls.SplitAudio.LEFT;
        check(TwitchHls.SplitAudio.leftVolume(m) == 1f && TwitchHls.SplitAudio.rightVolume(m) == 0f
                && "Audio: Left only".equals(TwitchHls.SplitAudio.label(m)), "split audio starts Left only (1.0 / 0.0)");
        m = TwitchHls.SplitAudio.next(m);
        check(m == TwitchHls.SplitAudio.RIGHT && TwitchHls.SplitAudio.leftVolume(m) == 0f && TwitchHls.SplitAudio.rightVolume(m) == 1f
                && "Audio: Right only".equals(TwitchHls.SplitAudio.label(m)), "split audio Left -> Right (0.0 / 1.0)");
        m = TwitchHls.SplitAudio.next(m);
        check(m == TwitchHls.SplitAudio.BOTH && TwitchHls.SplitAudio.leftVolume(m) == 1f && TwitchHls.SplitAudio.rightVolume(m) == 1f
                && "Audio: Both".equals(TwitchHls.SplitAudio.label(m)), "split audio Right -> Both (1.0 / 1.0)");
        m = TwitchHls.SplitAudio.next(m);
        check(m == TwitchHls.SplitAudio.LEFT, "split audio Both -> Left");

        // 5. EXT-X-DATERANGE twitch-stitched-ad window stripping (even when segments have plain #EXTINF:2.000,live)
        String drAd = "#EXTM3U\n"
                + "#EXT-X-VERSION:6\n"
                + "#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-MEDIA-SEQUENCE:900\n"
                + "#EXT-X-DATERANGE:ID=\"playlist-session-1\",CLASS=\"twitch-session\",START-DATE=\"2026-12-25T04:10:00.000Z\"\n"
                + "#EXT-X-DATERANGE:ID=\"stitched-ad-999\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-12-25T04:10:02.000Z\",DURATION=6.000\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:00.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/before.ts\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:02.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/ad_in_window_1.ts\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:04.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/ad_in_window_2.ts\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:06.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/ad_in_window_3.ts\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:08.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/after.ts\n";
        String drStripped = TwitchHls.stripAdSegments(drAd);
        check(drStripped != null && drStripped.contains("before.ts") && drStripped.contains("after.ts"),
                "DATERANGE ad window keeps clean segments before and after window");
        check(drStripped != null && !drStripped.contains("ad_in_window_1.ts")
                && !drStripped.contains("ad_in_window_2.ts") && !drStripped.contains("ad_in_window_3.ts"),
                "DATERANGE ad window strips plain #EXTINF:2.000,live segments inside [START-DATE, START-DATE+DURATION)");

        String drAllAd = "#EXTM3U\n"
                + "#EXT-X-TARGETDURATION:2\n"
                + "#EXT-X-MEDIA-SEQUENCE:910\n"
                + "#EXT-X-DATERANGE:ID=\"stitched-ad-1000\",CLASS=\"twitch-stitched-ad\",START-DATE=\"2026-12-25T04:10:00.000Z\",DURATION=30.000\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:02.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/ad_only_1.ts\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:10:04.000Z\n"
                + "#EXTINF:2.000,live\nhttps://cdn/ad_only_2.ts\n";
        check(TwitchHls.stripAdSegments(drAllAd) == null,
                "DATERANGE covering all plain-live segments strips to null (0 clean segments)");

        // 6. Dual-auth ([auth] + [anon]) backup candidate ordering & selection
        List<TwitchHls.BackupCandidate> dual = TwitchHls.backupCandidates(true, false);
        int authCount = 0, anonCount = 0;
        for (TwitchHls.BackupCandidate c : dual) {
            if (c.useAuth) authCount++; else anonCount++;
        }
        check(authCount == 5 && anonCount == 11 && dual.size() == 16,
                "signed-in non-subOnly probes 5 [auth] + 11 [anon] backups (got " + authCount + "+" + anonCount + ")");
        check(dual.get(0).useAuth && dual.get(0).label().endsWith("[auth]"),
                "signed-in [auth] backups prioritized first (" + dual.get(0).label() + ")");
        check(!dual.get(2).useAuth && dual.get(2).label().endsWith("[anon]"),
                "full-quality [anon] backups follow full-quality [auth] backups (" + dual.get(2).label() + ")");

        List<TwitchHls.BackupCandidate> anonOnly = TwitchHls.backupCandidates(false, false);
        boolean allAnon = true;
        for (TwitchHls.BackupCandidate c : anonOnly) if (c.useAuth) allAnon = false;
        check(allAnon && anonOnly.size() == 11, "signed-out mode probes 11 [anon] backups only");

        List<TwitchHls.BackupCandidate> subOnlyCands = TwitchHls.backupCandidates(true, true);
        boolean allAuth = true;
        for (TwitchHls.BackupCandidate c : subOnlyCands) if (!c.useAuth) allAuth = false;
        check(allAuth && subOnlyCands.size() == 11, "sub-only signed-in mode probes 11 [auth] backups only");

        // 7. Never serve raw ad-laden mainM3u8 when 0 clean segments remain
        check(TwitchHls.selectAdFallback(null, null) == null,
                "selectAdFallback returns null when 0 clean segments and no prior clean playlist (triggers HTTP 503)");
        String goodHeld = liveWin(500, 0, 6);
        check(goodHeld.equals(TwitchHls.selectAdFallback(null, goodHeld)),
                "selectAdFallback holds prior clean playlist when 0 clean segments remain");
        String stripped2 = liveWin(510, 0, 2);
        check(goodHeld.equals(TwitchHls.selectAdFallback(stripped2, goodHeld)),
                "selectAdFallback holds prior clean playlist when stripped has <3 segments");
        String stripped4 = liveWin(510, 0, 4);
        check(stripped4.equals(TwitchHls.selectAdFallback(stripped4, goodHeld)),
                "selectAdFallback serves stripped playlist when >=3 clean segments exist");

        // 8. Live VOD recording window builder
        long vodNow = TwitchHls.parsePdtMs("2026-12-25T04:10:50.000Z");
        String vodLive = "#EXTM3U\n"
                + "#EXT-X-VERSION:6\n"
                + "#EXT-X-TARGETDURATION:10\n"
                + "#EXT-X-MEDIA-SEQUENCE:0\n"
                + "#EXT-X-MAP:URI=\"init-0.mp4\"\n"
                + "#EXT-X-PROGRAM-DATE-TIME:2026-12-25T04:09:40.000Z\n"
                + "#EXTINF:10.000,\n0.ts\n"
                + "#EXTINF:10.000,\n1.ts\n"
                + "#EXTINF:10.000,\n2.ts\n"
                + "#EXTINF:10.000,\n3.ts\n"
                + "#EXTINF:10.000,\n4.ts\n"
                + "#EXTINF:10.000,\n5.ts\n";
        String vodWin = TwitchHls.buildLiveVodWindow(vodLive, "https://vod.ttvnw.net/abc/chunked/index-dvr.m3u8",
                vodNow, 90_000L, 4);
        check(vodWin != null && TwitchHls.segmentCount(vodWin) == 4 && mediaSeq(vodWin) == 2,
                "live VOD window slices newest 4 segments starting at seq 2");
        check(vodWin != null && vodWin.contains("https://vod.ttvnw.net/abc/chunked/5.ts")
                && vodWin.contains("URI=\"https://vod.ttvnw.net/abc/chunked/init-0.mp4\""),
                "live VOD window resolves relative segment and MAP URIs");
        check(TwitchHls.buildLiveVodWindow(vodLive + "#EXT-X-ENDLIST\n",
                "https://vod.ttvnw.net/abc/chunked/index-dvr.m3u8", vodNow, 90_000L, 4) == null,
                "finished VOD with EXT-X-ENDLIST is rejected");
        check(TwitchHls.buildLiveVodWindow(vodLive, "https://vod.ttvnw.net/abc/chunked/index-dvr.m3u8",
                vodNow + 180_000L, 90_000L, 4) == null,
                "stale VOD >90s behind live is rejected");

        System.out.println("TwitchHlsTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static String liveWin(long seq, int unused, int n) {
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:" + seq + "\n");
        for (int i = 0; i < n; i++) b.append("#EXTINF:2.000,live\nhttps://cdn/live").append(seq + i).append(".ts\n");
        return b.toString();
    }

    static String leadingAds(long seq, int ads, int liveStart, int live) {
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:" + seq + "\n");
        for (int i = 0; i < ads; i++) b.append("#EXTINF:2.000,Amazon|stitched-ad\nhttps://cdn/adsquared/a").append(seq + i).append(".ts\n");
        if (ads > 0) b.append("#EXT-X-DISCONTINUITY\n");
        for (int i = 0; i < live; i++) b.append("#EXTINF:2.000,live\nhttps://cdn/live").append(liveStart + i).append(".ts\n");
        return b.toString();
    }

    static long seqOfUri(String m3u8, String uri) {
        long seq = mediaSeq(m3u8);
        long idx = 0;
        for (String l : m3u8.split("\n")) {
            String t = l.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            if (t.equals(uri)) return seq + idx;
            idx++;
        }
        return -1;
    }


    /** Live window with 2 s segments and PROGRAM-DATE-TIME, offset from 2026-12-25T04:10:00Z by startOffsetMs. */
    static String pdtWin(long seq, int unused, int n, long startOffsetMs) {
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:" + seq + "\n");
        long base = TwitchHls.parsePdtMs("2026-12-25T04:10:00.000Z") + startOffsetMs;
        for (int i = 0; i < n; i++) {
            long t = base + i * 2000L;
            long sec = t / 1000;
            long ms = t % 1000;
            String ts = String.format(java.util.Locale.ROOT, "2026-12-25T%02d:%02d:%02d.%03dZ",
                    (sec / 3600) % 24, (sec / 60) % 60, sec % 60, ms);
            b.append("#EXT-X-PROGRAM-DATE-TIME:").append(ts).append("\n#EXTINF:2.000,live\nhttps://cdn/p").append(seq + i).append(".ts\n");
        }
        return b.toString();
    }

    /** Same simple name Media3 uses, so the cause-chain check can be tested off-device. */
    private static final class PlaylistStuckException extends java.io.IOException {
    }

    static long mediaSeq(String m3u8) {
        for (String l : m3u8.split("\n")) if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) return Long.parseLong(l.substring(22).trim());
        return -1;
    }

    /** Starts with #EXTM3U, declares target duration and media sequence, and every URI follows an #EXTINF. */
    static boolean validMediaPlaylist(String m3u8) {
        if (m3u8 == null) return false;
        String[] lines = m3u8.split("\n");
        if (lines.length == 0 || !lines[0].trim().equals("#EXTM3U")) return false;
        boolean td = false, ms = false, inf = false;
        int segs = 0;
        for (String raw : lines) {
            String l = raw.trim();
            if (l.startsWith("#EXT-X-TARGETDURATION:")) td = true;
            else if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) ms = true;
            else if (l.startsWith("#EXTINF:")) inf = true;
            else if (!l.isEmpty() && !l.startsWith("#")) {
                if (!inf) return false;
                inf = false;
                segs++;
            }
        }
        return td && ms && segs > 0;
    }
}

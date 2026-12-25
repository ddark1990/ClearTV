package com.goomero.cleartv.tv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java Twitch HLS playlist parser, stitched-ad detector, and sequence-preserving rewriter.
 * Kept free of Android imports so it can be unit-tested directly on the JVM (tools/twitchtest).
 */
public final class TwitchHls {
    private TwitchHls() {}

    /**
     * Stitched-ad markers observed in Twitch HLS media playlists.
     * Deliberately excludes CLASS="twitch-trigger", CLASS="twitch-session", CLASS="twitch-stream-source",
     * and CLASS="twitch-assignment", which appear on normal ad-free live playlists.
     */
    private static final String[] AD_SIGNIFIERS = {
            "stitched-ad",
            "twitch-stitched",
            "EXT-X-CUE-OUT",
            "CLASS=\"twitch-maf-ad\"",
            "SCTE35",
            "Amazon|",
            "/adsquared/",
            "/_404/"
    };

    private static final Pattern RES_PAT = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern BW_PAT = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern VIDEO_PAT = Pattern.compile("VIDEO=\"([^\"]+)\"");
    private static final Pattern URI_PAT = Pattern.compile("URI=\"([^\"]+)\"");

    /** One quality variant from a Twitch Usher master playlist. */
    public static final class Variant {
        public final int index;
        public final String url;
        public final int width;
        public final int height;
        public final int bandwidth;
        public final String name;

        public Variant(int index, String url, int width, int height, int bandwidth, String name) {
            this.index = index;
            this.url = url;
            this.width = width;
            this.height = height;
            this.bandwidth = bandwidth;
            this.name = name;
        }

        public String label() {
            if (width > 0 && height > 0) return width + "x" + height;
            return name != null && !name.isEmpty() ? name : "audio";
        }
    }

    /** Returns true when the media playlist contains stitched ad markers or ad segments. */
    /**
     * True when a live Twitch playback error should be retried instead of ending the stream.
     * Covers a stuck live playlist (the proxy repeated its last playlist while every backup carried ads),
     * falling behind the live window, and I/O errors while reading the local ad-block proxy.
     */
    public static boolean isRecoverableLiveError(int errorCode, Throwable error, String mediaUri) {
        if (errorCode == 1002) return true; // ERROR_CODE_BEHIND_LIVE_WINDOW
        for (Throwable t = error; t != null; t = t.getCause()) {
            String n = t.getClass().getName();
            if (n.endsWith("PlaylistStuckException") || n.endsWith("BehindLiveWindowException")) return true;
            if (t.getCause() == t) break;
        }
        boolean proxy = mediaUri != null && (mediaUri.startsWith("http://127.0.0.1") || mediaUri.startsWith("http://localhost"));
        if (proxy && errorCode >= 2000 && errorCode <= 2008) return true;
        // Live Twitch through the ad-block proxy: an ad break where every backup is ad-laden can make the
        // player report an unspecified runtime error or a malformed playlist/container. Reconnect instead of giving up.
        if (!proxy) return false;
        return errorCode == 1000 || errorCode == 3001 || errorCode == 3002 || errorCode == 3003
                || (errorCode >= 2000 && errorCode <= 2008);
    }

    /** Bounded retry budget for automatic live recoveries of one stream. */
    public static final class LiveRecoveryBudget {
        public static final int MAX = 5;
        public static final long WINDOW_MS = 60_000;
        private final long[] at = new long[MAX];
        private int used;

        public synchronized boolean tryAcquire() {
            return tryAcquire(System.currentTimeMillis());
        }

        /** At most MAX recoveries within any WINDOW_MS window. */
        public synchronized boolean tryAcquire(long now) {
            int recent = 0;
            for (int i = 0; i < used; i++) if (now - at[i] < WINDOW_MS) at[recent++] = at[i];
            used = recent;
            if (used >= MAX) return false;
            at[used++] = now;
            return true;
        }

        public synchronized int used() {
            return used;
        }
    }

    public static boolean hasStitchedAd(String m3u8) {
        if (m3u8 == null || m3u8.isEmpty()) return false;
        for (String sig : AD_SIGNIFIERS) {
            if (m3u8.contains(sig)) return true;
        }
        return false;
    }

    /** Returns the distinct ad signifiers matched in the playlist (for CTV.TwitchAdBlock logs). */
    public static List<String> matchedAdSignifiers(String m3u8) {
        if (m3u8 == null || m3u8.isEmpty()) return Collections.emptyList();
        Set<String> out = new LinkedHashSet<>();
        for (String sig : AD_SIGNIFIERS) {
            if (m3u8.contains(sig)) out.add(sig);
        }
        return new ArrayList<>(out);
    }

    /** Parses the stream variants listed in a Twitch Usher master playlist. */
    public static List<Variant> parseMasterVariants(String masterM3u8) {
        List<Variant> out = new ArrayList<>();
        if (masterM3u8 == null || masterM3u8.isEmpty()) return out;
        String[] lines = masterM3u8.split("\\r?\\n");
        String pendingInf = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                pendingInf = line;
            } else if (!line.startsWith("#") && pendingInf != null) {
                int w = 0, h = 0, bw = 0;
                String name = "";
                Matcher rm = RES_PAT.matcher(pendingInf);
                if (rm.find()) {
                    w = parseInt(rm.group(1), 0);
                    h = parseInt(rm.group(2), 0);
                }
                Matcher bm = BW_PAT.matcher(pendingInf);
                if (bm.find()) bw = parseInt(bm.group(1), 0);
                Matcher vm = VIDEO_PAT.matcher(pendingInf);
                if (vm.find()) name = vm.group(1);
                out.add(new Variant(out.size(), line, w, h, bw, name));
                pendingInf = null;
            }
        }
        return out;
    }

    /**
     * Rewrites a Twitch master playlist so every variant URL points to {@code proxyBaseUrl/media/<idx>.m3u8}.
     * Also rewrites any #EXT-X-MEDIA URI attributes if present, while leaving codec/resolution metadata intact.
     */
    public static String rewriteMaster(String masterM3u8, String proxyBaseUrl) {
        if (masterM3u8 == null) return "";
        String base = proxyBaseUrl.endsWith("/") ? proxyBaseUrl.substring(0, proxyBaseUrl.length() - 1) : proxyBaseUrl;
        String[] lines = masterM3u8.split("\\r?\\n");
        StringBuilder sb = new StringBuilder(masterM3u8.length() + 128);
        boolean nextIsVariant = false;
        int idx = 0;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                sb.append(line).append('\n');
                nextIsVariant = true;
            } else if (!line.startsWith("#") && nextIsVariant) {
                sb.append(base).append("/media/").append(idx++).append(".m3u8\n");
                nextIsVariant = false;
            } else {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Picks the best variant for a requested height (e.g. 1080 or 720).
     * Prefers the highest video variant <= targetHeight; if none, falls back to the highest video variant.
     */
    public static Variant pickBestVariant(List<Variant> variants, int targetHeight) {
        if (variants == null || variants.isEmpty()) return null;
        Variant bestUnder = null;
        Variant bestAny = null;
        for (Variant v : variants) {
            if (v.height <= 0) continue; // skip audio-only when video exists
            if (bestAny == null || v.height > bestAny.height
                    || (v.height == bestAny.height && v.bandwidth > bestAny.bandwidth)) {
                bestAny = v;
            }
            if (targetHeight > 0 && v.height <= targetHeight) {
                if (bestUnder == null || v.height > bestUnder.height
                        || (v.height == bestUnder.height && v.bandwidth > bestUnder.bandwidth)) {
                    bestUnder = v;
                }
            }
        }
        if (bestUnder != null) return bestUnder;
        if (bestAny != null) return bestAny;
        return variants.get(0);
    }

    /** Number of media segments in a playlist. */
    public static int segmentCount(String m3u8) {
        return parseMedia(m3u8).segments.size();
    }

    /**
     * Strips ad segments and ad DATERANGE tags from a media playlist (last-resort fallback when all
     * backup player types also carry ads). Returns null if zero clean segments remain.
     */
    public static String stripAdSegments(String m3u8) {
        Parsed p = parseMedia(m3u8);
        List<Segment> clean = new ArrayList<>();
        int firstKept = -1;
        int prevKept = -1;
        for (int i = 0; i < p.segments.size(); i++) {
            Segment s = p.segments.get(i);
            if (s.isAd) continue;
            if (firstKept < 0) firstKept = i;
            // A removed ad run in the middle leaves a timeline gap: mark it so the player
            // does not treat the segments on either side as continuous.
            boolean gap = prevKept >= 0 && i != prevKept + 1;
            clean.add(gap && !s.discontinuityBefore
                    ? new Segment(s.pdt, s.extinf, s.url, s.mapUri, true, false)
                    : s);
            prevKept = i;
        }
        if (clean.isEmpty()) return null;
        // Keep each surviving segment's original media-sequence number. Dropping leading ad
        // segments while keeping the old MEDIA-SEQUENCE renumbers the live segments on every
        // refresh, which makes the player replay or stall every few seconds.
        long outSeq = p.mediaSeq + firstKept;
        return renderMedia(p.version, p.targetDuration, outSeq, p.discontinuitySeq, clean);
    }

    /** One segment parsed from a media playlist. */
    public static final class Segment {
        public final String pdt;
        public final String extinf;
        public final String url;
        public final String mapUri;
        public final boolean discontinuityBefore;
        public final boolean isAd;

        public Segment(String pdt, String extinf, String url, String mapUri, boolean discontinuityBefore, boolean isAd) {
            this.pdt = pdt;
            this.extinf = extinf;
            this.url = url;
            this.mapUri = mapUri;
            this.discontinuityBefore = discontinuityBefore;
            this.isAd = isAd;
        }
    }

    /** Parsed representation of a media playlist. */
    public static final class Parsed {
        public final int version;
        public final int targetDuration;
        public final long mediaSeq;
        public final int discontinuitySeq;
        public final List<Segment> segments;

        Parsed(int version, int targetDuration, long mediaSeq, int discontinuitySeq, List<Segment> segments) {
            this.version = version;
            this.targetDuration = targetDuration;
            this.mediaSeq = mediaSeq;
            this.discontinuitySeq = discontinuitySeq;
            this.segments = segments;
        }
    }

    private static final class AdRange {
        final long startMs;
        final long endMs; // Long.MAX_VALUE when open-ended (no DURATION / END-DATE)
        boolean matchedAny;

        AdRange(long startMs, long endMs) {
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    /** True when an #EXT-X-DATERANGE line declares a stitched ad break (never normal session/source/trigger tags). */
    static boolean isAdDateRange(String line) {
        if (line == null || !line.startsWith("#EXT-X-DATERANGE:")) return false;
        return line.contains("twitch-stitched-ad")
                || line.contains("stitched-ad")
                || line.contains("twitch-stitched")
                || line.contains("X-TV-TWITCH-AD")
                || line.contains("Amazon|")
                || line.contains("twitch-maf-ad");
    }

    private static String extractAttr(String line, String name) {
        String key = name + "=";
        int idx = line.indexOf(key);
        if (idx < 0) return null;
        int pos = idx + key.length();
        if (pos >= line.length()) return null;
        if (line.charAt(pos) == '"') {
            int end = line.indexOf('"', pos + 1);
            return end > pos ? line.substring(pos + 1, end) : null;
        }
        int end = line.indexOf(',', pos);
        return (end > pos ? line.substring(pos, end) : line.substring(pos)).trim();
    }

    private static AdRange parseAdDateRange(String line) {
        String sd = extractAttr(line, "START-DATE");
        long startMs = parsePdtMs(sd);
        if (startMs <= 0) return null;
        long endMs = Long.MAX_VALUE;
        String ed = extractAttr(line, "END-DATE");
        long parsedEnd = parsePdtMs(ed);
        if (parsedEnd > startMs) {
            endMs = parsedEnd;
        } else {
            String durStr = extractAttr(line, "DURATION");
            if (durStr == null || durStr.isEmpty()) durStr = extractAttr(line, "PLANNED-DURATION");
            if (durStr != null && !durStr.isEmpty()) {
                try {
                    long durMs = Math.round(Double.parseDouble(durStr) * 1000.0);
                    if (durMs > 0) endMs = startMs + durMs;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new AdRange(startMs, endMs);
    }

    /** Parses an HLS media playlist into header numbers + segments, marking ad segments from CUE-OUT, EXTINF, URL, and ad DATERANGEs. */
    public static Parsed parseMedia(String m3u8) {
        int version = 6;
        int targetDur = 6;
        long mediaSeq = 0;
        int discSeq = 0;
        List<Segment> segs = new ArrayList<>();
        if (m3u8 == null || m3u8.isEmpty()) {
            return new Parsed(version, targetDur, mediaSeq, discSeq, segs);
        }
        String[] lines = m3u8.split("\\r?\\n");
        // First pass: collect all ad DATERANGE windows so segments preceding or following the tag are covered.
        List<AdRange> adRanges = new ArrayList<>();
        for (String raw : lines) {
            String line = raw.trim();
            if (isAdDateRange(line)) {
                AdRange r = parseAdDateRange(line);
                if (r != null) adRanges.add(r);
            }
        }

        String curMap = null;
        String pendingPdt = null;
        String pendingInf = null;
        boolean pendingDisc = false;
        boolean inCueOut = false;
        boolean inInlineAdRange = false;
        long runningPdtMs = -1;
        long lastDurMs = 0;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-VERSION:")) {
                version = parseInt(line.substring("#EXT-X-VERSION:".length()).trim(), version);
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDur = parseInt(line.substring("#EXT-X-TARGETDURATION:".length()).trim(), targetDur);
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSeq = parseLong(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()).trim(), mediaSeq);
            } else if (line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:")) {
                discSeq = parseInt(line.substring("#EXT-X-DISCONTINUITY-SEQUENCE:".length()).trim(), discSeq);
            } else if (line.startsWith("#EXT-X-MAP:")) {
                Matcher m = URI_PAT.matcher(line);
                if (m.find()) curMap = m.group(1);
            } else if (line.startsWith("#EXT-X-DISCONTINUITY")) {
                pendingDisc = true;
                inInlineAdRange = false;
            } else if (line.startsWith("#EXT-X-CUE-OUT")) {
                inCueOut = true;
            } else if (line.startsWith("#EXT-X-CUE-IN")) {
                inCueOut = false;
                inInlineAdRange = false;
                pendingDisc = true;
            } else if (line.startsWith("#EXT-X-DATERANGE:")) {
                // DATERANGE windows with START-DATE are handled via adRanges above;
                // DATERANGE tags without START-DATE rely on segment EXTINF/URL markers.
            } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                pendingPdt = line;
            } else if (line.startsWith("#EXTINF:")) {
                pendingInf = line;
            } else if (!line.startsWith("#")) {
                if (pendingInf != null) {
                    long segPdt = parsePdtMs(pendingPdt);
                    if (segPdt > 0) {
                        runningPdtMs = segPdt;
                    } else if (runningPdtMs > 0 && lastDurMs > 0) {
                        runningPdtMs += lastDurMs;
                    }
                    boolean inDateRange = inInlineAdRange;
                    if (runningPdtMs > 0 && !adRanges.isEmpty()) {
                        for (AdRange r : adRanges) {
                            if (r.endMs == Long.MAX_VALUE) {
                                // Open-ended ad daterange: stop once a discontinuity occurs after we already matched ad segments.
                                if (pendingDisc && r.matchedAny) continue;
                                if (runningPdtMs >= r.startMs - 500) {
                                    inDateRange = true;
                                    r.matchedAny = true;
                                    break;
                                }
                            } else if (runningPdtMs >= r.startMs - 500 && runningPdtMs < r.endMs) {
                                inDateRange = true;
                                r.matchedAny = true;
                                break;
                            }
                        }
                    }
                    boolean isAd = inCueOut || inDateRange || isAdSegment(pendingInf, line);
                    segs.add(new Segment(pendingPdt, pendingInf, line, curMap, pendingDisc, isAd));
                    lastDurMs = durationMs(pendingInf);
                    pendingPdt = null;
                    pendingInf = null;
                    pendingDisc = false;
                }
            }
        }
        return new Parsed(version, targetDur, mediaSeq, discSeq, segs);
    }

    private static boolean isAdSegment(String extinf, String url) {
        if (extinf != null) {
            if (extinf.contains("Amazon|") || extinf.contains("stitched-ad") || extinf.contains("twitch-stitched")) {
                return true;
            }
            int comma = extinf.indexOf(',');
            if (comma >= 0) {
                String title = extinf.substring(comma + 1).trim();
                if (!title.isEmpty() && !"live".equalsIgnoreCase(title)) {
                    String tl = title.toLowerCase(Locale.ROOT);
                    if (tl.contains("amazon") || tl.contains("stitched") || tl.contains("ad|") || tl.contains("|ad")
                            || "ad".equals(tl) || tl.startsWith("ad ") || tl.endsWith(" ad")) {
                        return true;
                    }
                }
            }
        }
        if (url != null) {
            String low = url.toLowerCase(Locale.ROOT);
            if (low.contains("/adsquared/") || low.contains("/_404/") || low.contains("stitched-ad")) {
                return true;
            }
        }
        return false;
    }

    private static String renderMedia(int version, int targetDur, long mediaSeq, int discSeq, List<Segment> segs) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:").append(version).append('\n');
        sb.append("#EXT-X-TARGETDURATION:").append(Math.max(2, targetDur)).append('\n');
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(mediaSeq).append('\n');
        if (discSeq > 0) {
            sb.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(discSeq).append('\n');
        }
        String emittedMap = null;
        for (Segment s : segs) {
            if (s.discontinuityBefore) {
                sb.append("#EXT-X-DISCONTINUITY\n");
                emittedMap = null; // force re-emitting #EXT-X-MAP after discontinuity for fMP4
            }
            if (s.mapUri != null && !s.mapUri.equals(emittedMap)) {
                sb.append("#EXT-X-MAP:URI=\"").append(s.mapUri).append("\"\n");
                emittedMap = s.mapUri;
            }
            if (s.pdt != null) sb.append(s.pdt).append('\n');
            sb.append(s.extinf).append('\n');
            sb.append(s.url).append('\n');
        }
        return sb.toString();
    }

    /**
     * Stateful per-variant playlist rewriter that keeps {@code EXT-X-MEDIA-SEQUENCE} monotonic and
     * inserts {@code EXT-X-DISCONTINUITY} + {@code EXT-X-MAP} cleanly across main <-> backup switches
     * so Media3 ExoPlayer plays continuously without stalling or losing A/V sync.
     */
    public static final class PlaylistRewriter {
        private String currentSource;
        private long seqOffset;
        private long lastOutSeq = -1;
        private long lastOutEnd = -1;
        private int discSeq;
        private long pendingDiscAtSeq = -1;
        private String lastGoodPlaylist;
        private long lastEndPdtMs = -1;
        /** Tolerance when matching PROGRAM-DATE-TIME across sources. */
        static final long PDT_TOLERANCE_MS = 500;
        /** Keep at least this many segments after a timestamp-aligned slice. */
        static final int MIN_ALIGNED_SEGMENTS = 3;
        /** Last alignment: segments dropped from the front of the new source, or -1 if not aligned. */
        private int lastAlignDropped = -1;
        private long lastAlignDeltaMs = Long.MIN_VALUE;

        public synchronized String rewrite(String rawM3u8, String sourceTag) {
            Parsed p = parseMedia(rawM3u8);
            if (p.segments.isEmpty()) {
                return lastGoodPlaylist != null ? lastGoodPlaylist : rawM3u8;
            }
            // A stripped fallback with only 1-2 live segments starves the player. Keep serving the
            // last clean playlist unchanged until the stripped window has at least 3 segments again.
            if ("stripped".equals(sourceTag) && p.segments.size() < 3 && lastGoodPlaylist != null) {
                return lastGoodPlaylist;
            }

            boolean switched = currentSource != null && !currentSource.equals(sourceTag);
            lastAlignDropped = -1;
            lastAlignDeltaMs = Long.MIN_VALUE;
            if (switched && lastEndPdtMs > 0) {
                int drop = alignDropCount(p, lastEndPdtMs);
                if (drop > 0) {
                    List<Segment> kept = new ArrayList<>(p.segments.subList(drop, p.segments.size()));
                    p = new Parsed(p.version, p.targetDuration, p.mediaSeq + drop, p.discontinuitySeq, kept);
                }
                if (drop >= 0) {
                    lastAlignDropped = drop;
                    long first = segmentStartPdt(p, 0);
                    if (first > 0) lastAlignDeltaMs = first - lastEndPdtMs;
                }
            }
            long outSeq;
            if (currentSource == null) {
                currentSource = sourceTag;
                seqOffset = 0;
                outSeq = p.mediaSeq;
            } else if (switched) {
                currentSource = sourceTag;
                // Align the new source's window START with the previous window start so the two playlists
                // overlap. The discontinuity below tells the player the content changed. Starting after the
                // previous window's end leaves no overlap, so the player cannot place its position, freezes,
                // and later falls behind the live window (seen on the TV during a midroll).
                long targetSeq = lastOutSeq >= 0 ? lastOutSeq : p.mediaSeq;
                // If the new source has fewer segments, aligning starts would end the window before
                // the last segment number already served, and the player can index past the end
                // (IndexOutOfBoundsException). Slide the start forward so the end never moves back.
                if (lastOutEnd >= 0) {
                    targetSeq = Math.max(targetSeq, lastOutEnd - p.segments.size() + 1);
                }
                seqOffset = targetSeq - p.mediaSeq;
                outSeq = targetSeq;
                // If an earlier discontinuity has already rolled off the window, advance discSeq
                if (pendingDiscAtSeq >= 0 && pendingDiscAtSeq < outSeq) {
                    discSeq++;
                }
                pendingDiscAtSeq = outSeq;
            } else {
                outSeq = p.mediaSeq + seqOffset;
                if (outSeq < lastOutSeq) {
                    // Never allow media-sequence to move backwards
                    seqOffset += (lastOutSeq - outSeq);
                    outSeq = lastOutSeq;
                }
                if (pendingDiscAtSeq >= 0 && pendingDiscAtSeq < outSeq) {
                    discSeq++;
                    pendingDiscAtSeq = -1;
                }
                if (lastOutEnd >= 0 && outSeq + p.segments.size() - 1 < lastOutEnd) {
                    long need = lastOutEnd - p.segments.size() + 1;
                    seqOffset += need - outSeq;
                    outSeq = need;
                }
            }

            List<Segment> outSegs = new ArrayList<>(p.segments.size());
            for (int i = 0; i < p.segments.size(); i++) {
                Segment s = p.segments.get(i);
                long segSeq = outSeq + i;
                boolean disc = s.discontinuityBefore || (pendingDiscAtSeq == segSeq);
                outSegs.add(new Segment(s.pdt, s.extinf, s.url, s.mapUri, disc, false));
            }

            lastOutSeq = outSeq;
            lastOutEnd = outSeq + outSegs.size() - 1;
            long endPdt = segmentEndPdt(p);
            if (endPdt > 0) lastEndPdtMs = endPdt;
            String rendered = renderMedia(p.version, p.targetDuration, outSeq, discSeq, outSegs);
            lastGoodPlaylist = rendered;
            return rendered;
        }

        public synchronized int lastAlignDropped() {
            return lastAlignDropped;
        }

        public synchronized long lastAlignDeltaMs() {
            return lastAlignDeltaMs;
        }

        public synchronized long lastEndPdtMs() {
            return lastEndPdtMs;
        }

        /**
         * Number of leading segments of {@code p} that end at or before the wall-clock end of the last
         * served segment (within tolerance), so the new source continues where the old one stopped
         * instead of jumping a few seconds. Returns 0 when nothing should be dropped and -1 when
         * timestamps are missing or alignment would leave too few segments.
         */
        static int alignDropCount(Parsed p, long lastEndPdtMs) {
            if (p.segments.isEmpty() || lastEndPdtMs <= 0) return -1;
            int drop = 0;
            for (int i = 0; i < p.segments.size(); i++) {
                long start = segmentStartPdt(p, i);
                if (start <= 0) return -1;
                // segment already covered if it starts before the previous end (minus tolerance)
                if (start < lastEndPdtMs - PDT_TOLERANCE_MS) drop = i + 1;
                else break;
            }
            if (p.segments.size() - drop < MIN_ALIGNED_SEGMENTS) return -1;
            return drop;
        }

        /** Wall-clock start of segment {@code index}, carrying PROGRAM-DATE-TIME forward by durations. */
        static long segmentStartPdt(Parsed p, int index) {
            long t = -1;
            for (int i = 0; i <= index && i < p.segments.size(); i++) {
                long own = parsePdtMs(p.segments.get(i).pdt);
                if (own > 0) t = own;
                else if (t > 0 && i > 0) t += durationMs(p.segments.get(i - 1).extinf);
                if (i == index) return t;
            }
            return -1;
        }

        static long segmentEndPdt(Parsed p) {
            int last = p.segments.size() - 1;
            long start = segmentStartPdt(p, last);
            if (start <= 0) return -1;
            return start + durationMs(p.segments.get(last).extinf);
        }

        public synchronized String lastGoodPlaylist() {
            return lastGoodPlaylist;
        }

        public synchronized long lastOutSeq() {
            return lastOutSeq;
        }

        public synchronized int discontinuitySeq() {
            return discSeq;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Minimum live segments a stripped fallback must have before it replaces the last clean playlist. */
    public static final int MIN_STRIPPED_SEGMENTS = 3;

    /** True when a stripped fallback is too short to play and the last clean playlist should be held. */
    public static boolean holdLastCleanInsteadOfStripped(String stripped) {
        return stripped == null || segmentCount(stripped) < MIN_STRIPPED_SEGMENTS;
    }

    /** True while full backup probes are cooling down after every backup was ad-laden. */
    public static boolean probeCoolingDown(long nowMs, long lastExhaustedAtMs, long cooldownMs) {
        return lastExhaustedAtMs != 0 && nowMs - lastExhaustedAtMs < cooldownMs;
    }

    /** Parses an #EXT-X-PROGRAM-DATE-TIME line (ISO-8601 UTC) to epoch ms, or -1. */
    public static long parsePdtMs(String pdtLine) {
        if (pdtLine == null) return -1;
        String v = pdtLine.trim();
        int colon = v.indexOf(':');
        if (v.startsWith("#") && colon >= 0) v = v.substring(colon + 1).trim();
        if (v.length() < 19) return -1;
        try {
            int year = Integer.parseInt(v.substring(0, 4));
            int mon = Integer.parseInt(v.substring(5, 7));
            int day = Integer.parseInt(v.substring(8, 10));
            int hh = Integer.parseInt(v.substring(11, 13));
            int mm = Integer.parseInt(v.substring(14, 16));
            int ss = Integer.parseInt(v.substring(17, 19));
            int ms = 0;
            int pos = 19;
            if (pos < v.length() && v.charAt(pos) == '.') {
                int e = pos + 1;
                while (e < v.length() && Character.isDigit(v.charAt(e))) e++;
                String frac = (v.substring(pos + 1, e) + "000").substring(0, 3);
                ms = Integer.parseInt(frac);
                pos = e;
            }
            long days = daysFromCivil(year, mon, day);
            long secs = days * 86_400L + hh * 3600L + mm * 60L + ss;
            // timezone offset, default UTC
            if (pos < v.length() && (v.charAt(pos) == '+' || v.charAt(pos) == '-')) {
                int sign = v.charAt(pos) == '-' ? -1 : 1;
                String off = v.substring(pos + 1).replace(":", "");
                if (off.length() >= 4) {
                    int oh = Integer.parseInt(off.substring(0, 2));
                    int om = Integer.parseInt(off.substring(2, 4));
                    secs -= sign * (oh * 3600L + om * 60L);
                }
            }
            return secs * 1000L + ms;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static long daysFromCivil(int y, int m, int d) {
        y -= m <= 2 ? 1 : 0;
        long era = (y >= 0 ? y : y - 399) / 400;
        long yoe = y - era * 400;
        long doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
        long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        return era * 146_097 + doe - 719_468;
    }

    static long durationMs(String extinf) {
        if (extinf == null) return 0;
        try {
            String v = extinf.substring(extinf.indexOf(':') + 1);
            int comma = v.indexOf(',');
            if (comma >= 0) v = v.substring(0, comma);
            return Math.round(Double.parseDouble(v.trim()) * 1000.0);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * Whether a clean alternate player type may replace the signed-in primary at startup.
     * Never for subscriber-only streams; the alternate must offer the same top height and be ad-free.
     */
    public static boolean useCleanPrimary(boolean subOnly, boolean altFailed, boolean altHasAds,
                                          int altTopHeight, int signedTopHeight) {
        if (subOnly || altFailed || altHasAds) return false;
        if (altTopHeight <= 0) return false;
        return signedTopHeight <= 0 || altTopHeight >= signedTopHeight;
    }

    public static final int PREWARM_USE = 0, PREWARM_PROBE = 1;

    /** Pre-warmed backup is used directly only if it was fetched and is clean; otherwise probe. */
    public static int prewarmDecision(boolean haveWarm, boolean fetchFailed, boolean warmHasAds) {
        if (!haveWarm || fetchFailed || warmHasAds) return PREWARM_PROBE;
        return PREWARM_USE;
    }

    /** One backup player_type + platform + auth-mode candidate for parallel probing. */
    public static final class BackupCandidate {
        public final String playerType;
        public final String platform;
        public final boolean useAuth;

        public BackupCandidate(String playerType, String platform, boolean useAuth) {
            this.playerType = playerType;
            this.platform = platform;
            this.useAuth = useAuth;
        }

        public String label() {
            return playerType + "@" + platform + (useAuth ? "[auth]" : "[anon]");
        }
    }

    /**
     * Ordered backup candidates. Full-quality types come before 480p/360p types so HD wins when
     * clean, while signed-in low-res types (picture-by-picture@web[auth], autoplay@android[auth])
     * are probed in the same parallel batch so mid-rolls are still bypassed when all full-quality
     * types carry ads.
     */
    public static List<BackupCandidate> backupCandidates(boolean hasOAuth, boolean subOnly) {
        List<BackupCandidate> out = new ArrayList<>();
        if (hasOAuth && subOnly) {
            String[][] all = {
                    {"site", "android"}, {"site", "ps4"}, {"popout", "web"}, {"embed", "web"},
                    {"site", "ps5"}, {"frontpage", "web"}, {"mobile_web", "web"},
                    {"picture-by-picture", "web"}, {"picture-by-picture", "android"},
                    {"autoplay", "android"}, {"thunderdome", "web"},
            };
            for (String[] c : all) out.add(new BackupCandidate(c[0], c[1], true));
            return out;
        }
        if (hasOAuth) {
            // High-priority full-quality signed-in backups
            out.add(new BackupCandidate("site", "android", true));
            out.add(new BackupCandidate("site", "ps4", true));
        }
        // Full-quality signed-out backups
        String[][] anonHigh = {
                {"site", "ps4"}, {"site", "android"}, {"popout", "web"}, {"embed", "web"},
                {"site", "ps5"}, {"frontpage", "web"}, {"mobile_web", "web"},
        };
        for (String[] c : anonHigh) out.add(new BackupCandidate(c[0], c[1], false));
        if (hasOAuth) {
            // High-success signed-in 360p mid-roll backups
            out.add(new BackupCandidate("picture-by-picture", "web", true));
            out.add(new BackupCandidate("picture-by-picture", "android", true));
            out.add(new BackupCandidate("autoplay", "android", true));
        }
        // Low-res signed-out backups
        String[][] anonLow = {
                {"thunderdome", "web"}, {"picture-by-picture", "web"},
                {"autoplay", "android"}, {"picture-by-picture", "android"},
        };
        for (String[] c : anonLow) out.add(new BackupCandidate(c[0], c[1], false));
        return out;
    }

    /**
     * Last-resort fallback selection when all backups carry ads. Returns a clean playlist to serve
     * (either {@code lastGood} when {@code stripped} is too short, or {@code stripped}), or
     * {@code null} when zero clean segments exist so the proxy returns HTTP 503 instead of leaking
     * raw ad segments to the player.
     */
    public static String selectAdFallback(String stripped, String lastGood) {
        if (holdLastCleanInsteadOfStripped(stripped)) {
            if (lastGood != null && segmentCount(lastGood) > 0) return lastGood;
        }
        if (stripped != null && segmentCount(stripped) > 0) return stripped;
        if (lastGood != null && segmentCount(lastGood) > 0) return lastGood;
        return null;
    }

    /**
     * Slices the newest {@code maxSegments} segments from an actively recording Twitch archive VOD
     * playlist into a live media playlist with absolute segment/map URIs. Returns null if the VOD
     * has ended (#EXT-X-ENDLIST), carries ads, has no segments, or its newest PDT is older than
     * {@code maxBehindMs}.
     */
    public static String buildLiveVodWindow(String vodM3u8, String playlistUrl, long nowMs,
                                            long maxBehindMs, int maxSegments) {
        if (vodM3u8 == null || vodM3u8.isEmpty() || playlistUrl == null) return null;
        if (vodM3u8.contains("#EXT-X-ENDLIST") || hasStitchedAd(vodM3u8)) return null;
        Parsed p = parseMedia(vodM3u8);
        if (p.segments.isEmpty()) return null;
        long endPdt = PlaylistRewriter.segmentEndPdt(p);
        if (endPdt > 0 && nowMs > 0 && maxBehindMs > 0 && (nowMs - endPdt) > maxBehindMs) {
            return null;
        }
        int keep = Math.max(1, maxSegments);
        int first = Math.max(0, p.segments.size() - keep);
        java.net.URL base;
        try {
            base = new java.net.URL(playlistUrl);
        } catch (java.net.MalformedURLException e) {
            return null;
        }
        List<Segment> out = new ArrayList<>(p.segments.size() - first);
        for (int i = first; i < p.segments.size(); i++) {
            Segment s = p.segments.get(i);
            if (s.isAd) return null;
            String segUrl = resolveUrl(base, s.url);
            String mapUrl = s.mapUri != null ? resolveUrl(base, s.mapUri) : null;
            out.add(new Segment(s.pdt, s.extinf, segUrl, mapUrl, s.discontinuityBefore, false));
        }
        return renderMedia(p.version, p.targetDuration, p.mediaSeq + first, p.discontinuitySeq, out);
    }

    private static String resolveUrl(java.net.URL base, String ref) {
        if (ref == null || ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        try {
            return new java.net.URL(base, ref).toString();
        } catch (java.net.MalformedURLException e) {
            return ref;
        }
    }

    /** Split-view audio: which of the two side-by-side live streams is audible. */
    public static final class SplitAudio {
        public static final int LEFT = 0, RIGHT = 1, BOTH = 2;

        private SplitAudio() {
        }

        /** Left -> Right -> Both -> Left. */
        public static int next(int mode) {
            return mode == LEFT ? RIGHT : mode == RIGHT ? BOTH : LEFT;
        }

        public static float leftVolume(int mode) {
            return mode == RIGHT ? 0f : 1f;
        }

        public static float rightVolume(int mode) {
            return mode == LEFT ? 0f : 1f;
        }

        public static String label(int mode) {
            return mode == RIGHT ? "Audio: Right only" : mode == BOTH ? "Audio: Both" : "Audio: Left only";
        }
    }
}

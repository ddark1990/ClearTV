package com.goomero.cleartv.tv;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * On-device loopback HLS proxy (127.0.0.1:<ephemeralPort>) that intercepts Twitch media playlists,
 * detects stitched pre-roll and mid-roll ads, probes clean backup player_types (vaft strategy),
 * and splices ad-free segments with continuous EXT-X-MEDIA-SEQUENCE / EXT-X-DISCONTINUITY for ExoPlayer.
 */
public final class TwitchAdBlockProxy {
    static final String TAG = "CTV.TwitchAdBlock";
    static final String CLIENT_ID = "kimne78kx3ncx6brgo4mv6wki5h1ko";
    static final String CLIENT_ID_TV = "ue6666qo983tsx6so1t0vnawi233wa";
    private static final String GQL_URL = "https://gql.twitch.tv/gql";
    private static final String PAT_HASH = "ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9";
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    // Live VOD recording fallback timing (used when every live backup carries ads).
    private static final long LIVE_REC_KEEP_MS = 10 * 60_000L;
    private static final long LIVE_REC_RETRY_MS = 60_000L;
    private static final long LIVE_REC_READ_MS = 4_000L;
    private static final long LIVE_REC_MAX_BEHIND_MS = 90_000L;

    private static final Map<String, TwitchAdBlockProxy> ACTIVE =
            Collections.synchronizedMap(new HashMap<String, TwitchAdBlockProxy>());
    private static final Random RNG = new SecureRandom();

    private final String channel;
    private final String deviceId;
    private final String oauthToken;
    private volatile boolean subOnly;
    private final ServerSocket server;
    private final String baseUrl;
    private final String masterUrl;
    private final ExecutorService pool;
    private List<TwitchHls.Variant> mainVariants;
    private String rewrittenMaster;
    private String primaryLabel = "site@web";
    private volatile Thread prewarmThread;
    private volatile String warmLabel;
    private volatile String warmUrl;
    private volatile long warmAt;
    static final long PREWARM_REFRESH_MS = 11 * 60_000L;
    private final Object vodLock = new Object();
    private List<TwitchHls.Variant> liveRecVariants;
    private long liveRecLookedUpAt;
    private String liveRecCachedUrl;
    private String liveRecCachedM3u8;
    private long liveRecReadAt;
    private final Map<Integer, TwitchHls.PlaylistRewriter> rewriters = new HashMap<>();

    private volatile boolean running = true;
    private volatile String adStatus;
    private volatile boolean pendingAlignLog;

    // Synchronized ad-break state shared across variant polls
    private final Object adLock = new Object();
    private boolean seenCleanMain;
    private boolean inAdBreak;
    private int cleanMainStreak;
    private String activeBackupLabel;
    private String activeBackupUrl;
    private String activeBackupRes;
    private int activeBackupHeight;
    private long lastAdLogAt;
    private long lastExhaustedAt;
    private final java.util.concurrent.atomic.AtomicBoolean probeRunning = new java.util.concurrent.atomic.AtomicBoolean();
    /** Stay under FastLoad's 2.5 s playlist read timeout so ExoPlayer does not abort the poll. */
    static final long PROBE_BUDGET_MS = 1_600;
    static final long PROBE_COOLDOWN_MS = 7_000;

    private TwitchAdBlockProxy(String channel, String oauthToken) throws IOException {
        this.channel = channel.toLowerCase(Locale.ROOT).trim();
        this.deviceId = randomHex(32);
        this.oauthToken = oauthToken == null ? "" : oauthToken.trim();

        // Fetch main master playlist (site@web) before binding so offline channels fail immediately
        String mainMaster = fetchMainMaster(this.channel, "site", "web", this.deviceId);
        List<TwitchHls.Variant> vars = TwitchHls.parseMasterVariants(mainMaster);
        if (vars.isEmpty()) {
            throw new IOException("Channel is offline or has no playable stream.");
        }
        this.mainVariants = vars;

        this.server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        int port = this.server.getLocalPort();
        this.baseUrl = "http://127.0.0.1:" + port;
        this.masterUrl = this.baseUrl + "/master.m3u8";
        this.rewrittenMaster = TwitchHls.rewriteMaster(mainMaster, this.baseUrl);
        tryCleanPrimary(vars);
        this.pool = Executors.newCachedThreadPool();

        Thread acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "ctv-twitch-proxy-" + this.channel);
        acceptThread.setDaemon(true);
        acceptThread.start();

        Log.i(TAG, "proxy started for " + this.channel + " on 127.0.0.1:" + port
                + " (variants=" + mainVariants.size() + ", top=" + mainVariants.get(0).label()
                + ", primary=" + primaryLabel + ")");
        startPrewarm();
    }

    /** Starts a fresh proxy for {@code channel} (stopping any previous proxy) and returns its master URL. */
    public static String start(String channel) throws IOException {
        return start(channel, null);
    }

    /** Starts a fresh proxy with optional user OAuth token (unlocks sub-only & Turbo while preserving ad-block). */
    public static String start(String channel, String oauthToken) throws IOException {
        stopAll();
        TwitchAdBlockProxy p = new TwitchAdBlockProxy(channel, oauthToken);
        ACTIVE.put(p.masterUrl, p);
        return p.masterUrl;
    }

    /**
     * Starts another proxy for a second live channel (split view) without stopping the proxies already running.
     * Stop it with {@link #stopForUrl} when the second stream closes.
     */
    public static String startAdditional(String channel, String oauthToken) throws IOException {
        TwitchAdBlockProxy p = new TwitchAdBlockProxy(channel, oauthToken);
        ACTIVE.put(p.masterUrl, p);
        return p.masterUrl;
    }

    /** Number of proxies currently running (tests and diagnostics). */
    public static int activeCount() {
        return ACTIVE.size();
    }

    /** Stops the proxy associated with {@code hlsUrl}, if any. */
    public static void stopForUrl(String hlsUrl) {
        if (hlsUrl == null) return;
        TwitchAdBlockProxy p = ACTIVE.remove(hlsUrl);
        if (p != null) p.stop();
    }

    /** Stops all active proxies. */
    public static void stopAll() {
        List<TwitchAdBlockProxy> copy;
        synchronized (ACTIVE) {
            copy = new ArrayList<>(ACTIVE.values());
            ACTIVE.clear();
        }
        for (TwitchAdBlockProxy p : copy) p.stop();
    }

    /** Returns a short status string while an ad break is being bypassed, or null when clean. */
    public static String statusForUrl(String hlsUrl) {
        if (hlsUrl == null) return null;
        TwitchAdBlockProxy p = ACTIVE.get(hlsUrl);
        return p == null ? null : p.adStatus;
    }

    private void stop() {
        if (!running) return;
        running = false;
        adStatus = null;
        try {
            server.close();
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
        Thread w = prewarmThread;
        if (w != null) w.interrupt();
        prewarmThread = null;
        Log.i(TAG, "proxy stopped for " + channel);
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                s.setSoTimeout(10_000);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(s);
                    }
                });
            } catch (IOException e) {
                if (running) Log.w(TAG, "accept error: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket s) {
        try (Socket sock = s;
             BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
             OutputStream out = sock.getOutputStream()) {
            String reqLine = in.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            // Drain headers
            String h;
            while ((h = in.readLine()) != null && !h.isEmpty()) {
                // ignore
            }
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                sendResponse(out, 400, "text/plain", "Bad Request");
                return;
            }
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            if ("/master.m3u8".equals(path)) {
                sendResponse(out, 200, "application/vnd.apple.mpegurl", rewrittenMaster);
            } else if (path.startsWith("/media/") && path.endsWith(".m3u8")) {
                String idxStr = path.substring("/media/".length(), path.length() - ".m3u8".length());
                int idx;
                try {
                    idx = Integer.parseInt(idxStr);
                } catch (NumberFormatException e) {
                    sendResponse(out, 404, "text/plain", "Not Found");
                    return;
                }
                if (idx < 0 || idx >= mainVariants.size()) {
                    sendResponse(out, 404, "text/plain", "Not Found");
                    return;
                }
                String body = serveMediaPlaylist(idx);
                if (body == null) {
                    sendResponse(out, 503, "text/plain", "Blocking ad, retry");
                } else {
                    sendResponse(out, 200, "application/vnd.apple.mpegurl", body);
                }
            } else {
                sendResponse(out, 404, "text/plain", "Not Found");
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "client error for " + channel + ": " + e.getMessage());
        }
    }

    private String serveMediaPlaylist(int variantIdx) throws IOException {
        TwitchHls.Variant mainVar = mainVariants.get(variantIdx);
        TwitchHls.PlaylistRewriter rewriter;
        synchronized (rewriters) {
            rewriter = rewriters.get(variantIdx);
            if (rewriter == null) {
                rewriter = new TwitchHls.PlaylistRewriter();
                rewriters.put(variantIdx, rewriter);
            }
        }

        long pollStart = System.currentTimeMillis();
        String mainM3u8 = httpGet(mainVar.url);
        boolean hasAd = TwitchHls.hasStitchedAd(mainM3u8);

        if (!hasAd) {
            synchronized (adLock) {
                if (inAdBreak) {
                    cleanMainStreak++;
                    if (cleanMainStreak < 2 && activeBackupUrl != null) {
                        // Hold backup for one extra poll to avoid boundary flapping
                        try {
                            String bkp = httpGet(activeBackupUrl);
                            if (!TwitchHls.hasStitchedAd(bkp)) {
                                return rewriter.rewrite(bkp, activeBackupLabel);
                            }
                        } catch (IOException ignored) {
                        }
                    }
                    Log.i(TAG, "ad break ended on " + channel + ", returning to main (" + mainVar.label() + ")");
                    pendingAlignLog = true;
                    inAdBreak = false;
                    cleanMainStreak = 0;
                    activeBackupLabel = null;
                    activeBackupUrl = null;
                    activeBackupRes = null;
                    activeBackupHeight = 0;
                    lastExhaustedAt = 0;
                    adStatus = null;
                }
                seenCleanMain = true;
            }
            String outMain = rewriter.rewrite(mainM3u8, "main");
            if (pendingAlignLog) {
                pendingAlignLog = false;
                Log.i(TAG, "returned to main on " + channel + alignNote(rewriter));
            }
            return outMain;
        }

        // Ad detected on main playlist!
        String breakKind;
        boolean newlyDetected;
        String cachedUrl;
        String cachedLabel;
        synchronized (adLock) {
            breakKind = seenCleanMain ? "midroll" : "preroll";
            newlyDetected = !inAdBreak;
            inAdBreak = true;
            cleanMainStreak = 0;
            cachedUrl = activeBackupUrl;
            cachedLabel = activeBackupLabel;
        }

        if (newlyDetected) {
            List<String> sigs = TwitchHls.matchedAdSignifiers(mainM3u8);
            Log.i(TAG, "ad detected (" + breakKind + ") on " + channel + " [markers=" + sigs + "]");
        }

        // 1. Try active cached backup first if we already found a clean one for this break
        if (cachedUrl != null && cachedLabel != null) {
            try {
                String bkpM3u8 = httpGet(cachedUrl);
                if (!TwitchHls.hasStitchedAd(bkpM3u8)) {
                    String out = rewriter.rewrite(bkpM3u8, cachedLabel);
                    Log.i(TAG, "pinned backup " + cachedLabel + " refresh on " + channel + " in "
                            + (System.currentTimeMillis() - pollStart) + " ms, segments=" + TwitchHls.segmentCount(out));
                    return out;
                }
                Log.i(TAG, "cached backup " + cachedLabel + " became ad-laden on " + channel + ", re-probing");
                synchronized (adLock) {
                    activeBackupUrl = null;
                    activeBackupLabel = null;
                }
            } catch (IOException e) {
                Log.w(TAG, "cached backup " + cachedLabel + " failed: " + e.getMessage());
                synchronized (adLock) {
                    activeBackupUrl = null;
                    activeBackupLabel = null;
                }
            }
        }

        // 1b. Pre-warmed backup: one media-playlist GET, no cold parallel probe.
        String warm = warmUrl;
        String warmName = warmLabel;
        if (warm != null && warmName != null && System.currentTimeMillis() - warmAt < PREWARM_REFRESH_MS + 120_000L) {
            long t0 = System.currentTimeMillis();
            boolean failed = false;
            boolean ads = false;
            String warmM3u8 = null;
            try {
                warmM3u8 = httpGet(warm);
                ads = TwitchHls.hasStitchedAd(warmM3u8);
            } catch (IOException e) {
                failed = true;
            }
            if (TwitchHls.prewarmDecision(true, failed, ads) == TwitchHls.PREWARM_USE) {
                synchronized (adLock) {
                    activeBackupLabel = warmName;
                    activeBackupUrl = warm;
                    adStatus = "Bypassing ad";
                }
                String out = rewriter.rewrite(warmM3u8, warmName);
                Log.i(TAG, "pre-warmed backup " + warmName + " used on " + channel + " in "
                        + (System.currentTimeMillis() - t0) + " ms (poll "
                        + (System.currentTimeMillis() - pollStart) + " ms), segments=" + TwitchHls.segmentCount(out)
                        + alignNote(rewriter));
                return out;
            }
            Log.i(TAG, "pre-warmed backup " + warmName + " " + (failed ? "failed" : "ad-laden") + " on " + channel
                    + ", falling back to parallel probe");
            warmUrl = null;
        }

        // 2. Probe backup player_types in parallel, but never hold the playlist response past the
        // player's ~2.5 s playlist timeout. If every backup is still ad-laden, answer with the fallback
        // now and keep probing in the background on a short cooldown.
        long nowProbe = System.currentTimeMillis();
        boolean cooling;
        synchronized (adLock) {
            cooling = TwitchHls.probeCoolingDown(nowProbe, lastExhaustedAt, PROBE_COOLDOWN_MS);
        }
        if (cooling) {
            // Do not probe again until the cooldown ends: repeated full probes kept the TV busy
            // every few seconds while every backup carried ads.
        } else if (lastExhaustedOnce()) {
            // Cooldown elapsed: probe in the background so this playlist response is not delayed.
            synchronized (adLock) {
                lastExhaustedAt = System.currentTimeMillis();
            }
            startBackgroundProbe(mainVar, rewriter);
        } else {
            ProbeHit hit = probeBackupsParallel(mainVar, PROBE_BUDGET_MS);
            if (hit != null) {
                String out = rewriter.rewrite(hit.m3u8, hit.label);
                Log.i(TAG, "cold probe backup " + hit.label + " on " + channel + " in "
                        + (System.currentTimeMillis() - pollStart) + " ms" + alignNote(rewriter));
                return out;
            }
            synchronized (adLock) {
                lastExhaustedAt = System.currentTimeMillis();
            }
        }

        // 3. Live VOD recording fallback (signed-out archive of the running stream, zero stitched ads)
        String vodOut = tryServeLiveRecording(mainVar, rewriter, pollStart);
        if (vodOut != null) {
            synchronized (adLock) {
                adStatus = "Bypassing ad · VOD";
            }
            return vodOut;
        }

        // 4. Last-resort fallback: all live backups & VOD unavailable -> strip ad segments (NEVER serve raw ad playlist)
        long now = System.currentTimeMillis();
        synchronized (adLock) {
            adStatus = "Blocking ad";
            if (now - lastAdLogAt > 10_000) {
                lastAdLogAt = now;
                Log.w(TAG, "all backup player_types ad-laden on " + channel + "; stripping ad segments");
            }
        }
        String stripped = TwitchHls.stripAdSegments(mainM3u8);
        String chosen = TwitchHls.selectAdFallback(stripped, rewriter.lastGoodPlaylist());
        if (chosen == null) {
            Log.w(TAG, "zero clean segments on " + channel + " (no prior clean playlist); returning HTTP 503 to block ad");
            return null;
        }
        if (chosen.equals(rewriter.lastGoodPlaylist())) return chosen;
        return rewriter.rewrite(chosen, "stripped");
    }


    private static final class ProbeHit {
        final String label;
        final String url;
        final String m3u8;
        final TwitchHls.Variant chosen;
        ProbeHit(String label, TwitchHls.Variant chosen, String m3u8) {
            this.label = label;
            this.chosen = chosen;
            this.url = chosen.url;
            this.m3u8 = m3u8;
        }
    }

    private boolean lastExhaustedOnce() {
        synchronized (adLock) {
            return lastExhaustedAt != 0;
        }
    }

    private void startBackgroundProbe(final TwitchHls.Variant mainVar, final TwitchHls.PlaylistRewriter rewriter) {
        if (!probeRunning.compareAndSet(false, true)) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ProbeHit hit = probeBackupsParallel(mainVar, 8_000);
                    if (hit == null) {
                        synchronized (adLock) {
                            lastExhaustedAt = System.currentTimeMillis();
                        }
                    }
                } finally {
                    probeRunning.set(false);
                }
            }
        }, "ctv-twitch-probe");
        t.setDaemon(true);
        t.start();
    }

    /** Probes both signed-in and signed-out backup player types at once and returns the highest-priority clean stream, or null. */
    private ProbeHit probeBackupsParallel(final TwitchHls.Variant mainVar, long budgetMs) {
        final List<TwitchHls.BackupCandidate> cands = TwitchHls.backupCandidates(!oauthToken.isEmpty(), subOnly);
        final String freshDev = randomHex(32);
        ExecutorService ex = Executors.newFixedThreadPool(cands.size());
        ExecutorCompletionService<ProbeHit> ecs = new ExecutorCompletionService<>(ex);
        final ProbeHit[] byPriority = new ProbeHit[cands.size()];
        try {
            for (int i = 0; i < cands.size(); i++) {
                final TwitchHls.BackupCandidate cand = cands.get(i);
                ecs.submit(new java.util.concurrent.Callable<ProbeHit>() {
                    @Override
                    public ProbeHit call() {
                        String label = cand.label();
                        try {
                            String tok = cand.useAuth ? oauthToken : null;
                            String bkpMaster = fetchUsherMaster(channel, cand.playerType, cand.platform, freshDev, tok);
                            List<TwitchHls.Variant> bkpVars = TwitchHls.parseMasterVariants(bkpMaster);
                            TwitchHls.Variant chosen = TwitchHls.pickBestVariant(bkpVars, mainVar.height);
                            if (chosen == null) {
                                Log.i(TAG, "trying backup " + label + " on " + channel + "... no variants");
                                return null;
                            }
                            String bkpM3u8 = httpGet(chosen.url);
                            if (!TwitchHls.hasStitchedAd(bkpM3u8)) {
                                Log.i(TAG, "trying backup " + label + " on " + channel + "... CLEAN (" + chosen.label()
                                        + ")! Splicing into stream.");
                                return new ProbeHit(label, chosen, bkpM3u8);
                            }
                            TwitchHls.Variant lower = findCleanLowerVariant(bkpVars, chosen);
                            if (lower != null) {
                                String lowM3u8 = httpGet(lower.url);
                                if (!TwitchHls.hasStitchedAd(lowM3u8)) {
                                    Log.i(TAG, "trying backup " + label + " on " + channel + "... matched rendition ad-laden, lower rendition CLEAN ("
                                            + lower.label() + ")! Splicing into stream.");
                                    return new ProbeHit(label, lower, lowM3u8);
                                }
                            }
                            Log.i(TAG, "trying backup " + label + " on " + channel + "... ad-laden ("
                                    + TwitchHls.matchedAdSignifiers(bkpM3u8) + ")");
                        } catch (IOException e) {
                            Log.i(TAG, "trying backup " + label + " on " + channel + "... failed (" + e.getMessage() + ")");
                        }
                        return null;
                    }
                });
            }
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
            for (int n = 0; n < cands.size(); n++) {
                long left = deadline - System.nanoTime();
                if (left <= 0) break;
                Future<ProbeHit> f = ecs.poll(left, TimeUnit.NANOSECONDS);
                if (f == null) break;
                try {
                    ProbeHit hit = f.get();
                    if (hit != null) {
                        for (int i = 0; i < cands.size(); i++) {
                            if (cands.get(i).label().equals(hit.label)) {
                                byPriority[i] = hit;
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            ex.shutdownNow();
        }
        for (ProbeHit hit : byPriority) {
            if (hit != null) {
                synchronized (adLock) {
                    activeBackupLabel = hit.label;
                    activeBackupUrl = hit.url;
                    activeBackupRes = hit.chosen.label();
                    activeBackupHeight = hit.chosen.height;
                    lastExhaustedAt = 0;
                    adStatus = hit.chosen.height > 0 ? ("Bypassing ad · " + hit.chosen.height + "p") : "Bypassing ad";
                }
                return hit;
            }
        }
        return null;
    }

    /**
     * Highest rendition below {@code chosen} whose media playlist is currently ad-free, or null.
     * At most two lower renditions are checked so the probe stays inside the refresh budget.
     */
    private TwitchHls.Variant findCleanLowerVariant(List<TwitchHls.Variant> vars, TwitchHls.Variant chosen) {
        List<TwitchHls.Variant> lower = new ArrayList<>();
        for (TwitchHls.Variant v : vars) {
            if (v.height > 0 && v.height < chosen.height && !v.url.equals(chosen.url)) lower.add(v);
        }
        Collections.sort(lower, new java.util.Comparator<TwitchHls.Variant>() {
            @Override
            public int compare(TwitchHls.Variant a, TwitchHls.Variant b) {
                return Integer.compare(b.height, a.height);
            }
        });
        int checked = 0;
        for (TwitchHls.Variant v : lower) {
            if (checked++ >= 2) break;
            try {
                if (!TwitchHls.hasStitchedAd(httpGet(v.url))) return v;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String alignNote(TwitchHls.PlaylistRewriter r) {
        int d = r.lastAlignDropped();
        if (d < 0) return ", pdt align=none";
        return ", pdt align dropped=" + d + " delta=" + r.lastAlignDeltaMs() + " ms";
    }

    private static int topHeight(List<TwitchHls.Variant> vars) {
        int h = 0;
        for (TwitchHls.Variant v : vars) h = Math.max(h, v.height);
        return h;
    }

    /**
     * For streams that are not subscriber-only, serve the master from a player type that usually
     * carries no ads (site@ps4) when it offers the same top quality and its top rendition is clean.
     * Otherwise keep the signed-in site@web master.
     */
    private void tryCleanPrimary(List<TwitchHls.Variant> signedVars) {
        if (subOnly) {
            Log.i(TAG, "primary stays site@web on " + channel + " (subscriber-only)");
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            String alt = fetchUsherMaster(channel, "site", "ps4", randomHex(32), null);
            List<TwitchHls.Variant> altVars = TwitchHls.parseMasterVariants(alt);
            boolean failed = altVars.isEmpty();
            boolean ads = false;
            if (!failed) {
                TwitchHls.Variant top = TwitchHls.pickBestVariant(altVars, 0);
                ads = top == null || TwitchHls.hasStitchedAd(httpGet(top.url));
            }
            if (subOnly || !TwitchHls.useCleanPrimary(subOnly, failed, ads, topHeight(altVars), topHeight(signedVars))) {
                Log.i(TAG, "clean primary site@ps4 not used on " + channel + " (failed=" + failed + ", ads=" + ads
                        + ", subOnly=" + subOnly + ", top=" + topHeight(altVars) + " vs " + topHeight(signedVars)
                        + "), keeping site@web");
                return;
            }
            this.mainVariants = altVars;
            this.rewrittenMaster = TwitchHls.rewriteMaster(alt, this.baseUrl);
            this.primaryLabel = "site@ps4";
            Log.i(TAG, "clean primary site@ps4 on " + channel + " top=" + topHeight(altVars) + "p in "
                    + (System.currentTimeMillis() - t0) + " ms");
        } catch (Exception e) {
            Log.i(TAG, "clean primary site@ps4 failed on " + channel + " (" + e.getMessage() + "), keeping site@web");
        }
    }

    /** Keeps one backup media playlist URL warm so an ad break can switch with a single GET. */
    private void startPrewarm() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        refreshWarm();
                    } catch (Throwable ignored) {
                    }
                    try {
                        Thread.sleep(PREWARM_REFRESH_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "ctv-twitch-prewarm-" + channel);
        t.setDaemon(true);
        prewarmThread = t;
        t.start();
    }

    private void refreshWarm() {
        List<TwitchHls.BackupCandidate> picks = new ArrayList<>();
        if (!oauthToken.isEmpty()) {
            picks.add(new TwitchHls.BackupCandidate("site", "android", true));
            picks.add(new TwitchHls.BackupCandidate("picture-by-picture", "web", true));
        }
        if ("site@ps4".equals(primaryLabel)) {
            picks.add(new TwitchHls.BackupCandidate("popout", "web", false));
        } else {
            picks.add(new TwitchHls.BackupCandidate("site", "ps4", false));
        }
        int target = topHeight(mainVariants);
        for (TwitchHls.BackupCandidate cand : picks) {
            if (!running) return;
            String label = cand.label();
            long t0 = System.currentTimeMillis();
            try {
                String tok = cand.useAuth ? oauthToken : null;
                String master = fetchUsherMaster(channel, cand.playerType, cand.platform, randomHex(32), tok);
                List<TwitchHls.Variant> vars = TwitchHls.parseMasterVariants(master);
                TwitchHls.Variant chosen = TwitchHls.pickBestVariant(vars, target);
                if (chosen == null || !running) continue;
                String media = httpGet(chosen.url);
                boolean ads = TwitchHls.hasStitchedAd(media);
                Log.i(TAG, "pre-warm " + label + " on " + channel + " " + (ads ? "ad-laden" : "clean") + " ("
                        + chosen.label() + ") in " + (System.currentTimeMillis() - t0) + " ms");
                if (!ads) {
                    warmLabel = label;
                    warmUrl = chosen.url;
                    warmAt = System.currentTimeMillis();
                    return;
                }
            } catch (Exception e) {
                Log.i(TAG, "pre-warm " + label + " on " + channel + " failed (" + e.getMessage() + ")");
            }
        }
    }

    /**
     * Looks up the channel's actively recording live archive VOD (signed-out) and serves its newest
     * 4 segments as a clean live playlist when every live backup carries ads.
     */
    private String tryServeLiveRecording(TwitchHls.Variant mainVar, TwitchHls.PlaylistRewriter rewriter, long pollStart) {
        if (subOnly) return null;
        List<TwitchHls.Variant> vars = getOrFetchLiveRecordingVariants();
        if (vars == null || vars.isEmpty()) return null;
        TwitchHls.Variant chosen = TwitchHls.pickBestVariant(vars, mainVar.height);
        if (chosen == null) return null;

        long now = System.currentTimeMillis();
        String vodM3u8 = null;
        synchronized (vodLock) {
            if (chosen.url.equals(liveRecCachedUrl) && liveRecCachedM3u8 != null
                    && (now - liveRecReadAt) < LIVE_REC_READ_MS) {
                vodM3u8 = liveRecCachedM3u8;
            }
        }
        if (vodM3u8 == null) {
            try {
                vodM3u8 = httpGet(chosen.url);
                synchronized (vodLock) {
                    liveRecCachedUrl = chosen.url;
                    liveRecCachedM3u8 = vodM3u8;
                    liveRecReadAt = System.currentTimeMillis();
                }
            } catch (IOException e) {
                Log.i(TAG, "live recording playlist read failed on " + channel + ": " + e.getMessage());
                return null;
            }
        }
        String win = TwitchHls.buildLiveVodWindow(vodM3u8, chosen.url, System.currentTimeMillis(),
                LIVE_REC_MAX_BEHIND_MS, 4);
        if (win == null) return null;
        String out = rewriter.rewrite(win, "vod-archive");
        Log.i(TAG, "live recording fallback on " + channel + " (" + chosen.label() + ") in "
                + (System.currentTimeMillis() - pollStart) + " ms, segments=" + TwitchHls.segmentCount(out));
        return out;
    }

    private List<TwitchHls.Variant> getOrFetchLiveRecordingVariants() {
        long now = System.currentTimeMillis();
        synchronized (vodLock) {
            if (liveRecLookedUpAt != 0) {
                long ttl = (liveRecVariants != null && !liveRecVariants.isEmpty()) ? LIVE_REC_KEEP_MS : LIVE_REC_RETRY_MS;
                if (now - liveRecLookedUpAt < ttl) return liveRecVariants;
            }
        }
        long t0 = System.currentTimeMillis();
        List<TwitchHls.Variant> found = null;
        try {
            // Always signed-out (Helli24 v68.24.2: signed-out lookup succeeds reliably while signed-in often fails)
            String qBody = "{\"query\":\"query($login: String!) { user(login: $login) { stream { archiveVideo { id status } } } }\","
                    + "\"variables\":{\"login\":\"" + jsonEsc(channel) + "\"}}";
            String resp = httpPostJson(GQL_URL, qBody, randomHex(32), null);
            JSONObject root = new JSONObject(resp);
            JSONObject data = root.optJSONObject("data");
            JSONObject user = data != null ? data.optJSONObject("user") : null;
            JSONObject stream = user != null ? user.optJSONObject("stream") : null;
            JSONObject vid = stream != null ? stream.optJSONObject("archiveVideo") : null;
            if (vid != null && "RECORDING".equals(vid.optString("status", ""))) {
                String vodId = vid.optString("id", "");
                if (!vodId.isEmpty() && vodId.matches("\\d+")) {
                    String tokBody = "{\"operationName\":\"PlaybackAccessToken\",\"variables\":{"
                            + "\"isLive\":false,\"login\":\"\",\"isVod\":true,\"vodID\":\"" + vodId + "\","
                            + "\"playerType\":\"site\",\"platform\":\"web\""
                            + "},\"extensions\":{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"" + PAT_HASH + "\"}}}";
                    String tokResp = httpPostJson(GQL_URL, tokBody, randomHex(32), null);
                    JSONObject tData = new JSONObject(tokResp).optJSONObject("data");
                    JSONObject tok = tData != null ? tData.optJSONObject("videoPlaybackAccessToken") : null;
                    if (tok != null) {
                        String sig = tok.optString("signature", "");
                        String val = tok.optString("value", "");
                        if (!sig.isEmpty() && !val.isEmpty()) {
                            String usher = "https://usher.ttvnw.net/vod/" + vodId + ".m3u8"
                                    + "?allow_source=true&platform=web&player_backend=mediaplayer"
                                    + "&playlist_include_framerate=true&supported_codecs=avc1"
                                    + "&sig=" + URLEncoder.encode(sig, "UTF-8")
                                    + "&token=" + URLEncoder.encode(val, "UTF-8");
                            String master = httpGet(usher);
                            List<TwitchHls.Variant> all = TwitchHls.parseMasterVariants(master);
                            List<TwitchHls.Variant> clean = new ArrayList<>();
                            for (TwitchHls.Variant v : all) {
                                if (!v.url.contains("/v1/vod/")) clean.add(v);
                            }
                            if (!clean.isEmpty()) {
                                found = clean;
                                Log.i(TAG, "live recording found on " + channel + " (vod=" + vodId
                                        + ", variants=" + clean.size() + ") in " + (System.currentTimeMillis() - t0) + " ms");
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.i(TAG, "live recording lookup unavailable on " + channel + ": " + e.getMessage());
        }
        synchronized (vodLock) {
            liveRecVariants = found;
            liveRecLookedUpAt = System.currentTimeMillis();
        }
        return found;
    }

    private String fetchMainMaster(String channel, String playerType, String platform, String deviceId) throws IOException {
        boolean hasAuth = !oauthToken.isEmpty();
        if (TwitchData.shouldUseAuthForPlayback(hasAuth, false, false)) {
            try {
                return fetchUsherMaster(channel, playerType, platform, deviceId, oauthToken);
            } catch (IOException e) {
                Log.w(TAG, "authenticated main fetch failed for " + channel + ", falling back to anonymous: " + e.getMessage());
            }
        }
        return fetchUsherMaster(channel, playerType, platform, deviceId, null);
    }

    private String fetchUsherMaster(String channel, String playerType, String platform, String deviceId, String token) throws IOException {
        // 1. GQL PlaybackAccessToken (with optional user OAuth; never log token)
        String body = "{\"operationName\":\"PlaybackAccessToken\",\"variables\":{"
                + "\"isLive\":true,\"login\":\"" + jsonEsc(channel) + "\",\"isVod\":false,\"vodID\":\"\","
                + "\"playerType\":\"" + jsonEsc(playerType) + "\",\"platform\":\"" + jsonEsc(platform) + "\""
                + "},\"extensions\":{\"persistedQuery\":{\"version\":1,\"sha256Hash\":\"" + PAT_HASH + "\"}}}";
        String gqlResp = httpPostJson(GQL_URL, body, deviceId, token);
        String sig;
        String value;
        try {
            JSONObject root = new JSONObject(gqlResp);
            JSONObject data = root.optJSONObject("data");
            JSONObject tok = data != null ? data.optJSONObject("streamPlaybackAccessToken") : root.optJSONObject("streamPlaybackAccessToken");
            if (tok == null) {
                throw new IOException("no PlaybackAccessToken for " + playerType + "@" + platform);
            }
            sig = tok.optString("signature", "");
            value = tok.optString("value", "");
            if (sig.isEmpty() || value.isEmpty()) {
                throw new IOException("empty PlaybackAccessToken for " + playerType + "@" + platform);
            }
            if (TwitchData.isSubOnlyTokenValue(value)) {
                this.subOnly = true;
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("bad token JSON: " + e.getMessage());
        }

        // 2. Usher HLS master playlist
        int p = 100_000 + RNG.nextInt(900_000);
        String usher = "https://usher.ttvnw.net/api/channel/hls/" + URLEncoder.encode(channel, "UTF-8") + ".m3u8"
                + "?allow_source=true&allow_audio_only=true&fast_bread=true"
                + "&p=" + p
                + "&player_backend=mediaplayer&playlist_include_framerate=true&reassignments_supported=true"
                + "&supported_codecs=avc1"
                + "&platform=" + URLEncoder.encode(platform, "UTF-8")
                + "&player_type=" + URLEncoder.encode(playerType, "UTF-8")
                + "&sig=" + URLEncoder.encode(sig, "UTF-8")
                + "&token=" + URLEncoder.encode(value, "UTF-8");
        return httpGet(usher);
    }

    private static String httpGet(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(6_000);
        c.setReadTimeout(8_000);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "*/*");
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String txt = readAll(is);
        c.disconnect();
        if (code >= 400) throw new IOException("HTTP " + code);
        return txt;
    }

    private static String httpPostJson(String url, String json, String deviceId, String oauthToken) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(6_000);
        c.setReadTimeout(8_000);
        boolean auth = oauthToken != null && !oauthToken.isEmpty();
        c.setRequestProperty("Client-ID", auth ? CLIENT_ID_TV : CLIENT_ID);
        if (auth) c.setRequestProperty("Authorization", "OAuth " + oauthToken);
        c.setRequestProperty("X-Device-Id", deviceId);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Content-Type", "application/json");
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(bytes);
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String txt = readAll(is);
        c.disconnect();
        if (code >= 400) throw new IOException("GQL HTTP " + code);
        return txt;
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) >= 0) baos.write(buf, 0, n);
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void sendResponse(OutputStream out, int code, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String status = code == 200 ? "OK" : (code == 503 ? "Service Unavailable" : (code == 404 ? "Not Found" : "Bad Request"));
        String hdr = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + (code == 503 ? "Retry-After: 1\r\n" : "")
                + "Cache-Control: no-cache, no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String randomHex(int len) {
        final String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(chars.charAt(RNG.nextInt(chars.length())));
        return sb.toString();
    }

    private static String jsonEsc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

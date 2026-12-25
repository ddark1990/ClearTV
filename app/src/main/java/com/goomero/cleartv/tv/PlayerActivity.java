package com.goomero.cleartv.tv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;

import com.goomero.cleartv.Ui;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ClearTV's player for the native service screens: one HLS stream (or a Widevine DASH stream) full screen in
 * Media3 at the best quality the stream and TV allow ({@link Quality}), with the shared overlay and remote
 * behaviour of {@link PlayerChrome}
 * (options: quality, captions). If the stream fails and the service has a web player for the title, that
 * opens instead (inside ClearTV).
 */
@OptIn(markerClass = UnstableApi.class)
public final class PlayerActivity extends Activity {
    private static final String TAG = "CTV.Player";
    public static final String EXTRA_HLS = "hls", EXTRA_UA = "ua", EXTRA_HEADERS = "headers", EXTRA_TITLE = "title",
            EXTRA_SUBTITLE = "subtitle", EXTRA_LIVE = "live", EXTRA_ACCENT = "accent", EXTRA_SERVICE = "service",
            EXTRA_WEB = "web", EXTRA_WEB_TV = "webTv", EXTRA_DOMAINS = "domains", EXTRA_SERVICE_ID = "serviceId",
            EXTRA_PRESSED = "pressed", EXTRA_CAPTIONS = "captions", EXTRA_CAPTIONS_LABEL = "captionsLabel",
            EXTRA_DASH = "dash", EXTRA_PROGRESSIVE = "progressive", EXTRA_DRM_URL = "drmUrl", EXTRA_DRM_HEADERS = "drmHeaders";

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private TextureView surface;
    private Box box;
    private TextView status;
    private TextView adPill;
    private TwitchChatView chatView;
    private boolean chatOpen;
    private TwitchSource twitchSource;
    private volatile Boolean twitchFollowing;
    private String hlsUrl;
    private Item currentItem;
    private PlayerChrome chrome;
    private final TwitchHls.LiveRecoveryBudget liveRecovery = new TwitchHls.LiveRecoveryBudget();
    // split view: a second live Twitch stream on the right half
    private ExoPlayer player2;
    private TextureView surface2;
    private Box box2;
    private View divider;
    private LinearLayout splitRow;
    private FrameLayout rootView;
    private String hlsUrl2;
    private String leftName = "", rightName = "";
    private Item rightItem;
    private boolean splitActive;
    private int audioMode = TwitchHls.SplitAudio.LEFT;
    private final TwitchHls.LiveRecoveryBudget liveRecovery2 = new TwitchHls.LiveRecoveryBudget();
    private TextView badgeLeft, badgeRight;
    private android.widget.ScrollView splitPicker;
    private LinearLayout splitPickerList;
    private int splitGen;
    private final Runnable badgeTick = new Runnable() {
        @Override public void run() {
            if (!splitActive) return;
            updateBadges();
            main.postDelayed(this, 500);
        }
    };
    private final Runnable adStatusTick = new Runnable() {
        @Override public void run() {
            if (adPill != null && hlsUrl != null) {
                String s = TwitchAdBlockProxy.statusForUrl(hlsUrl);
                if (s != null && !s.isEmpty()) {
                    adPill.setText(s.toUpperCase(Locale.ROOT));
                    adPill.setVisibility(View.VISIBLE);
                } else {
                    adPill.setVisibility(View.GONE);
                }
            }
            main.postDelayed(this, 1000);
        }
    };
    private boolean live, triedWeb, captionsOn;
    private StallWatchdog watchdog;
    private int blwCount;
    private long blwSince;
    private int accent;
    private String serviceId = "";
    private String playError;
    private int q;
    private String loggedFormat = "";
    private long resumeMs;
    /** Captions from a caption file next to the stream (Tubi): cues sorted by start, drawn by the chrome. */
    private long[] cueStart, cueEnd;
    private String[] cueText;
    private String captionsLabel = "";
    private int lastCue = -1;
    private final Runnable cueTick = new Runnable() {
        @Override
        public void run() {
            showFileCue();
            main.postDelayed(this, 250);
        }
    };

    public static Intent intent(Context c, Source s, Source.Playback p) {
        Intent i = new Intent(c, PlayerActivity.class);
        i.putExtra(EXTRA_HLS, p.hls);
        i.putExtra(EXTRA_DASH, p.dash);
        i.putExtra(EXTRA_PROGRESSIVE, p.progressive);
        if (p.drmLicenseUrl != null) i.putExtra(EXTRA_DRM_URL, p.drmLicenseUrl);
        if (p.drmHeaders != null) i.putExtra(EXTRA_DRM_HEADERS, new HashMap<>(p.drmHeaders));
        i.putExtra(EXTRA_UA, p.userAgent);
        if (p.headers != null) i.putExtra(EXTRA_HEADERS, new HashMap<>(p.headers));
        i.putExtra(EXTRA_TITLE, p.title);
        i.putExtra(EXTRA_SUBTITLE, p.subtitle);
        i.putExtra(EXTRA_LIVE, p.live);
        i.putExtra(EXTRA_ACCENT, Ui.serviceAccent(s.accent()));
        i.putExtra(EXTRA_SERVICE, s.name());
        i.putExtra(EXTRA_SERVICE_ID, s.id());
        i.putExtra(EXTRA_WEB, p.webUrl);
        i.putExtra(EXTRA_WEB_TV, p.webTvUa);
        i.putExtra(EXTRA_DOMAINS, s.webDomains());
        if (p.captionsUrl != null) {
            i.putExtra(EXTRA_CAPTIONS, p.captionsUrl);
            i.putExtra(EXTRA_CAPTIONS_LABEL, p.captionsLabel);
        }
        return i;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        accent = in.getIntExtra(EXTRA_ACCENT, Ui.ACCENT);
        live = in.getBooleanExtra(EXTRA_LIVE, false);
        serviceId = in.getStringExtra(EXTRA_SERVICE_ID) == null ? "" : in.getStringExtra(EXTRA_SERVICE_ID);
        hlsUrl = in.getStringExtra(EXTRA_HLS);
        currentItem = Library.decode(in.getStringExtra(Launcher.EXTRA_ITEM));
        if ("twitch".equals(serviceId)) {
            twitchSource = new TwitchSource(this);
            if (twitchSource.signedIn() && currentItem != null) {
                final String login = TwitchSource.channelLogin(currentItem);
                if (!login.isEmpty()) {
                    new Thread(new Runnable() {
                        @Override public void run() {
                            try {
                                twitchFollowing = twitchSource.isFollowingChannel(login);
                            } catch (Exception ignored) {
                            }
                        }
                    }, "ctv-twitch-follow-chk").start();
                }
            }
        }
        q = Quality.get(this, serviceId);
        StartTrace.mark("player screen");
        buildUi(in.getStringExtra(EXTRA_SERVICE), in.getStringExtra(EXTRA_TITLE), in.getStringExtra(EXTRA_SUBTITLE));
        createPlayer(in);
    }

    private void buildUi(String service, String title, String subtitle) {
        Context c = this;
        FrameLayout root = new FrameLayout(c);
        root.setBackgroundColor(0xFF000000);
        rootView = root;
        box = new Box(c);
        surface = new TextureView(c);
        box.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        root.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        status = Ui.kicker(c, "Loading…", 13, Ui.V_MUTED);
        status.setPadding(Ui.dp(c, Ui.S2), Ui.dp(c, Ui.S1), Ui.dp(c, Ui.S2), Ui.dp(c, Ui.S1));
        status.setBackground(Ui.rounded(0xCC060809, Ui.dp(c, Ui.RADIUS)));
        root.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        adPill = Ui.kicker(c, "", 11, 0xFFE9D8FF);
        adPill.setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 12), Ui.dp(c, 6));
        adPill.setBackground(Ui.rounded(0xCC241240, Ui.dp(c, Ui.RADIUS)));
        adPill.setVisibility(View.GONE);
        chatView = new TwitchChatView(c);
        chatView.setVisibility(View.GONE);
        root.addView(chatView, new FrameLayout.LayoutParams(Ui.dp(c, 360), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END));

        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        pillLp.setMargins(0, Ui.dp(c, 20), Ui.dp(c, 24), 0);
        root.addView(adPill, pillLp);

        chrome = new PlayerChrome(c, root, accent, new PlayerChrome.Target() {
            @Override public boolean isLive() {
                return live || (player != null && player.isCurrentMediaItemLive());
            }
            @Override public long positionMs() {
                return player == null ? 0 : player.getCurrentPosition();
            }
            @Override public long durationMs() {
                long d = player == null ? C.TIME_UNSET : player.getDuration();
                return d == C.TIME_UNSET ? 0 : d;
            }
            @Override public boolean isPlaying() {
                return player != null && player.getPlayWhenReady();
            }
            @Override public void setPlaying(boolean play) {
                if (player != null) player.setPlayWhenReady(play);
            }
            @Override public void seekTo(long ms) {
                if (player != null) player.seekTo(ms);
            }
            @Override public void options(java.util.List<String> labels, java.util.List<Runnable> actions) {
                labels.add("Quality: " + Quality.shortLabel(q) + (loggedFormat.isEmpty() ? "" : " · " + loggedFormat));
                actions.add(new Runnable() {
                    @Override public void run() {
                        pickQuality();
                    }
                });
                if (hasCaptions()) {
                    labels.add(captionsOn ? "Captions: On · " + captionsName() : "Captions: Off");
                    actions.add(new Runnable() {
                        @Override public void run() {
                            setCaptions(!captionsOn);
                        }
                    });
                }
                if ("twitch".equals(serviceId) && currentItem != null) {
                    final String chLogin = TwitchSource.channelLogin(currentItem);
                    if (live && !chLogin.isEmpty()) {
                        if (splitActive) {
                            labels.add(splitAudioLabel());
                            actions.add(new Runnable() {
                                @Override public void run() { cycleAudio(); if (splitActive && chrome != null) chrome.options(); }
                            });
                            labels.add("Change 2nd stream");
                            actions.add(new Runnable() {
                                @Override public void run() { openSplitPicker(true); }
                            });
                            labels.add("Swap streams");
                            actions.add(new Runnable() {
                                @Override public void run() { swapSplit(); }
                            });
                            labels.add("Close 2nd stream");
                            actions.add(new Runnable() {
                                @Override public void run() { closeSplitView(); }
                            });
                        } else {
                            labels.add("Split view: Add 2nd stream");
                            actions.add(new Runnable() {
                                @Override public void run() { openSplitPicker(false); }
                            });
                        }
                        labels.add(chatOpen ? "Live Chat: On (Hide)" : "Live Chat: Off (Show)");
                        actions.add(new Runnable() {
                            @Override public void run() {
                                toggleTwitchChat(chLogin);
                            }
                        });
                        if (chatOpen && twitchSource != null && twitchSource.signedIn()) {
                            labels.add("Send Chat Message");
                            actions.add(new Runnable() {
                                @Override public void run() {
                                    promptTwitchChatSend();
                                }
                            });
                        }
                    }
                    if (twitchSource != null && twitchSource.signedIn() && !chLogin.isEmpty()) {
                        final boolean following = Boolean.TRUE.equals(twitchFollowing);
                        labels.add(following ? "Following ✓ (Unfollow)" : "+ Follow " + chLogin);
                        actions.add(new Runnable() {
                            @Override public void run() {
                                toggleTwitchFollow(chLogin, !following);
                            }
                        });
                    }
                    final boolean fav = Library.isFavorite(PlayerActivity.this, serviceId, currentItem.id);
                    labels.add(fav ? "Remove from Favorites" : "Add to Favorites");
                    actions.add(new Runnable() {
                        @Override public void run() {
                            boolean now = Library.toggleFavorite(PlayerActivity.this, serviceId, currentItem);
                            android.widget.Toast.makeText(PlayerActivity.this,
                                    now ? "Added to Twitch Favorites" : "Removed from Twitch Favorites",
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
            @Override public void exit() {
                finish();
            }
        });
        chrome.setInfo(service, title, subtitle);
        chrome.setQuality(Quality.overlayLine(q, ""));
        // progress for Continue watching, the next episode with its countdown, Skip intro from the markers
        resumeMs = Launcher.attach(this, chrome, getIntent(), serviceId);
        setContentView(root);
    }

    private boolean hasTextTracks() {
        if (player == null) return false;
        for (androidx.media3.common.Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() == C.TRACK_TYPE_TEXT && g.length > 0) return true;
        }
        return false;
    }

    /** A caption file (loaded) or a text track in the stream. */
    private boolean hasCaptions() {
        return cueStart != null || hasTextTracks();
    }

    private String captionsName() {
        return captionsLabel == null || captionsLabel.isEmpty() ? "English" : captionsLabel;
    }

    /** Turns captions on or off (remembered per service) and updates the CC chip in the controls. */
    private void setCaptions(boolean on) {
        captionsOn = on;
        getSharedPreferences("svc_" + serviceId, MODE_PRIVATE).edit().putBoolean("cc_on", on).apply();
        // the stream's own text track only plays when there is no caption file
        if (player != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on || cueStart != null).build());
        }
        lastCue = -1;
        if (!on) chrome.showCaption(null);
        updateCcChip();
    }

    private void updateCcChip() {
        if (!hasCaptions()) {
            chrome.setCaptions(null, null);
            return;
        }
        chrome.setCaptions(captionsOn ? captionsName() : "", new Runnable() {
            @Override
            public void run() {
                setCaptions(!captionsOn);
            }
        });
    }

    /** Fetches and parses the caption file (SRT or WebVTT) in the background. */
    private void loadCaptionFile(final String url) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String body = new String(Http.get(url, null), java.nio.charset.StandardCharsets.UTF_8);
                    // SRT writes 00:01:02,345; WebVTT 00:01:02.345
                    body = body.replaceAll("(\\d{1,2}:\\d{2}:\\d{2}),(\\d{1,3})", "$1.$2");
                    java.util.List<long[]> times = new java.util.ArrayList<>();
                    java.util.List<String> lines = new java.util.ArrayList<>();
                    WebCaptions.parseVtt(body, times, lines);
                    final int n = times.size();
                    if (n == 0) return;
                    Integer[] order = new Integer[n];
                    for (int i = 0; i < n; i++) order[i] = i;
                    final java.util.List<long[]> t = times;
                    java.util.Arrays.sort(order, new java.util.Comparator<Integer>() {
                        @Override
                        public int compare(Integer a, Integer b) {
                            return Long.compare(t.get(a)[0], t.get(b)[0]);
                        }
                    });
                    final long[] st = new long[n], en = new long[n];
                    final String[] tx = new String[n];
                    for (int i = 0; i < n; i++) {
                        st[i] = times.get(order[i])[0];
                        en[i] = times.get(order[i])[1];
                        tx[i] = lines.get(order[i]);
                    }
                    Log.i(TAG, serviceId + " captions: " + n + " cues (" + captionsName() + ")");
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            cueStart = st;
                            cueEnd = en;
                            cueText = tx;
                            setCaptions(captionsOn);
                            main.removeCallbacks(cueTick);
                            main.post(cueTick);
                        }
                    });
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "captions file: " + e.getMessage());
                }
            }
        }, "ctv-captions").start();
    }

    /** The caption-file cue at the playing position, or none. */
    private void showFileCue() {
        if (cueStart == null || player == null) return;
        if (!captionsOn) {
            lastCue = -1;
            return;
        }
        long pos = player.getCurrentPosition();
        int lo = 0, hi = cueStart.length - 1, at = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cueStart[mid] <= pos) {
                at = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        int show = at >= 0 && pos < cueEnd[at] ? at : -1;
        if (show == lastCue) return;
        lastCue = show;
        chrome.showCaption(show >= 0 ? cueText[show] : null);
    }

    private void createPlayer(Intent in) {
        String url = in.getStringExtra(EXTRA_HLS);
        if (url == null) {
            fail();
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, String> headers = (Map<String, String>) in.getSerializableExtra(EXTRA_HEADERS);
        String ua = in.getStringExtra(EXTRA_UA);
        // about 12 MB of media at most: plenty for smooth HD, a fraction of the default buffer's memory
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(12_000, 30_000, 1_500, 3_000)
                .setTargetBufferBytes(12 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build();
        // short timeouts with instant retries (tv/FastLoad); live streams keep their own start position here
        @SuppressWarnings("unchecked")
        Map<String, String> drmHeaders = (Map<String, String>) in.getSerializableExtra(EXTRA_DRM_HEADERS);
        String agent = ua != null ? ua : Http.DESKTOP_UA;
        // DASH (Widevine), progressive MP4 (Twitch clips), or HLS (everything else)
        androidx.media3.exoplayer.source.MediaSource.Factory media = in.getBooleanExtra(EXTRA_DASH, false)
                ? FastLoad.dash(agent, headers, in.getStringExtra(EXTRA_DRM_URL), drmHeaders, serviceId)
                : (in.getBooleanExtra(EXTRA_PROGRESSIVE, false)
                        ? FastLoad.progressive(agent, headers)
                        : FastLoad.hls(agent, headers, 0));
        player = Quality.build(this, media, load, q);
        quiet = new FastLoad.QuietBuffering(main, serviceId, new Runnable() {
            @Override
            public void run() {
                showStatus("Loading…");
            }
        });
        quiet.attach(player);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setPreferredTextLanguage("en")
                .setPreferredAudioLanguage("en")
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build());
        player.setVideoTextureView(surface);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int s) {
                // a short rebuffer during playback shows nothing; the start, a seek or a longer one shows "Loading"
                boolean now = quiet.onState(s);
                if (s == Player.STATE_READY) status.setVisibility(View.GONE);
                else if (s == Player.STATE_BUFFERING && now) showStatus("Loading…");
                else if (s == Player.STATE_ENDED) chrome.onEnded();
            }

            @Override
            public void onIsPlayingChanged(boolean playing) {
                if (playing) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                chrome.onPlayingChanged();
            }

            @Override
            public void onPositionDiscontinuity(Player.PositionInfo from, Player.PositionInfo to, int reason) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) quiet.reset();
            }

            @Override
            public void onPlayerError(PlaybackException e) {
                playError = e.getErrorCodeName();
                Log.w(TAG, "playback error " + playError + ": " + e.getMessage());
                // a live stream that fell out of its window: back to the live edge (a few times a minute at most)
                if (player != null && "twitch".equals(serviceId)
                        && TwitchHls.isRecoverableLiveError(e.errorCode, e, hlsUrl)
                        && liveRecovery.tryAcquire()) {
                    playError = null;
                    Log.w(TAG, "recoverable live error " + e.getErrorCodeName() + "; reconnecting ("
                            + liveRecovery.used() + "/" + TwitchHls.LiveRecoveryBudget.MAX + ")");
                    quiet.reset();
                    showStatus("Reconnecting…");
                    // short backoff so a playlist that is mid-rewrite settles before the player reloads it
                    main.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (player == null || isFinishing()) return;
                            player.seekToDefaultPosition();
                            player.prepare();
                            player.setPlayWhenReady(true);
                        }
                    }, 600);
                    return;
                }
                if (StallWatchdog.isBehindLiveWindow(e) && player != null) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - blwSince > 60_000) {
                        blwSince = now;
                        blwCount = 0;
                    }
                    if (++blwCount <= 3) {
                        playError = null;
                        Log.i(TAG, "behind the live window: back to the live edge");
                        quiet.reset();
                        player.seekToDefaultPosition();
                        player.prepare();
                        player.setPlayWhenReady(true);
                        return;
                    }
                }
                fail();
            }

            @Override
            public void onVideoSizeChanged(VideoSize v) {
                if (v.width > 0 && v.height > 0) box.setAspect(v.width * v.pixelWidthHeightRatio / v.height);
                updateQuality();
            }

            @Override
            public void onTracksChanged(androidx.media3.common.Tracks tracks) {
                updateQuality();
                updateCcChip();
            }

            @Override
            public void onCues(CueGroup cues) {
                if (cueStart != null || !captionsOn) return; // the caption file draws its own lines
                StringBuilder sb = new StringBuilder();
                for (Cue cue : cues.cues) if (cue.text != null) sb.append(sb.length() > 0 ? "\n" : "").append(cue.text);
                chrome.showCaption(sb);
            }
        });
        captionsOn = getSharedPreferences("svc_" + serviceId, MODE_PRIVATE).getBoolean("cc_on", false);
        if (captionsOn) player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build());
        captionsLabel = in.getStringExtra(EXTRA_CAPTIONS_LABEL);
        String capUrl = in.getStringExtra(EXTRA_CAPTIONS);
        if (capUrl != null) loadCaptionFile(capUrl);
        player.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
            private long lastLog;

            @Override
            public void onBandwidthEstimate(EventTime t, int loadMs, long bytes, long bitrate) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastLog < 10_000) return;
                lastLog = now;
                Log.i("CTV.Quality", String.format(Locale.ROOT, "%s estimate %.1f Mbps, playing %s", serviceId,
                        bitrate / 1e6, Quality.describe(Quality.selectedVideo(player))));
            }
        });
        StartTrace.watch(player);
        StallWatchdog.logLoadTrouble(player, serviceId);
        watchdog = new StallWatchdog(main, serviceId, new StallWatchdog.Target() {
            @Override
            public boolean wantsToPlay() {
                return StallWatchdog.exoWantsToPlay(player);
            }

            @Override
            public long clockMs() {
                return StallWatchdog.exoClockMs(player);
            }

            @Override
            public void recover(int attempt) {
                quiet.reset();
                showStatus("Loading…");
                StallWatchdog.exoReload(player);
            }

            @Override
            public void giveUp() {
                fail();
            }

            @Override
            public String describe() {
                return StallWatchdog.exoDescribe(player);
            }
        });
        watchdog.start();
        player.setMediaItem(MediaItem.fromUri(url));
        if (resumeMs > 0 && !live) player.seekTo(resumeMs);
        player.prepare();
        player.setPlayWhenReady(true);
        chrome.show();
        chrome.hidePausedMark();
        if ("twitch".equals(serviceId)) main.postDelayed(adStatusTick, 1000);
    }

    /** The stream failed: the service's web player when it has one, otherwise say so. */
    private void fail() {
        double pos = 0, dur = 0;
        if (player != null) {
            pos = player.getCurrentPosition() / 1000.0;
            dur = player.getDuration() / 1000.0;
            if (dur < 0) dur = 0;
        }
        PlaybackLog.event(this, playError == null ? "stall" : playError, "",
                getIntent().getStringExtra(EXTRA_TITLE), pos, dur, "native", false, false, null,
                Quality.codecOf(player));
        playError = null;
        String web = getIntent().getStringExtra(EXTRA_WEB);
        if (web != null && !triedWeb) {
            triedWeb = true;
            Intent i = WebActivity.player(this, web, getIntent().getBooleanExtra(EXTRA_WEB_TV, false),
                    getIntent().getStringArrayExtra(EXTRA_DOMAINS), accent, getIntent().getStringExtra(EXTRA_SERVICE),
                    serviceId, getIntent().getStringExtra(EXTRA_TITLE), getIntent().getStringExtra(EXTRA_SUBTITLE), 0);
            // the web player keeps the library item, the queue, the resume point and the markers
            for (String k : new String[]{Launcher.EXTRA_ITEM, Launcher.EXTRA_QUEUE}) {
                if (getIntent().hasExtra(k)) i.putExtra(k, getIntent().getStringExtra(k));
            }
            i.putExtra(Launcher.EXTRA_RESUME, getIntent().getLongExtra(Launcher.EXTRA_RESUME, 0));
            if (getIntent().hasExtra(Launcher.EXTRA_MARKERS)) i.putExtra(Launcher.EXTRA_MARKERS, getIntent().getLongArrayExtra(Launcher.EXTRA_MARKERS));
            startActivity(i);
            finish();
            return;
        }
        showStatus("This video can't play right now.");
    }

    /** Overlay quality line and a log line whenever the playing rendition changes. */
    private void updateQuality() {
        androidx.media3.common.Format f = Quality.selectedVideo(player);
        String d = Quality.describe(f);
        chrome.setQuality(Quality.overlayLine(q, d));
        if (!d.isEmpty() && !d.equals(loggedFormat)) {
            loggedFormat = d;
            Quality.log(serviceId, f, Quality.bestVideo(player));
            Log.i("CTV.Quality", serviceId + " ladder " + Quality.ladder(player));
        }
    }

    private void pickQuality() {
        chrome.pick("Video quality · " + getIntent().getStringExtra(EXTRA_SERVICE), Quality.rows(q), new com.goomero.cleartv.Panel.OnPick() {
            @Override
            public void onPick(int which) {
                q = which;
                Quality.set(PlayerActivity.this, serviceId, q);
                if (player != null) Quality.apply(PlayerActivity.this, player, q, true);
                updateQuality();
            }
        });
    }

    private FastLoad.QuietBuffering quiet;

    private void showStatus(String s) {
        status.setText(s.toUpperCase(Locale.ROOT));
        status.setVisibility(View.VISIBLE);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent ev) {
        if (player == null && ev.getKeyCode() != KeyEvent.KEYCODE_BACK) return true;
        if (splitPicker != null && splitPicker.getVisibility() == View.VISIBLE) {
            if (ev.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (ev.getAction() == KeyEvent.ACTION_UP) closeSplitPicker();
                return true;
            }
            return super.dispatchKeyEvent(ev);
        }
        if (splitActive && ev.getKeyCode() == KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) cycleAudio();
            return true;
        }
        if (chrome.dispatch(ev)) return true;
        return super.dispatchKeyEvent(ev);
    }

    @Override
    protected void onStop() {
        super.onStop();
        chrome.saveProgress();
        if (player2 != null) player2.setPlayWhenReady(false);
        if (player != null) player.setPlayWhenReady(false);
    }

    @Override
    protected void onDestroy() {
        if (watchdog != null) watchdog.stop();
        if (quiet != null) quiet.release();
        main.removeCallbacksAndMessages(null);
        chrome.release();
        if (player != null) {
            player.release();
            player = null;
        }
        if (chatView != null) chatView.stop();
        releaseSecond();
        TwitchAdBlockProxy.stopForUrl(hlsUrl);
        super.onDestroy();
    }

    /** Keeps the centred status text ("Loading…", errors) inside the video column while chat is docked. */
    private void setStatusInset(int px) {
        if (status == null || !(status.getLayoutParams() instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) status.getLayoutParams();
        lp.rightMargin = Math.max(0, px);
        status.setLayoutParams(lp);
    }

    // ----------------------------------------------------------------------------- split view

    private String primaryLogin() {
        return currentItem == null ? "" : TwitchSource.channelLogin(currentItem);
    }

    private void openSplitPicker(final boolean changing) {
        if (twitchSource == null) return;
        if (splitPicker == null) {
            splitPicker = new android.widget.ScrollView(this);
            splitPicker.setBackgroundColor(0xF00B0A10);
            splitPickerList = new LinearLayout(this);
            splitPickerList.setOrientation(LinearLayout.VERTICAL);
            splitPickerList.setPadding(Ui.dp(this, 48), Ui.dp(this, 32), Ui.dp(this, 48), Ui.dp(this, 32));
            splitPicker.addView(splitPickerList, new android.widget.ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Ui.dp(this, 560), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
            rootView.addView(splitPicker, lp);
        }
        splitPickerList.removeAllViews();
        TextView title = Ui.text(this, changing ? "Change 2nd stream" : "Split view · Add 2nd stream", 22, Ui.TEXT);
        splitPickerList.addView(title);
        TextView loading = Ui.text(this, "Loading live channels…", 14, Ui.V_MUTED);
        splitPickerList.addView(loading);
        splitPicker.setVisibility(View.VISIBLE);
        splitPicker.bringToFront();
        final int gen = ++splitGen;
        final String excludeLeft = primaryLogin();
        new Thread(new Runnable() {
            @Override public void run() {
                final List<Item> items = twitchSource.splitCandidates(excludeLeft);
                main.post(new Runnable() {
                    @Override public void run() {
                        if (gen != splitGen || isFinishing() || splitPicker.getVisibility() != View.VISIBLE) return;
                        bindSplitPicker(items);
                    }
                });
            }
        }, "ctv-split-picker").start();
    }

    private void bindSplitPicker(List<Item> items) {
        splitPickerList.removeAllViews();
        TextView title = Ui.text(this, splitActive ? "Change 2nd stream" : "Split view · Add 2nd stream", 22, Ui.TEXT);
        title.setPadding(0, 0, 0, Ui.dp(this, 8));
        splitPickerList.addView(title);
        if (items == null || items.isEmpty()) {
            splitPickerList.addView(Ui.text(this, "No other live channels right now.", 14, Ui.V_MUTED));
            return;
        }
        boolean topHead = false, followHead = false;
        View first = null;
        String rightLogin = rightItem == null ? "" : TwitchSource.channelLogin(rightItem);
        for (final Item it : items) {
            boolean followed = "FOLLOWING".equals(it.description);
            if (followed && !followHead) {
                followHead = true;
                splitPickerList.addView(pickerHead("FOLLOWED · LIVE"));
            } else if (!followed && !topHead) {
                topHead = true;
                splitPickerList.addView(pickerHead("TOP LIVE CHANNELS"));
            }
            if (splitActive && TwitchSource.channelLogin(it).equals(rightLogin)) continue;
            String viewers = it.badge == null ? "" : it.badge.replace("LIVE · ", "");
            String game = it.subtitle == null ? "" : it.subtitle;
            int dot = game.indexOf(" · ");
            if (dot > 0) game = game.substring(0, dot);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
            row.setFocusable(true);
            row.setClickable(true);
            row.setBackground(pickerFocus());
            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            TextView name = Ui.text(this, it.title, 16, Ui.TEXT);
            name.setTypeface(name.getTypeface(), android.graphics.Typeface.BOLD);
            Ui.oneLine(name);
            top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            top.addView(Ui.text(this, "● " + viewers, 13, 0xFFE91916));
            row.addView(top);
            TextView g = Ui.text(this, game, 12, Ui.V_MUTED);
            Ui.oneLine(g);
            row.addView(g);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    closeSplitPicker();
                    startSecond(it);
                }
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = Ui.dp(this, 2);
            splitPickerList.addView(row, rlp);
            if (first == null) first = row;
        }
        if (first != null) first.requestFocus();
    }

    private TextView pickerHead(String s) {
        TextView h = Ui.kicker(this, s, 11, Ui.V_MUTED);
        h.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), 0, Ui.dp(this, 4));
        return h;
    }

    private android.graphics.drawable.StateListDrawable pickerFocus() {
        android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
        GradientDrawable f = new GradientDrawable();
        f.setColor(0xFF2A1B45);
        f.setCornerRadius(Ui.dp(this, 8));
        f.setStroke(Ui.dp(this, 2), accent);
        sl.addState(new int[]{android.R.attr.state_focused}, f);
        GradientDrawable n = new GradientDrawable();
        n.setColor(0x00000000);
        sl.addState(new int[]{}, n);
        return sl;
    }

    private void closeSplitPicker() {
        splitGen++;
        if (splitPicker != null) splitPicker.setVisibility(View.GONE);
    }

    /** Starts (or replaces) the right-hand stream. The left stream keeps playing. */
    private void startSecond(final Item it) {
        final String login = TwitchSource.channelLogin(it);
        if (login.isEmpty()) return;
        android.widget.Toast.makeText(this, "Opening " + it.title + "…", android.widget.Toast.LENGTH_SHORT).show();
        final int gen = ++splitGen;
        new Thread(new Runnable() {
            @Override public void run() {
                String url = null;
                String err = null;
                try {
                    url = twitchSource.splitStreamUrl(login);
                } catch (IOException e) {
                    err = e.getMessage();
                }
                final String fUrl = url, fErr = err;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (gen != splitGen || isFinishing()) {
                            if (fUrl != null) TwitchAdBlockProxy.stopForUrl(fUrl);
                            return;
                        }
                        if (fUrl == null) {
                            android.widget.Toast.makeText(PlayerActivity.this,
                                    "Couldn't open " + it.title + (fErr == null ? "" : ": " + fErr), android.widget.Toast.LENGTH_LONG).show();
                            return;
                        }
                        attachSecond(it, fUrl);
                    }
                });
            }
        }, "ctv-split-start").start();
    }

    private void attachSecond(Item it, String url) {
        releaseSecondPlayerOnly();
        if (!splitActive) enterSplitLayout();
        rightItem = it;
        hlsUrl2 = url;
        rightName = it.title;
        leftName = currentItem != null && !currentItem.title.isEmpty() ? currentItem.title : primaryLogin();
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(10_000, 20_000, 1_500, 3_000)
                .setTargetBufferBytes(8 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build();
        player2 = Quality.build(this, FastLoad.hls(Http.DESKTOP_UA, null, 0), load, q);
        noAudioFocus(player2);
        noAudioFocus(player);
        capSplit(player2);
        player2.setVideoTextureView(surface2);
        player2.addListener(new Player.Listener() {
            @Override public void onVideoSizeChanged(VideoSize v) {
                if (v.width > 0 && v.height > 0 && box2 != null) box2.setAspect(v.width * v.pixelWidthHeightRatio / v.height);
                Log.i("CTV.Split", "player2 video " + v.width + "x" + v.height);
            }
            @Override public void onPlaybackStateChanged(int st) {
                if (st == Player.STATE_READY && player2 != null) {
                    applyAudio();
                    androidx.media3.common.Format f = Quality.selectedVideo(player2);
                    Log.i("CTV.Split", "player2 ready " + Quality.describe(f) + " state=" + player2.getPlaybackState());
                }
            }
            @Override public void onPlayerError(PlaybackException e) {
                Log.w("CTV.Split", "player2 error " + e.getErrorCodeName() + ": " + e.getMessage());
                if (player2 != null && TwitchHls.isRecoverableLiveError(e.errorCode, e, hlsUrl2) && liveRecovery2.tryAcquire()) {
                    Log.w("CTV.Split", "player2 reconnecting (" + liveRecovery2.used() + "/" + TwitchHls.LiveRecoveryBudget.MAX + ")");
                    final ExoPlayer p = player2;
                    main.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (player2 != p || isFinishing()) return;
                            p.seekToDefaultPosition();
                            p.prepare();
                            p.setPlayWhenReady(true);
                        }
                    }, 600);
                    return;
                }
                android.widget.Toast.makeText(PlayerActivity.this, "2nd stream stopped: " + rightName, android.widget.Toast.LENGTH_LONG).show();
                closeSplitView();
            }
        });
        player2.setMediaItem(MediaItem.fromUri(url));
        player2.prepare();
        player2.setPlayWhenReady(true);
        audioMode = TwitchHls.SplitAudio.LEFT;
        applyAudio();
        Log.i("CTV.Split", "split started left=" + leftName + " right=" + rightName);
    }

    /** Split view plays two streams at once: neither may pause or duck the other over audio focus. */
    private void noAudioFocus(ExoPlayer p) {
        if (p == null) return;
        androidx.media3.common.AudioAttributes attrs = new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();
        p.setAudioAttributes(attrs, false);
    }

    private void capSplit(ExoPlayer p) {
        if (p == null) return;
        p.setTrackSelectionParameters(p.getTrackSelectionParameters().buildUpon().setMaxVideoSize(1280, 720).build());
    }

    private void enterSplitLayout() {
        if (chatOpen && chatView != null) {
            toggleTwitchChat(primaryLogin());
        }
        splitActive = true;
        ViewGroup parent = (ViewGroup) box.getParent();
        if (splitRow == null) {
            splitRow = new LinearLayout(this);
            splitRow.setOrientation(LinearLayout.HORIZONTAL);
            splitRow.setBackgroundColor(0xFF000000);
            box2 = new Box(this);
            surface2 = new TextureView(this);
            box2.addView(surface2, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
            divider = new View(this);
            divider.setBackgroundColor(0xFF1A1A1F);
            badgeLeft = splitBadge();
            badgeRight = splitBadge();
            rootView.addView(badgeLeft, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
            rootView.addView(badgeRight, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
            ((FrameLayout.LayoutParams) badgeLeft.getLayoutParams()).setMargins(Ui.dp(this, 24), Ui.dp(this, 20), 0, 0);
            ((FrameLayout.LayoutParams) badgeRight.getLayoutParams()).setMargins(0, Ui.dp(this, 20), Ui.dp(this, 24), 0);
        }
        int index = parent.indexOfChild(box);
        parent.removeView(box);
        splitRow.removeAllViews();
        splitRow.addView(box, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        splitRow.addView(divider, new LinearLayout.LayoutParams(Ui.dp(this, 2), ViewGroup.LayoutParams.MATCH_PARENT));
        splitRow.addView(box2, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        parent.addView(splitRow, index, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        capSplit(player);
        main.removeCallbacks(badgeTick);
        main.post(badgeTick);
    }

    private TextView splitBadge() {
        TextView t = Ui.kicker(this, "", 12, Ui.TEXT);
        t.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        t.setBackground(Ui.rounded(0xCC060809, Ui.dp(this, Ui.RADIUS)));
        t.setVisibility(View.GONE);
        return t;
    }

    private void updateBadges() {
        if (badgeLeft == null) return;
        boolean show = splitActive && chrome != null && (chrome.overlayVisible() || chrome.optionsShowing());
        badgeLeft.setVisibility(show ? View.VISIBLE : View.GONE);
        badgeRight.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        boolean leftAudible = TwitchHls.SplitAudio.leftVolume(audioMode) > 0f;
        boolean rightAudible = TwitchHls.SplitAudio.rightVolume(audioMode) > 0f;
        badgeLeft.setText(leftName + (leftAudible ? "  🔊" : "  🔇"));
        badgeRight.setText(rightName + (rightAudible ? "  🔊" : "  🔇"));
    }

    private void applyAudio() {
        float l = TwitchHls.SplitAudio.leftVolume(audioMode);
        float r = splitActive ? TwitchHls.SplitAudio.rightVolume(audioMode) : 0f;
        if (player != null) player.setVolume(splitActive ? l : 1f);
        if (player2 != null) player2.setVolume(r);
        Log.i("CTV.Split", "audio " + TwitchHls.SplitAudio.label(audioMode) + " player1=" + (splitActive ? l : 1f)
                + " player2=" + r);
        updateBadges();
    }

    /** Options row: which side is audible, with the channel on that side, and that OK switches it. */
    private String splitAudioLabel() {
        String who = audioMode == TwitchHls.SplitAudio.RIGHT ? "Right only · " + rightName
                : audioMode == TwitchHls.SplitAudio.BOTH ? "Both · " + leftName + " + " + rightName
                : "Left only · " + leftName;
        return "Audio: " + who + "  (OK switches)";
    }

    private void cycleAudio() {
        audioMode = TwitchHls.SplitAudio.next(audioMode);
        applyAudio();
        android.widget.Toast.makeText(this, splitAudioLabel(), android.widget.Toast.LENGTH_SHORT).show();
        // The Options row reopens Options itself (see splitAudioAction) so the new choice is visible.
    }

    /** Swaps the two streams' sides (and keeps the audio mode tied to the sides). */
    private void swapSplit() {
        if (!splitActive || player2 == null) return;
        ExoPlayer tp = player;
        player = player2;
        player2 = tp;
        String tu = hlsUrl;
        hlsUrl = hlsUrl2;
        hlsUrl2 = tu;
        String tn = leftName;
        leftName = rightName;
        rightName = tn;
        Item ti = currentItem;
        currentItem = rightItem;
        rightItem = ti;
        player.clearVideoTextureView(surface2);
        player2.clearVideoTextureView(surface);
        player.setVideoTextureView(surface);
        player2.setVideoTextureView(surface2);
        applyAudio();
        android.widget.Toast.makeText(this, "Swapped: " + leftName + " | " + rightName, android.widget.Toast.LENGTH_SHORT).show();
        Log.i("CTV.Split", "swapped left=" + leftName + " right=" + rightName);
    }

    private void releaseSecondPlayerOnly() {
        if (player2 != null) {
            player2.release();
            player2 = null;
        }
        if (hlsUrl2 != null) {
            TwitchAdBlockProxy.stopForUrl(hlsUrl2);
            hlsUrl2 = null;
        }
    }

    private void releaseSecond() {
        splitGen++;
        releaseSecondPlayerOnly();
    }

    /** Closes the right-hand stream and restores the left stream full screen without interrupting it. */
    private void closeSplitView() {
        if (!splitActive) {
            releaseSecond();
            return;
        }
        releaseSecond();
        splitActive = false;
        main.removeCallbacks(badgeTick);
        if (splitRow != null && splitRow.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) splitRow.getParent();
            int index = parent.indexOfChild(splitRow);
            splitRow.removeView(box);
            parent.removeView(splitRow);
            parent.addView(box, index, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (badgeLeft != null) badgeLeft.setVisibility(View.GONE);
        if (badgeRight != null) badgeRight.setVisibility(View.GONE);
        if (player != null) {
            player.setVolume(1f);
            Quality.apply(this, player, q);
        }
        audioMode = TwitchHls.SplitAudio.LEFT;
        rightItem = null;
        Log.i("CTV.Split", "split closed; player1 continues full screen");
    }

    private void toggleTwitchChat(final String channelLogin) {
        if (chatView == null) return;
        chatOpen = !chatOpen;
        FrameLayout.LayoutParams pillLp = (FrameLayout.LayoutParams) adPill.getLayoutParams();
        int chatW = Ui.dp(this, 360);
        FrameLayout.LayoutParams boxLp = (FrameLayout.LayoutParams) box.getLayoutParams();
        if (chatOpen) {
            chatView.setVisibility(View.VISIBLE);
            if (boxLp != null) {
                boxLp.rightMargin = chatW;
                box.setLayoutParams(boxLp);
            }
            if (chrome != null) chrome.setRightInset(chatW);
            setStatusInset(chatW);
            if (pillLp != null) {
                pillLp.rightMargin = chatW + Ui.dp(this, 16);
                adPill.setLayoutParams(pillLp);
            }
            new Thread(new Runnable() {
                @Override public void run() {
                    final String tok = twitchSource != null && twitchSource.signedIn()
                            ? twitchSource.getValidAccessToken() : "";
                    final String login = twitchSource != null ? twitchSource.accountLogin() : "";
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (chatOpen && !isFinishing() && !isDestroyed()) {
                                chatView.start(channelLogin, tok, login);
                            }
                        }
                    });
                }
            }, "ctv-twitch-chat-init").start();
        } else {
            try {
                chatView.stop();
            } catch (RuntimeException e) {
                android.util.Log.w("CTV.TwitchChat", "chat stop failed: " + e);
            }
            chatView.setVisibility(View.GONE);
            if (boxLp != null) {
                boxLp.rightMargin = 0;
                box.setLayoutParams(boxLp);
            }
            if (chrome != null) chrome.setRightInset(0);
            setStatusInset(0);
            if (pillLp != null) {
                pillLp.rightMargin = Ui.dp(this, 24);
                adPill.setLayoutParams(pillLp);
            }
        }
    }

    private void promptTwitchChatSend() {
        if (chatView == null || !chatView.canSend() || twitchSource == null) return;
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setSingleLine(true);
        input.setHint("Type a chat message…");
        new android.app.AlertDialog.Builder(this)
                .setTitle("Send Twitch Chat")
                .setView(input)
                .setPositiveButton("Send", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String msg = input.getText().toString().trim();
                        if (!msg.isEmpty()) {
                            chatView.sendMessage(msg, twitchSource.accountLogin());
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void toggleTwitchFollow(final String channelLogin, final boolean follow) {
        if (twitchSource == null) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final boolean now = twitchSource.setFollowingChannel(channelLogin, follow);
                    twitchFollowing = now;
                    main.post(new Runnable() {
                        @Override public void run() {
                            android.widget.Toast.makeText(PlayerActivity.this,
                                    now ? "Following " + channelLogin : "Unfollowed " + channelLogin,
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override public void run() {
                            android.widget.Toast.makeText(PlayerActivity.this,
                                    "Could not update follow: " + e.getMessage(),
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }, "ctv-twitch-follow").start();
    }

    /** Keeps the video at its aspect ratio, centred. */
    private static final class Box extends FrameLayout {
        private float aspect = 16f / 9f;

        Box(Context c) {
            super(c);
        }

        void setAspect(float a) {
            if (Math.abs(a - aspect) < 0.01f) return;
            aspect = a;
            requestLayout();
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            super.onMeasure(wSpec, hSpec);
            int w = getMeasuredWidth(), h = getMeasuredHeight();
            if (w == 0 || h == 0 || getChildCount() == 0) return;
            int cw = w, ch = Math.round(w / aspect);
            if (ch > h) {
                ch = h;
                cw = Math.round(h * aspect);
            }
            getChildAt(0).measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY));
        }
    }
}

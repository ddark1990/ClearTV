package com.goomero.cleartv.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.ReplacementSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.goomero.cleartv.Ui;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Right-column Live Chat panel for Twitch streams in {@link PlayerActivity}.
 * Caps retained rows at {@link #MAX_MESSAGES} to keep RAM usage minimal on 1.8 GB TVs.
 * Never steals D-pad focus from {@link PlayerChrome}.
 */
public final class TwitchChatView extends LinearLayout {
    public static final int MAX_MESSAGES = 80;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final TextView headerTitle;
    private final TextView statusLine;
    private final ScrollView scroll;
    private final LinearLayout list;
    private final TwitchIrc.RingBuffer buffer = new TwitchIrc.RingBuffer(MAX_MESSAGES);
    private final LinearLayout body;
    private TwitchChatClient client;
    private int generation;
    private volatile String roomId = "";
    private volatile boolean thirdPartyRequested;
    private final Map<String, String> globalEmotes = new HashMap<>();
    private final Map<String, String> channelEmotes = new HashMap<>();
    private final List<Row> rows = new ArrayList<>();

    private static final class Row {
        final TextView view;
        final TwitchIrc.ChatMessage msg;
        Row(TextView view, TwitchIrc.ChatMessage msg) {
            this.view = view;
            this.msg = msg;
        }
    }

    public TwitchChatView(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setFocusable(false);
        setFocusableInTouchMode(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        setBackgroundColor(0xFF0E0F14);
        // Subtle 1dp left divider between the video column and the chat column
        View edge = new View(c);
        edge.setBackgroundColor(0xFF262833);
        addView(edge, new LayoutParams(Math.max(1, Ui.dp(c, 1)), ViewGroup.LayoutParams.MATCH_PARENT));
        setOrientation(HORIZONTAL);
        body = new LinearLayout(c);
        body.setOrientation(VERTICAL);

        // Subtle left Twitch purple accent line via container padding + top header bar
        LinearLayout topBar = new LinearLayout(c);
        topBar.setOrientation(VERTICAL);
        topBar.setBackgroundColor(0xE6151224);
        int hp = Ui.dp(c, 14);
        int vp = Ui.dp(c, 10);
        topBar.setPadding(hp, vp, hp, vp);

        headerTitle = Ui.oneLine(Ui.kicker(c, "LIVE CHAT", 12, 0xFFC8A6FF));
        topBar.addView(headerTitle);

        statusLine = Ui.oneLine(Ui.text(c, "Connecting…", 11, 0xFFA6A8B8));
        topBar.addView(statusLine, Ui.below(c, 2));
        body.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(c);
        divider.setBackgroundColor(0x669146FF);
        body.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(c, 1))));

        scroll = new ScrollView(c);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        list = new LinearLayout(c);
        list.setOrientation(VERTICAL);
        int lp = Ui.dp(c, 12);
        list.setPadding(lp, Ui.dp(c, 8), lp, Ui.dp(c, 12));
        scroll.addView(list, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        addView(body, new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
    }

    public void start(final String channel, String oauthToken, String login) {
        stop();
        buffer.clear();
        list.removeAllViews();
        headerTitle.setText(("LIVE CHAT · #" + channel).toUpperCase(Locale.ROOT));
        statusLine.setText(oauthToken != null && !oauthToken.isEmpty() ? "Connecting as @" + login + "…" : "Connecting (read-only)…");

        client = new TwitchChatClient(channel, oauthToken, login, new TwitchChatClient.Listener() {
            @Override
            public void onConnected(final String ch, final boolean auth) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        statusLine.setText(auth ? "Connected as @" + login : "Connected · Read-only");
                    }
                });
            }

            @Override
            public void onMessage(final TwitchIrc.ChatMessage message) {
                buffer.add(message);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        appendRow(message);
                    }
                });
            }

            @Override
            public void onRoomId(String id) {
                onRoom(id);
            }

            @Override
            public void onStatus(final String status) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        statusLine.setText(status);
                    }
                });
            }
        });
        client.start();
    }

    public boolean canSend() {
        return client != null && client.isAuthenticated();
    }

    public boolean sendMessage(String text, String selfLogin) {
        if (client == null || !client.sendMessage(text)) return false;
        // Echo our own message locally immediately
        TwitchIrc.ChatMessage self = new TwitchIrc.ChatMessage(
                selfLogin, selfLogin, 0xFFC8A6FF, java.util.Collections.<String>emptyList(),
                text.trim(), false, false, false, false, false);
        buffer.add(self);
        appendRow(self);
        return true;
    }

    public void stop() {
        generation++;
        if (client != null) {
            client.stop();
            client = null;
        }
        main.removeCallbacksAndMessages(null);
        rows.clear();
        roomId = "";
        thirdPartyRequested = false;
    }

    private void onRoom(String id) {
        if (id == null || id.isEmpty() || thirdPartyRequested) return;
        if (!roomId.isEmpty() && roomId.equals(id)) return;
        roomId = id;
        thirdPartyRequested = true;
        final int gen = generation;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                Map<String, String> g = new HashMap<>();
                Map<String, String> ch = new HashMap<>();
                g.putAll(fetchMap("https://7tv.io/v3/emote-sets/global", true));
                g.putAll(fetchMap("https://api.betterttv.net/3/cached/emotes/global", false));
                ch.putAll(fetchMap("https://7tv.io/v3/users/twitch/" + roomId, true));
                ch.putAll(fetchMap("https://api.betterttv.net/3/cached/users/twitch/" + roomId, false));
                main.post(new Runnable() {
                    @Override public void run() {
                        if (gen != generation) return;
                        globalEmotes.clear();
                        globalEmotes.putAll(g);
                        channelEmotes.clear();
                        channelEmotes.putAll(ch);
                        for (Row r : rows) bind(r);
                    }
                });
            }
        }, "ctv-twitch-3p-emotes");
        t.setDaemon(true);
        t.start();
    }

    private static Map<String, String> fetchMap(String url, boolean sevenTv) {
        try {
            byte[] data = Http.get(url, null);
            String json = new String(data, java.nio.charset.StandardCharsets.UTF_8);
            return sevenTv ? TwitchEmotes.parseSevenTv(json) : TwitchEmotes.parseBttv(json);
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    public int messageCount() {
        return buffer.size();
    }

    private void appendRow(TwitchIrc.ChatMessage msg) {
        if (!msg.roomId.isEmpty()) onRoom(msg.roomId);
        Context c = getContext();
        TextView tv = new TextView(c);
        tv.setTextSize(13f);
        tv.setLineSpacing(0f, 1.18f);
        tv.setFocusable(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(c, 6);
        list.addView(tv, lp);
        Row row = new Row(tv, msg);
        rows.add(row);
        bind(row);

        while (list.getChildCount() > MAX_MESSAGES) {
            list.removeViewAt(0);
            if (!rows.isEmpty()) rows.remove(0);
        }

        scroll.post(new Runnable() {
            @Override
            public void run() {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private void bind(final Row row) {
        final TwitchIrc.ChatMessage msg = row.msg;
        Context c = getContext();
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int badgePx = Ui.dp(c, 18);
        for (String kind : TwitchEmoteImages.badgeKinds(msg)) {
            int at = sb.length();
            sb.append("\uFFFC");
            Drawable d = TwitchEmoteImages.badge(c.getResources(), kind, badgePx);
            sb.setSpan(new CenteredImageSpan(d, badgePx, badgePx), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(" ");
        }
        int uStart = sb.length();
        sb.append(msg.displayName);
        sb.setSpan(new ForegroundColorSpan(msg.colorArgb), uStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new StyleSpan(Typeface.BOLD), uStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        sb.append(msg.isAction ? " " : ": ");
        int emoteH = Ui.dp(c, 22);
        final int gen = generation;
        List<TwitchEmotes.Segment> segs = TwitchEmotes.segment(msg.text, msg.emotes, channelEmotes, globalEmotes);
        for (TwitchEmotes.Segment seg : segs) {
            if (!seg.isEmote()) {
                int tStart = sb.length();
                sb.append(seg.text);
                sb.setSpan(new ForegroundColorSpan(msg.isAction ? msg.colorArgb : 0xFFEAECEF),
                        tStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }
            Bitmap bmp = TwitchEmoteImages.get(seg.url);
            if (bmp == null) {
                int tStart = sb.length();
                sb.append(seg.text);
                sb.setSpan(new ForegroundColorSpan(msg.isAction ? msg.colorArgb : 0xFFEAECEF),
                        tStart, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                TwitchEmoteImages.request(seg.url, new TwitchEmoteImages.Ready() {
                    @Override public void onReady() {
                        main.post(new Runnable() {
                            @Override public void run() {
                                if (gen != generation) return;
                                if (rows.contains(row)) bind(row);
                            }
                        });
                    }
                });
                continue;
            }
            int w = Math.max(1, Math.round(emoteH * (bmp.getWidth() / (float) Math.max(1, bmp.getHeight()))));
            BitmapDrawable d = new BitmapDrawable(c.getResources(), bmp);
            d.setBounds(0, 0, w, emoteH);
            int at = sb.length();
            sb.append("\uFFFC");
            sb.setSpan(new CenteredImageSpan(d, w, emoteH), at, at + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        row.view.setText(sb);
    }

    /** ImageSpan replacement that centres the drawable on the text line (API 22 safe). */
    static final class CenteredImageSpan extends ReplacementSpan {
        private final Drawable d;
        private final int w, h;

        CenteredImageSpan(Drawable d, int w, int h) {
            this.d = d;
            this.w = w;
            this.h = h;
        }

        @Override
        public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
            if (fm != null) {
                Paint.FontMetricsInt p = paint.getFontMetricsInt();
                int center = (p.ascent + p.descent) / 2;
                fm.ascent = Math.min(p.ascent, center - h / 2);
                fm.descent = Math.max(p.descent, center + h / 2);
                fm.top = Math.min(p.top, fm.ascent);
                fm.bottom = Math.max(p.bottom, fm.descent);
            }
            return w + Math.round(paint.getTextSize() * 0.12f);
        }

        @Override
        public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y,
                         int bottom, Paint paint) {
            Paint.FontMetricsInt p = paint.getFontMetricsInt();
            int center = y + (p.ascent + p.descent) / 2;
            int transY = center - h / 2;
            canvas.save();
            canvas.translate(x, transY);
            d.setBounds(0, 0, w, h);
            d.draw(canvas);
            canvas.restore();
        }
    }
}

package com.goomero.cleartv.tv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.util.LruCache;

import com.goomero.cleartv.tv.Http;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Bounded in-memory cache of decoded chat emote bitmaps (4 MB cap) plus pure-Canvas badge icons.
 * Downloads run on two background threads with short timeouts and fail softly.
 */
public final class TwitchEmoteImages {
    private static final String TAG = "CTV.TwitchEmotes";

    public interface Ready {
        void onReady();
    }

    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(4 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private static final Map<String, List<Ready>> PENDING = new HashMap<>();
    private static final Set<String> FAILED = new HashSet<>();
    private static final Map<String, Bitmap> BADGES = new HashMap<>();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, new java.util.concurrent.ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "ctv-twitch-emote");
            t.setDaemon(true);
            return t;
        }
    });

    private TwitchEmoteImages() {}

    public static Bitmap get(String url) {
        synchronized (CACHE) {
            return CACHE.get(url);
        }
    }

    /** Requests {@code url}; {@code ready} runs on the download thread once decoded. Failed URLs are not retried. */
    public static void request(final String url, final Ready ready) {
        if (url == null || url.isEmpty()) return;
        synchronized (CACHE) {
            if (CACHE.get(url) != null || FAILED.contains(url)) return;
            List<Ready> list = PENDING.get(url);
            if (list != null) {
                if (ready != null) list.add(ready);
                return;
            }
            list = new ArrayList<>();
            if (ready != null) list.add(ready);
            PENDING.put(url, list);
        }
        POOL.execute(new Runnable() {
            @Override public void run() {
                Bitmap bmp = null;
                try {
                    byte[] data = Http.get(url, null);
                    if (data != null && data.length > 0) {
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
                        bmp = BitmapFactory.decodeStream(new ByteArrayInputStream(data), null, o);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "emote fetch failed: " + e.getClass().getSimpleName());
                }
                List<Ready> waiters;
                synchronized (CACHE) {
                    waiters = PENDING.remove(url);
                    if (bmp != null) CACHE.put(url, bmp);
                    else FAILED.add(url);
                }
                if (bmp != null && waiters != null) {
                    for (Ready r : waiters) {
                        try { r.onReady(); } catch (RuntimeException ignored) {}
                    }
                }
            }
        });
    }

    public static int cachedCount() {
        synchronized (CACHE) {
            return CACHE.size();
        }
    }

    // ------------------------------------------------------------------ badge icons

    /** Badge kind for a Twitch badge name, or null when it is not one we draw. */
    public static String badgeKind(String badge) {
        if (badge == null) return null;
        switch (badge) {
            case "broadcaster": return "broadcaster";
            case "moderator": return "moderator";
            case "vip": return "vip";
            case "subscriber":
            case "founder": return "subscriber";
            case "turbo": return "turbo";
            case "premium": return "prime";
            case "staff":
            case "admin":
            case "global_mod": return "staff";
            case "partner": return "partner";
            default: return null;
        }
    }

    /** Ordered, de-duplicated badge kinds to draw for a message. */
    public static List<String> badgeKinds(TwitchIrc.ChatMessage m) {
        List<String> out = new ArrayList<>();
        for (String b : m.badges) {
            String k = badgeKind(b);
            if (k != null && !out.contains(k)) out.add(k);
        }
        if (m.isBroadcaster && !out.contains("broadcaster")) out.add(0, "broadcaster");
        if (m.isMod && !m.isBroadcaster && !out.contains("moderator")) out.add("moderator");
        if (m.isVip && !out.contains("vip")) out.add("vip");
        if (m.isSub && !out.contains("subscriber")) out.add("subscriber");
        return out;
    }

    public static synchronized Drawable badge(android.content.res.Resources res, String kind, int sizePx) {
        String key = kind + "@" + sizePx;
        Bitmap b = BADGES.get(key);
        if (b == null) {
            b = drawBadge(kind, sizePx);
            BADGES.put(key, b);
        }
        BitmapDrawable d = new BitmapDrawable(res, b);
        d.setBounds(0, 0, sizePx, sizePx);
        return d;
    }

    private static Bitmap drawBadge(String kind, int s) {
        Bitmap bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int bg;
        switch (kind) {
            case "broadcaster": bg = 0xFFE91916; break;
            case "moderator": bg = 0xFF00AD03; break;
            case "vip": bg = 0xFFE005B9; break;
            case "subscriber": bg = 0xFF9146FF; break;
            case "turbo": bg = 0xFF6441A5; break;
            case "prime": bg = 0xFF00A3E0; break;
            case "staff": bg = 0xFF200F3B; break;
            case "partner": bg = 0xFF9146FF; break;
            default: bg = 0xFF555555; break;
        }
        p.setColor(bg);
        float r = s * 0.2f;
        c.drawRoundRect(new RectF(0, 0, s, s), r, r, p);
        p.setColor(0xFFFFFFFF);
        p.setStyle(Paint.Style.FILL);
        float u = s / 18f; // design on an 18 unit grid
        switch (kind) {
            case "broadcaster": { // camera body + lens triangle
                c.drawRoundRect(new RectF(3.5f * u, 5.5f * u, 11.5f * u, 12.5f * u), u, u, p);
                Path lens = new Path();
                lens.moveTo(12.2f * u, 8f * u);
                lens.lineTo(15f * u, 6f * u);
                lens.lineTo(15f * u, 12f * u);
                lens.lineTo(12.2f * u, 10f * u);
                lens.close();
                c.drawPath(lens, p);
                break;
            }
            case "moderator": { // sword pointing up-right
                c.save();
                c.rotate(45f, s / 2f, s / 2f);
                c.drawRect(8.1f * u, 2.5f * u, 9.9f * u, 11f * u, p);
                Path tip = new Path();
                tip.moveTo(8.1f * u, 2.8f * u);
                tip.lineTo(9f * u, 1.4f * u);
                tip.lineTo(9.9f * u, 2.8f * u);
                tip.close();
                c.drawPath(tip, p);
                c.drawRect(5.8f * u, 10.8f * u, 12.2f * u, 12.2f * u, p);
                c.drawRect(8.2f * u, 12.2f * u, 9.8f * u, 15.6f * u, p);
                c.restore();
                break;
            }
            case "vip": { // diamond
                Path d = new Path();
                d.moveTo(9f * u, 3f * u);
                d.lineTo(15f * u, 9f * u);
                d.lineTo(9f * u, 15f * u);
                d.lineTo(3f * u, 9f * u);
                d.close();
                c.drawPath(d, p);
                break;
            }
            case "turbo":
            case "prime": {
                // lightning bolt
                Path b = new Path();
                b.moveTo(10f * u, 2.5f * u);
                b.lineTo(4.5f * u, 10f * u);
                b.lineTo(8.5f * u, 10f * u);
                b.lineTo(7.5f * u, 15.5f * u);
                b.lineTo(13.5f * u, 7.5f * u);
                b.lineTo(9.5f * u, 7.5f * u);
                b.close();
                c.drawPath(b, p);
                break;
            }
            case "partner": { // check mark
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2f * u);
                p.setStrokeCap(Paint.Cap.ROUND);
                Path k = new Path();
                k.moveTo(4.5f * u, 9.5f * u);
                k.lineTo(7.8f * u, 12.8f * u);
                k.lineTo(13.5f * u, 5.8f * u);
                c.drawPath(k, p);
                break;
            }
            default: { // star: subscriber, staff
                Path star = new Path();
                double cx = 9 * u, cy = 9.4 * u, outer = 6.2 * u, inner = 2.7 * u;
                for (int i = 0; i < 10; i++) {
                    double rad = (i % 2 == 0) ? outer : inner;
                    double ang = -Math.PI / 2 + i * Math.PI / 5;
                    float x = (float) (cx + rad * Math.cos(ang));
                    float y = (float) (cy + rad * Math.sin(ang));
                    if (i == 0) star.moveTo(x, y); else star.lineTo(x, y);
                }
                star.close();
                c.drawPath(star, p);
                break;
            }
        }
        return bmp;
    }
}

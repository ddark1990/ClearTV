package com.goomero.cleartv.tv;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One JSON line per YouTube player error or stalled playback. The private file is the record that survives
 * restarts; the same bytes are copied to external files so {@code adb pull} can read them without root.
 */
public final class PlaybackLog {
    static final String TAG = "CTV.PlaybackErr";
    static final String FILE = "playback-errors.jsonl";
    private static final int MAX = 200;

    private PlaybackLog() {}

    /** Local time as {@code 2026-12-09T17:19:04-05:00}. */
    static String isoLocal() {
        Calendar c = Calendar.getInstance();
        int min = (c.get(Calendar.ZONE_OFFSET) + c.get(Calendar.DST_OFFSET)) / 60000;
        char sign = min < 0 ? '-' : '+';
        int abs = Math.abs(min);
        return String.format(Locale.US, "%04d-%02d-%02dT%02d:%02d:%02d%c%02d:%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND),
                sign, abs / 60, abs % 60);
    }

    /**
     * One line for any player. {@code code} is a YouTube error, a native player error name, or {@code stall}.
     * {@code mode} is {@code embed}, {@code other}, {@code native}, or {@code live}.
     */
    public static void event(Context context, String code, String videoId, String title, double position, double duration,
                       String mode, boolean adGuard, boolean qualitySeek, Iterable<String> events, String codec) {
        event(context, code, videoId, title, position, duration, mode, adGuard, qualitySeek, events, codec, 0, null);
    }

    public static void event(Context context, String code, String videoId, String title, double position, double duration,
                       String mode, boolean adGuard, boolean qualitySeek, Iterable<String> events, String codec,
                       int attempt, String outcome) {
        event(context, code, videoId, title, position, duration, mode, adGuard, qualitySeek, events, codec,
                attempt, outcome, null, false);
    }

    public static void event(Context context, String code, String videoId, String title, double position, double duration,
                       String mode, boolean adGuard, boolean qualitySeek, Iterable<String> events, String codec,
                       int attempt, String outcome, String spot, boolean h264) {
        event(context, code, videoId, title, position, duration, mode, adGuard, qualitySeek, events, codec,
                attempt, outcome, spot, h264, Double.NaN);
    }

    public static void event(Context context, String code, String videoId, String title, double position, double duration,
                       String mode, boolean adGuard, boolean qualitySeek, Iterable<String> events, String codec,
                       int attempt, String outcome, String spot, boolean h264, double at) {
        try {
            JSONObject o = new JSONObject();
            String name = title == null ? "" : title;
            if (name.length() > 180) name = name.substring(0, 180);
            String mime = codec == null ? "" : codec;
            if (mime.length() > 160) mime = mime.substring(0, 160);
            o.put("time", isoLocal());
            o.put("code", code == null ? "" : code);
            o.put("videoId", videoId == null ? "" : videoId);
            o.put("title", name);
            o.put("position", Math.round(position * 10) / 10.0);
            o.put("duration", Math.round(duration * 10) / 10.0);
            o.put("mode", mode == null ? "" : mode);
            o.put("codec", mime);
            if (attempt > 0) o.put("attempt", attempt);
            if (outcome != null && !outcome.isEmpty()) {
                o.put("outcome", outcome);
                o.put("action", outcome);
            }
            if (spot != null && !spot.isEmpty()) o.put("spot", spot);
            if (!Double.isNaN(at)) o.put("at", Math.round(at * 10) / 10.0);
            if (h264) o.put("h264", true);
            o.put("adGuard", adGuard);
            o.put("qualitySeek", qualitySeek);
            JSONArray ev = new JSONArray();
            if (events != null) for (String e : events) ev.put(e);
            o.put("events", ev);
            append(context, o.toString());
        } catch (Exception e) {
            Log.w(TAG, "playback log line was not built");
        }
    }

    /** Prints each saved line to logcat. Does not write or change the file. */
    public static void dumpToLogcat(Context context) {
        List<String> lines;
        synchronized (PlaybackLog.class) {
            lines = read(new File(context.getApplicationContext().getFilesDir(), FILE));
        }
        for (String line : lines) Log.i("CTV.PlaybackLog", line);
        Log.i("CTV.PlaybackLog", "END");
    }

    static void append(Context context, String jsonLine) {
        Log.w(TAG, jsonLine);
        Context app = context.getApplicationContext();
        synchronized (PlaybackLog.class) {
            try {
                List<String> lines = read(new File(app.getFilesDir(), FILE));
                lines.add(jsonLine);
                if (lines.size() > MAX) lines = new ArrayList<>(lines.subList(lines.size() - MAX, lines.size()));
                write(new File(app.getFilesDir(), FILE), lines);
                File ext = app.getExternalFilesDir(null);
                if (ext != null) write(new File(ext, FILE), lines);
            } catch (Exception e) {
                Log.w(TAG, "playback log was not saved");
            }
        }
    }

    private static List<String> read(File f) {
        List<String> lines = new ArrayList<>();
        if (!f.isFile()) return lines;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String s;
            while ((s = in.readLine()) != null) {
                if (!s.isEmpty()) lines.add(s);
            }
        } catch (Exception ignored) {
            // a torn file still should not drop the new line
        }
        return lines;
    }

    private static void write(File f, List<String> lines) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            for (String s : lines) {
                out.write(s.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
        }
        if (f.exists() && !f.delete()) Log.w(TAG, "previous playback log stayed");
        if (!tmp.renameTo(f)) throw new IllegalStateException("rename");
    }
}

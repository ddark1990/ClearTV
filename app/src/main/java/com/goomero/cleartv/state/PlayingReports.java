package com.goomero.cleartv.state;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Which frames are playing. A new document clears the set; the same document does not, so a subframe that
 * starts during a repeated main-frame notice is kept. Over the cap, the oldest report is dropped, not the set.
 */
public final class PlayingReports {
    private final int max;
    private final LinkedHashMap<String, Boolean> frames = new LinkedHashMap<String, Boolean>();
    private String document = "";

    public PlayingReports(int max) {
        this.max = max;
    }

    /** @return true when {@code url} is a different document and the set was cleared */
    public synchronized boolean setDocument(String url) {
        if (url == null) url = "";
        if (url.equals(document)) return false;
        document = url;
        frames.clear();
        return true;
    }

    public synchronized void set(String frame, boolean playing) {
        if (frame == null) return;
        frames.remove(frame);
        if (!playing) return;
        frames.put(frame, Boolean.TRUE);
        if (frames.size() <= max) return;
        Iterator<Map.Entry<String, Boolean>> it = frames.entrySet().iterator();
        if (it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    public synchronized boolean any() {
        return frames.containsValue(Boolean.TRUE);
    }

    public synchronized int size() {
        return frames.size();
    }

    public synchronized boolean playing(String frame) {
        return Boolean.TRUE.equals(frames.get(frame));
    }
}

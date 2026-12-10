package com.goomero.cleartv.state;

import java.util.List;

/**
 * One Pluto tune. A session answer applies only when its generation is still current, so an older boot cannot
 * replace a newer forced refresh. {@code retried} is set only after a recovery boot succeeds.
 */
public final class Tune {
    public enum Phase { IDLE, BOOTING, PREPARING, PLAYING, RECOVERING }

    private Phase phase = Phase.IDLE;
    private int generation;
    private boolean retried;
    private String currentId = "";

    public Phase phase() {
        return phase;
    }

    public int generation() {
        return generation;
    }

    public boolean retried() {
        return retried;
    }

    public boolean accept(int gen) {
        return gen != 0 && gen == generation;
    }

    /** Starts a tune. A channel change clears the recovery bit. */
    public int begin(String id, boolean newChannel) {
        generation++;
        phase = Phase.BOOTING;
        if (newChannel) retried = false;
        currentId = id == null ? "" : id;
        return generation;
    }

    /** Same channel, new playlist (stall reload). Does not spend the recovery bit. */
    public int beginSame() {
        generation++;
        phase = Phase.BOOTING;
        return generation;
    }

    /**
     * @return the generation, 0 when a recovery is already running, or -1 when this channel already recovered
     * once and should show unavailable
     */
    public int beginRecover() {
        if (phase == Phase.RECOVERING) return 0;
        if (retried) return -1;
        generation++;
        phase = Phase.RECOVERING;
        return generation;
    }

    public void preparing(int gen) {
        if (accept(gen)) phase = Phase.PREPARING;
    }

    public void playing(int gen) {
        if (accept(gen)) phase = Phase.PLAYING;
    }

    /** The new session booted. A later playback error is the second failure. */
    public void recoverBooted(int gen) {
        if (!accept(gen)) return;
        retried = true;
        phase = Phase.PREPARING;
    }

    /** The boot failed. The recovery bit stays clear so the next error can try again. */
    public void recoverFailed(int gen) {
        if (!accept(gen)) return;
        phase = Phase.PLAYING;
    }

    /** A healthy playback resets the one recovery. */
    public void noteReady() {
        if (phase == Phase.PLAYING) retried = false;
    }

    /** Drops every in-flight boot (the player was released). */
    public void invalidate() {
        generation++;
        phase = Phase.IDLE;
    }

    public String currentId() {
        return currentId;
    }

    /** Index of {@code id} in {@code ids}, or -1. Identity of the row object does not matter. */
    public static int indexOf(List<String> ids, String id) {
        if (id == null || ids == null) return -1;
        for (int i = 0; i < ids.size(); i++) if (id.equals(ids.get(i))) return i;
        return -1;
    }
}

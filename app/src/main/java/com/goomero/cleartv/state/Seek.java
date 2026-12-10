package com.goomero.cleartv.state;

/**
 * One outstanding seek. Fast forward and rewind step from the target already sent, so a playhead report that is
 * still at an older position cannot pull the next seek backward. A report on the far side of the target is ignored
 * until it is close ({@link #SLOP_MS}) and a short beat has passed ({@link #ECHO_MS}), so an optimistic echo of the
 * target does not clear the guard before a late older report arrives. After {@link #SETTLE_MS} the player's report
 * is trusted again.
 */
public final class Seek {
    /** A report this close to the target has landed (players stop on a keyframe short of the ask). */
    public static final long SLOP_MS = 2_500;
    /** Ignore an immediate echo of the target; the real report comes on a later tick. */
    public static final long ECHO_MS = 800;
    /** Give up on a target the player never reaches. */
    public static final long SETTLE_MS = 4_000;

    private long aim = Long.MIN_VALUE;
    private int dir;
    private long issuedAt;

    public boolean pending() {
        return aim != Long.MIN_VALUE;
    }

    /** The target last sent, or {@link Long#MIN_VALUE} when none is outstanding. */
    public long aim() {
        return aim;
    }

    public void reset() {
        aim = Long.MIN_VALUE;
        dir = 0;
    }

    /**
     * Position to draw and to step from. {@code reported} is the player's own position. {@code now} is a monotonic
     * clock in ms (the same clock passed to {@link #advance}).
     */
    public long display(long reported, long now) {
        if (!pending()) return reported;
        long age = now - issuedAt;
        if (!stale(reported)) {
            if (age >= ECHO_MS) {
                reset();
                return reported;
            }
            return aim;
        }
        if (age >= SETTLE_MS) {
            reset();
            return reported;
        }
        return aim;
    }

    /**
     * The next absolute position: {@code delta} ms from {@link #display}, clamped to the title. Negative {@code delta}
     * rewinds. {@code durationMs} &lt;= 0 means the length is not known yet (only the start is clamped).
     */
    public long advance(long reported, long delta, long now, long durationMs) {
        long base = display(reported, now);
        long to = clamp(base + delta, durationMs);
        anchor(to, delta < 0 ? -1 : 1, now);
        return to;
    }

    /** An absolute seek (skip, scrub release). {@code direction} is negative when {@code to} is behind the playhead. */
    public void anchor(long to, int direction, long now) {
        aim = to;
        dir = direction < 0 ? -1 : 1;
        issuedAt = now;
    }

    public static long clamp(long ms, long durationMs) {
        long to = Math.max(0, ms);
        if (durationMs > 1000) to = Math.min(durationMs - 1000, to);
        return to;
    }

    private boolean stale(long reported) {
        if (dir < 0) return reported > aim + SLOP_MS;
        return reported < aim - SLOP_MS;
    }
}

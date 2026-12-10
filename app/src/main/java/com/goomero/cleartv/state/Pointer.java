package com.goomero.cleartv.state;

/**
 * D-pad pointer: reveal, move and drag are exclusive, and an in-flight edge scroll cannot wedge the next one
 * or throw away distance that has not been sent yet.
 */
public final class Pointer {
    public enum Phase { IDLE, REVEALING, MOVING, DRAGGING }

    public static final int DIR_L = 1, DIR_R = 2, DIR_U = 4, DIR_D = 8;
    public static final long SCROLL_INTERVAL_MS = 40;
    public static final long JS_INTERVAL_MS = 180;
    /** A script that never calls back stops blocking edge scroll after this long. */
    public static final long JS_TIMEOUT_MS = 500;
    /** Focus can vanish for a frame when a view layout runs; longer than this is a real focus loss. */
    public static final long FOCUS_GRACE_MS = 300;

    private Phase phase = Phase.IDLE;
    private int heldDirs;
    private int revealDirs;
    private float edgeX, edgeY;
    private long centerDownAt = -1;
    private boolean pressed;
    private int scrollGen;
    private int inFlight;
    private long inFlightAt;
    private long lastScrollMs = Long.MIN_VALUE / 4;
    private long lastJsMs = Long.MIN_VALUE / 4;

    public Phase phase() {
        return phase;
    }

    public int heldDirs() {
        return heldDirs;
    }

    public int revealDirs() {
        return revealDirs;
    }

    public boolean pressed() {
        return pressed;
    }

    public long centerDownAt() {
        return centerDownAt;
    }

    public boolean jsBusy() {
        return inFlight != 0;
    }

    public boolean hasDebt() {
        return edgeX != 0 || edgeY != 0;
    }

    public int debtX() {
        return Math.round(edgeX);
    }

    public int debtY() {
        return Math.round(edgeY);
    }

    /** Stops motion, drag, pressed and any in-flight scroll. Later script callbacks are ignored. */
    public void stop() {
        phase = Phase.IDLE;
        heldDirs = 0;
        revealDirs = 0;
        edgeX = edgeY = 0;
        centerDownAt = -1;
        pressed = false;
        scrollGen++;
        inFlight = 0;
    }

    /**
     * Arrow pressed. The first press while the pointer is hidden only reveals it.
     * @return true when the pointer should step immediately
     */
    public boolean keyDown(int dir, boolean wasVisible) {
        if (!wasVisible) {
            phase = Phase.REVEALING;
            revealDirs |= dir;
            return false;
        }
        revealDirs &= ~dir;
        heldDirs |= dir;
        if (phase != Phase.DRAGGING) phase = Phase.MOVING;
        return true;
    }

    /** @return true when the last held direction was released and edge scroll should flush */
    public boolean keyUp(int dir) {
        revealDirs &= ~dir;
        heldDirs &= ~dir;
        if (heldDirs != 0) return false;
        if (phase == Phase.DRAGGING) return true;
        phase = pressed ? Phase.DRAGGING : Phase.IDLE;
        return true;
    }

    public void centerDown(long time) {
        centerDownAt = time;
        pressed = true;
        phase = Phase.DRAGGING;
    }

    /** @return false when there was no matching press (a stray key-up) */
    public boolean centerUp() {
        if (centerDownAt < 0) return false;
        centerDownAt = -1;
        pressed = false;
        phase = heldDirs != 0 ? Phase.MOVING : Phase.IDLE;
        return true;
    }

    public void addEdge(float x, float y) {
        edgeX += x;
        edgeY += y;
    }

    /**
     * A brief focus loss keeps the held keys. A long one tells the caller to {@link #stop()}.
     * @param lostForMs how long focus has been gone
     */
    public boolean keepThroughFocusLoss(long lostForMs) {
        boolean live = heldDirs != 0 || phase == Phase.DRAGGING || phase == Phase.MOVING;
        return live && lostForMs < FOCUS_GRACE_MS;
    }

    public void expireScroll(long now) {
        if (inFlight != 0 && now - inFlightAt >= JS_TIMEOUT_MS) inFlight = 0;
    }

    /** Native scroll took the current debt. Does nothing while a script scroll is outstanding. */
    public boolean takeNative(long now, boolean force) {
        expireScroll(now);
        if (inFlight != 0) return false;
        if (!force && now - lastScrollMs < SCROLL_INTERVAL_MS) return false;
        if (debtX() == 0 && debtY() == 0) return false;
        edgeX = edgeY = 0;
        lastScrollMs = now;
        return true;
    }

    /**
     * Starts one script scroll and consumes the debt. Returns 0 when a script is already running, the interval
     * has not elapsed, or there is no debt (the debt is kept in those cases).
     */
    public int takeJs(long now) {
        expireScroll(now);
        if (inFlight != 0) return 0;
        if (now - lastJsMs < JS_INTERVAL_MS) return 0;
        if (debtX() == 0 && debtY() == 0) return 0;
        edgeX = edgeY = 0;
        lastScrollMs = now;
        lastJsMs = now;
        inFlight = ++scrollGen;
        inFlightAt = now;
        return inFlight;
    }

    /** @return false when {@code gen} is stale, so a late callback cannot clear a newer scroll */
    public boolean finishJs(int gen) {
        if (gen == 0 || gen != inFlight) return false;
        inFlight = 0;
        return true;
    }
}

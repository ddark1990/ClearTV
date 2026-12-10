package com.goomero.cleartv.state;

/**
 * One focus-nav round trip to the page. {@link #invalidate()} drops a callback that arrives after home,
 * a new page, or the activity pausing, so it cannot tap or open the keyboard.
 */
public final class FocusGate {
    private int generation;
    private int pending;

    public boolean pending() {
        return pending != 0;
    }

    public int begin() {
        pending = ++generation;
        return pending;
    }

    /** @return true only for the round trip that is still current */
    public boolean complete(int gen) {
        if (gen == 0 || gen != pending) return false;
        pending = 0;
        return true;
    }

    public void invalidate() {
        generation++;
        pending = 0;
    }
}

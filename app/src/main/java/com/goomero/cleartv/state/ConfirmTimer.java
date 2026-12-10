package com.goomero.cleartv.state;

/**
 * A confirm-to-delete arm. {@link #fire} runs only for the token that is still armed, so a timeout for a
 * previous theme cannot clear a newer confirmation.
 */
public final class ConfirmTimer {
    private String armed;
    private int token;

    public String armed() {
        return armed;
    }

    public int arm(String id) {
        armed = id;
        return ++token;
    }

    /** @return true when this timeout is still the armed confirmation */
    public boolean fire(int tok) {
        if (tok == 0 || tok != token || armed == null) return false;
        armed = null;
        return true;
    }

    public void clear() {
        armed = null;
        token++;
    }
}

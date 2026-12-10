package com.goomero.cleartv.state;

/**
 * One-shot adoption of a saved sign-in, with a single retry when the attempt fails. Nothing to adopt, or a
 * success, finishes it. An explicit sign-out finishes it so cookies are not adopted again.
 */
public final class SessionRecovery {
    private int tries;

    public boolean allow() {
        return tries < 2;
    }

    public int tries() {
        return tries;
    }

    public void nothingToDo() {
        tries = 2;
    }

    public void result(boolean ok) {
        tries = ok ? 2 : tries + 1;
    }
}

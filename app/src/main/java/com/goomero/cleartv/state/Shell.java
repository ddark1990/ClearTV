package com.goomero.cleartv.state;

/**
 * What the main screen is showing. Home, an open service and HTML fullscreen are mutually exclusive:
 * showing home always leaves fullscreen, and fullscreen exists only over a service.
 */
public final class Shell {
    public enum Mode { HOME, SERVICE, FULLSCREEN }

    private Mode mode = Mode.HOME;

    public Mode mode() {
        return mode;
    }

    public void showHome() {
        mode = Mode.HOME;
    }

    public void showService() {
        mode = Mode.SERVICE;
    }

    /** Fullscreen only from a service. A second request, or one while home is up, is refused. */
    public boolean showFullscreen() {
        if (mode != Mode.SERVICE) return false;
        mode = Mode.FULLSCREEN;
        return true;
    }

    /** Leaves fullscreen for the service underneath. */
    public boolean exitFullscreen() {
        if (mode != Mode.FULLSCREEN) return false;
        mode = Mode.SERVICE;
        return true;
    }

    /** A dead renderer restores the page while a service (including fullscreen) is up, and home otherwise. */
    public boolean restorePage() {
        return mode != Mode.HOME;
    }
}

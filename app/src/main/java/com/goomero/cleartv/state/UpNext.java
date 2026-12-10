package com.goomero.cleartv.state;

/**
 * Up next. One phase instead of a pile of flags: before the credits, counting through them, counting after the
 * end, cancelled, or waiting on the card after the end.
 */
public final class UpNext {
    public enum Phase { BEFORE_END, CREDITS_COUNTDOWN, POST_END_COUNTDOWN, CANCELLED, ENDED }

    public enum Step { NONE, SHOW_COUNT, SHOW_HOLD, HIDE, PLAY, EXIT }

    public static final int COUNTDOWN_S = 10;

    private Phase phase = Phase.BEFORE_END;
    private int seconds = -1;
    private boolean card;

    public Phase phase() {
        return phase;
    }

    public int seconds() {
        return seconds;
    }

    public boolean card() {
        return card;
    }

    public Step onEnded(boolean hasNext, boolean autoplay) {
        if (phase == Phase.CANCELLED || !hasNext) {
            card = false;
            seconds = -1;
            return Step.EXIT;
        }
        if (autoplay) {
            phase = Phase.ENDED;
            card = false;
            seconds = -1;
            return Step.PLAY;
        }
        phase = Phase.ENDED;
        seconds = -1;
        card = true;
        return Step.SHOW_HOLD;
    }

    /**
     * One second of playback. {@code creditsMs} is the service's end-credit time, or 0 to count the last
     * {@link #COUNTDOWN_S} seconds.
     */
    public Step tick(boolean hasNext, boolean live, long pos, long dur, long creditsMs, boolean playing, boolean autoplay) {
        if (phase == Phase.CANCELLED) {
            card = false;
            return Step.HIDE;
        }
        if (phase == Phase.ENDED || phase == Phase.POST_END_COUNTDOWN) return tickEnded(autoplay);
        if (!hasNext || live || dur <= 0) return hide();
        long startAt = creditsMs > 0 && creditsMs < dur ? creditsMs : dur - COUNTDOWN_S * 1000L;
        if (pos < startAt) return hide();
        if (!playing) return Step.NONE;
        if (autoplay) {
            phase = Phase.CREDITS_COUNTDOWN;
            if (seconds < 0) seconds = COUNTDOWN_S;
            else seconds--;
            if (seconds <= 0) return Step.PLAY;
            card = true;
            return Step.SHOW_COUNT;
        }
        phase = Phase.BEFORE_END;
        seconds = -1;
        card = true;
        return Step.SHOW_HOLD;
    }

    private Step tickEnded(boolean autoplay) {
        if (!card && seconds < 0) return Step.NONE;
        if (seconds >= 0 && autoplay) {
            phase = Phase.POST_END_COUNTDOWN;
            seconds--;
            if (seconds <= 0) return Step.PLAY;
            card = true;
            return Step.SHOW_COUNT;
        }
        if (phase == Phase.POST_END_COUNTDOWN && !autoplay) {
            phase = Phase.ENDED;
            seconds = -1;
        }
        if (card && seconds < 0) return Step.NONE;
        card = true;
        seconds = -1;
        return Step.SHOW_HOLD;
    }

    /** @return true when playback had already ended, so the controls should stay up */
    public boolean cancel() {
        boolean ended = phase == Phase.ENDED || phase == Phase.POST_END_COUNTDOWN;
        phase = Phase.CANCELLED;
        card = false;
        seconds = -1;
        return ended;
    }

    /**
     * The saved Autoplay next switch changed. While the card is up, the countdown follows it. While a video is
     * still playing and the card is hidden, nothing about this episode changes: the next credits read the switch
     * themselves. Turning it on here must not start the next title.
     */
    public Step applyPreference(boolean on) {
        if (!card) return Step.NONE;
        return toggle(on);
    }

    public Step toggle(boolean on) {
        if (phase == Phase.CANCELLED) return Step.HIDE;
        if (on) {
            seconds = COUNTDOWN_S;
            phase = (phase == Phase.ENDED || phase == Phase.POST_END_COUNTDOWN)
                    ? Phase.POST_END_COUNTDOWN : Phase.CREDITS_COUNTDOWN;
            card = true;
            return Step.SHOW_COUNT;
        }
        seconds = -1;
        if (phase == Phase.POST_END_COUNTDOWN) phase = Phase.ENDED;
        card = true;
        return Step.SHOW_HOLD;
    }

    /** The next title started. The card is gone; a new player owns the next countdown. */
    public void consume() {
        phase = Phase.ENDED;
        card = false;
        seconds = -1;
    }

    private Step hide() {
        phase = Phase.BEFORE_END;
        card = false;
        seconds = -1;
        return Step.HIDE;
    }
}

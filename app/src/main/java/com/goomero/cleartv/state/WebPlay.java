package com.goomero.cleartv.state;

/**
 * Web player as the page reports it: cover, playing, or ended. Clock polls and console lines both go through
 * here, so a second "ended" or a second first frame does not run twice. A title counts as live only after the
 * clock has stayed without a duration; a duration of 0 while metadata is still loading does not.
 */
public final class WebPlay {
    public enum Phase { COVER, PLAYING, ENDED }

    public enum Event { NONE, STARTED, ENDED, PLAY_CHANGED }

    /** Polls with no duration before a stream is treated as live. */
    public static final int LIVE_POLLS = 3;
    /** Polls parked on the last moments of a title before it counts as ended (the page may not say so). */
    public static final int END_POLLS = 4;

    private Phase phase = Phase.COVER;
    private double time;
    private double duration;
    private boolean playing;
    private boolean sawDuration;
    private int livePolls;
    private int endTicks;

    public Phase phase() {
        return phase;
    }

    public double time() {
        return time;
    }

    public double duration() {
        return duration;
    }

    public boolean playing() {
        return playing;
    }

    public boolean coverUp() {
        return phase == Phase.COVER;
    }

    public boolean isLive() {
        return phase != Phase.COVER && !sawDuration && livePolls >= LIVE_POLLS;
    }

    /** Optimistic play or pause from the remote. The next {@link #clock} is the page's answer. */
    public void desired(boolean play) {
        playing = play;
    }

    public Event clock(double t, double d, boolean play) {
        boolean was = playing;
        time = t;
        duration = d;
        playing = play;
        boolean starting = phase == Phase.COVER && play && t >= 0.5;
        if (d > 0) {
            sawDuration = true;
            livePolls = 0;
        } else if (play && (phase == Phase.PLAYING || starting)) {
            livePolls++;
        }
        if (starting) {
            phase = Phase.PLAYING;
            return Event.STARTED;
        }
        if (phase == Phase.PLAYING && sawDuration && d > 0 && t >= d - 2.5) {
            if (++endTicks == END_POLLS) {
                phase = Phase.ENDED;
                return Event.ENDED;
            }
        } else if (phase != Phase.ENDED) {
            endTicks = 0;
        }
        if (phase == Phase.PLAYING && was != play) return Event.PLAY_CHANGED;
        return Event.NONE;
    }

    public Event consoleStart() {
        if (phase != Phase.COVER) return Event.NONE;
        phase = Phase.PLAYING;
        playing = true;
        return Event.STARTED;
    }

    public Event consoleEnd() {
        if (phase == Phase.ENDED) return Event.NONE;
        phase = Phase.ENDED;
        endTicks = END_POLLS;
        return Event.ENDED;
    }
}

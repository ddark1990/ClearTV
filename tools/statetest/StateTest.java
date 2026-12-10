package com.goomero.cleartv.state;

import java.util.Arrays;

/** Transitions for the explicit screen, pointer, browse, player and tune models. */
public final class StateTest {
    private static int failed;

    static void check(boolean ok, String what) {
        if (!ok) {
            failed++;
            System.out.println("FAIL " + what);
        }
    }

    public static void main(String[] a) {
        shell();
        pointer();
        focus();
        playing();
        browse();
        upNext();
        seek();
        web();
        tune();
        confirm();
        recovery();
        if (failed > 0) {
            System.out.println(failed + " failed");
            System.exit(1);
        }
        System.out.println("state ok");
    }

    static void shell() {
        Shell s = new Shell();
        check(s.mode() == Shell.Mode.HOME && !s.restorePage(), "starts on home");
        check(!s.showFullscreen(), "fullscreen refused on home");
        check(s.mode() == Shell.Mode.HOME, "still home");
        s.showService();
        check(s.restorePage() && s.showFullscreen(), "fullscreen over a service");
        check(s.mode() == Shell.Mode.FULLSCREEN && !s.showFullscreen(), "a second fullscreen is refused");
        s.showHome();
        check(s.mode() == Shell.Mode.HOME && !s.restorePage(), "home leaves fullscreen");
        s.showService();
        s.showFullscreen();
        check(s.exitFullscreen() && s.mode() == Shell.Mode.SERVICE, "exit returns to the service");
        check(!s.exitFullscreen(), "exit is a no-op on a service");
    }

    static void pointer() {
        Pointer p = new Pointer();
        check(!p.keyDown(Pointer.DIR_R, false) && p.phase() == Pointer.Phase.REVEALING, "first press reveals");
        check(p.revealDirs() == Pointer.DIR_R && p.heldDirs() == 0, "reveal does not move");
        check(p.keyDown(Pointer.DIR_R, true) && p.phase() == Pointer.Phase.MOVING, "next press moves");
        check(p.heldDirs() == Pointer.DIR_R && p.revealDirs() == 0, "reveal bit cleared once moving");
        check(p.keepThroughFocusLoss(50) && p.heldDirs() == Pointer.DIR_R, "a focus blip keeps the held key");
        check(!p.keepThroughFocusLoss(Pointer.FOCUS_GRACE_MS), "a real focus loss does not keep going");
        p.centerDown(10);
        check(p.phase() == Pointer.Phase.DRAGGING && p.pressed(), "ok drags");
        p.stop();
        check(p.phase() == Pointer.Phase.IDLE && !p.pressed() && p.centerDownAt() < 0 && p.heldDirs() == 0, "stop clears drag");

        p.addEdge(10, 4);
        int gen = p.takeJs(0);
        check(gen != 0 && !p.hasDebt() && p.jsBusy(), "script scroll takes the debt");
        p.addEdge(3, 0);
        check(p.takeJs(10) == 0 && p.hasDebt(), "a second script waits and keeps the new debt");
        check(!p.finishJs(gen - 1) && p.jsBusy(), "a stale callback is ignored");
        check(p.finishJs(gen) && !p.jsBusy(), "the matching callback clears the gate");
        int next = p.takeJs(Pointer.JS_INTERVAL_MS);
        check(next != 0 && next != gen, "the waiting debt can go out");
        p.expireScroll(Pointer.JS_INTERVAL_MS + Pointer.JS_TIMEOUT_MS);
        check(!p.jsBusy(), "a script that never returns stops blocking");
        p.addEdge(1, 0);
        int late = p.takeJs(Pointer.JS_INTERVAL_MS * 3 + Pointer.JS_TIMEOUT_MS);
        p.stop();
        check(late != 0 && !p.finishJs(late) && !p.jsBusy() && !p.hasDebt(), "stop invalidates the script");
    }

    static void focus() {
        FocusGate g = new FocusGate();
        int a = g.begin();
        int b = g.begin();
        check(a != b && !g.complete(a) && g.pending(), "an older nav cannot complete");
        check(g.complete(b) && !g.pending(), "the current nav completes once");
        int c = g.begin();
        g.invalidate();
        check(!g.complete(c) && !g.pending(), "home or pause drops the nav");
    }

    static void playing() {
        PlayingReports r = new PlayingReports(2);
        check(r.setDocument("https://a/"), "first document clears");
        r.set("f1", true);
        check(!r.setDocument("https://a/") && r.playing("f1"), "the same document keeps a subframe");
        r.set("f2", true);
        r.set("f3", true);
        check(r.size() == 2 && !r.playing("f1") && r.playing("f3"), "oldest report drops, the rest stay");
        check(r.setDocument("https://b/") && !r.any(), "a new document starts empty");
        r.set("f3", true);
        r.set("f3", false);
        check(!r.playing("f3"), "a pause removes the frame");
    }

    static void browse() {
        BrowseLoad b = new BrowseLoad();
        int g = b.begin(BrowseLoad.Kind.CACHE);
        check(b.noteShown(g), "cache is on screen");
        check(b.arrive(g, false) == BrowseLoad.Arrival.KEEP, "a failed refresh keeps the cache");
        g = b.begin(BrowseLoad.Kind.PARTIAL);
        check(b.noteShown(g), "partial similar rows are on screen");
        check(b.arrive(g, false) == BrowseLoad.Arrival.FAIL, "a failed similar load is not finished");
        g = b.begin(BrowseLoad.Kind.PARTIAL);
        b.noteShown(g);
        check(b.arrive(g, true) == BrowseLoad.Arrival.REPLACE, "the full page replaces the partial");
        int old = b.begin(BrowseLoad.Kind.FRESH);
        int neu = b.begin(BrowseLoad.Kind.FRESH);
        check(b.arrive(old, true) == BrowseLoad.Arrival.DROP, "a stale page is dropped");
        check(b.arrive(neu, false) == BrowseLoad.Arrival.SHOW, "the current failure is shown");

        b.section();
        b.search();
        b.detail();
        check(b.screen() == BrowseLoad.Screen.DETAIL, "a title is its own screen");
        b.closeDetail(true);
        check(b.screen() == BrowseLoad.Screen.SEARCH, "back from a title returns to search");

        int page = b.begin(BrowseLoad.Kind.FRESH);
        check(b.startPaging("t"), "paging starts");
        b.begin(BrowseLoad.Kind.FRESH);
        check(b.startPaging("n"), "the new page can page");
        check(!b.finishPaging(page) && b.loadingMore(), "the old completion does not clear the new fetch");
        check(b.finishPaging(b.generation()), "the current completion clears it");
        check(b.pagingToken() != null, "the token is still there to restore on failure");

        int row = b.generation();
        check(b.finishRow(row, true, true) == BrowseLoad.Row.RETRY, "a row error keeps its token");
        check(b.finishRow(row, false, true) == BrowseLoad.Row.END, "an empty row is the end");
        check(b.finishRow(row - 1, true, false) == BrowseLoad.Row.DROP, "a stale row answer is dropped");
        b.invalidate();
        check(b.generation() != row && !b.loadingMore(), "back drops paging");
    }

    static void upNext() {
        UpNext u = new UpNext();
        check(u.tick(true, false, 1_000, 60_000, 50_000, true, true) == UpNext.Step.HIDE, "before the credits the card is hidden");
        check(u.tick(true, false, 50_000, 60_000, 50_000, true, true) == UpNext.Step.SHOW_COUNT
                && u.seconds() == UpNext.COUNTDOWN_S && u.phase() == UpNext.Phase.CREDITS_COUNTDOWN, "credits start at 10");
        for (int i = 0; i < 9; i++) u.tick(true, false, 51_000, 60_000, 50_000, true, true);
        check(u.tick(true, false, 52_000, 60_000, 50_000, true, true) == UpNext.Step.PLAY, "the tenth second plays next");

        UpNext hold = new UpNext();
        check(hold.tick(true, false, 50_000, 60_000, 50_000, true, false) == UpNext.Step.SHOW_HOLD
                && hold.phase() == UpNext.Phase.BEFORE_END, "autoplay off waits on the card");
        check(hold.onEnded(true, false) == UpNext.Step.SHOW_HOLD && hold.phase() == UpNext.Phase.ENDED, "the end waits");
        check(hold.toggle(true) == UpNext.Step.SHOW_COUNT && hold.phase() == UpNext.Phase.POST_END_COUNTDOWN, "autoplay on the card counts");
        check(hold.cancel(), "back at the end keeps the controls");
        check(hold.phase() == UpNext.Phase.CANCELLED && !hold.card(), "cancel hides the card");
        check(hold.tick(true, false, 55_000, 60_000, 50_000, true, true) == UpNext.Step.HIDE, "cancel sticks");

        UpNext go = new UpNext();
        check(go.onEnded(true, true) == UpNext.Step.PLAY, "autoplay at the end starts the next title");
        go.consume();
        check(go.tick(true, false, 60_000, 60_000, 50_000, false, true) == UpNext.Step.NONE, "after the next title starts the card stays gone");
        check(go.onEnded(false, true) == UpNext.Step.EXIT, "nothing next leaves");
        UpNext intro = new UpNext();
        check(intro.tick(true, true, 1, 0, 0, true, true) == UpNext.Step.HIDE, "live has no countdown");

        UpNext mid = new UpNext();
        check(mid.applyPreference(true) == UpNext.Step.NONE && mid.phase() == UpNext.Phase.BEFORE_END,
                "the options switch does not start the next title");
        check(mid.tick(true, false, 1_000, 60_000, 50_000, true, true) == UpNext.Step.HIDE, "playback continues");
        UpNext card = new UpNext();
        check(card.tick(true, false, 50_000, 60_000, 50_000, true, false) == UpNext.Step.SHOW_HOLD, "card up");
        check(card.applyPreference(true) == UpNext.Step.SHOW_COUNT && card.seconds() == UpNext.COUNTDOWN_S,
                "the card follows the same switch");
    }

    static void seek() {
        Seek s = new Seek();
        long dur = 3_600_000;
        long a = s.advance(10_000, 30_000, 0, dur);
        long b = s.advance(10_000, 30_000, 120, dur);
        long c = s.advance(10_000, 30_000, 240, dur);
        check(a == 40_000 && b == 70_000 && c == 100_000, "a burst steps from the target, not the stale report: " + a + "," + b + "," + c);
        check(s.display(40_000, 300) == 100_000, "an older landing does not replace the latest target");
        check(s.display(10_000, 500) == 100_000, "the playhead staying put does not snap the bar back");
        long back = s.advance(12_000, -30_000, 600, dur);
        check(back == 70_000, "rewind reverses from the target already sent: " + back);
        check(s.display(100_000, 700) == 70_000, "a report from before the rewind is ignored");
        check(s.display(69_000, 600 + Seek.ECHO_MS) == 69_000 && !s.pending(), "a close report after the echo window lands");

        Seek held = new Seek();
        held.advance(0, 30_000, 0, dur);
        check(held.display(30_000, 100) == 30_000 && held.pending(), "an immediate echo does not clear the guard");
        check(held.display(1_000, 200) == 30_000, "a late older report is still ignored");
        check(held.display(30_000, Seek.ECHO_MS) == 30_000 && !held.pending(), "the same report later counts as landed");

        Seek give = new Seek();
        give.advance(5_000, 30_000, 0, dur);
        check(give.display(5_000, Seek.SETTLE_MS - 1) == 35_000, "the target is kept until the settle time");
        check(give.display(5_000, Seek.SETTLE_MS) == 5_000 && !give.pending(), "a seek the player never reaches is dropped");

        Seek edge = new Seek();
        check(edge.advance(2_000, -30_000, 0, dur) == 0, "rewind stops at the start");
        check(edge.advance(0, -10_000, 100, dur) == 0, "another rewind at the start stays there");
        Seek end = new Seek();
        check(end.advance(dur - 5_000, 30_000, 0, dur) == dur - 1000, "forward stops just before the end");
        check(end.advance(dur - 20_000, 30_000, 100, dur) == dur - 1000, "a stale report cannot pull the end back");

        Seek keys = new Seek();
        long p = 0;
        for (int i = 0; i < 8; i++) p = keys.advance(0, 10_000, i * 40L, dur);
        check(p == 80_000, "eight quick taps of 10 s land at 80 s: " + p);
        check(keys.display(20_000, 400) == 80_000, "the first taps landing out of order stay behind");
    }

    static void web() {
        WebPlay w = new WebPlay();
        check(w.clock(0.1, 0, true) == WebPlay.Event.NONE && w.coverUp(), "a twitch does not lift the cover");
        check(w.clock(0.6, 0, true) == WebPlay.Event.STARTED && !w.isLive(), "the clock lifts the cover, duration unknown is not live yet");
        check(w.clock(1, 0, true) == WebPlay.Event.NONE, "second poll");
        check(w.clock(2, 0, true) == WebPlay.Event.NONE && w.isLive(), "three empty durations are live");
        WebPlay vod = new WebPlay();
        vod.consoleStart();
        check(vod.clock(1, 0, true) == WebPlay.Event.NONE && !vod.coverUp(), "console and clock share one start");
        check(vod.consoleStart() == WebPlay.Event.NONE, "start runs once");
        vod.clock(10, 30, true);
        check(!vod.isLive(), "a real duration is not live");
        check(vod.clock(28, 30, true) == WebPlay.Event.NONE, "near the end once");
        vod.clock(28, 30, true);
        vod.clock(28, 30, true);
        check(vod.clock(28.2, 30, true) == WebPlay.Event.ENDED, "the fourth poll ends it");
        check(vod.consoleEnd() == WebPlay.Event.NONE, "ended runs once");
        WebPlay cut = new WebPlay();
        cut.consoleStart();
        check(cut.consoleEnd() == WebPlay.Event.ENDED, "the page's ended line wins");
        cut.desired(false);
        check(!cut.playing(), "the remote can ask for pause");
    }

    static void tune() {
        Tune t = new Tune();
        int old = t.begin("a", true);
        int neu = t.begin("b", true);
        check(!t.accept(old) && t.accept(neu) && !t.retried(), "a newer tune wins and a channel change clears recovery");
        check(t.beginRecover() > 0 && t.phase() == Tune.Phase.RECOVERING, "recovery starts");
        check(t.beginRecover() == 0, "a second recovery waits");
        int gen = t.generation();
        t.recoverFailed(gen);
        check(!t.retried() && t.phase() == Tune.Phase.PLAYING, "a failed boot does not spend the retry");
        int again = t.beginRecover();
        t.recoverBooted(again);
        check(t.retried(), "a booted recovery spends the retry");
        check(t.beginRecover() == -1, "the next failure gives up");
        t.playing(again);
        t.noteReady();
        check(!t.retried(), "a healthy playback resets the retry");
        int live = t.beginSame();
        t.invalidate();
        check(!t.accept(live) && t.phase() == Tune.Phase.IDLE, "releasing the player drops the boot");
        check(Tune.indexOf(Arrays.asList("x", "y"), "y") == 1, "zap finds a channel by id");
        check(Tune.indexOf(Arrays.asList("x"), "missing") == -1, "a channel that is not in the list is not row 0");
    }

    static void confirm() {
        ConfirmTimer c = new ConfirmTimer();
        int first = c.arm("a");
        int second = c.arm("b");
        check(!c.fire(first) && "b".equals(c.armed()), "an old delete timeout does not clear the new one");
        c.clear();
        check(c.armed() == null && !c.fire(second), "confirm or leave disarms the timeout");
        int third = c.arm("c");
        check(c.fire(third) && c.armed() == null, "the armed timeout fires once");
    }

    static void recovery() {
        SessionRecovery r = new SessionRecovery();
        check(r.allow(), "a saved sign-in can be tried");
        r.result(false);
        check(r.allow() && r.tries() == 1, "one failure gets one retry");
        r.result(false);
        check(!r.allow(), "a second failure stops");
        SessionRecovery done = new SessionRecovery();
        done.result(true);
        check(!done.allow(), "success finishes it");
        SessionRecovery none = new SessionRecovery();
        none.nothingToDo();
        check(!none.allow(), "nothing to adopt finishes it");
    }
}

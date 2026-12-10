package com.goomero.cleartv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.goomero.cleartv.tv.PlaybackLog;

/** Prints the saved playback log to logcat. Sent from adb; the app does not send it itself. */
public final class PlaybackLogDumpReceiver extends BroadcastReceiver {
    public static final String ACTION = "com.goomero.cleartv.DUMP_PLAYBACK_LOG";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION.equals(intent.getAction())) return;
        PlaybackLog.dumpToLogcat(context);
    }
}

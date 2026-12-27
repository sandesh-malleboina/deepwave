package dev.local.deepwave;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Brings the engine back after a reboot or an app update, if it was switched on. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (!Prefs.enabled(c)) return;
        try {
            EngineService.poke(c);
        } catch (Throwable e) {
            Log.w(EngineService.TAG, "could not start after " + i.getAction(), e);
        }
    }
}

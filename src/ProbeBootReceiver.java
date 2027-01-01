package cn.keyra.community;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Restores only the read-only collector; never clears the user's manual stop. */
public final class ProbeBootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !AccessMode.root(context)) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        if (context.getSharedPreferences(CarProbeService.CONTROL, Context.MODE_PRIVATE)
                .getBoolean(CarProbeService.MANUAL_STOP, false)) {
            Log.i("HandleProbeBoot", "manual_stop_preserved");
            return;
        }
        try {
            context.startForegroundService(new Intent(context, CarProbeService.class));
            Log.i("HandleProbeBoot", "collector_requested action=" + action);
        } catch (RuntimeException failure) {
            Log.w("HandleProbeBoot", "collector_start_rejected " + failure.getClass().getSimpleName());
        }
    }
}

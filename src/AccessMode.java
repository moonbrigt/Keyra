package cn.keyra.community;

import android.content.Context;

/** Explicit authority selection. ADB mode never falls back to su. */
final class AccessMode {
    static final String KEY="access-mode-v1";
    static boolean root(Context context){return context.getSharedPreferences(CarProbeService.CONTROL,0).getBoolean(KEY,false);}
    static boolean ready(Context context){
        return root(context) && CarProbeService.active && RootSensorBridge.ready();
    }
    static void select(MainActivity a,boolean root){
        if(a.busy || root(a)==root)return;
        if(!root)DarkWatch.cancel(a);
        a.stopService(new android.content.Intent(a,CarProbeService.class));
        a.prefs.edit().putBoolean(KEY,root).putBoolean(CarProbeService.LIVE,false).remove(MicroPrep.PREF).remove(MediaKeeper.PREF).remove(Proximity.KEY).remove(Proximity.TREND).remove(Proximity.SOLO_TREND).remove(FreezeReview.KEY)
            .putBoolean(CarProbeService.MANUAL_STOP,true)
            .putInt(Proximity.REVISION,a.prefs.getInt(Proximity.REVISION,0)+1)
            .putInt(CarProbeService.GENERATION,a.prefs.getInt(CarProbeService.GENERATION,0)+1).apply();
        CarProbeService.resetStatus();
        a.refresh();
    }
}

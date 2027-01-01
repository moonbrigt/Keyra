package cn.keyra.community;

import android.content.Context;
import android.os.SystemClock;

/** The chosen permission path supplies fresh read-only evidence, never vehicle commands. */
final class VehicleState {
    static final String UNKNOWN="X000X0"+"0000000000000000";
    static final class Reading {
        final String value;
        final boolean timedOut;
        Reading(String current){this(current,false);}
        private Reading(String current,boolean timeout){value=current;timedOut=timeout;}
        static Reading invalid(){return new Reading("X000X");}
        static Reading timeout(){return new Reading("X000X",true);}
    }
    static Reading departure(Context context,String challenge){
        return AccessMode.ready(context)?RootSensorBridge.departureReading(challenge):Reading.invalid();
    }
    static String report(Context context,String challenge){
        return report(context,challenge,false);
    }
    static String report(Context context,String challenge,boolean keepRearOnly){
        return report(context,challenge,keepRearOnly,false);
    }
    static String report(Context context,String challenge,boolean keepRearOnly,boolean stateOnly){
        String value=AccessMode.ready(context)?RootSensorBridge.vehicleReport(challenge,stateOnly):null;
        if(value==null || value.length()!=(stateOnly?5:22))return stateOnly?"X000X":UNKNOWN;
        return normalize(value,keepRearOnly);
    }
    static String normalize(String value,boolean keepRearOnly){
        if(value==null || !value.matches("[LUMRX][01]{3}[DAX]([01][0-9A-F]{16})?"))return UNKNOWN;
        if(value.startsWith("M") || (!keepRearOnly && value.startsWith("R")))return "X"+value.substring(1);
        return value;
    }
    private static boolean readable(String value){
        return value!=null && value.matches("[LUMRX][01]{3}[DAX]([01][0-9A-F]{16})?");
    }
    private static String locksAndPower(String value){
        return (value.startsWith("R")?"四侧门未锁、后背门已锁":value.startsWith("L")?"五门已锁":value.startsWith("U")?"五门已解锁":value.startsWith("M")?"门锁状态不一致":"锁态未知")
            +" · "+(value.charAt(4)=='D'?"已下电":value.charAt(4)=='A'?"未下电":"电源未知");
    }
    static String brief(String value){
        if(!readable(value))return "车况暂不可用";
        return locksAndPower(value)+"\n"+(value.charAt(3)=='1'?"五门关闭":"未确认五门关闭")
                +(value.charAt(1)=='1'?"":" · 未确认 P 挡")+(value.charAt(2)=='1'?"":" · 未确认零速");
    }
    static String describe(String value){
        if(!readable(value))return "车况暂不可用";
        return locksAndPower(value)
            +"\n"+(value.charAt(1)=='1'?"P 挡":"未确认 P 挡")+" · "+(value.charAt(2)=='1'?"零速":"未确认零速")
            +" · "+(value.charAt(3)=='1'?"五门关闭":"未确认五门关闭")
            +(value.length()==5?"":"\n"+(value.charAt(5)=='1'?"车辆标识可读":"车辆标识不可用，联动暂停"));
    }
    static Micro.Snapshot sample(Context context){
        long start=SystemClock.elapsedRealtime();
        if(AccessMode.ready(context)){
            String value=RootSensorBridge.vehicleReport("00000000 000000000000",true);
            if(value==null)value=UNKNOWN;
            return new Micro.Snapshot(value.charAt(0)=='L'?Micro.Doors.LOCKED:
                value.charAt(0)=='U'?Micro.Doors.UNLOCKED:(value.charAt(0)=='M'||value.charAt(0)=='R')?Micro.Doors.MIXED:Micro.Doors.UNKNOWN,
                value.charAt(4)=='D'?Micro.Power.OFF:value.charAt(4)=='A'?Micro.Power.ON:Micro.Power.UNKNOWN,start,value.charAt(0)=='R');
        }
        return new Micro.Snapshot(Micro.Doors.UNKNOWN,Micro.Power.UNKNOWN,start);
    }
}

package cn.keyra.community;

import android.content.Context;
import android.os.SystemClock;

/** Two independent, time-bounded vehicle samples. No send or retry path. */
final class DoorProof {
    static String sample(Context c){
        long at=SystemClock.elapsedRealtime();
        String value=AccessMode.ready(c)?RootSensorBridge.vehicleReport("00000000 "+Proximity.nonce(),true):null;
        long elapsed=SystemClock.elapsedRealtime()-at;
        return elapsed>=0 && elapsed<=500 && value!=null && value.matches("[LUMRX][01]{3}[DAX]")?value:"X000X";
    }
    static char stable(String a,String b){
        if(a==null || b==null || !a.matches("[LUMR]11[01][DAX]") || !b.matches("[LUMR]11[01][DAX]") ||
                !a.substring(0,4).equals(b.substring(0,4)))return 'X';
        if(a.charAt(0)=='L' && a.charAt(3)!='1')return 'X';
        return a.charAt(0);
    }
    static boolean matches(int direction,char state){
        return direction==Micro.LOCK && state=='L' || direction==Micro.UNLOCK && (state=='U' || state=='R');
    }
    static String describe(char state){
        switch(state){
            case 'L':return "五门已锁";
            case 'U':return "五门已解锁";
            case 'R':return "四侧门已解锁，尾门仍锁";
            case 'M':return "各门锁态不一致，请现场确认";
            default:return "锁态未确认，请现场核实";
        }
    }
    static String check(Context c){
        String a=sample(c);
        SystemClock.sleep(380);
        String b=sample(c);
        return describe(stable(a,b));
    }
}

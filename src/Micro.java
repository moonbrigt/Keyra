package cn.keyra.community;

/** A read-only policy. A board receipt is transport acknowledgement only. */
final class Micro {
    static final int UNLOCK=1, LOCK=2, OFF=4;
    enum Doors { LOCKED, UNLOCKED, MIXED, UNKNOWN }
    enum Power { OFF, ON, UNKNOWN }
    enum Step { DISABLED, UNKNOWN, BLOCKED, UNLOCK, LOCK, WAIT_LOCK, KEEP_POWER, CHECK_OFF, ALREADY_OFF }

    static int options(int bits) {
        return bits & ((bits & LOCK)==0 ? UNLOCK : UNLOCK|LOCK|OFF);
    }

    static Doors doors(int[] states, int locked, int unlocked) {
        if(states.length!=5 || locked==unlocked)return Doors.UNKNOWN;
        int count=0;
        for(int s:states){
            if(s==locked)count++;
            else if(s!=unlocked)return Doors.UNKNOWN;
        }
        return count==5?Doors.LOCKED:count==0?Doors.UNLOCKED:Doors.MIXED;
    }

    static final class Snapshot {
        final Doors doors;
        final Power power;
        final long sampled;
        final boolean rearOnly;
        Snapshot(Doors d,Power p,long t){this(d,p,t,false);}
        Snapshot(Doors d,Power p,long t,boolean rear){
            doors=d;power=p;sampled=t;rearOnly=rear && d==Doors.MIXED;
        }
        boolean fresh(long now){return sampled>=0 && now>=sampled && now-sampled<=2000;}
        String label(){
            String d=rearOnly?"四侧门未锁、后背门已锁":doors==Doors.LOCKED?"五门已锁":doors==Doors.UNLOCKED?"五门已解锁":doors==Doors.MIXED?"门锁状态不一致":"门锁未知";
            return d+"  ·  "+(power==Power.OFF?"已下电":power==Power.ON?"未下电":"电源未知");
        }
    }

    /** Preview is deliberately isolated from the sensor service, with no actuator. */
    static Step preview(int bits, Snapshot state, long now, boolean authorized, boolean parked,
                        boolean stopped, boolean closed, boolean phoneNear) {
        if(options(bits)==0)return Step.DISABLED;
        if(!state.fresh(now) || state.doors==Doors.UNKNOWN || state.doors==Doors.MIXED)return Step.UNKNOWN;
        if(!authorized || !parked || !stopped || !closed || !phoneNear)return Step.BLOCKED;
        if(state.doors==Doors.LOCKED)return (bits&UNLOCK)!=0?Step.UNLOCK:Step.DISABLED;
        return (bits&LOCK)!=0?Step.LOCK:Step.DISABLED;
    }
    static Step afterLock(int bits,Step previous,long requested,Snapshot outcome,long now,
                          boolean sameRequest,boolean stillSafe,boolean empty){
        if(previous!=Step.LOCK || (options(bits)&LOCK)==0)return Step.DISABLED;
        if(!sameRequest || requested<0 || now-requested>5000 || !outcome.fresh(now) ||
           outcome.sampled<=requested || outcome.doors!=Doors.LOCKED)return Step.WAIT_LOCK;
        if((bits&OFF)==0)return Step.KEEP_POWER;
        if(outcome.power==Power.OFF)return Step.ALREADY_OFF;
        if(!stillSafe || !empty || outcome.power!=Power.ON)return Step.BLOCKED;
        return Step.CHECK_OFF;
    }

    static String review(int bits,Snapshot state,long now){
        if(options(bits)==0)return "微动核验未开启";
        if(!state.fresh(now))return "车况已过期，请重新读取";
        if(state.rearOnly)return "四侧门与后背门锁态不同";
        if(state.doors==Doors.UNKNOWN || state.doors==Doors.MIXED)return "无法确认统一锁态";
        if(state.doors==Doors.UNLOCKED)return (bits&UNLOCK)!=0?"观察到解锁状态":"未观察到全部闭锁";
        if((bits&LOCK)==0)return "未观察到全部解锁";
        if((bits&OFF)==0)return "观察到闭锁状态";
        return state.power==Power.OFF?"观察到闭锁和下电":state.power==Power.ON?"已闭锁，未下电":"已闭锁，下电未知";
    }
}

package cn.keyra.community;

/** All times in monotonic milliseconds. A press always needs a real release. */
final class Press {
    // Run on the serialized USB worker. Use the rising edge even if release or USB was delayed.
    static boolean unlocked(String result){return "UNLOCKED".equals(result) || "SIDE_UNLOCKED".equals(result);}
    static final class Interval {
        private long confirmed=-1;
        boolean tooSoon(long rising){
            return confirmed>=0 && rising-confirmed<1000;
        }
        void result(String state,long now){
            if("LOCKED".equals(state) || unlocked(state) || "LOCKED_OFF".equals(state))confirmed=now;
        }
    }
    static final long MAX_HOLD_MS=1500;
    private int level=-1;
    private long rise=-1,ready=Long.MAX_VALUE;
    private boolean healthy,needsRepeat,repeated,started;
    private String filtered;

    private void resetPulse(){
        rise=-1;needsRepeat=repeated=false;
    }
    void health(boolean active,long now){
        if(healthy==active)return;
        healthy=active;ready=active?now+500:Long.MAX_VALUE;
        level=-1;started=false;filtered=null;resetPulse();
    }
    String filtered(){return filtered;}
    boolean started(){return started;}
    boolean awaitingInitialRepeat(){return needsRepeat && !repeated;}
    boolean expireFirst(long at,long now){
        if(!needsRepeat || rise!=at || now-at<=MAX_HOLD_MS)return false;
        resetPulse(); // Stay high until a real release, even if more highs arrive.
        filtered="首次按压超过 1500 毫秒仍未松开";
        return true;
    }
    long sample(int input,long now){
        filtered=null;started=false;
        if(!healthy)return -1;
        if(input!=0 && input!=1){level=-1;resetPulse();return -1;}
        if(input==level){
            // A repeat confirms the same press. Never restart duration or send from a high.
            if(input==1 && awaitingInitialRepeat() && now>rise && now-rise<=MAX_HOLD_MS){
                repeated=true;
            }
            return -1;
        }
        int previous=level;level=input;
        if(input==1){
            if(now<ready){filtered="监听启动不足 500 毫秒";return -1;}
            rise=now;
            needsRepeat=previous!=0;
            started=true;
            return -1;
        }
        long at=rise;
        boolean missing=awaitingInitialRepeat();
        resetPulse();
        if(at<0)return -1;
        if(now-at<10 || now-at>MAX_HOLD_MS)
            filtered="按压时长 "+(now-at)+" 毫秒，超出 10–1500 毫秒";
        else if(missing)
            filtered="初始松开状态未知，只收到一次按下电平";
        return filtered==null?at:-1;
    }
    static String request(String id,String challenge){
        if(id==null || challenge==null || !id.matches("[0-9A-F]{8}") || !challenge.matches("KHT "+id+" [0-9A-F]{12}"))
            throw new IllegalArgumentException("请连接已经绑定的 C3");
        return "KHP "+challenge.substring(4);
    }
    static boolean receipt(String req,String answer){
        return req!=null && req.matches("KHP [0-9A-F]{8} [0-9A-F]{12}") && ("KHA "+req.substring(4)).equals(answer);
    }
}

package cn.keyra.community;

/** Volatile only. A press ticket is useless after a new press, phone or board session. */
final class DepartureWatch {
    static final class Exit {
        final String proof,client=Proximity.nonce();
        final int press,gen,epoch;
        private String owner,stream;
        private long sampled=-1;
        private boolean opened,closed;
        boolean blocked,ended;
        Exit(String proof,int press,int gen,int epoch){
            this.proof=proof;this.press=press;this.gen=gen;this.epoch=epoch;
        }
        boolean matches(int serial,int revision,int ticket){
            return !ended && serial==press && revision==gen && ticket==epoch;
        }
        boolean accept(String link,String session,String door,String state,long now){
            if(ended)return false;
            if("-".equals(link) || "-".equals(session) || (owner!=null &&
                (!link.equals(owner) || !session.equals(stream) || now<sampled || now-sampled>2300))){
                ended=true;return false;
            }
            owner=link;stream=session;sampled=now;
            // The confirmed unlock report already established all five doors closed.
            if("O".equals(door)){opened=true;closed=false;}
            else if("C".equals(door) && opened){opened=false;closed=true;}
            else if(!"C".equals(door)){opened=closed=false;}
            if(!"FAR".equals(state)){
                if("NEAR".equals(state))blocked=false;
                return false;
            }
            if(!closed || !"C".equals(door))blocked=true;
            return !blocked;
        }
    }

    // One diagnostic on loss of a previously observed connection. Do not emit
    // periodic failures when the car is left alone or label a drop a departure.
    private boolean connected,weakReported,blockedReported,observedFar;
    private int lastRssi;
    private long missing=-1;
    private int revision=-1,epoch=-1;
    void reset(){
        connected=weakReported=blockedReported=observedFar=false;missing=-1;lastRssi=0;
    }
    String observe(int gen,int ticket,String state,long at,boolean unlocked,int dbm){
        if(gen!=revision || ticket!=epoch){reset();revision=gen;epoch=ticket;}
        if("NO_PHONE".equals(state)){
            boolean lost=(connected || unlocked) && !observedFar;
            String signal=lastRssi==0?"":"，最后有效信号 "+lastRssi+" dBm";
            reset();
            return lost?"手机安全连接中断，尚未确认本轮稳定远离，未发送锁车指令"+signal:null;
        }
        if("BUSY".equals(state) || "NO_KEY".equals(state))return null;
        connected=true;
        if(dbm>=-100 && dbm<0)lastRssi=dbm;
        if("FAR".equals(state))observedFar=true;
        if("NEAR".equals(state))observedFar=false;
        if("NO_SIGNAL".equals(state)){
            if(missing<0)missing=at;
            if(!observedFar && !weakReported && at-missing>=3000){
                weakReported=true;
                return "手机仍在线，连续 3 秒未读到有效信号，未判定远离";
            }
        }else{
            missing=-1;
            if("NEAR".equals(state))weakReported=blockedReported=false;
        }
        return null;
    }
    boolean firstBlock(){
        if(blockedReported)return false;
        blockedReported=true;return true;
    }
}

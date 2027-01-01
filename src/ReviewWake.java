package cn.keyra.community;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;

/** A single, opt-in CPU hold. No screen flag, alarm, restart or persisted consent. */
final class ReviewWake {
    static final String SOURCE="复核保活试验";
    static final long LIMIT=150000L;
    interface Lease {
        void acquire(long timeout);
        boolean held();
        void release();
    }
    interface Factory { Lease create(); }
    static ReviewWake forService(Context context,SharedPreferences prefs){
        final Context app=context.getApplicationContext();
        return new ReviewWake(prefs,()->{
            PowerManager manager=app.getSystemService(PowerManager.class);
            PowerManager.WakeLock lock=manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Keyra:Review");
            lock.setReferenceCounted(false);
            return new Lease(){
                public void acquire(long timeout){lock.acquire(timeout);}
                public boolean held(){return lock.isHeld();}
                public void release(){lock.release();}
            };
        });
    }

    private final SharedPreferences prefs;
    private final Factory factory;
    private String target="",message="";
    private int generation,binding;
    private Lease lock;
    private ActionLog log;
    private long start;
    private int checkpoint;
    private boolean closed;
    ReviewWake(SharedPreferences prefs,Factory factory){
        this.prefs=prefs;this.factory=factory;
        ActionLog.interruptedWake(prefs);
    }

    private boolean matches(){
        return !target.isEmpty() && target.equals(prefs.getString(CarProbeService.BOARD,""))
                && generation==prefs.getInt(Proximity.REVISION,0) && binding==prefs.getInt(CarProbeService.GENERATION,0)
                && prefs.getBoolean(FreezeReview.KEY,false) && !prefs.getBoolean(CarProbeService.MANUAL_STOP,false);
    }
    synchronized boolean selected(){return !target.isEmpty();}
    synchronized String detail(){return message;}
    synchronized boolean select(String board){
        if(closed || selected() || !board.matches("[0-9A-F]{8}"))return false;
        target=board;
        generation=prefs.getInt(Proximity.REVISION,0);
        binding=prefs.getInt(CarProbeService.GENERATION,0);
        if(!matches()){target="";return false;}
        message="已预约。下次安排复核时生效，停止监听或更改设置会取消。";
        return true;
    }
    synchronized void start(String board,long scheduled,long now){
        if(closed || target.isEmpty() || lock!=null)return;
        boolean valid=target.equals(board) && matches();
        if(!valid || now<scheduled || now-scheduled>=LIMIT){target="";message="条件变化，本次保活已取消";return;}
        log=new ActionLog(prefs,board,SOURCE,0);
        start=scheduled;checkpoint=0;
        try{
            lock=factory.create();
            lock.acquire(LIMIT-(now-start));
            if(!lock.held())throw new IllegalStateException();
            message="本轮已申请 CPU 保活，复核结束即释放，最长 150 秒。";
            log.step(message);
        }catch(RuntimeException unavailable){
            end(now,"申请失败，仍按原条件复核",ActionLog.UNKNOWN);
        }
    }
    synchronized void tick(long now){
        if(selected() && !matches()){cancel(now,"设置或监听变化");return;}
        if(lock==null)return;
        long elapsed=now-start;
        if(elapsed<0 || elapsed>=LIMIT){end(now,"已到保活时限",ActionLog.SKIP);return;}
        try{
            if(!lock.held()){end(now,"系统已提前释放",ActionLog.UNKNOWN);return;}
        }catch(RuntimeException unknown){end(now,"无法核实保活状态",ActionLog.UNKNOWN);return;}
        int level=elapsed>=120000?4:elapsed>=110000?3:elapsed>=60000?2:elapsed>=20000?1:0;
        if(level>checkpoint){
            checkpoint=level;
            log.step("第 "+elapsed/1000+" 秒仍在运行，已申请 CPU 保活");
        }
    }
    synchronized void finish(long now){
        if(lock!=null){tick(now);if(lock!=null)end(now,"本轮复核结束",ActionLog.OK);}
    }
    synchronized void cancel(long now,String why){
        if(!selected())return;
        target="";
        if(lock==null)message=why+"，已取消预约";
        else end(now,why,ActionLog.SKIP);
    }
    synchronized void close(){
        closed=true;
        cancel(SystemClock.elapsedRealtime(),"监听已停止");
    }
    private void end(long now,String why,int result){
        target="";
        Lease held=lock;
        lock=null;
        try{if(held!=null && held.held())held.release();}
        catch(RuntimeException error){why+="，释放未确认";result=ActionLog.UNKNOWN;}
        message=why+" · 经过 "+Math.max(0,now-start)/1000+" 秒，下一轮默认关闭。";
        log.end(result,message);
        log=null;
    }
}

package cn.keyra.community;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.List;

/** Local display only. Never feed a saved event back to a vehicle operation.
 *  One slot per decision, updated in place so quick sleep can leave a useful checkpoint.
 *  Only callers' fixed phrases may be recorded, never raw replies, IDs, or exception messages. */
final class ActionLog {
    static final int OK=1, DENIED=2, UNKNOWN=3, SKIP=4, ACTIVE=5;
    static final int LIMIT=100;
    static final String SEQ="act-seq-v1", PREFIX="act-row-v1-";
    static final class Entry {
        final long id,when;
        final int direction,result;
        final String source,detail;
        Entry(long id,long when,int direction,int result,String source,String detail){
            this.id=id;this.when=when;this.direction=direction;this.result=result;
            this.source=source;this.detail=detail;
        }
        String title(){
            if(source.startsWith("演练") || source.equals("联动模式") || source.equals("门锁核验"))return source;
            if(detail.startsWith("锁态核验 · "))return source+" · "+detail.split(" · ",3)[1];
            if(detail.startsWith("等待锁态核验"))return source+" · 锁态待核实";
            if(direction==0 && ReviewWake.SOURCE.equals(source))
                return source+" · "+(result==ACTIVE?"进行中":result==OK?"已结束":result==SKIP?"已停止":"未确认");
            if(direction==0 && source.startsWith("C3 热点"))return source+" · "+(result==OK?"联网成功":"未确认");
            if(direction==0 && source.startsWith("C3 ") && source.endsWith("复核"))return source+" · 未补发";
            if(direction==0 && "C3 微动采样".equals(source))return source+" · 仅观察";
            String action=direction==Micro.LOCK?"锁车":direction==Micro.UNLOCK?"解锁":"";
            String outcome=result==OK?"已确认":result==DENIED?"被拒":result==SKIP?"已跳过":"未确认";
            return source+" · "+action+outcome;
        }
        String encode(){
            return new JSONArray().put(id).put(when).put(direction).put(result).put(source).put(detail).toString();
        }
        static Entry decode(String encoded,long expected) throws JSONException{
            JSONArray a=new JSONArray(encoded);
            return a.getLong(0)!=expected?null:new Entry(expected,a.getLong(1),a.getInt(2),a.getInt(3),a.getString(4),a.getString(5));
        }
    }
    private static long revision;
    static synchronized long revision(){return revision;}
    static synchronized void clear(SharedPreferences p){
        SharedPreferences.Editor edit=p.edit();
        for(int i=0;i<LIMIT;i++)edit.remove(PREFIX+i);
        // Keep SEQ monotone to invalidate outstanding callbacks, including rebind to the same board.
        edit.remove(RestHistory.CURSOR).putLong(SEQ,p.getLong(SEQ,0)+LIMIT).apply();revision++;
    }
    static synchronized boolean observation(SharedPreferences p,String board,long cursor,long stamp,int direction,String source,int outcome,String detail){
        if(!board.equals(p.getString(CarProbeService.BOARD,"")) || cursor<=p.getLong(RestHistory.CURSOR,0))return false;
        long id=p.getLong(SEQ,0)+1;
        Entry row=new Entry(id,stamp,direction,outcome,source,detail);
        SharedPreferences.Editor edit=p.edit().putLong(SEQ,id).putLong(RestHistory.CURSOR,cursor)
                .putString(PREFIX+(id%LIMIT),row.encode());
        if(source.startsWith("C3 ") && source.endsWith("复核") && stamp>0 &&
                stamp>p.getLong("review-stamp-v1",0)){
            String date=new java.text.SimpleDateFormat("MM-dd HH:mm:ss",java.util.Locale.CHINA).format(new java.util.Date(stamp));
            String recent=p.getString(FreezeReview.RECENT,"");
            boolean sameReview=source.equals("C3 离车复核") && stamp-p.getLong("review-stamp-v1",0)<=133000 &&
                    (recent.endsWith(FreezeReview.VERIFIED_OFF) || recent.endsWith(FreezeReview.VERIFIED));
            edit.putLong("review-stamp-v1",stamp).putString(FreezeReview.RECENT,
                    (sameReview?recent+"\n":"")+date+"  "+source+" · "+detail);
        }
        edit.apply();
        revision++;
        if(direction==Micro.UNLOCK && source.equals("C3 自主靠近") && outcome==UNKNOWN &&
                detail.startsWith("车辆已受理") && stamp>0 && Math.abs(System.currentTimeMillis()-stamp)<20000)
            schedule(p,row);
        return true;
    }
    // A process stop can strand a checkpoint. Mark it as incomplete on a new
    // service instance. It never becomes a new lease or a timer.
    static synchronized void interruptedWake(SharedPreferences p){
        for(Entry e:recent(p)){
            if(e.direction!=0 || e.result!=ACTIVE || !ReviewWake.SOURCE.equals(e.source))continue;
            Entry ended=new Entry(e.id,e.when,0,UNKNOWN,e.source,e.detail+"。上次记录中断，未见结束。");
            p.edit().putString(PREFIX+(e.id%LIMIT),ended.encode()).apply();
            revision++;
        }
    }
    static synchronized List<Entry> recent(SharedPreferences p){
        ArrayList<Entry> list=new ArrayList<>();
        long last=p.getLong(SEQ,0);
        for(long id=last;id>0 && id>last-LIMIT;id--){
            String value=p.getString(PREFIX+(id%LIMIT),null);
            if(value==null)continue;
            try{Entry row=Entry.decode(value,id);if(row!=null)list.add(row);}
            catch(JSONException ignored){/* independent slots */}
        }
        return list;
    }
    private static void schedule(SharedPreferences p,Entry row){
        CarProbeService service=CarProbeService.current();
        if(service!=null)service.verifyLocks(p,row);
    }
    static synchronized boolean currentProof(SharedPreferences p,Entry row){
        if(!row.encode().equals(p.getString(PREFIX+(row.id%LIMIT),"")) || p.getLong(SEQ,0)-row.id>=LIMIT)return false;
        for(Entry newer:recent(p)){
            if(newer.id<=row.id)break;
            if(newer.direction!=0 && newer.result!=SKIP)return false;
        }
        return true;
    }
    static synchronized void verified(SharedPreferences p,Entry row,String first,String second){
        String key=PREFIX+(row.id%LIMIT);
        if(!currentProof(p,row))return;
        char state=DoorProof.stable(first,second);
        boolean match=DoorProof.matches(row.direction,state);
        String text="锁态核验 · "+DoorProof.describe(state)+" · "+
                row.detail.replace("等待锁态核验 · ","").replace("车辆已受理解锁，未确认门锁状态","车辆已受理解锁");
        if(row.result==SKIP){
            // A later locked car cannot prove that we sent a command.
            String power=state!='X' && first.endsWith("D") && second.endsWith("D")?"，已下电":
                    state!='X' && first.endsWith("A") && second.endsWith("A")?"，未下电":"，电源未确认";
            text=row.detail+"。离车后只读复核 · "+DoorProof.describe(state)+power;
        }
        int result=row.result==SKIP?SKIP:row.result==DENIED?DENIED:match?OK:UNKNOWN;
        p.edit().putString(key,new Entry(row.id,row.when,row.direction,result,row.source,text).encode()).apply();
        revision++;
    }
    final SharedPreferences prefs;
    final String source;
    private final long when;
    private long id;
    private int direction;
    private String previous="";
    private boolean done,observationOnly;
    DepartureTiming departure;
    ActionLog(SharedPreferences prefs,String target,String source,int dir){
        this(prefs,target,source,dir,System.currentTimeMillis());
    }
    ActionLog(SharedPreferences prefs,String target,String source,int dir,long time){
        this.prefs=prefs;this.source=source;direction=dir;when=time;
        synchronized(ActionLog.class){
            if(target.isEmpty() || !target.equals(prefs.getString(CarProbeService.BOARD,""))){done=true;return;}
            id=prefs.getLong(SEQ,0)+1;
            write(ACTIVE,"开始检查条件，尚无最终回执",true);
        }
    }
    private void write(int result,String text,boolean first){
        synchronized(ActionLog.class){
            if(done || (!first && prefs.getLong(SEQ,0)-id>=LIMIT))return;
            if(result==ACTIVE && previous.equals(text))return;
            previous=text;
            if(result!=ACTIVE){
                done=true;
                if(departure!=null)departure.sample("STOPPED");
            }
            SharedPreferences.Editor e=prefs.edit();
            if(first)e.putLong(SEQ,id);
            boolean departureCheck=departure!=null && direction==Micro.LOCK && result==SKIP && !text.startsWith("五门已锁");
            boolean verify=!observationOnly && direction!=0 && (result==OK || result==UNKNOWN || result==DENIED)
                    && CarProbeService.current()!=null;
            Entry row=new Entry(id,when,direction,verify && result==OK?UNKNOWN:result,source,
                    (verify?"等待锁态核验 · ":"")+text+(departure==null?"":"。"+departure.detail()));
            e.putString(PREFIX+(id%LIMIT),row.encode()).apply();
            if(verify || departureCheck)schedule(prefs,row);
            revision++;
        }
    }
    void intended(int dir){if(dir==Micro.UNLOCK || dir==Micro.LOCK)direction=dir;}
    void step(String text){write(ACTIVE,text,false);}
    void stage(String code){
        if("UNLOCKING".equals(code))direction=Micro.UNLOCK;
        if("LOCKING".equals(code))direction=Micro.LOCK;
        if(PowerEvent.waiting(code))step(PowerEvent.describe(code));
    }
    void observed(int result,String detail){observationOnly=true;end(result,detail);}
    void end(int result,String detail){write(result,detail,false);}
    static int outcome(String code){
        if(Press.unlocked(code) || "LOCKED".equals(code) || "LOCKED_OFF".equals(code) ||
                "WINDOW_ACCEPTED".equals(code) || "POWERED_OFF".equals(code) || "ALREADY_OFF".equals(code))return OK;
        if("REJECTED".equals(code)||"POWER_REJECTED".equals(code))return DENIED;
        if(code.contains("UNCONFIRMED")||code.startsWith("LOCKED_OFF_")||code.startsWith("WINDOW_"))return UNKNOWN;
        return SKIP;
    }
    void result(String code,String detail){
        if(Press.unlocked(code))direction=Micro.UNLOCK;
        else if("LOCKED".equals(code)||"LOCKED_OFF".equals(code)||"WINDOW_ACCEPTED".equals(code))direction=Micro.LOCK;
        end(outcome(code),detail);
    }
    void interrupted(){
        end(UNKNOWN,previous+"。流程中断或回执不完整，请核实实车");
    }
    static void note(SharedPreferences prefs,String target,String source,int dir,int result,String text){
        new ActionLog(prefs,target,source,dir).end(result,text);
    }
}

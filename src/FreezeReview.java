package cn.keyra.community;

import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A single in-memory review. Restarting, changing phones or losing the
 * collector never reconstructs an action from a saved freeze timestamp. */
final class FreezeReview {
    static final String KEY="review-after-press-v1";
    static final String RECENT="recent-review-v1";
    static volatile String status="";
    private SharedPreferences history;
    private ReviewWake wake;
    synchronized void attachWake(ReviewWake trial){wake=trial;}
    synchronized boolean requestWake(String target){
        return !tracking && wake!=null && wake.select(target);
    }
    private String board;
    private boolean tracking,lockConfirmed,powerAccepted;
    private boolean pairedReview,automatic,seenFar,sawLocked;
    private int extras,choice;
    private long completed,proofAt;
    static final String VERIFIED="已复核五门已锁，无需补发";
    static final String VERIFIED_OFF="已复核五门已锁、车辆已下电，无需补发";
    synchronized String complete(String value){
        if(value==null || !value.matches("L111[DAX]") || (extras&Proximity.WINDOWS)!=0)return null;
        if(value.endsWith("D"))return VERIFIED_OFF;
        return (choice&Micro.OFF)==0 && !powerAccepted?VERIFIED:null;
    }
    // Read-only early completion. Never move the deadline for an actual command.
    synchronized void prove(String value,int serial,long at){
        if(!automatic() || press!=serial || sampled!=at || !lockConfirmed)return;
        String confirmed=complete(value);
        if(confirmed==null){proofAt=-1;return;}
        if(proofAt<0){proofAt=at;return;}
        if(at-proofAt>=DepartureWait.INTERVAL)finish(serial,confirmed);
    }
    private String source(){return pairedReview?(automatic?"离车复核":"微动复核"):"冻结复核";}
    synchronized boolean scheduled(){return tracking && pairedReview && due>=0;}
    synchronized boolean automatic(){return scheduled() && automatic;}
    synchronized boolean enhanced(){return pairedReview;}
    synchronized boolean active(int serial){
        return tracking && press==serial && due<0;
    }
    synchronized boolean selected(int manual,int auto){
        return !pairedReview || (automatic?auto:manual)==choice;
    }
    static boolean confirmed(String result){
        return "LOCKED".equals(result) || "LOCKED_OFF".equals(result) || "LOCKED_OFF_REJECTED".equals(result);
    }
    static boolean reviewable(String result){
        return confirmed(result) || "REJECTED".equals(result) || "AUTH_FAILED".equals(result)
                || "UNCONFIRMED".equals(result) || "LOCKED_OFF_UNCONFIRMED".equals(result);
    }
    // Promote only a known lock request anchored to a fresh, pre-action phone observation.
    // Initial ambiguity is not permission to lock. A new unambiguous snapshot is mandatory.
    synchronized void schedule(int serial,long end,boolean auto,int selected,int autoBits,
                               boolean confirmed,boolean acceptedWindow){
        schedule(serial,end,auto,selected,autoBits,confirmed,acceptedWindow,false);
    }
    synchronized void schedule(int serial,long end,boolean auto,int selected,int autoBits,
                               boolean confirmed,boolean acceptedWindow,boolean acceptedPower){
        if(!tracking || serial!=press || due<0 || pairedReview)return;
        powerAccepted=acceptedPower;
        pairedReview=true;automatic=auto;choice=selected;seenFar=auto;
        lockConfirmed=sawLocked=confirmed;
        extras=(acceptedPower?0:selected&Micro.OFF)|(acceptedWindow?0:autoBits&Proximity.WINDOWS);
        completed=end;proofAt=-1;due=end+120000;
        status=source()+" · 两分钟后检查未完成项";
        if(wake!=null)wake.start(board,end,android.os.SystemClock.elapsedRealtime());
    }
    static final class Transfer {
        private String token;
        private String note="";
        String note(){return note;}
        void track(String line){
            if(line.startsWith("KHM2 ")){
                String[] f=line.split(" ");
                token=f.length==5 && f[2].matches("[0-9A-F]{12}")?f[1]+" "+f[2]:null;
            }
        }
    }
    // Transfer only a current lock attempt. The board checks the actual session and
    // owns a read-only timer. No log, cursor or saved timestamp can create it.
    synchronized void transfer(int serial,Transfer tx,String target,CarSession.Port port){
        if(!scheduled() || serial!=press || !target.equals(board) || tx.token==null ||
                !tx.token.startsWith(target+" "))return;
        String request="KRV "+tx.token;
        tx.note=" · C3 接收复核未确认，仅车机在线可复核";
        tx.token=null;
        try{
            if((request+" OK").equals(port.exchange(request+(automatic?" A":" M")))){
                tx.note=" · C3 已接收两分钟只读复核";
                status=source()+tx.note;
                return;
            }
        }catch(java.io.IOException ignored){}
        status=source()+" · C3 接收未确认，车机在线时复核";
    }
    synchronized void check(String value,int serial,long at,boolean near){
        if(!scheduled() || serial!=press)return;
        if(at<completed || at>due+1800){clear("复核已过期，未补发");return;}
        if(near && seenFar){clear("手机已折返，复核取消");return;}
        if(value==null || !value.matches("[LURX]111[DAX]")){
            clear(value==null || value.length()!=5?"车况不可用，复核取消":
                !value.startsWith("111",1)?Proximity.blocked(value,Micro.LOCK)+"，复核取消":"锁态未知，复核取消");
            return;
        }
        if(powerChanged(value)){clear("下电受理后电源状态已变化或未知，不重复下电");return;}
        if(value.startsWith("L"))sawLocked=true;
        else if(value.startsWith("X"))clear("锁态未知，复核取消");
        else if(sawLocked)clear("锁车后又解锁，复核取消");
    }
    synchronized boolean afterPower(){
        return scheduled() && powerAccepted;
    }
    synchronized boolean powerChanged(String value){
        return powerAccepted && (value==null || value.length()!=5 || value.charAt(4)!='D');
    }
    synchronized int plan(String value){
        if(!tracking || due>=0 || !pairedReview || value==null || !value.matches("[LUR]111[DAX]"))return 0;
        boolean locked=value.startsWith("L");
        if((!locked && sawLocked) || powerChanged(value))return 0;
        int missing=extras&Proximity.WINDOWS;
        if(value.charAt(4)=='A')missing|=extras&Micro.OFF;
        return locked && missing==0?0:Micro.LOCK|missing;
    }
    synchronized void beginRecord(boolean alreadyLocked){
        if(history!=null && record==null)
            record=new ActionLog(history,board,source(),alreadyLocked?0:Micro.LOCK);
    }
    synchronized void result(int serial,int outcome,String detail){
        if(!tracking || serial!=press)return;
        if(record!=null)record.end(outcome,detail);
        finish(serial,detail);
    }
    private ActionLog record;
    synchronized void attach(SharedPreferences prefs){history=prefs;status="";}
    // Display only. Never restore a timer, command, raw USB/vehicle data or phone ID from this field.
    private void save(String result){
        if(history==null || board==null || board.isEmpty() || !board.equals(history.getString(CarProbeService.BOARD,"")))return;
        String when=new SimpleDateFormat("MM-dd HH:mm:ss",Locale.CHINA).format(new Date());
        history.edit().putLong("review-stamp-v1",System.currentTimeMillis()).putString(RECENT,when+"  "+result).apply();
        if(lockConfirmed || pairedReview){
            // Keep the intended direction for the chart, but a cancelled observation
            // never submits a new verification job or becomes a successful command.
            if(record==null)record=new ActionLog(history,board,source(),pairedReview && !sawLocked?Micro.LOCK:0);
            int status=result.equals(PowerEvent.describe("POWERED_OFF")) || VERIFIED.equals(result) || VERIFIED_OFF.equals(result)?ActionLog.OK:
                    result.contains("拒绝")?ActionLog.DENIED:result.contains("未确认")?ActionLog.UNKNOWN:ActionLog.SKIP;
            record.observed(status,result);
        }
    }
    synchronized void finish(int serial,String result){
        if(!tracking || press!=serial)return;
        tracking=false;due=-1;
        if(wake!=null)wake.finish(android.os.SystemClock.elapsedRealtime());
        save(result);lockConfirmed=pairedReview=false;record=null;
        status=history==null?result:"";
    }
    synchronized void progress(int serial,String text){
        if(tracking && serial==press){status=text;if(record!=null)record.step(text);}
    }
    static String display(SharedPreferences prefs,String current){
        String last=prefs.getString(RECENT,"");
        return last.isEmpty()?current:current+(current.isEmpty()?"":"\n")+"最近复核  "+last;
    }
    static String skipped(String v){
        if(v==null || !v.matches("[LUMRX][01]{3}[DAX]([01][0-9A-F]{16})?"))return "车况未读到，已跳过";
        if(v.charAt(1)!='1')return "未确认 P 挡，已跳过";
        if(v.charAt(2)!='1')return "未确认零速，已跳过";
        if(v.charAt(3)!='1')return "未确认五门关闭，已跳过";
        if(v.charAt(4)=='D')return v.startsWith("L")?"五门已锁，车辆已下电":"已下电，未确认五门全锁，请检查锁态";
        if(v.charAt(4)!='A')return "电源状态未知，已跳过";
        if(v.charAt(0)=='U')return "已解锁，不补锁、不下电";
        if(v.charAt(0)!='L')return "未确认五门锁态一致，已跳过";
        return "车况校验未通过，已跳过";
    }
    private int generation,epoch,press;
    private long sampled=-1,opened=-1,closed=-1,due=-1;
    private String owner,prior;
    synchronized void cancel(){due=-1;finish(press,"检测到新按压，上一次复核已取消");}
    synchronized void clear(String reason){
        due=-1;finish(press,reason);
        owner=prior=null;sampled=opened=closed=-1;
    }
    // Only the matching press can promote a pending check. A later press invalidates it.
    synchronized void resolved(int serial,String result){
        if(pairedReview)return;
        if(!tracking || serial!=press || due<0)return;
        lockConfirmed="LOCKED".equals(result) || "LOCKED_OFF".equals(result);
        if(lockConfirmed)status="微动已锁车，冻结结束后复核下电";
        else{
            if(Press.unlocked(result)){
                // A verified unlock includes a fresh closed-door observation.
                prior="C";opened=closed=-1;
            }
            finish(serial,Press.unlocked(result)?"最后一次微动为解锁，不复核":"微动锁车未确认，不复核");
        }
    }
    synchronized void arm(int serial,long now,int gen,int ticket){
        cancel();
        press=serial;tracking=true;pairedReview=lockConfirmed=powerAccepted=false;
        board=history==null?null:history.getString(CarProbeService.BOARD,"");
        if(owner==null || sampled<0 || now<sampled || now-sampled>2300 || generation!=gen || epoch!=ticket){
            finish(serial,"按压前未确认当前手机，已跳过");return;
        }
        due=now+120000;status="等待本次微动确认锁车";
    }
    // Nothing was sent. Preserve observed door edges and identity, not a pending timer.
    synchronized void deferDeparture(int serial){
        if(tracking && press==serial && !pairedReview){tracking=false;due=-1;status="";}
    }
    synchronized boolean pending(){return due>=0;}
    synchronized boolean accept(String link,String door,long at,int gen,int ticket,int serial,boolean weak){
        return accept(link,door,at,gen,ticket,serial,weak,"NO_PHONE");
    }
    synchronized boolean accept(String link,String door,long at,int gen,int ticket,int serial,boolean weak,String state){
        if(link==null || "-".equals(link)){
            clear("BUSY".equals(state)?"设备被占用，复核已取消":"NO_KEY".equals(state)?"车辆钥匙不可用，复核已取消":"手机安全连接中断，复核已取消");
            return false;
        }
        if(!link.equals(owner) || generation!=gen || epoch!=ticket || at<sampled || (due>=0 && press!=serial)){
            clear(generation!=gen?"感应设置已变更，复核已取消":epoch!=ticket?"车况监听已重连，复核已取消":
                    !link.equals(owner)?"手机连接已变化，复核已取消":"采样已变化，复核已取消");
            owner=link;generation=gen;epoch=ticket;
        }
        if(scheduled()){
            if(!"C".equals(door)){clear("车门或后备厢打开或状态未知，复核取消");return false;}
            if(at<completed || at-Math.max(completed,sampled)>2300){
                clear("连续采样中断，复核取消");return false;
            }
            if(weak)seenFar=true;
            if("NEAR".equals(state) && seenFar){clear("手机已折返，复核取消");return false;}
        }
        if("X".equals(door) || (opened>=0 && at-opened>240000)){
            prior=null;opened=closed=-1;
        }
        if("O".equals(door)){
            if("C".equals(prior))opened=at;
            closed=-1;
        }else if("C".equals(door) && "O".equals(prior) && opened>=0)closed=at;
        prior=door;sampled=at;
        if(due<0 || at<due)return false;
        long deadline=due;due=-1;
        if(!lockConfirmed && !pairedReview){finish(serial,"本次锁车未确认，不复核");return false;}
        boolean exited=opened>=0 && closed>opened && closed>=deadline-240000 && "C".equals(door);
        opened=closed=-1;
        if(at-deadline>1800){finish(serial,"复核已过期，未补发");return false;}
        if(!exited){finish(serial,"未确认车门或后备厢先开再关，已跳过");return false;}
        if(!weak){finish(serial,"没有新鲜、持续的远离信号，已跳过");return false;}
        if(history!=null && !pairedReview)record=new ActionLog(history,board,source(),0);
        status="正在复核锁态、电源和驻车条件";
        return true;
    }
}

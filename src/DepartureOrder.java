package cn.keyra.community;

import java.io.IOException;

/** One opted-in departure. Every new action requires a separate, stage-bound report. */
final class DepartureOrder {
    private final int bits;
    private final boolean power,windows;
    private String off,close,lock="未执行",reason="";
    private boolean offDone,windowDone,acceptedPower,deferred;
    private String reread="";
    private long readStarted;
    boolean powerAccepted(){return acceptedPower;}
    private char lastPower;
    private int lockedReads,offReads;
    private String id;
    boolean locked,keepLocked;
    private boolean reviewed,retryAllowed,retryChecked;
    String terminal="";
    boolean windowAccepted(){return close.startsWith("已受理");}
    boolean lockSubmitted(){return "未确认".equals(lock) || "被拒".equals(lock) || locked;}
    boolean canReview(){
        return deferred || locked || lockSubmitted() || terminal.matches("AUTH_FAILED|UNCONFIRMED|REJECTED");
    }
    private ActionLog entry;
    void attach(ActionLog item){entry=item;}
    int outcome(){
        if(reviewed)return off.equals("被拒") || close.equals("被拒")?ActionLog.DENIED:ActionLog.OK;
        if(locked)return ActionLog.OK;
        if(lock.equals("被拒"))return ActionLog.DENIED;
        return lock.equals("未执行")?ActionLog.SKIP:ActionLog.UNKNOWN;
    }
    private void checkpoint(String step){
        if(entry!=null)entry.step(summary()+" · "+PowerEvent.describe(step));
    }

    DepartureOrder(int action){
        if((action & ~Proximity.EXTRAS)!=Micro.LOCK || (action & Proximity.EXTRAS)==0)
            throw new IllegalArgumentException("非远离联动");
        bits=64|16|action;
        power=(action&Micro.OFF)!=0;
        windows=(action&Proximity.WINDOWS)!=0;
        off=power?"未执行":"未选";
        close=windows?"未执行":"未选";
    }

    String summary(){
        return "下电"+off+" · 关窗"+close+" · 锁车"+lock+
                (reread.isEmpty()?"":"。"+reread)+(reason.isEmpty()?"":"。"+reason)+(locked || reviewed?"":"。请核对实车锁态");
    }
    private static boolean sample(String s){
        return "RETRY_CHECK".equals(s) || "VERIFY".equals(s) || "BEFORE".equals(s) || "VERIFY_LOCK".equals(s)
                || s.startsWith("OFF_") || s.startsWith("WIN_");
    }
    private boolean allowed(String prev,String next){
        if(keepLocked && "LOCKING".equals(next))return false;
        if(keepLocked && "REVIEW_DONE".equals(next))
            return windows?prev.matches("WIN_ACK|WIN_DENIED"):prev.matches("OFF_ACK|OFF_DENIED|OFF_SKIP|OFF_UNKNOWN");
        if(retryAllowed && !retryChecked && next.equals("RETRY_WAIT") && (prev.equals("START") || prev.equals("CONNECTING")))return true;
        switch(prev){
            case "RETRY_WAIT":return next.equals(prev)||next.equals("RETRY_CHECK");
            case "RETRY_CHECK":return next.equals("CONNECTING");
            case "START":return next.equals("CONNECTING");
            case "CONNECTING":return next.equals(prev)||next.equals("PROXIMITY")||next.equals("VERIFY");
            case "PROXIMITY":return next.equals(prev)||next.equals("VERIFY");
            case "VERIFY":return next.equals("BEFORE");
            case "BEFORE":
                if(next.equals(prev))return true;
                if(power)return next.equals(lastPower=='A'?"POWERING":lastPower=='D'?"OFF_SKIP":"OFF_UNKNOWN");
                return next.equals("WINDOWING");
            case "POWERING":return next.equals(prev)||next.equals("OFF_ACK")||next.equals("OFF_DENIED");
            case "OFF_SKIP":case "OFF_UNKNOWN":case "OFF_ACK":case "OFF_DENIED":
                return next.equals(windows?"WINDOWING":"LOCKING");
            case "WINDOWING":return next.equals(prev)||next.equals("WIN_ACK")||next.equals("WIN_DENIED");
            case "WIN_ACK":case "WIN_DENIED":return next.equals("LOCKING");
            case "LOCKING":return next.equals(prev)||next.equals("VERIFY_LOCK");
            case "VERIFY_LOCK":
                return next.equals(prev)||(lockedReads>=2 && (next.equals("FINAL_LOCK")
                        || (next.equals("FINAL_OFF") && offReads>=2)));
            default:return false;
        }
    }

    private void record(String step){
        switch(step){
            case "REVIEW_DONE":reviewed=true;lock="已锁，未重发";break;
            case "POWERING":off="未确认";break;
            case "OFF_ACK":off="已受理";offDone=acceptedPower=true;break;
            case "OFF_DENIED":off="被拒";offDone=true;break;
            case "OFF_SKIP":off="已跳过（原车已下电）";offDone=true;break;
            case "OFF_UNKNOWN":off="跳过（电源未知）";offDone=true;break;
            case "WINDOWING":close="未确认";break;
            case "WIN_ACK":close="已受理（窗态未核实）";windowDone=true;break;
            case "WIN_DENIED":close="被拒";windowDone=true;break;
            case "LOCKING":case "VERIFY_LOCK":lock="未确认";break;
            case "FINAL_LOCK":case "FINAL_OFF":
                locked=true;lock="已确认";
                if(power)reason=step.equals("FINAL_OFF")?"已连续两次确认下电":"实际下电未确认";
                break;
        }
    }

    private void cancel(HandleEvent.Port port,String why){
        reason=why;
        if(id!=null)try{port.exchange("KHX2 "+id);}catch(IOException ignored){}
    }

    // The original board phase still expires after 1.5 s. Only retry the sensor
    // request. The same USB ticket, phone and phase protect the one next write.
    private VehicleState.Reading afterPower(HandleEvent.Port port,long begin,long at)
            throws InterruptedException,IOException{
        VehicleState.Reading sample=port.postOff(id);
        long end=port.now();
        if(!sample.timedOut && !(end-at>500 && eligible(sample.value)))return sample;
        if(!port.live() || end<at || end-begin>30000 || end-at>900)return sample;
        reread="下电后车况读取超时，正在重读";
        if(entry!=null)entry.step(summary());
        long endFirst=end;
        port.pause();
        long next=port.now();
        if(!port.live() || next<end || next-begin>30000 || next-at>900){
            cancel(port,"重读前条件变化或超时");return null;
        }
        readStarted=next;
        sample=port.postOff(id);
        end=port.now();
        reread="下电后车况超时，已重读一次（首次 "+(endFirst-at)+" ms，重读 "+(end-next)+" ms）";
        if(!port.live() || end<next || end-begin>30000 || end-at>1150){
            cancel(port,"重读期间条件变化或超时");return null;
        }
        if(sample.timedOut || (end-next>500 && eligible(sample.value))){
            // The board must confirm retirement of this particular transaction.
            // No action may follow a second timeout. A separate guarded review
            // can still inspect outstanding work if enabled and the phone stays.
            reason="重读仍超时，剩余动作未发送";
            String result=PowerEvent.checked(id,port.exchange("KHX2 "+id));
            long closed=port.now();
            deferred="UNCONFIRMED".equals(result) && port.live() && closed>=end && closed-begin<=30000;
            return null;
        }
        if(!eligible(sample.value) || sample.value.charAt(4)!='D' || end-next>500){
            cancel(port,!eligible(sample.value)?Proximity.blocked(sample.value,Micro.LOCK):"重读未确认已下电");
            return null;
        }
        return sample;
    }

    void run(HandleEvent.Port port,String board,long stamp,String session)throws InterruptedException{
        if(!port.stateOnly() || !port.live() || !session.matches("[0-9A-F]{12}")){
            reason="感应条件已变化";return;
        }
        keepLocked="L".equals(port.reviewLock());
        retryAllowed=port.departureV2() && port.reviewLock().isEmpty();
        try{
            String query=PowerEvent.departureQuery(port,"KHM2? STATE "+board+" "+session+" "+bits);
            String ticket=port.exchange(query);
            if(port.farGuard() && ("KERR EXIT".equals(ticket) || "KERR STALE".equals(ticket))){
                reason=PowerEvent.describe("KERR EXIT".equals(ticket)?"EXIT_CHANGED":"FAR_STALE");return;
            }
            id=PowerEvent.ticket(board,ticket);
            long begin=port.now();
            String first=port.snapshot(id);
            if(!eligible(first) || !port.live() || port.now()<begin || port.now()-begin>500
                    || port.now()<stamp || port.now()-stamp>1500){
                if(DepartureWait.open(first) && port.live() && port.now()>=begin && port.now()-begin<=500
                        && port.now()>=stamp && port.now()-stamp<=1500)port.doorInterrupted(first);
                if((DepartureWait.incomplete(first) || DepartureWait.missingPark(first)) && port.live()
                        && port.now()>=begin && port.now()-begin<=500 && port.now()>=stamp && port.now()-stamp<=1500)
                    port.conditionInterrupted(first);
                reason=!eligible(first)?Proximity.blocked(first,Micro.LOCK):"离车条件不符或车况已过期";return;
            }
            String prev="START";
            int holds=0;
            String reply=port.exchange("KHM2 "+id+" "+bits+" "+(keepLocked?"L":"U")+first.substring(1));
            while(true){
                String step=PowerEvent.checked(id,reply);
                terminal=step;
                if(!allowed(prev,step)){
                    if("REJECTED".equals(step) && "LOCKING".equals(prev))lock="被拒";
                    String why=step.matches("REJECTED|CHANGED|UNCONFIRMED|NO_RANGE|AUTH_FAILED|NOT_PARKED|COOLDOWN|NO_PHONE|NO_KEY|BUSY|FAR_RETURN|FAR_TIMEOUT|FAR_NEAR|FAR_EXPIRED|FAR_UNSTABLE|PHONE_LOST|EXPIRED")
                            ?PowerEvent.describe(step):"回执超时或顺序异常";
                    cancel(port,why);return;
                }
                if(step.equals("RETRY_CHECK"))retryChecked=true;
                record(step);
                if(locked || reviewed)return;
                if(!step.equals(prev) && (step.endsWith("ING") || step.startsWith("OFF_") ||
                        step.startsWith("WIN_") || step.equals("VERIFY_LOCK")))checkpoint(step);
                port.update(step);
                if(!port.live() || port.now()<begin || port.now()-begin>30000){
                    cancel(port,"条件变化或联动超时");return;
                }
                if(sample(step)){
                    long at=readStarted=port.now();
                    String value;
                    if(port.farGuard() && acceptedPower && reread.isEmpty() && ("OFF_ACK".equals(step) || "WIN_ACK".equals(step))){
                        VehicleState.Reading fresh=afterPower(port,begin,at);
                        if(fresh==null)return;
                        value=fresh.value;
                        at=readStarted; // No late sample gets a new timestamp after the read.
                    }else value=port.snapshot(id);
                    boolean after="VERIFY_LOCK".equals(step);
                    if(!after && !reread.isEmpty() && eligible(value) && value.charAt(4)!='D'){
                        cancel(port,"已重读确认下电，后续电源状态变化或未知");return;
                    }
                    if(!(after ? value!=null && value.matches("[LURX]111[DAX]") : eligible(value))
                            || !port.live() || port.now()<at || port.now()-at>500 || port.now()-begin>30000){
                        String why=!port.live()?"感应条件已变化":
                                port.now()<at || port.now()-at>500?"读取车况超过 500 毫秒":
                                port.now()-begin>30000?"联动超过 30 秒":
                                value==null || value.length()!=5?"车况读数不完整":
                                !value.startsWith("111",1) || !after?Proximity.blocked(value,Micro.LOCK):"锁态已变化或无法确认";
                        // Only pre-actuation states can be retired for a later attempt.
                        if((DepartureWait.open(value) || DepartureWait.incomplete(value) || DepartureWait.missingPark(value)) && port.live() && port.now()>=at && port.now()-at<=500
                                && port.now()-begin<=30000 && step.matches("VERIFY|BEFORE|RETRY_CHECK|OFF_SKIP|OFF_UNKNOWN")){
                            reason=why;
                            if("CANCELLED".equals(PowerEvent.checked(id,port.exchange("KHX2 "+id)))){
                                if(DepartureWait.open(value))port.doorInterrupted(value);
                                else port.conditionInterrupted(value);
                            }
                            return;
                        }
                        cancel(port,why);return;
                    }
                    String savedOff=off,savedClose=close,savedLock=lock;
                    if(after){
                        if(value.startsWith("R"))value="X"+value.substring(1);
                        lockedReads=value.startsWith("L")?lockedReads+1:0;
                        offReads="L111D".equals(value)?offReads+1:0;
                    }else{
                        lastPower=value.charAt(4);
                        value=(keepLocked?"L":"U")+value.substring(1);
                        // If USB drops after this write the command may already have gone out.
                        if("RETRY_CHECK".equals(step)){} // A fresh report authorizes reconnecting only.
                        else if("BEFORE".equals(step) && power && !offDone)off="未确认";
                        else if(!"VERIFY".equals(step) && windows && !windowDone)close="未确认";
                        else if(!"VERIFY".equals(step) && !keepLocked)lock="未确认";
                    }
                    if(entry!=null && !after && !"VERIFY".equals(step) && !"RETRY_CHECK".equals(step))entry.step(summary());
                    String prior=reply;
                    reply=port.exchange("KHF2 "+id+" "+bits+" "+value+":"+step);
                    String result=PowerEvent.checked(id,reply);
                    if(port.farGuard() && !after && (result.startsWith("FAR_") || "PHONE_LOST".equals(result))){
                        // Board explicitly withheld this step. Keep earlier acknowledgements.
                        off=savedOff;close=savedClose;lock=savedLock;
                        if("FAR_WAIT".equals(result)){
                            if(++holds>PowerEvent.farHoldLimit(port)){cancel(port,PowerEvent.describe("FAR_UNSTABLE"));return;}
                            checkpoint(result);port.update(result);
                            reply=prior;port.pause();continue;
                        }
                    }
                    holds=0;
                }else{
                    reply=port.exchange("KHS2 "+id);
                }
                prev=step;
                port.pause();
            }
        }catch(IOException unavailable){cancel(port,"通信中断或回执不符");}
        catch(InterruptedException interrupted){cancel(port,"离车联动已中止");throw interrupted;}
    }

    private boolean eligible(String value){
        return value!=null && value.length()==5 && (keepLocked?value.matches("L111[DAX]"):PowerEvent.safeForAuto(value,Micro.LOCK,false));
    }
}

package cn.keyra.community;

import java.io.IOException;

/** Versioned control flow; each next step receives a newly sampled read-only report. */
final class PowerEvent {
    static String checked(String id,String answer)throws IOException{
        String prefix="KHA2 "+id+" ";
        if(answer==null || !answer.startsWith(prefix) || !answer.substring(prefix.length()).matches("[A-Z_]{3,28}"))
            throw new IOException("新版联动回执不匹配，结果未确认");
        return answer.substring(prefix.length());
    }
    static boolean waiting(String status){
        return "RETRY_WAIT".equals(status)||"RETRY_CHECK".equals(status)||"CLOSING".equals(status)||"CONNECTING".equals(status)||"PROXIMITY".equals(status)||"VERIFY".equals(status)||
               "LOCKING".equals(status)||"UNLOCKING".equals(status)||"VERIFY_LOCK".equals(status)||
               "VERIFY_UNLOCK".equals(status)||"CHECK_OFF".equals(status)||"AFTER_WINDOWS".equals(status);
    }
    static boolean needsSnapshot(String status){
        return "RETRY_CHECK".equals(status)||"VERIFY".equals(status)||"VERIFY_LOCK".equals(status)||"VERIFY_UNLOCK".equals(status)||"CHECK_OFF".equals(status)||"AFTER_WINDOWS".equals(status);
    }
    static String ticket(String board,String reply)throws IOException{
        if(reply==null || !reply.matches("KHT2 "+java.util.regex.Pattern.quote(board)+" [0-9A-F]{12}"))
            throw new IOException("C3 未提供新版联动接口，请使用配套 0.5.3 或更新固件");
        return reply.substring(5);
    }
    static String send(HandleEvent.Port port,String board,int bits,long stamp)throws IOException,InterruptedException{
        if((bits!=8 && (bits==0 || Micro.options(bits)!=bits)) || !port.live())throw new IOException("本次请求已取消");
        return run(port,board,bits,stamp,bits==8?"KHM2?":"KHM2? PRESS");
    }
    static String button(HandleEvent.Port port,String board,int bits,long stamp,boolean supported)throws IOException,InterruptedException{
        if(!supported)return send(port,board,bits,stamp);
        if(bits==0 || Micro.options(bits)!=bits || !port.live())throw new IOException("按压已取消");
        return run(port,board,bits,stamp,"KHM2? BUTTON");
    }
    static String request(String original,boolean stateOnly){
        return stateOnly?"KHM2? STATE"+original.substring(5):original;
    }
    static int direction(String value,int bits,boolean anyPower){
        if(value==null || !value.matches("[LUXR]111[DAX](1[0-9A-F]{16})?"))return 0;
        if((bits&Micro.UNLOCK)!=0 && value.startsWith("L")){
            if(safeForAuto(value,Micro.UNLOCK,anyPower))return Micro.UNLOCK;
            // Never reinterpret a blocked unlock as a lock on an older STATE board.
            if(value.length()==5)return 0;
        }
        return bits&Micro.LOCK;
    }
    static int reviewBits(String value){
        return value!=null && value.matches("L111A(1[0-9A-F]{16})?")?36:0;
    }
    static String review(HandleEvent.Port port,String board,int bits,long stamp,String session)throws IOException,InterruptedException{
        if(bits!=36 || !session.matches("[0-9A-F]{12}") || !port.live())throw new IOException("复核条件已变化");
        return run(port,board,bits,stamp,"KHM2? "+board+" "+session+" "+bits);
    }
    // Opt in only with both peers present. The proof is the volatile ticket of
    // the last successful physical unlock, never a phone ID or a stored token.
    // A host cap for a stalled peer. C3 enforces the actual two-second budget.
    static int farHoldLimit(HandleEvent.Port port){
        return port.farGuard() && port.farSettle() && port.reviewLock().isEmpty()?16:5;
    }
    static boolean supportsDepartureV2(CarSession.Port port,String board,String nonce){
        if(!board.matches("[0-9A-F]{8}") || !nonce.matches("[0-9A-F]{12}"))return false;
        try{return ("KFD "+board+" "+nonce+" 2").equals(port.exchange("KFD? "+board+" "+nonce+" 2"));}
        catch(IOException unavailable){return false;}
    }
    static boolean supportsDirect(CarSession.Port port,String board,String nonce){
        if(!board.matches("[0-9A-F]{8}") || !nonce.matches("[0-9A-F]{12}"))return false;
        try{return ("KFD "+board+" "+nonce+" 1").equals(port.exchange("KFD? "+board+" "+nonce));}
        catch(IOException unavailable){return false;}
    }
    static String departureQuery(HandleEvent.Port port,String query)throws IOException{
        String proof=port.exitProof();
        if(!port.farGuard()){
            if(!proof.isEmpty() || !port.reviewLock().isEmpty())throw new IOException("复核或提前离车需要配套 C3");
            return query;
        }
        if(!port.stateOnly() || !query.startsWith("KHM2? STATE ") || !proof.matches("(?:[0-9A-F]{12})?"))
            throw new IOException("远离会话无效");
        String req=query.substring("KHM2? STATE ".length()),review=port.reviewLock();
        if(!review.isEmpty()){
            if(!proof.isEmpty() || !review.matches("[LU]"))throw new IOException("复核条件无效");
            return "KHM2? AGAIN "+req+" "+review;
        }
        if(port.farDirect()){
            if(!proof.isEmpty())throw new IOException("直接远离仍须等待微动冻结结束");
            return (port.departureV2()?"KHM2? FAR5 ":"KHM2? FAR4 ")+req;
        }
        return (port.farSettle()?"KHM2? FAR3 ":"KHM2? FAR ")+req+(proof.isEmpty()?"":" "+proof);
    }
    static String automatic(HandleEvent.Port port,String board,int action,long stamp,String session)throws IOException,InterruptedException{
        if((action!=Micro.UNLOCK && (action&~Proximity.EXTRAS)!=Micro.LOCK) || !session.matches("[0-9A-F]{12}") || !port.live())
            throw new IOException("感应条件已变化");
        int bits=16|action;
        return run(port,board,bits,stamp,"KHM2? "+board+" "+session+" "+bits);
    }
    private static String run(HandleEvent.Port port,String board,int bits,long stamp,String request)throws IOException,InterruptedException{
        boolean stateOnly=port.stateOnly();
        int width=stateOnly?5:22;
        boolean button=request.equals("KHM2? BUTTON"),review=bits==36 || bits==38;
        // Both peers must agree on direction before the first sample reaches the board.
        boolean anyPower=stateOnly && port.unlockAny() && (bits==17 || (button && (bits&Micro.UNLOCK)!=0));
        String query=anyPower?"KHM2? STATEU"+request.substring(5):request(request,stateOnly);
        if(bits==18)query=departureQuery(port,query);
        String ticketReply=port.exchange(query);
        if(bits==18 && port.farGuard() && "KERR EXIT".equals(ticketReply))return "EXIT_CHANGED";
        if(bits==18 && port.farGuard() && "KERR STALE".equals(ticketReply))return "FAR_STALE";
        String id=ticket(board,ticketReply);
        long begin=port.now();
        String first=port.snapshot(id);
        if(first==null || first.length()!=width)throw new IOException("车况格式与 C3 不符，已取消");
        if(!port.live() || port.now()-begin>500 || port.now()-stamp>1500 || port.now()<stamp)
            throw new IOException("请求或车况已过期，未执行");
        if((bits&16)!=0 && !safeForAuto(first,bits&3,anyPower)){
            if(bits==18 && DepartureWait.open(first))port.doorInterrupted(first);
            if(bits==18 && (DepartureWait.incomplete(first) || DepartureWait.missingPark(first)))port.conditionInterrupted(first);
            return "CHANGED";
        }
        if(review && reviewBits(first)!=bits)return "CHANGED";
        int direction=button?direction(first,bits,anyPower):(bits&16)!=0?(bits&3):first.startsWith("U")?Micro.LOCK:Micro.UNLOCK;
        if(button && direction==0){
            if(!first.startsWith("111",1))return "NOT_PARKED";
            if(stateOnly && !anyPower && first.startsWith("L111"))return "UPDATE_C3";
            return !stateOnly && first.charAt(5)!='1'?"NO_SCOPE":"DISABLED";
        }
        boolean sides=button && stateOnly && port.sideAck();
        String start=sides?first:boardReport(first,bits,true);
        String status=checked(id,port.exchange("KHM2 "+id+" "+bits+" "+start));
        boolean retryCheck=false;
        String previous="START";
        boolean unlockSent=false;
        int consecutiveSides=0,holds=0;
        boolean submitted=false,locked=false,closing=false;
        while(true){
            if(status.startsWith("RETRY_")){
                if(bits!=18 || !port.departureV2() || submitted
                        || (status.equals("RETRY_WAIT") && (retryCheck || !previous.matches("START|CONNECTING|RETRY_WAIT")))
                        || (status.equals("RETRY_CHECK") && !previous.equals("RETRY_WAIT")))
                    throw new IOException("补试阶段不符，已停止");
                if(status.equals("RETRY_CHECK"))retryCheck=true;
            }
            if("UNLOCKING".equals(status) && submitted && direction==Micro.UNLOCK)unlockSent=true;
            if("SIDE_UNLOCKED".equals(status) && (!sides || !anyPower || !unlockSent || consecutiveSides<2))
                throw new IOException("四侧门解锁回读不完整，请核对实车");
            if(("LOCKED".equals(status)||"UNLOCKED".equals(status)||"POWERED_OFF".equals(status)||"LOCKED_OFF".equals(status)) && !submitted)
                throw new IOException("收到未提交动作的成功状态");
            if(((bits==8 || bits==36) && ("LOCKED".equals(status)||"UNLOCKED".equals(status)||"LOCKED_OFF".equals(status))) ||
               (bits!=8 && bits!=36 && "POWERED_OFF".equals(status)))throw new IOException("回执动作与本次请求不符");
            if(("UNLOCKED".equals(status) && (direction!=Micro.UNLOCK || (bits&Micro.UNLOCK)==0)) ||
               (("LOCKED".equals(status)||"LOCKED_OFF".equals(status)) && (direction!=Micro.LOCK || (bits&Micro.LOCK)==0)) ||
               ("LOCKED_OFF".equals(status) && (bits&Micro.OFF)==0) ||
               ("ALREADY_OFF".equals(status) && bits!=8))throw new IOException("回执与原始状态或选项不符");
            if("VERIFY_LOCK".equals(status)){
                if(!submitted || (bits&Micro.LOCK)==0 || direction!=Micro.LOCK)throw new IOException("锁车回执顺序不符");
                locked=true;
            }
            if("CLOSING".equals(status)){
                if(!locked || (bits!=26 && bits!=30))throw new IOException("未选择关窗");
                closing=true;
            }
            if(("WINDOW_ACCEPTED".equals(status) && (!closing || bits!=26)) ||
               ("AFTER_WINDOWS".equals(status) && (!closing || bits!=30)) ||
               (bits==30 && "LOCKED_OFF".equals(status) && !closing))
                throw new IOException("关窗回执顺序不符");
            port.update(status);
            if(!waiting(status))return status;
            if(!port.live() || port.now()-begin>30000 || port.now()<begin){
                port.exchange("KHX2 "+id);
                return locked && (bits&4)!=0?"LOCKED_OFF_UNCONFIRMED":submitted?"UNCONFIRMED":"CANCELLED";
            }
            previous=status;
            if(needsSnapshot(status)){
                // Post-command states can repeat; they only sample, never resubmit the command.
                if("VERIFY".equals(status) && submitted)throw new IOException("动作提交后收到重复确认请求，已停止等待");
                long at=port.now();
                String current=port.snapshot(id);
                if(current==null || current.length()!=width){
                    port.exchange("KHX2 "+id);
                    return submitted?"UNCONFIRMED":"CHANGED";
                }
                if(("VERIFY".equals(status) || "RETRY_CHECK".equals(status)) && (((bits&16)!=0 && !safeForAuto(current,bits&3,anyPower))
                        || (review && reviewBits(current)!=bits) || (button && direction(current,bits,anyPower)!=direction))){
                    String ack=port.exchange("KHX2 "+id);
                    if(bits==18 && !submitted && (DepartureWait.open(current) || DepartureWait.incomplete(current) || DepartureWait.missingPark(current)) && port.live()
                            && port.now()>=at && port.now()-at<=500 && "CANCELLED".equals(checked(id,ack))){
                        if(DepartureWait.open(current))port.doorInterrupted(current);
                        else port.conditionInterrupted(current);
                    }
                    return "CHANGED";
                }
                if(!port.live() || port.now()-at>500 || port.now()<at){
                    port.exchange("KHX2 "+id);
                    return submitted?"UNCONFIRMED":"EXPIRED";
                }
                boolean before="VERIFY".equals(status),retry="RETRY_CHECK".equals(status);
                boolean sideFeedback=sides && anyPower && unlockSent && "VERIFY_UNLOCK".equals(status)
                        && current.matches("R111[DAX]");
                consecutiveSides=sideFeedback?consecutiveSides+1:0;
                String report=(sides && before || sideFeedback)?current:boardReport(current,bits,before || retry);
                String reply=checked(id,port.exchange("KHF2 "+id+" "+bits+" "+report));
                // Only FAR_WAIT certifies that no command was submitted. Stay on
                // VERIFY and read a fresh snapshot. Never retry a missing reply.
                if("FAR_WAIT".equals(reply)){
                    if(!before || bits!=18 || !port.farGuard() || ++holds>farHoldLimit(port)){
                        port.exchange("KHX2 "+id);return submitted?"UNCONFIRMED":"FAR_UNSTABLE";
                    }
                    port.update(reply);port.pause();continue;
                }
                if(before)submitted=true;
                status=reply;
                // LOCKING/UNLOCKING already pause before polling. Keep the existing
                // settling interval for repeated vehicle reports and other workflows.
                if(waiting(status) && (!button || needsSnapshot(status)))port.pause();
            }else{
                port.pause();status=checked(id,port.exchange("KHS2 "+id));
            }
        }
    }
    // Firmware 0.6.7 accepts U for an eligible departure. R is internal to the car.
    // Legacy and automatic reports never use R as successful feedback.
    static String boardReport(String value,int bits,boolean beforeAction){
        if(!value.startsWith("R"))return value;
        boolean departure=beforeAction && (bits & ~Proximity.EXTRAS)==(16|Micro.LOCK)
                && safeForAuto(value,Micro.LOCK,false);
        return (departure?"U":"X")+value.substring(1);
    }
    static boolean safeForAuto(String value,int direction,boolean anyPower){
        if(value==null)return false;
        if(direction==Micro.UNLOCK)return value.matches(anyPower?"L111[DAX]":"L111D(1[0-9A-F]{16})?");
        return direction==Micro.LOCK && value.matches("[UR]111[DAX](1[0-9A-F]{16})?");
    }
    static String describe(String status){
        switch(status){
            case "UPDATE_C3":return "当前 C3 仍要求下电，请更新至 0.6.9 或更高版本";
            case "RETRY_WAIT":return "尚未发送动作，等待一次连接补试";
            case "RETRY_CHECK":return "补试前重新读取驻车与五门状态";
            case "BEFORE":return "远离联动前再次检查车况";
            case "POWERING":return "等待原车受理下电";
            case "OFF_ACK":return "下电已受理，正在复查车况";
            case "OFF_DENIED":return "下电被拒，正在复查下一步条件";
            case "OFF_SKIP":return "车辆已下电，跳过下电请求";
            case "OFF_UNKNOWN":return "电源状态未知，跳过下电请求";
            case "WINDOWING":return "等待原车受理关窗";
            case "WIN_ACK":return "关窗已受理，正在复查锁车条件";
            case "WIN_DENIED":return "关窗被拒，正在复查锁车条件";
            case "LOCKING":return "等待车辆锁车回执";
            case "UNLOCKING":return "等待车辆解锁回执";
            case "VERIFY_LOCK":return "已收到锁车回执，正在复核五门与驻车状态";
            case "VERIFY_UNLOCK":return "正在回读车辆解锁状态";
            case "CLOSING":return "五门已锁，等待原车受理关窗";
            case "WINDOW_ACCEPTED":return "五门已锁，关窗已受理，未核实窗态";
            case "WINDOW_REJECTED":return "五门已锁，原车拒绝关窗，后续动作已取消";
            case "WINDOW_UNCONFIRMED":return "五门已锁，关窗未确认，后续动作已取消";
            case "AFTER_WINDOWS":return "关窗已受理，正在复核下电条件";
            case "FAR_WAIT":return "信号刚回到阈值内，暂停下发，等待稳定";
            case "FAR_NEAR":return "连续两次回到靠近阈值，已取消本次远离";
            case "FAR_TIMEOUT":return "信号回升后 2 秒内未恢复连续远离，已停止";
            case "FAR_RETURN":return "手机信号明显回升或再次越回阈值内，已停止";
            case "FAR_UNSTABLE":return "越回阈值后 600 毫秒内未恢复稳定远离，已停止";
            case "FAR_EXPIRED":return "远离读数已超过 3 秒，未取得新的有效远侧信号";
            case "FAR_STALE":return "远离采样会话已失效，未发送";
            case "EXIT_CHANGED":return "上次微动解锁或原手机连接已失效，未发送";
            case "PHONE_LOST":return "已绑定手机安全连接中断，停止后续操作";
            case "NO_RANGE":return "未收到当前手机的新信号，或自动感应未达到阈值";
            case "CHECK_OFF":return "正在连续核实整车电源状态";
            case "POWERED_OFF":return "已连续两次读到整车下电";
            case "LOCKED_OFF":return "已确认五门闭锁和整车下电";
            case "ALREADY_OFF":return "当前已经下电，未发送熄火指令";
            case "LOCKED_OFF_UNCONFIRMED":return "已收到锁车回执，下电结果未确认，请查看实车";
            case "LOCKED_OFF_REJECTED":return "已收到锁车回执，车辆拒绝了下电请求";
            case "POWER_REJECTED":return "车辆拒绝整车下电请求";
            case "LOCKED":return "已回读五门闭锁";
            case "UNLOCKED":return "已回读五门解锁";
            case "SIDE_UNLOCKED":return "四侧门已解锁，后背门仍锁";
            default:return HandleEvent.describe(status);
        }
    }
}

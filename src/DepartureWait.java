package cn.keyra.community;

/** One in-memory, pre-command departure. No USB lock or action ticket is held between polls. */
final class DepartureWait {
    static final long LIMIT=60000, MAX_GAP=2300, STABLE=600;
    final String board,owner;
    final int generation,epoch,press,bits;
    final boolean follow;
    boolean renew;
    static final long INTERVAL=2000;
    boolean checking,hadExit;
    private long nextCheck,renewedAt;
    long delay(long now,long normal){
        return checking && now<nextCheck?Math.min(normal,nextCheck-now):normal;
    }
    boolean due(long now){return !checking || now>=nextCheck;}
    static boolean missingPark(String report){
        return report!=null && report.matches("[URX](00|01|10)1[DAX]");
    }
    static boolean incomplete(String report){
        return report!=null && report.matches("X000X|X111[DAX]|[UR]111X");
    }
    DepartureWait restart(long at){
        // The earlier ticket was not used, or was explicitly cancelled before any actuation.
        // The board has stopped that session. Preserve the owner and original deadline.
        stream=null;renewedAt=last=at;renew=true;ready=false;weakAt=-1;nextCheck=at+INTERVAL;
        return this;
    }
    DepartureWait recheck(boolean exit){
        checking=true;hadExit=exit;renewedAt=since;nextCheck=since+INTERVAL;
        return this;
    }
    final long since;
    final ActionLog log;
    private String stream;
    private long last,closed=-1,weakAt=-1;
    private String power;
    boolean sameVehicleState(String report){return unlockedParked(report) && (power.equals("X") && checking || power.equals(report.substring(4)));}
    boolean ready;
    DepartureWait(String target,String[] frame,long at,int gen,int ticket,int serial,int actions,boolean review,
                  boolean consumed,String vehicle,ActionLog entry){
        board=target;owner=frame[6];since=last=at;generation=gen;epoch=ticket;press=serial;
        bits=actions;follow=review;renew=consumed;log=entry;
        // KHM2? consumes the original ranging session. Only the same secure phone tag
        // may supply the next session, which must then remain unchanged.
        stream=consumed?null:frame[3];
        power=vehicle.substring(4);
    }
    static boolean unlockedParked(String report){
        return report!=null && report.matches("[UR]11[01][DAX]");
    }
    static boolean open(String report){
        return unlockedParked(report) && report.charAt(3)=='0';
    }
    static boolean eligible(String report,String physical){
        return unlockedParked(report) && "O".equals(physical);
    }
    String invalid(String target,long now,int gen,int ticket,int serial,int actions,boolean review){
        if(now<since || now-since>LIMIT)return checking?"离车复核超时，请确认锁态":"等待关门超时";
        if(now<last || now-last>MAX_GAP)return "连续采样中断";
        if(!board.equals(target) || generation!=gen || epoch!=ticket || bits!=actions || review!=follow)
            return "绑定、设置或监听已变化";
        if(press!=serial)return "检测到微动操作";
        return null;
    }
    String observe(String[] frame,long at,String physical,String report){
        return observe(frame,at,physical,report,false);
    }
    String observe(String[] frame,long at,String physical,String report,boolean parkedSeparately){
        ready=false;
        String error=invalid(board,at,generation,epoch,press,bits,follow);
        if(error!=null)return error;
        if(frame==null || frame.length<9 || !owner.equals(frame[6]) || "-".equals(owner)
                || "-".equals(frame[3]))return "手机安全连接中断或变化";
        if(stream==null)stream=frame[3];
        if(!stream.equals(frame[3]))return "测距会话已变化";
        if("NEAR".equals(frame[4]))return "手机已折返";
        if(!frame[4].matches("MID|FAR") || Integer.parseInt(frame[7])<0 || Integer.parseInt(frame[7])>900)
            return "未取得新鲜手机信号";
        if(checking){
            if(!"C".equals(physical))return "车门或后备厢打开或状态未知";
            last=at;
            if(!"1".equals(frame[8]) || (!renew && !"FAR".equals(frame[4]))){
                if(renew && weakAt<0 && at-renewedAt<=6500)return null;
                return "手机不再持续远离";
            }
            long measured=at-Integer.parseInt(frame[7]);
            if(weakAt<0)weakAt=measured;
            if(renew && weakAt<renewedAt){weakAt=-1;return null;}
            if(renew && measured-weakAt<400)return null;
            if(!due(at))return null;
            nextCheck=at+INTERVAL;
            if(incomplete(report) || (parkedSeparately && missingPark(report))){
                if(report.endsWith("D") || report.endsWith("A")){
                    if(!"X".equals(power) && !power.equals(report.substring(4)))return "电源状态已变化";
                    power=report.substring(4);
                }
                return null;
            }
            if(!sameVehicleState(report) || open(report))return "驻车、五门或电源状态已变化";
            power=report.substring(4);
            ready=true;
            return null;
        }
        if(!unlockedParked(report))return "驻车或门锁条件已变化";
        if(!sameVehicleState(report))return "电源状态已变化";
        if(!"C".equals(physical) && !"O".equals(physical))return "五门状态不可用";
        last=at;
        if(!"C".equals(physical) || open(report)){
            closed=weakAt=-1;
            return null;
        }
        if(closed<0)closed=at;
        // Two fresh observations after closing. On the original session require
        // FAR again. A new session also needs C3's fresh guarded AGAIN check.
        long measured=at-Integer.parseInt(frame[7]);
        if(!"1".equals(frame[8]) || (!renew && !"FAR".equals(frame[4])) || measured<closed){
            weakAt=-1;
            return null;
        }
        if(weakAt<0)weakAt=measured;
        ready=at-closed>=STABLE && measured-weakAt>=400;
        return null;
    }
    String message(){return checking?"车况待确认，每 2 秒复核，尚未发送车控":closed<0?"已远离，等待五门全部关闭":"五门已关，正在重新确认持续远离";}
}

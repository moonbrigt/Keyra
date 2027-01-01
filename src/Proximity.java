package cn.keyra.community;

import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import java.io.IOException;
import java.util.UUID;

/** The board owns signal windows. The service owns consent and the five-door departure history. */
final class Proximity {
    static final String TREND="approach-trend-v1";
    // Independent consent. An old 3 dB preference is never a solo sampling opt-in.
    static final String SOLO_TREND="solo-trend-sampling-v1";
    static final String KEY="threshold-actions-v1",REVISION="threshold-revision-v1";
    static volatile String status="等待手机信号";
    static volatile String lastDecision="";
    private static void decision(int action,String result){
        status=result;
        lastDecision=(action==Micro.LOCK?"上次远离 · ":"上次靠近 · ")+result;
    }
    static String blocked(String report,int direction){
        if(report==null || (report.length()!=22 && report.length()!=5))return "车况不可用";
        if(!report.startsWith("111",1)){
            StringBuilder missing=new StringBuilder();
            if(report.charAt(1)!='1')missing.append("、P 挡");
            if(report.charAt(2)!='1')missing.append("、零速");
            if(report.charAt(3)!='1')missing.append("、五门关闭");
            return (report.charAt(1)!='1'?"未确认 ":"未确认")+missing.substring(1);
        }
        if(report.length()==22 && report.charAt(5)!='1')return "车辆标识不可用";
        if(direction==Micro.UNLOCK && report.startsWith("L") && report.charAt(4)!='D')return "当前 C3 仍要求下电，请更新至 0.6.9 或更高版本";
        if(direction==Micro.LOCK && report.startsWith("L"))return "五门已锁";
        if(direction==Micro.UNLOCK && report.startsWith("R"))return "四侧门已解锁，后背门仍锁，无需重复解锁";
        if(direction==Micro.UNLOCK && report.startsWith("U"))return "五门已解锁，无需重复解锁";
        return direction==Micro.UNLOCK?"未确认五门全锁":"未确认四侧门均已解锁";
    }
    static final int WINDOWS=8, EXTRAS=Micro.OFF|WINDOWS;
    static int options(int bits){
        return bits<0 || bits>15?0:(bits&Micro.LOCK)!=0?bits:bits&Micro.UNLOCK;
    }
    static long remaining(long press,long now){
        return press<0 || now<press?0:Math.max(0L,120000L-(now-press));
    }
    private final CarProbeService service;
    private final Window window=new Window();
    final FreezeReview review=new FreezeReview();
    private final DepartureWatch watch=new DepartureWatch();
    private volatile DepartureWait waiting;
    boolean maintenanceBusy(){return waiting!=null || review.pending();}
    synchronized void cancelWait(String why){
        DepartureWait prior=waiting;
        waiting=null;
        if(prior!=null){
            String note=why+"，已取消等待，未发送车控";
            prior.log.end(ActionLog.SKIP,note);
            decision(Micro.LOCK,note);
        }
    }
    private synchronized void hold(DepartureWait next,String[] frame){
        if(!service.matchesSignal(next.epoch,next.board,next.generation,next.press) || CarProbeService.pressPending()){
            next.log.end(ActionLog.SKIP,"监听状态变化，未发送车控");return;
        }
        waiting=next;
        quietUntil=0;
        watch.reset();
        if(next.follow)review.deferDeparture(next.press);
        if(next.follow && !next.checking){
            // A real open read between the two normal snapshots is an edge too.
            review.accept(next.owner,"O",next.since,next.generation,next.epoch,next.press,false,frame[4]);
        }
        if(!next.checking)next.log.departure.sample("DOOR_WAIT");
        next.log.step(next.message());
        decision(Micro.LOCK,next.message());
    }
    private static String recoverable(String value){
        // A fresh motion reading can veto a wait, never authorize a command.
        if(DepartureWait.missingPark(value)){
            return RootSensorBridge.motion()==1?value:null;
        }
        return DepartureWait.incomplete(value) && RootSensorBridge.motion()!=2?value:null;
    }
    private void skip(String target,String reason){
        if(reason==null)return;
        ActionLog.note(service.getSharedPreferences(CarProbeService.CONTROL,0),target,"离车检测",Micro.LOCK,ActionLog.SKIP,reason);
        decision(Micro.LOCK,reason);
    }
    private Boolean monitor;
    private boolean farGuard,farSettle,farDirect,departureV2,sharedApproach,boardNear;
    private boolean stateOnly,unlockAny,supportsTrend,lockLast;
    private boolean fast;
    long delay(){
        DepartureWait pending=waiting;
        long normal=fast?250:600;
        return pending==null?normal:pending.delay(SystemClock.elapsedRealtime(),normal);
    }
    static boolean enhance(boolean supported,boolean selected,int bits,boolean frozen){
        return supported && selected && (bits&Micro.UNLOCK)!=0 && !frozen;
    }
    private int lastPress=-1;
    private int generation=-1;
    private long quietUntil, lastPoll;
    private String client;
    // A different client starts a new signal window on the board. Samples from
    // this client are for the visible chart only and cannot arm the next action.
    private final String chartClient=nonce();
    interface ChartReader { String[] read() throws IOException; }
    static String chartPause(boolean visible,long remaining,ChartReader reader){
        if(!visible || remaining<=0)return "";
        String reason;
        try{
            String[] row=reader.read();
            if(row==null)return "";
            switch(row[4]){
                case "NO_PHONE":reason="等待手机回连";break;
                case "NO_KEY":reason="车辆钥匙不可用";break;
                case "BUSY":reason="设备忙，采样暂停";break;
                case "NO_SIGNAL":reason="暂无有效信号";break;
                default:reason="仅显示信号";break;
            }
        }catch(Exception error){reason="信号读取中断";}
        return "防重复剩余 "+((remaining+999)/1000)+" 秒 · "+reason;
    }
    private void chartOnly(int ticket,String target,int gen,int press,long now){
        if(!Boolean.TRUE.equals(monitor) || !target.matches("[0-9A-F]{8}"))return;
        String message=chartPause(SignalHistory.visible,quietUntil-now,()->{
            synchronized(BoardLink.Usb.LOCK){
                long at=SystemClock.elapsedRealtime();
                if(!SignalHistory.visible || at>=quietUntil || CarProbeService.pressPending()
                        || !service.matchesSignal(ticket,target,gen,press) || service.freezeLeft(at)>0)return null;
                UsbManager manager=service.getSystemService(UsbManager.class);
                try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                    return SignalHistory.observe(usb,target,chartClient,nonce());
                }
            }
        });
        if(!message.isEmpty())status=message;
    }
    static String nonce(){return UUID.randomUUID().toString().replace("-","").substring(0,12).toUpperCase(java.util.Locale.ROOT);}
    Proximity(CarProbeService service){this.service=service;}

    static final class Window {
        String session,prior;
        boolean opened,exit,nearUsed,farUsed;
        long openedAt;
        private String owner;
        private long closed=-1,weak=-1,inside=-1;
        void resetDoor(){prior=owner=null;opened=exit=false;inside=closed=weak=-1;}
        // A solo unlock can finish without the host ever receiving NEAR.
        // A real new visit needs two fresh departing samples after the last door closed.
        int solo(String[] frame,String door,long now,int bits,boolean quiet){
            if(!frame[6].equals(owner) || !frame[3].equals(session))resetDoor();
            boolean closing=opened && "O".equals(prior) && "C".equals(door);
            int action=accept(frame[3],quiet || closing || closed>=0?"MID":frame[4],door,now,bits);
            owner=frame[6];
            int age=Integer.parseInt(frame[7]);
            if("NO_SIGNAL".equals(frame[4])){inside=closed=weak=-1;return 0;}
            if(("NEAR".equals(frame[4]) || "MID".equals(frame[4])) && !"1".equals(frame[8])
                    && age>=0 && age<=900 && !"X".equals(door))inside=now-age;
            if(!"C".equals(door) || "-".equals(frame[6]) || !exit){closed=weak=-1;return action;}
            if(closing){
                // Do not re-arm an old FAR solely because someone else opened a door.
                if(inside>=0 && now>=inside && now-inside<=10000)closed=now;
                weak=-1;return 0;
            }
            if(closed<0)return action;
            if("NEAR".equals(frame[4])){farUsed=false;weak=-1;return 0;}
            long measured=now-age;
            if(!"FAR".equals(frame[4]) || !"1".equals(frame[8]) || measured<=closed){
                weak=-1;return 0;
            }
            if(weak<0)weak=measured;
            if(measured-weak<400 || now-closed<DepartureWait.STABLE)return 0;
            inside=closed=weak=-1;farUsed=true;nearUsed=false;
            return bits&Micro.LOCK;
        }
        void observeFrozen(String stream,String door,long now){
            accept(stream,"MID",door,now,0);
        }
        int accept(String stream,String state,String door,long now,int bits){
            if(!stream.equals(session)){resetDoor();session=stream;}
            if("-".equals(stream)){
                if("NO_PHONE".equals(state))nearUsed=farUsed=false;
                return 0;
            }
            if("X".equals(door) || ((opened || exit) && (now<openedAt || now-openedAt>900000)))resetDoor();
            if("O".equals(door)){
                if("C".equals(prior)){opened=true;openedAt=now;}
                exit=false;
            }else if("C".equals(door) && "O".equals(prior) && opened){
                opened=false;exit=true;
            }
            prior=door;
            if("NEAR".equals(state)){
                farUsed=false;
                if(nearUsed)return 0;
                nearUsed=true;
                return bits & Micro.UNLOCK;
            }
            if("FAR".equals(state)){
                nearUsed=false;
                if(farUsed)return 0;
                farUsed=true;
                return bits & Micro.LOCK;
            }
            return 0;
        }
    }
    // Keep the original near/far window for door history and departure. Only one owner may unlock.
    static int hostActions(int bits,boolean boardNear){
        return boardNear?bits & ~Micro.UNLOCK:bits;
    }
    static String[] parse(String board,String request,String reply)throws IOException{
        String[] f=reply.split(" ",-1);
        if(f.length!=6 || !"KRNG".equals(f[0]) || !board.equals(f[1]) || !request.equals(f[2]))
            throw new IOException("感应回执不匹配");
        boolean idle=f[4].matches("NO_PHONE|NO_KEY|BUSY");
        if(!(idle?"-".equals(f[3]):f[3].matches("[0-9A-F]{12}"))
                || !(idle || f[4].matches("NEAR|FAR|MID|NO_SIGNAL"))
                || !(idle || "NO_SIGNAL".equals(f[4])?"0".equals(f[5]):f[5].matches("-(?:[1-9][0-9]?|100)")))
            throw new IOException("感应数据无效");
        return f;
    }
    private void reset(){
        client=null;window.resetDoor();window.session=null;
    }
    void modeChanged(){
        cancelWait("联动模式已变化");review.clear("模式切换，旧复核已取消");
        watch.reset();reset();monitor=null;
        window.nearUsed=window.farUsed=false;
        status="等待新信号";lastDecision="";
    }
    static boolean waitForNear(android.content.SharedPreferences p,String target,String state){
        if(!target.equals(p.getString(DrivePause.FRESH,"")))return false;
        if("NEAR".equals(state))p.edit().remove(DrivePause.FRESH).apply();
        return true;
    }
    void poll(){
        fast=false;
        // Give a valid button press the next USB slot. In-flight control sessions
        // still follow their existing cancellation and feedback rules.
        if(CarProbeService.pressPending()){cancelWait("检测到微动操作");return;}
        if(service.paused())return;
        int bits=service.autoBits();
        boolean follow=service.reviewEnabled();
        if(waiting!=null){
            String why=waiting.invalid(service.bound(),SystemClock.elapsedRealtime(),service.signalGeneration(),
                    service.epoch(),service.pressNumber(),bits,follow);
            if(why!=null)cancelWait(why);
        }
        if((bits&Micro.LOCK)==0)watch.reset();
        if(!follow)review.clear("已关闭锁车复核");
        if(bits==0 && !follow){reset();window.nearUsed=window.farUsed=false;status="等待手机信号";return;}
        int gen=service.signalGeneration(),press=service.pressNumber(),ticket=service.epoch();
        String target=service.bound();
        long now=SystemClock.elapsedRealtime();
        long remaining=service.freezeLeft(now);
        if(!review.selected(service.choices(),bits))review.clear("联动选项已变化，复核取消");
        boolean frozen=remaining>0 || (review.pending() && !review.automatic());
        if(frozen || review.scheduled())cancelWait("微动冻结或已有复核");
        if(press!=lastPress){
            reset();window.nearUsed=window.farUsed=false;lastPress=press;
        }
        if(frozen){
            status=remaining>0?"微动冻结中 · 剩余 "+((remaining+999)/1000)+" 秒":"等待锁车复核";
            // Every physical press keeps its full two-minute automatic-action freeze.
            if(!follow && (bits&Micro.LOCK)==0 && !SignalHistory.visible){reset();return;}
        }
        boolean watchVisit=boardNear && farGuard && (bits&Micro.LOCK)!=0;
        if(now<quietUntil && !frozen && !review.scheduled() && !watchVisit){
            reset();
            if(SignalHistory.visible)chartOnly(ticket,target,gen,press,now);
            return;
        }
        if(!target.matches("[0-9A-F]{8}") || !service.matchesSignal(ticket,target,gen,press)){
            cancelWait("监听或绑定不可用");reset();review.clear("监听或绑定不可用，复核已取消");if(!frozen)status="等待监听与绑定就绪";return;
        }
        if(gen!=generation){lastDecision="";ApproachTiming.latest="";}
        if(gen!=generation || now-lastPoll>2300){reset();monitor=null;generation=gen;}
        lastPoll=now;
        if(client==null)client=nonce();
        ApproachTiming started=null;
        ActionLog pendingAction=null;
        try{
            String doors=follow || (bits&Micro.LOCK)!=0?RootSensorBridge.doorStates(review.afterPower()):"XXXXX";
            String door=VehicleRead.departureDoor(doors);
            synchronized(BoardLink.Usb.LOCK){
                if(service.paused() || CarProbeService.pressPending() || !service.matchesSignal(ticket,target,gen,press) || (!frozen && service.freezeLeft(SystemClock.elapsedRealtime())>0) || SystemClock.elapsedRealtime()-now>750)return;
                UsbManager manager=service.getSystemService(UsbManager.class);
                try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                    String request=nonce();
                    if(monitor==null){
                        CarSession session=CarSession.parse(usb.exchange("KCAR?",340));
                        monitor=session.monitor;stateOnly=session.stateOnly;unlockAny=session.unlockAny;supportsTrend=session.trend;lockLast=session.lockLast;farGuard=session.farGuard;
                        sharedApproach=session.warm;farSettle=session.farSettle;departureV2=session.farGuard && PowerEvent.supportsDepartureV2(line->usb.exchange(line,340),target,request);farDirect=departureV2 || (session.farGuard && PowerEvent.supportsDirect(line->usb.exchange(line,340),target,request));boardNear=session.solo;
                    }
                    if(CarProbeService.pressPending())return;
                    final boolean compact=stateOnly,anyPower=unlockAny;
                    boolean enhanced=enhance(supportsTrend,service.trendEnabled(),bits,frozen);
                    boolean extended=monitor && (follow || SignalHistory.visible || enhanced || (bits&Micro.LOCK)!=0);
                    String[] frame=extended?SignalHistory.observe(usb,target,client,request,enhanced):
                        parse(target,request,usb.exchange("KRNG? "+target+" "+client+" "+request,300));
                    long at=SystemClock.elapsedRealtime();
                    if(!service.matchesSignal(ticket,target,gen,press) || at-now>1100){
                        cancelWait("采样超时或监听变化");reset();return;
                    }
                    String state=frame[4];
                    if(waitForNear(service.getSharedPreferences(CarProbeService.CONTROL,0),target,state)){
                        status="模式已结束，等待新的靠近信号";window.resetDoor();return;
                    }
                    fast=enhanced && "BOOST".equals(frame[9]);
                    boolean assisted=enhanced && "ASSIST".equals(frame[9]);
                    boolean reviewing=review.scheduled();
                    String proof=null;
                    if(reviewing){
                        if(!farGuard)review.clear("缺少配套 C3，复核取消");
                        else if(extended && !"-".equals(frame[6])){
                            String challenge=target+" "+request;
                            String current;
                            if(review.afterPower()){
                                VehicleState.Reading read=VehicleState.departure(service,challenge);
                                if(read.timedOut && review.afterPower() && !CarProbeService.pressPending()
                                        && service.matchesSignal(ticket,target,gen,press))
                                    read=VehicleState.departure(service,challenge);
                                current=read.value;
                            }else current=VehicleState.report(service,challenge,true,true);
                            review.check(current,press,at,"NEAR".equals(state));
                            if(SystemClock.elapsedRealtime()-at<=500)proof=current;
                        }
                    }
                    boolean examine=follow && extended && review.accept(frame[6],door,at,gen,ticket,press,"1".equals(frame[8]),state);
                    if(reviewing && !examine && service.matchesSignal(ticket,target,gen,press) && !CarProbeService.pressPending())
                        review.prove(proof,press,at);
                    if(follow && !extended){review.clear("C3 不支持复核，已跳过");FreezeReview.status="请更新 C3 至 0.6.6";}
                    if(reviewing || waiting!=null)watch.reset();
                    else if((bits&Micro.LOCK)!=0 && !frozen){
                        skip(target,watch.observe(gen,ticket,state,at,false,Integer.parseInt(frame[5])));
                    }
                    if(frozen){
                        if(!examine || service.freezeLeft(at)>0){
                            // Door history and the same ranging session survive the timer;
                            // no automatic direction is consumed until a new post-freeze poll.
                            window.observeFrozen(frame[3],door,at);
                            if(extended)window.owner=frame[6];
                            return;
                        }
                    }else if(!examine && (service.freezeLeft(at)>0 || (at<quietUntil && !watchVisit)))return;
                    final DepartureWait pending=waiting;
                    if(pending!=null){
                        String why=pending.invalid(target,at,gen,ticket,press,bits,follow);
                        if(why==null && (!extended || !farGuard || !compact || !lockLast))why="板端能力变化";
                        if(why==null){
                            String vehicle=pending.due(at)?VehicleState.report(service,target+" "+request,true,true):null;
                            if(pending.checking && (DepartureWait.incomplete(vehicle) || DepartureWait.missingPark(vehicle))){
                                vehicle=recoverable(vehicle);
                                if(vehicle==null)why="无法排除车辆移动或退出 P 挡";
                            }
                            if(why==null){
                                if(SystemClock.elapsedRealtime()-at>500 && !pending.checking)why="车况采样超时";
                                else why=pending.observe(frame,at,door,SystemClock.elapsedRealtime()-at>500?"X000X":vehicle,
                                        pending.checking && DepartureWait.missingPark(vehicle));
                            }
                        }
                        if(why!=null){
                            cancelWait(why);
                            if("NEAR".equals(state) || "NO_PHONE".equals(state))window.farUsed=false;
                            return;
                        }
                        if(!pending.ready){
                            status=pending.message();pending.log.step(status);
                            return;
                        }
                        synchronized(this){
                            if(waiting!=pending)return;
                            waiting=null;
                        }
                        pendingAction=pending.log;
                        if(!pending.checking)pendingAction.departure.sample("DOOR_READY");
                        pendingAction.step("五门已关，重新检查驻车、门锁和远离条件");
                    }
                    final boolean resume=pending!=null;
                    final boolean renew=resume && pending.renew;
                    final int direction=resume?Micro.LOCK:frozen || examine?0:
                            extended && boardNear && farGuard?window.solo(frame,door,at,hostActions(bits,true),at<quietUntil):
                            window.accept(frame[3],state,door,at,hostActions(bits,boardNear));

                    if(!frozen && !examine)switch(state){
                        case "NO_PHONE":status="等待已绑定手机安全回连";break;
                        case "NO_KEY":status="C3 尚无可用车辆钥匙";break;
                        case "BUSY":status="配对或连接占用中，暂停感应";break;
                        case "NO_SIGNAL":status="手机已连接，等待有效信号读数";break;
                        default:status=fast?"信号持续增强 · 加速采样":assisted?"趋势辅助 · 已靠近":"感应判定 · "+("NEAR".equals(state)?"已靠近":
                                "FAR".equals(state)?"已远离":"等待稳定信号");
                    }
                    if(!examine && direction==0)return;
                    final ApproachTiming timing=direction==Micro.UNLOCK?new ApproachTiming(at):null;
                    started=timing;
                    final boolean departed=(resume?(!pending.checking || pending.hadExit):window.exit) && "C".equals(door);
                    final int action=direction==Micro.LOCK && departed?direction|(bits&EXTRAS):direction;
                    boolean departure=!examine && direction==Micro.LOCK;
                    if(!examine && !resume)pendingAction=new ActionLog(service.getSharedPreferences(CarProbeService.CONTROL,0),
                            target,departure?"自动远离":"自动靠近",direction);
                    final ActionLog record=pendingAction;
                    final DepartureTiming departureTiming=resume?record.departure:departure?new DepartureTiming(at,SystemClock::elapsedRealtime):null;
                    if(record!=null)record.departure=departureTiming;
                    if(departureTiming!=null && !resume)departureTiming.trigger(frame[5]);
                    String condition=VehicleState.report(service,target+" "+request,true,compact);
                    final boolean waitable=departure && !resume && !reviewing && extended && compact && lockLast && farGuard
                            && !"X".equals(door) && !"-".equals(frame[6]) && !"-".equals(frame[3]);
                    String uncertain=waitable && "C".equals(door) && "1".equals(frame[8])?recoverable(condition):null;
                    if(uncertain!=null){
                        hold(new DepartureWait(target,frame,at,gen,ticket,press,bits,follow,false,uncertain,record).recheck(departed),frame);
                        pendingAction=null;return;
                    }
                    if(waitable && ("O".equals(door) || DepartureWait.open(condition))){
                        String observed="O".equals(door)?door:VehicleRead.departureDoor(RootSensorBridge.doorStates());
                        if(DepartureWait.eligible(condition,observed) && SystemClock.elapsedRealtime()-at<=500
                                && service.matchesSignal(ticket,target,gen,press) && !CarProbeService.pressPending()){
                            hold(new DepartureWait(target,frame,at,gen,ticket,press,bits,follow,false,condition,record),frame);
                            pendingAction=null;return;
                        }
                        record.end(ActionLog.SKIP,"未确认开门时的驻车和门锁状态，未发送车控");return;
                    }
                    if(resume && pending.checking && recoverable(condition)!=null){
                        hold(pending,frame);pendingAction=null;return;
                    }
                    if(resume && !pending.sameVehicleState(condition)){
                        record.end(ActionLog.SKIP,"重新检查时车况发生变化，已取消");return;
                    }
                    final String[] interruptedDoor={null};
                    final DepartureWait[] recheck={null};
                    // A consumed ticket ended the original FAR session. AGAIN/U requires the
                    // board to verify fresh sustained distance and unchanged unlocked doors.
                    final boolean useV2=departureV2 && departure && !renew;
                    final boolean repeat=examine && review.enhanced();
                    final boolean alreadyLocked=condition.startsWith("L");
                    final boolean[] sawLocked={false};
                    if(examine && !repeat && (service.choices()&Micro.OFF)==0){
                        review.finish(press,"未开启微动锁车后下电，旧版复核已跳过");reset();return;
                    }
                    int reviewBits=examine?(repeat?review.plan(condition):PowerEvent.reviewBits(condition)):0;
                    if(examine && reviewBits==0){
                        String note=repeat?review.complete(condition):null;
                        if(note==null)note=FreezeReview.skipped(condition);
                        review.finish(press,note);reset();return;
                    }
                    if(!examine && !PowerEvent.safeForAuto(condition,direction,anyPower)){
                        if(timing!=null)timing.outcome("SKIPPED");
                        String why=blocked(condition,direction);
                        if(condition.length()>=4 && condition.charAt(3)!='1' && "O".equals(RootSensorBridge.driverDoor()))
                            why+="（主驾门仍开着）";
                        why+="，已跳过";
                        record.end(ActionLog.SKIP,why);decision(direction,why);return;
                    }
                    final FreezeReview.Transfer transfer=new FreezeReview.Transfer();
                    HandleEvent.Port port=new HandleEvent.Port(){
                        public String exchange(String line)throws IOException{
                            transfer.track(line);
                            String request=sharedApproach && direction==Micro.UNLOCK?service.preparedApproach(line):useV2?service.preparedDeparture(line):line;
                            String reply=useV2 && line.startsWith("KHS2 ")?
                                    departureTiming.decode(line.substring(5),usb.exchange("KDT5 "+line.substring(5))):usb.exchange(request);
                            if(departureTiming!=null && reply.startsWith("KHA2 ")){
                                String code=reply.substring(reply.lastIndexOf(' ')+1);
                                departureTiming.sample(code);
                            }
                            return reply;
                        }
                        public long now(){return SystemClock.elapsedRealtime();}
                        public boolean live(){
                            if(!service.matchesSignal(ticket,target,gen,press) || service.autoBits()!=bits
                                    || service.reviewEnabled()!=follow || CarProbeService.pressPending())return false;
                            if(examine && (!review.active(press) || !review.selected(service.choices(),bits)
                                    || (!repeat && (service.choices()&Micro.OFF)==0)))return false;
                            return service.freezeLeft(now())==0;
                        }
                        public boolean farGuard(){return farGuard && (departure || repeat);}
                        public boolean farSettle(){return farSettle && departure;}
                        public boolean farDirect(){return farDirect && departure;}
                        public boolean departureV2(){return useV2;}
                        public String reviewLock(){return renew?"U":!repeat?"":alreadyLocked?"L":"U";}
                        public void conditionInterrupted(String report){
                            if(!(waitable || (resume && pending.checking)) || !live() || !"C".equals(door)
                                    || !"1".equals(frame[8]) || recoverable(report)==null
                                    || !"C".equals(VehicleRead.departureDoor(RootSensorBridge.doorStates())))return;
                            if(!condition.endsWith("X") && !report.endsWith("X") && condition.charAt(4)!=report.charAt(4))return;
                            long stop=now();
                            if(resume){
                                if(stop-pending.since<=DepartureWait.LIMIT)recheck[0]=pending.restart(stop);
                            }else if(stop-at<=DepartureWait.LIMIT){
                                recheck[0]=new DepartureWait(target,frame,at,gen,ticket,press,bits,follow,true,condition,record)
                                        .recheck(departed).restart(stop);
                            }
                        }
                        public void doorInterrupted(String report){
                            if(waitable && live() && DepartureWait.eligible(report,VehicleRead.departureDoor(RootSensorBridge.doorStates())))
                                interruptedDoor[0]=report;
                        }
                        public void pause()throws InterruptedException{Thread.sleep(135);}
                        public boolean stateOnly(){return compact;}
                        public boolean unlockAny(){return anyPower;}
                        public VehicleState.Reading postOff(String id){
                            VehicleState.Reading read=VehicleState.departure(service,id);
                            if(departure && read.value.startsWith("L111"))sawLocked[0]=true;
                            return read;
                        }
                        public String snapshot(String id){
                            String value=VehicleState.report(service,id,departure || repeat,compact);
                            if(repeat && review.powerChanged(value)){
                                review.finish(press,"下电受理后电源状态变化或未知，已停止复核");
                                return "X000X";
                            }
                            if(departure && value.startsWith("L111"))sawLocked[0]=true;
                            return value;
                        }
                        public void update(String step){
                            if(timing!=null)timing.sample(step,now());
                            if(record!=null && (!lockLast || (action&EXTRAS)==0))record.stage(step);
                            if(examine)review.progress(press,PowerEvent.describe(step));
                            else status=PowerEvent.describe(step)+(PowerEvent.waiting(step)?" · 暂停采样":"");
                        }
                    };
                    if(!port.live() || port.now()-at>500){if(examine)review.finish(press,port.now()-at>500?"车况采样超时，已跳过":"联动条件已变化，已跳过");else {record.end(ActionLog.SKIP,"本次车况超时或条件变化");decision(direction,"本次车况超时或条件变化");}return;}
                    if(resume && port.now()-pending.since>DepartureWait.LIMIT){
                        record.end(ActionLog.SKIP,"等待关门超时，未发送车控");return;
                    }
                    window.nearUsed=direction==Micro.UNLOCK;
                    reset();
                    if(departure)watch.reset();
                    quietUntil=port.now()+30000;
                    if(repeat){
                        review.beginRecord(alreadyLocked);
                        if((reviewBits&EXTRAS)!=0){
                            DepartureOrder retry=new DepartureOrder(reviewBits);
                            retry.run(port,target,at,frame[3]);
                            review.result(press,retry.outcome(),retry.summary());
                            if(retry.locked && target.equals(service.bound()))SignalHistory.live.confirmed("LOCKED",port.now());
                        }else{
                            String result=PowerEvent.automatic(port,target,Micro.LOCK,at,frame[3]);
                            if(target.equals(service.bound()))SignalHistory.live.confirmed(result,port.now());
                            review.result(press,ActionLog.outcome(result),PowerEvent.describe(result));
                        }
                        quietUntil=port.now()+30000;status="本轮复核已结束";return;
                    }
                    if(examine){
                        String completed=PowerEvent.review(port,target,reviewBits,at,frame[3]);
                        if(target.equals(service.bound()))SignalHistory.live.confirmed(completed,port.now());
                        review.finish(press,PowerEvent.describe(completed));
                        quietUntil=port.now()+30000;status="冻结已结束";return;
                    }
                    boolean schedule=departure && follow && farGuard;
                    if(schedule)review.arm(press,at,gen,ticket);
                    if(lockLast && (action&EXTRAS)!=0){
                        DepartureOrder order=new DepartureOrder(action);order.attach(record);
                        try{
                            order.run(port,target,at,frame[3]);
                        }finally{
                            if(recheck[0]!=null && port.live()){
                                hold(recheck[0],frame);pendingAction=null;
                            }else if(interruptedDoor[0]!=null && port.live()){
                                hold(new DepartureWait(target,frame,port.now(),gen,ticket,press,bits,follow,true,interruptedDoor[0],record),frame);
                                pendingAction=null;
                            }else{
                                quietUntil=port.now()+30000;
                                if(order.locked && target.equals(service.bound()))
                                    SignalHistory.live.confirmed("LOCKED",port.now());
                                if(schedule){
                                    if(port.live() && order.canReview())
                                        review.schedule(press,port.now(),true,bits,bits,sawLocked[0] || order.locked,order.windowAccepted(),order.powerAccepted());
                                    else review.finish(press,"本次离车条件失效，不复核");
                                    if(service.canObserveReview(target))review.transfer(press,transfer,target,line->usb.exchange(line,360));
                                }
                                record.end(order.outcome(),order.summary()+transfer.note());decision(direction,order.summary());
                            }
                        }
                        return;
                    }
                    String result=PowerEvent.automatic(port,target,action,at,frame[3]);
                    if(recheck[0]!=null && port.live()){
                        hold(recheck[0],frame);pendingAction=null;return;
                    }
                    if(interruptedDoor[0]!=null && port.live()){
                        hold(new DepartureWait(target,frame,port.now(),gen,ticket,press,bits,follow,true,interruptedDoor[0],record),frame);
                        pendingAction=null;return;
                    }
                    quietUntil=port.now()+30000;
                    if(schedule){
                        if(port.live() && FreezeReview.reviewable(result))
                            review.schedule(press,port.now(),true,bits,bits,sawLocked[0] || FreezeReview.confirmed(result),false);
                        else review.finish(press,"本次离车条件失效，不复核");
                        if(service.canObserveReview(target))review.transfer(press,transfer,target,line->usb.exchange(line,360));
                    }
                    if(timing!=null)timing.outcome(result);
                    if(target.equals(service.bound()))SignalHistory.live.confirmed(result,port.now());
                    String detail=PowerEvent.describe(result);
                    if(action==(Micro.LOCK|EXTRAS) && "LOCKED_OFF".equals(result))detail+="，关窗已受理，未核实窗态";
                    if(departure && !departed && (bits&EXTRAS)!=0)detail="未记录车门或后备厢先开再关，跳过下电和关窗。"+detail;
                    if("NO_RANGE".equals(result) && departure)detail="远离信号未通过复查（旧版未区分折返与过期）";
                    if((action&EXTRAS)!=0)detail="旧 C3 先锁车 · "+detail;
                    record.result(result,detail+transfer.note());
                    decision(direction,(assisted?"趋势辅助 · ":"")+detail);
                }
            }
        }catch(InterruptedException stop){cancelWait("监听中断");reset();review.finish(press,"复核中断，结果未确认");Thread.currentThread().interrupt();}
         catch(BoardLink.UsbUnavailable usb){cancelWait("USB 已断开");reset();monitor=null;review.clear("USB 不可用，复核已取消");status="感应暂停 · "+usb.getMessage();}
         catch(Exception unavailable){cancelWait("通信或车况中断");reset();monitor=null;review.clear("通信或车况读取中断，复核未确认，不补发");status="感应未确认，请检查 USB、车况和 C3 固件";}
         finally{
             if(pendingAction!=null)pendingAction.interrupted();
             if(started!=null && target.equals(service.bound()) && ticket==service.epoch() && gen==service.signalGeneration())
                 ApproachTiming.latest=started.summary(SystemClock.elapsedRealtime());
         }
    }
}

package cn.keyra.community;

import android.content.SharedPreferences;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import java.io.IOException;

/** Temporary policy for the bound board. Never overwrites the driver's settings. */
final class DrivePause {
    static final int NORMAL=0, LOG=1, STAY=2, PENDING=3;
    static final String KEY="drive-pause-v1", BOARD=KEY+"-board", END=KEY+"-end",
            WALL=KEY+"-wall", BOOT=KEY+"-boot", FRESH=KEY+"-fresh";
    static final long MINUTE=60000L;
    static volatile String feedback="";
    static volatile long checked=-1;
    private static volatile boolean switching;
    static boolean busy(){return switching;}
    static int get(SharedPreferences p){
        return p.getInt(KEY,NORMAL);
    }
    static boolean active(SharedPreferences p){return get(p)!=NORMAL || switching;}
    static String label(int mode){
        return mode==LOG?"仅记录演练":mode==STAY?"临时驻留":mode==PENDING?"暂停待核实":"正常联动";
    }
    static long left(SharedPreferences p,int boot,long now,long wall){
        long end=p.getLong(END,0),until=p.getLong(WALL,0);
        return Math.max(0,Math.min(120*MINUTE,boot>=0 && p.getInt(BOOT,-2)==boot?end-now:until-wall));
    }
    static String status(SharedPreferences p,int boot,long now,long wall){
        if(switching)return "正在核对原板与联动状态…";
        int mode=get(p);
        if(mode==PENDING)return "车机已暂停，板端未确认。请接回原板核对，离车请手动锁车。";
        if(mode==NORMAL)return "正常联动 · 按下方开关执行";
        String time="";
        if(mode==STAY){
            long seconds=(left(p,boot,now,wall)+999)/1000;
            time=seconds>0?" · 剩余 "+seconds/60+" 分 "+seconds%60+" 秒":" · 等待原板恢复";
        }
        return label(mode)+time+(checked<0 || now<checked || now-checked>6000?" · USB 待核实":" · C3 已暂停")
                +"\n不会自动锁车，请手动锁车并确认。";
    }
    static boolean confirmed(CarSession s,boolean pause){
        return s.rest && s.solo && !s.autonomous && (s.guard<0 || s.guard==(pause?1:0));
    }
    static CarSession change(CarSession.Port port,String target,boolean pause,String nonce)throws IOException{
        CarSession before=CarSession.request(port,target,CarSession.Action.STATUS);
        if(!before.rest || !before.solo || "CONTROL".equals(before.state) ||
                before.phones==null || before.phones.busy())throw new IOException("C3 正忙或不支持暂停，请检查固件");
        String prefix="KREST "+target+" "+nonce+" ";
        // Compatible units persist auto=0. 0.6.35 also inhibits control and stale configuration.
        int command=before.guard<0?0:pause?4096:8192;
        String ack=port.exchange(prefix+command+" 0 0 0");
        if(!ack.startsWith(prefix) || ack.endsWith("FAULT") || command!=0 && !ack.equals(prefix+"OK"))
            throw new IOException("未收到本次暂停回执");
        CarSession after=CarSession.request(port,target,CarSession.Action.STATUS);
        if(!before.board.equals(after.board) || (before.guard<0)!=(after.guard<0) || !confirmed(after,pause))
            throw new IOException("原板状态未确认");
        return after;
    }
    static void change(CarProbeService service,int mode,int minutes,boolean timeout)throws IOException{
        if(mode<NORMAL || mode>STAY || mode==STAY && (minutes<1 || minutes>120))throw new IOException("驻留时长无效");
        SharedPreferences p=service.getSharedPreferences(CarProbeService.CONTROL,0);
        String target=service.bound();
        int original=get(p);
        if(!target.matches("[A-F0-9]{8}") || original!=NORMAL && !target.equals(p.getString(BOARD,"")))
            throw new IOException("请接回开启此模式的原板");
        synchronized(BoardLink.Usb.LOCK){
            if(original!=get(p) || !target.equals(service.bound()) || !service.available() ||
                    CarProbeService.pressPending() || BoardUpdate.installing || switching)
                throw new IOException("监听、按压或原板状态变化，请重试");
            if(timeout && (original!=STAY || left(p,service.bootNumber(),SystemClock.elapsedRealtime(),System.currentTimeMillis())>0))return;
            UsbManager m=service.getSystemService(UsbManager.class);
            try(BoardLink.Usb usb=new BoardLink.Usb(m,BoardLink.find(m))){
                if(!target.equals(usb.sample().id))throw new IOException("请接回原板");
                if(!timeout && !VehicleRead.stopped(service,null))throw new IOException("请停车挂 P 挡后操作");
                if(CarProbeService.pressPending() || !service.available() || !target.equals(service.bound()))
                    throw new IOException("当前状态已变化，未切换");
                switching=true;
                try{
                    service.resetForMode();
                    checked=-1;
                    if(!timeout && !p.edit().putString(BOARD,target).putInt(KEY,PENDING)
                            .putInt(Proximity.REVISION,service.signalGeneration()+1)
                            .putInt(CarProbeService.GENERATION,service.generation()+1).commit())throw new IOException("未能保存模式");
                    change(q->usb.exchange(q,660),target,mode!=NORMAL,Proximity.nonce());
                    if(!target.equals(service.bound()) || !service.available())throw new IOException("监听或绑定已变，请重新核实");
                    long now=SystemClock.elapsedRealtime();
                    SharedPreferences.Editor edit=p.edit().putInt(KEY,mode).remove(RestHistory.OWNER)
                            .putInt(Proximity.REVISION,service.signalGeneration()+1)
                            .putInt(CarProbeService.GENERATION,service.generation()+1)
                            .putLong(END,now+minutes*MINUTE).putLong(WALL,System.currentTimeMillis()+minutes*MINUTE)
                            .putInt(BOOT,service.bootNumber()).putString(BOARD,mode==NORMAL?"":target);
                    if(mode==NORMAL)edit.putString(FRESH,target);
                    if(!edit.commit())throw new IOException("模式保存失败，请重新核实");
                    checked=now;
                    feedback="";
                    ActionLog.note(p,target,"联动模式",0,ActionLog.SKIP,label(mode)+(mode==NORMAL?" · 旧事件已丢弃，等待新信号":" · 不发送车控，请手动锁车"));
                }finally{switching=false;}
            }
        }
    }
    private final CarProbeService service;
    private final SharedPreferences prefs;
    private String client,previous;
    private long retry,stamp;
    DrivePause(CarProbeService s,SharedPreferences p){service=s;prefs=p;}
    void clear(){client=previous=null;retry=stamp=0;}
    void poll(){
        long now=SystemClock.elapsedRealtime();
        int mode=get(prefs);
        if(mode==NORMAL || switching || mode==PENDING || now<retry || CarProbeService.pressPending())return;
        String board=service.bound();
        if(!board.equals(prefs.getString(BOARD,"")) || !service.available())return;
        try{
            if(mode==STAY && left(prefs,service.bootNumber(),now,System.currentTimeMillis())==0){
                change(service,NORMAL,0,true);return;
            }
            if(mode==STAY && now-stamp<2200)return;
            synchronized(BoardLink.Usb.LOCK){
                if(mode!=get(prefs) || switching || !service.available() || CarProbeService.pressPending())return;
                UsbManager m=service.getSystemService(UsbManager.class);
                try(BoardLink.Usb usb=new BoardLink.Usb(m,BoardLink.find(m))){
                    if(client==null || now-stamp>=2000){
                        CarSession s=CarSession.request(q->usb.exchange(q,480),board,CarSession.Action.STATUS);
                        if(!confirmed(s,true)){
                            change(q->usb.exchange(q,600),board,true,Proximity.nonce());
                        }
                        if(client==null)client=Proximity.nonce();
                        checked=stamp=now;
                    }
                    if(mode==STAY)return;
                    String nonce=Proximity.nonce();
                    String[] f=SignalHistory.observe(usb,board,client,nonce,service.trendEnabled());
                    String state=f[4];
                    if(!state.equals(previous) && ("NEAR".equals(state)||"FAR".equals(state))){
                        previous=state;
                        int dir="NEAR".equals(state)?Micro.UNLOCK:Micro.LOCK;
                        String condition=VehicleState.report(service,board+" "+nonce,true,true);
                        String detail=(service.autoBits()&dir)==0?"对应联动未开启":
                                service.freezeLeft(now)>0?"微动冻结中":would(condition,dir);
                        ActionLog.note(prefs,board,"演练 · "+(dir==Micro.LOCK?"远离":"靠近"),dir,ActionLog.SKIP,
                                f[5]+" dBm · "+detail+" · 未发车控");
                    }else if("NO_PHONE".equals(state))previous=null;
                    Proximity.status="演练中 · 只记录手机信号和判断结果";
                }
            }
        }catch(Exception unavailable){checked=-1;client=null;retry=now+1600;}
    }
    static String would(String condition,int dir){
        if(dir==0)return "未满足已启用的微动条件";
        return PowerEvent.safeForAuto(condition,dir,true)?"车况通过，预计"+(dir==Micro.LOCK?"锁车":"解锁"):
                Proximity.blocked(condition,dir);
    }
    static String press(CarSession s,String condition,int bits,boolean forward){
        int dir=PowerEvent.direction(condition,bits,s.unlockAny);
        String why=!forward || bits==0?"微动未开启":!s.key?"未配置车辆钥匙":
                !"KNOWN_LINK".equals(s.phone)?"手机未安全回连":would(condition,dir);
        return "USB 原板已应答 · "+why+" · "+VehicleState.brief(condition).replace('\n',' ')+" · 未发车控";
    }
}

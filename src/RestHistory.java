package cn.keyra.community;

import android.content.SharedPreferences;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import java.io.IOException;

/** Settings and journal only. Imported results never initiate a vehicle operation. */
final class RestHistory {
    static final String CURSOR="c3-rest-row-v1";
    private int sent=-1;
    private volatile String reviewBoard="";
    private String probed="";
    boolean capable(String target){return !target.isEmpty() && target.equals(reviewBoard);}
    private String observed="";
    private long next;
    private String lastBoard="";

    static int options(int actions,boolean trend,boolean paused){
        if(paused)return 0;
        int flags=Proximity.options(actions)&3;
        return flags|((flags&Micro.UNLOCK)!=0 && trend?16:0);
    }
    static String reason(String value,boolean far)throws IOException{
        if(far){
            if(!"NO_MOTION".equals(value))throw new IOException();
            return "未收到本轮停车信息，下电、关窗和锁车均未执行";
        }
        switch(value){
            case "NO_KEY":return "车辆钥匙不可用";
            case "AUTH":return "未完成车辆认证";
            case "NO_FRAME":return "未收到新车况";
            case "UNVERIFIED":return "收到蓝牙车况，五门字段尚未核实";
            case "BUSY":return "车辆连接正忙";
            case "HOST":return "车机已恢复通信，结束本轮只读检查";
            case "LOST":return "连接或采样条件已改变";
            case "RETURN":return "手机信号已折返";
            case "ERROR":return "只读检查中断";
            default:throw new IOException();
        }
    }
    static int settings(int flags,boolean capable){
        return capable && (flags&Micro.UNLOCK)!=0?flags|32:flags;
    }
    static int settings(int flags,CarSession session){
        int base=settings(flags,session.solo);
        return session.notice>0 && (base&32)!=0?base|128:base;
    }
    static int settings(int flags,CarSession session,boolean standby){
        int base=settings(flags,session);
        if(!standby || session.microScan==0)return base;
        // 3..5 advertise the unconnected observer. Its flag never enables approach.
        return base|256|(session.microScan>=3 && (base&Micro.UNLOCK)==0?512:0);
    }
    static int settings(int flags,CarSession session,boolean standby,boolean quick){
        // Bits 4 and 16 are mutually exclusive. Older C3s never receive the new flag.
        flags&=~4;
        if(session.soloTrend>=0){
            flags&=~16;
            if(quick && (flags&Micro.UNLOCK)!=0)flags|=4;
        }
        return settings(flags,session,standby);
    }
    private static String timing(String raw,String result)throws IOException{
        if(!raw.matches("-(?:-1|[0-9]{1,5})[.](?:-1|[0-9]{1,5})[.][0-9]{1,5}"))throw new IOException();
        String[] parts=raw.substring(1).split("[.]");
        int ready=Integer.parseInt(parts[0]), sent=Integer.parseInt(parts[1]), total=Integer.parseInt(parts[2]);
        if(total>60000 || ready>total || sent>total || sent>=0 && (ready<0 || ready>sent)
                || sent<0 && ("ACK".equals(result) || "DENIED".equals(result)))throw new IOException();
        String detail=" · 触发后共 "+total+" ms";
        if(ready>=0)detail+=" · 连接认证 "+ready+" ms";
        if(sent>=0)detail+=" · 复核 "+(sent-ready)+" ms · 发出后等待 "+(total-sent)+" ms";
        return detail;
    }
    private static String sample(String raw)throws IOException{
        if(!raw.matches("[0-9A-F]{6}(?:[SCPE][0-9A-F]{3}){0,6}"))throw new IOException();
        int duration=Integer.parseInt(raw.substring(0,4),16), count=Integer.parseInt(raw.substring(4,6),16);
        int shown=(raw.length()-6)/4;
        if(shown>count)throw new IOException();
        StringBuilder s=new StringBuilder("观察 ").append(duration).append(" ms，相关通知 ").append(count);
        if(count==255)s.append("+");
        s.append(" 条，未判定按压");
        int last=0;
        for(int i=6;i<raw.length();i+=4){
            int at=Integer.parseInt(raw.substring(i+1,i+4),16)*10;
            if(at<last || at>duration || at>20000)throw new IOException();
            last=at;
            char type=raw.charAt(i);
            s.append(" · +").append(at).append(" ms ").append(type=='C'?"车况":type=='P'?"连续车况":type=='S'?"类型 37":"退出通知");
        }
        if(shown<count)s.append(" · 其余仅计数");
        return s.toString();
    }
    // ALL pages contain the same window time and count. No data from the body of a notice.
    private static String allSample(String raw)throws IOException{
        if(raw.length()>370 || !raw.matches("[0-9A-F]{10}(?:(?:[0-9A-F]{2}|EX|--)[0-9A-F]{4}){0,60}"))throw new IOException();
        int duration=Integer.parseInt(raw.substring(0,4),16);
        int count=Integer.parseInt(raw.substring(4,8),16),page=Integer.parseInt(raw.substring(8,10),16);
        int saved=Math.min(960,count),pages=Math.max(1,(saved+59)/60);
        if(page>=pages || (raw.length()-10)/6!=Math.min(60,saved-60*page))throw new IOException();
        StringBuilder s=new StringBuilder("认证后观察 ").append(duration).append(" ms，采样 ").append(count);
        if(count==65535)s.append("+");
        s.append(" 条，未判定按压");
        if(pages>1)s.append(" · 第 ").append(page+1).append("/").append(pages).append(" 段");
        if(count>saved)s.append(" · 超出 960 条的部分仅计数");
        int last=0;
        for(int i=10;i<raw.length();i+=6){
            String type=raw.substring(i,i+2);
            int at=Integer.parseInt(raw.substring(i+2,i+6),16);
            if(at<last || at>duration)throw new IOException();
            last=at;
            s.append(" · +").append(at).append(" ms ");
            if("--".equals(type))s.append("未拼成完整帧");
            else if("EX".equals(type))s.append("0x24 退出通知");
            else{
                s.append("0x").append(type);
                if("3D".equals(type))s.append(" 车况");
            }
        }
        return s.toString();
    }
    // D3 keeps only XOR changes between consecutive condition frames of one link.
    private static String changes(String raw)throws IOException{
        if(raw.length()>330 || !raw.matches("[0-9A-F]{10}(?:[0-9A-F]{32}){1,10}"))throw new IOException();
        int duration=Integer.parseInt(raw.substring(0,4),16);
        int count=Integer.parseInt(raw.substring(4,8),16),page=Integer.parseInt(raw.substring(8,10),16);
        int saved=Math.min(count,80),pages=(saved+9)/10;
        if(page>=pages || (raw.length()-10)/32!=Math.min(10,saved-page*10))throw new IOException();
        StringBuilder s=new StringBuilder("0x3D 车况变化 · ").append(count);
        if(count==65535)s.append("+");
        s.append(" 帧，按字节和变化位记录");
        if(pages>1)s.append(" · 第 ").append(page+1).append("/").append(pages).append(" 段");
        if(count>saved)s.append(" · 仅保留前 80 帧变化");
        int last=0;
        for(int i=10;i<raw.length();i+=32){
            int at=Integer.parseInt(raw.substring(i,i+4),16);
            if(at<last || at>duration)throw new IOException();
            last=at;
            s.append(" · +").append(at).append(" ms");
            boolean first=page==0 && i==10,changed=false;
            for(int b=1;b<=14;b++){
                int j=i+2+2*b;
                int mask=Integer.parseInt(raw.substring(j,j+2),16);
                if(mask==0)continue;
                if(first)throw new IOException();
                changed=true;
                s.append(" B").append(b).append('[');
                for(int bit=0;bit<8;bit++){
                    if((mask&(1<<bit))==0)continue;
                    if(s.charAt(s.length()-1)!='[')s.append(',');
                    s.append(bit);
                }
                s.append(']');
            }
            if(!changed)s.append(first?" 基准帧":" 无变化");
        }
        return s.toString();
    }
    private static final String[] CAUSES={
        "行驶保护","未收到驻车信息","驻车信息超过 5 分钟","车控或连接占用",
        "记录不可用","手机信号读取不可用","绑定手机未安全连接","车辆钥匙不可用",
        "靠近未连续达标 3 次","手机已远离","观察时限已到","手机、连接或配置改变",
        "待命连接结束","启动连接失败","手机信号未达靠近阈值","手机读数无效"
    };
    private static int hex(String s,int at,int length)throws IOException{
        if(at+length>s.length())throw new IOException();
        return Integer.parseInt(s.substring(at,at+length),16);
    }
    // Diagnostics below only enter ActionLog. No contents, addresses or actions.
    private static String radio(String type,String s)throws IOException{
        if(!s.matches("[0-9A-F]{20,322}"))throw new IOException();
        int duration=hex(s,0,4),reason=hex(s,4,4),adv=hex(s,8,4),rsp=hex(s,12,4),changes=hex(s,16,4);
        int total=adv+rsp;
        if(duration>20000 || Integer.bitCount(reason)>1 || changes>total || (changes==0)!=(total==0))throw new IOException();
        if("ADV".equals(type)){
            if(s.length()!=100)throw new IOException();
            int a=0,r=0;
            boolean aFull=false,rFull=false;
            StringBuilder counts=new StringBuilder();
            for(int i=0;i<20;i++){
                int x=hex(s,20+4*i,2),y=hex(s,22+4*i,2);
                if(i*1000>duration && x+y!=0)throw new IOException();
                a+=x;r+=y;aFull|=x==255;rFull|=y==255;
                counts.append(' ').append(x).append(x==255?"+/":"/").append(y).append(y==255?"+":"");
            }
            if(a>adv || r>rsp || (!aFull && a!=adv) || (!rFull && r!=rsp))throw new IOException();
            String end=reason==0?"车机恢复通信":reason==1024?"观察时限已到":
                reason==4096?"扫描提前结束":reason==8192?"扫描异常":CAUSES[Integer.numberOfTrailingZeros(reason)];
            return "未连接车辆 · "+duration+" ms · 广播 "+adv+" 条，扫描响应 "+rsp+" 条 · "+end+
                    (total==0?" · 没收到目标报文":" · 基准及变化 "+changes+" 条")+
                    (total>600?" · 仅列前 600 条时间":"")+(changes>60?" · 仅列前 60 条基准及变化":"")+
                    " · 每秒广播/响应"+counts;
        }
        boolean diff="D26".equals(type);
        int stride=diff?15:5, limit=diff?20:60, n=diff?Math.min(changes,60):Math.min(total,600);
        int page=hex(s,20,2),start=page*limit;
        if(start>=n || s.length()!=22+stride*Math.min(n-start,limit))throw new IOException();
        StringBuilder result=new StringBuilder(diff?"广播与扫描响应变化":"广播与扫描响应时间");
        result.append(" · 第 ").append(page+1).append('/').append((n+limit-1)/limit).append(" 段");
        int last=0,seen=0,ads=0,responses=0;
        for(int i=22;i<s.length();i+=stride){
            int kind=hex(s,i,1),at=hex(s,i+1,4);
            if(kind>4 || at<last || at>=20000 || at>duration)throw new IOException();
            if(kind==4)responses++;else ads++;
            last=at;
            result.append(" · +").append(at).append(" ms ").append(kind==4?"响应":"广播"+kind);
            if(!diff)continue;
            int length=hex(s,i+5,2);
            long mask=Long.parseLong(s.substring(i+7,i+15),16);
            if(length>31 || mask>0x7fffffffL || mask==0 && (seen&(1<<kind))!=0 ||
                    page==0 && mask!=0 && (seen&(1<<kind))==0)throw new IOException();
            seen|=1<<kind;
            result.append(' ').append(length).append(" 字节");
            if(mask==0)result.append(" 基准");
            else{
                result.append(" 变化位置");
                for(int b=0;b<31;b++)if((mask&(1L<<b))!=0)result.append(' ').append(b);
            }
        }
        if(ads>adv || responses>rsp)throw new IOException();
        return result.toString();
    }
    private static String stage(String phase){
        switch(phase){
            case "BROADCAST":return "广播和扫描响应观察";
            case "NONE":return "未建立观察";
            case "SCANNING":return "搜索车辆";
            case "FOUND":case "CONNECTING":return "连接车辆";
            case "SERVICES":case "CHARACTERISTICS":case "DESCRIPTORS":return "读取车辆服务";
            case "NOTIFICATIONS":case "SUBSCRIBING":return "订阅通知";
            case "WAKING":return "唤醒车辆蓝牙";
            case "RANDOM":case "AUTHENTICATING":return "车辆认证";
            case "READY":case "CONTROL":return "已认证";
            case "AUTH_REJECTED":return "车辆拒绝认证";
            case "CAR_NOT_FOUND":return "未找到车辆";
            case "DISCONNECTED":return "车辆断连";
            case "SERVICE_MISSING":case "CHARACTERISTIC_MISSING":return "缺少车辆服务";
            case "NOTIFICATION_MISSING":return "缺少通知通道";
            case "WRITE_FAILED":return "车辆通信写入失败";
            case "OVERFLOW":return "车辆通知队列已满";
            case "PROTOCOL_ERROR":return "车辆通信异常";
            case "TIMEOUT":return "连接超时";
            default:return "其他连接状态";
        }
    }
    private static String gap(String raw)throws IOException{
        if(!raw.matches("[0-9]{1,6}[.](?:-1|[0-9]{1,8})[.](?:-1|[0-9]{1,8})[.][A-Z_]{1,40}[.][0-9]{1,8}[.][0-9]{1,5}"))throw new IOException();
        String[] f=raw.split("[.]");
        int wait=Integer.parseInt(f[0]),start=Integer.parseInt(f[1]),ready=Integer.parseInt(f[2]);
        int end=Integer.parseInt(f[4]),stop=Integer.parseInt(f[5]);
        if((wait&~0x1C1FF)!=0 || stop>32768 || Integer.bitCount(stop)>1 || start>end || ready>end ||
                ready>=0 && (start<0 || ready<start) || (start<0)!=f[3].equals("NONE"))throw new IOException();
        if(stop==256 && (start!=-1 || end<20000))throw new IOException();
        StringBuilder s=new StringBuilder(stop==256?"车机通信中断后 · 等待快照 · ":"车机通信中断后 · ");
        if(start<0)s.append("未启动观察");
        else{
            s.append('+').append(start).append(" ms 开始待命");
            if("BROADCAST".equals(f[3])){
                if(ready>=0)throw new IOException();
                s.append("，未连接车辆");
            }else if(ready<0)s.append("，未完成车辆认证");
            else s.append("，+").append(ready).append(" ms 已认证");
            boolean timeout=f[3].endsWith("_TIMEOUT");
            String phase=timeout?f[3].substring(0,f[3].length()-8):f[3];
            if(timeout || !"READY".equals(phase))s.append(" · ").append(stage(phase)).append(timeout?"超时":"");
        }
        // A few sub-threshold samples during an otherwise successful start are routine.
        if(start>=0)wait&=~256;
        if(wait!=0){
            s.append(" · 等待期间遇到");
            if((wait&65536)!=0)s.append(" 自动靠近等待手机返回，微动采样让行");
            for(int i=0;i<CAUSES.length;i++)if((wait&(1<<i))!=0)s.append(' ').append(CAUSES[i]);
        }
        return s.append(" · +").append(end).append(" ms ").append(stop==256?"仍在等待":stop==0?"车机恢复通信":CAUSES[Integer.numberOfTrailingZeros(stop)]).toString();
    }
    private static String condition(String data)throws IOException{
        if("-".equals(data))return "未收到新车况";
        if(!data.matches("[01][A-F0-9]{6}"))throw new IOException();
        int n=Integer.parseInt(data,16),doors=n&1023,locks=(n>>10)&1023,level=(n>>20)&7;
        return "本次蓝牙车况参考 · "+(doors==341?"五门关":doors==682?"五门开":"门态混合或未知")
            +" · "+(locks==682?"五门锁":locks==341?"五门未锁":"锁态混合或未知")
            +" · "+(level==1?"电源关闭":level==3?"电源开启":"电源状态待核实");
    }
    static String reviewResult(String code,String sample,String data)throws IOException{
        if(!sample.matches("0|-[1-9][0-9]{0,2}") || Integer.parseInt(sample)<-127 ||
                !data.matches("[0-9]{1,6}[.](?:-|[01][0-9A-F]{6})"))throw new IOException();
        String[] fields=data.split("[.]");
        String why;
        switch(code){
            case "READ":if(Integer.parseInt(fields[0])<120000 || Integer.parseInt(fields[0])>133000)throw new IOException();
                why="已到点，已认证，只读观察结束";break;
            case "LOST":why="手机安全连接或连续采样中断";break;
            case "CHANGE":why="设置、手机或当前操作变化";break;
            case "LATE":why="复核超时";break;
            case "HOST":why="车机恢复通信，结束观察";break;
            case "BACK":why="手机折返";break;
            case "WEAK":why="到点未确认持续远离";break;
            case "BUSY":why="车辆连接占用";break;
            case "AUTH":why="未能保持车辆认证";break;
            case "ERROR":why="读取中断";break;
            default:throw new IOException();
        }
        return "锁车流程结束后 "+fields[0]+" ms · "+why+("0".equals(sample)?"":" · "+sample+" dBm")
                +("READ".equals(code)?" · "+condition(fields[1]):"")
                +" · 未独立核实 P 挡和零速，C3 未补发车控";
    }
    static boolean accept(SharedPreferences p,String board,String request,String reply,long now)throws IOException{
        String prefix="KREST "+board+" "+request+" ";
        if(reply==null || !reply.startsWith(prefix))throw new IOException();
        String body=reply.substring(prefix.length());
        if(body.equals("OK"))return false;
        String[] f=body.split(" ",-1);
        // 0.6.18–20 cleared direction before saving an interrupted near observation.
        if(f.length==6 && "None".equals(f[2]) && "HOST".equals(f[4]) && "-".equals(f[5]))f[2]="NEAR";
        if(f.length!=6 || !f[0].matches("[1-9][0-9]{0,9}") || !f[1].matches("0|[1-9][0-9]{12}"))throw new IOException();
        boolean far="FAR".equals(f[2]);
        long id=Long.parseLong(f[0]), stamp=Long.parseLong(f[1]);
        if(stamp>now+60000 || stamp<1577836800000L)stamp=0;
        if("RV".equals(f[2]) && f[4].matches("[AM][A-Z]+")){
            String result=reviewResult(f[4].substring(1),f[3],f[5]);
            String source=f[4].startsWith("A")?"C3 离车复核":"C3 微动复核";
            return ActionLog.observation(p,board,id,stamp,0,source,ActionLog.SKIP,result);
        }
        if("NET".equals(f[2]) && "0".equals(f[3])){
            String detail=HotspotTrial.describe(f[4],f[5]);
            return ActionLog.observation(p,board,id,stamp,0,f[4].startsWith("A")?"C3 热点亮屏对照":"C3 热点休眠测试",
                    f[4].endsWith("OK")?ActionLog.OK:ActionLog.UNKNOWN,detail);
        }
        if("SCAN".equals(f[2]) && "0".equals(f[3])){
            String observation;
            switch(f[4]){
                case "ADV":case "T26":case "D26":observation=radio(f[4],f[5]);break;
                case "BLE":observation=sample(f[5]);break;
                case "ALL":observation=allSample(f[5]);break;
                case "D3":observation=changes(f[5]);break;
                case "GAP":observation=gap(f[5]);break;
                default:throw new IOException();
            }
            return ActionLog.observation(p,board,id,stamp,0,"C3 微动采样",ActionLog.SKIP,observation);
        }
        if(!f[2].matches("NEAR|FAR") || !f[3].matches("-(?:[1-9][0-9]?|100)"))throw new IOException();
        boolean autonomous=!far && f[4].startsWith("A_");
        String code=autonomous?f[4].substring(2):f[4];
        String elapsed="";
        if(autonomous && !f[5].equals("-"))elapsed=timing(f[5],code);
        else if(!(f[4].equals("UNVERIFIED")?f[5].matches("[01][A-F0-9]{6}"):f[5].equals("-")))throw new IOException();
        String detail;
        int outcome=ActionLog.SKIP;
        if(!autonomous)detail=reason(code,far)+(far?"":"，未执行解锁");
        else switch(code){
            case "LATE":detail="发送前复核超时，未执行解锁";break;
            case "RETURN":detail="靠近复核未通过，未执行解锁";break;
            case "DRIVE":detail="行驶保护生效，未执行解锁";break;
            case "ACK":outcome=ActionLog.UNKNOWN;detail="车辆已受理解锁，未确认门锁状态";break;
            case "DENIED":outcome=ActionLog.DENIED;detail="车辆拒绝解锁";break;
            case "UNKNOWN":outcome=ActionLog.UNKNOWN;detail="解锁回执不完整，请检查实车，不重发";break;
            case "ERROR":detail="板端检查中断，未执行解锁";break;
            case "CANCEL":detail="操作已切换，未执行解锁";break;
            default:detail=reason(code,false)+"，未执行解锁";
        }
        return ActionLog.observation(p,board,id,stamp,far?Micro.LOCK:Micro.UNLOCK,
                far?"C3 离线远离":autonomous?"C3 自主靠近":"C3 离线靠近",outcome,detail+" · "+f[3]+" dBm"+elapsed);
    }
    static final String OWNER="c3-approach-owner";
    private static volatile String disarming="";
    static boolean disable(android.content.Context context,String target){
        if(!target.matches("[A-F0-9]{8}"))return false;
        synchronized(BoardLink.Usb.LOCK){
            if(CarProbeService.pressPending())return false;
            UsbManager manager=context.getSystemService(UsbManager.class);
            try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                if(!target.equals(usb.sample().id))return false;
                CarSession before=CarSession.parse(usb.exchange("KCAR?",340));
                if(!before.solo)return false;
                String nonce=Proximity.nonce();
                String reply=usb.exchange("KREST "+target+" "+nonce+" 0 0 0 0",500);
                if(!reply.startsWith("KREST "+target+" "+nonce+" "))return false;
                CarSession after=CarSession.parse(usb.exchange("KCAR?",340));
                return after.solo && !after.autonomous;
            }catch(IOException|RuntimeException failed){return false;}
        }
    }
    static void beforeOff(MainActivity a,Runnable apply){
        String target=a.prefs.getString(OWNER,"");
        if(!disarming.isEmpty()){a.refresh();return;}
        if(target.isEmpty()){apply.run();return;}
        disarming=target;
        a.busy=true;
        a.refresh();
        new Thread(()->{
            boolean stopped=disable(a,target);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{
                try{
                    if(a.isDestroyed())return;
                    a.busy=false;
                    if(stopped && target.equals(a.bound())){
                        a.prefs.edit().remove(OWNER).apply();
                        apply.run();
                    }else{
                        a.refresh();
                        new KeyraDialog(a).setTitle("C3 自主解锁未确认关闭")
                            .setMessage("板子仍可能自动解锁。请接回已绑定的 C3，确认 USB 授权后再关闭。")
                            .setPositiveButton("知道了",null).show();
                    }
                }finally{disarming="";}
            });
        },"C3-stop").start();
    }
    void resetMode(){sent=-1;lastBoard="";next=0;}
    void poll(CarProbeService service,boolean stop){
        if(service.paused())return;
        long now=SystemClock.elapsedRealtime();
        String target=service.bound();
        if(!target.matches("[A-F0-9]{8}") || CarProbeService.pressPending())return;
        int gen=service.signalGeneration(), ticket=service.epoch(), seq=service.pressNumber();
        long freeze=service.freezeLeft(now);
        int selected=options(service.autoBits(),service.trendEnabled(),stop);
        int bits=freeze>0?0:selected;
        if(!stop && bits==sent && target.equals(lastBoard) && now<next)return;
        if(!stop && !service.matchesSignal(ticket,target,gen,seq))return;
        boolean standby=!stop && service.prepareEnabled();
        int motion=!stop && (standby || service.keepReview() || (selected&Micro.UNLOCK)!=0)?RootSensorBridge.motion():0;
        sent=bits; lastBoard=target; next=now+10000;
        try{
            synchronized(BoardLink.Usb.LOCK){
                if(service.paused() || CarProbeService.pressPending() || !target.equals(service.bound()) ||
                        (!stop && !service.matchesSignal(ticket,target,gen,seq)))return;
                UsbManager manager=service.getSystemService(UsbManager.class);
                try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                    CarSession session=CarSession.parse(usb.exchange("KCAR?",340));
                    if(!session.rest){next=now+60000;return;}
                    if(CarProbeService.pressPending())return;
                    SharedPreferences p=service.getSharedPreferences(CarProbeService.CONTROL,0);
                    String request=Proximity.nonce();
                    long wall=System.currentTimeMillis();
                    if(!stop && !service.matchesSignal(ticket,target,gen,seq))return;
                    if(target.equals(disarming))return;
                    if(session.solo)next=now+1000;
                    int flags=settings(session.solo?selected:bits,session,standby && service.prepareEnabled(),
                            p.getBoolean(Proximity.SOLO_TREND,false));
                    if((flags&32)!=0 && !target.equals(p.getString(OWNER,"")) && !p.edit().putString(OWNER,target).commit())return;
                    if(!stop && session.microScan>=3 && !target.equals(probed)){
                        probed=target;reviewBoard="";
                        try{
                            if(BoardLink.matchesDiagnostics(target,request,usb.exchange("KVER? "+request,360)))reviewBoard=target;
                        }catch(IOException ignored){probed="";}
                        if(!service.matchesSignal(ticket,target,gen,seq) || CarProbeService.pressPending())return;
                    }
                    if(!stop && capable(target)){
                        flags|=2048;
                        if(service.keepReview())flags|=1024;
                    }
                    String line="KREST "+target+" "+request+" "+flags+" "+wall/1000+" "+p.getLong(CURSOR,0);
                    if(session.solo)line+=" "+(((freeze+999)/1000)*10+motion);
                    String reply=usb.exchange(line,320);
                    boolean imported=accept(p,target,request,reply,wall);
                    if(imported)next=0;
                    if(session.solo){
                        String status="active="+session.autonomous+" hold="+session.driveHold
                                +" trend="+session.soloTrend+" n22="+session.notice+" m23="+session.microScan+" motion="+motion+" paused="+(freeze>0)+" cursor="+p.getLong(CURSOR,0);
                        if(!status.equals(observed)){observed=status;android.util.Log.i("KeyraNear",status);}
                    }
                    if(session.solo && (flags&32)==0 && !session.autonomous && target.equals(p.getString(OWNER,"")))
                        p.edit().remove(OWNER).apply();
                }
            }
        }catch(IOException|RuntimeException failure){
            // Reporting must never cancel a press, reset an action or cause it to be retried.
            next=now+2500;
        }
    }
}

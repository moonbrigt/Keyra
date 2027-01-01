package cn.keyra.community;

import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** USB session diagnostics only. Never persist or expose the board's raw reply. */
final class CarSession {
    enum Action { STATUS, CONNECT, DISCONNECT }
    interface Port { String exchange(String request)throws IOException; }
    final String state,phone,board;
    // Local receipt only; never inferred from a status poll or supplied by JSON.
    boolean startedScan;
    final boolean passive23,key,paired,monitor,stateOnly,unlockAny,trend,timing,sideAck,prep,lockLast,rest,farGuard,warm,farSettle,solo,autonomous,driveHold;
    final PhoneList phones;
    static final int MAX_FRAME=512;
    final int notice,microScan;
    // -1 = no independent sampling mode, 0 = off, 1 = confirmed by C3.
    final int soloTrend;
    final int guard;
    // -2 is an old board without inline diagnostics. -1 means its BLE
    // controller has not accepted the current advertisement yet.
    final int pairStatus;
    boolean advertisingRetry(){
        return pairStatus==-1 && "WAIT_PHONE".equals(phone) && paired && phones!=null &&
                phones.count>0 && phones.active==0 && !phones.busy() && !"UNCERTAIN".equals(phones.phase);
    }
    boolean directPair(){return (guard>=0 || pairStatus>=-1) && phones!=null;}
    private CarSession(String state,String phone,boolean key,boolean paired,String board,PhoneList phones,boolean monitor,boolean stateOnly,boolean unlockAny,boolean trend,boolean timing,boolean sideAck,boolean prep,boolean lockLast,boolean rest,boolean farGuard,boolean warm,boolean farSettle,boolean solo,boolean autonomous,boolean driveHold,int notice,int microScan,int guard,int pairStatus,boolean passive23,int soloTrend){
        this.passive23=passive23;
        this.pairStatus=pairStatus;
        this.guard=guard;
        this.microScan=solo && rest && prep && (microScan>=1 && microScan<=5)?microScan:0;
        this.notice=solo && rest && (notice==1 || notice==2)?notice:0;
        this.driveHold=solo && driveHold;
        this.solo=solo && rest;
        this.soloTrend=this.solo && monitor && stateOnly && unlockAny && this.notice>0 && guard==0
                && (soloTrend==0 || soloTrend==1 && autonomous)?soloTrend:-1;
        this.autonomous=autonomous;
        this.rest=rest;
        this.timing=timing;
        this.trend=monitor && stateOnly && unlockAny && trend;
        this.stateOnly=monitor && stateOnly;
        this.unlockAny=this.stateOnly && unlockAny;
        this.sideAck=this.unlockAny && sideAck;
        this.prep=this.sideAck && prep;
        this.lockLast=this.stateOnly && lockLast;
        this.farGuard=this.lockLast && farGuard;
        this.warm=this.prep && warm;
        this.farSettle=this.farGuard && farSettle;
        this.monitor=monitor;
        this.phones=phones;
        this.board=board;
        this.state=state;this.phone=phone;this.key=key;this.paired=paired;
    }
    static CarSession parse(String line)throws IOException{return parse(line,null);}
    static CarSession parse(String line,TailCheck requested)throws IOException{
        try{
            if(line==null || !line.startsWith("KCAR/1 ") || line.length()>MAX_FRAME)throw new JSONException("frame");
            JSONTokener json=new JSONTokener(line.substring(7));
            JSONObject data=(JSONObject)json.nextValue();
            if(data==null || json.nextClean()!=0 || !Integer.valueOf(1).equals(data.get("version"))
                    || !data.getString("board").matches("Keyra-C3-[0-9A-F]{6}")
                    || !(data.get("has_key") instanceof Boolean) || !(data.get("paired") instanceof Boolean)
                    || !(data.get("automatic") instanceof Boolean)
                    || (data.getBoolean("automatic") && !(Boolean.TRUE.equals(data.opt("solo")) && Boolean.TRUE.equals(data.opt("rest")))))throw new JSONException("version");
            String phase=data.getString("vehicle"),mobile=data.getString("phone");
            boolean key=data.getBoolean("has_key");
            boolean missing="NO_KEY".equals(phase) || "KEY_STORAGE_ERROR".equals(phase);
            if(!phase.matches("[A-Z_]{1,32}") || !mobile.matches("[A-Z_]{1,32}")
                    || !(key?"dk":"").equals(data.get("protocol"))
                    || key==missing)throw new JSONException("status");
            int guard=-1;
            if(data.has("g")){
                if(!(data.opt("g") instanceof Integer) || !Boolean.TRUE.equals(data.opt("rest"))
                        || !Boolean.TRUE.equals(data.opt("solo")))throw new JSONException("guard");
                guard=data.getInt("g");
                if(guard<0 || guard>1 || guard==1 && data.getBoolean("automatic"))throw new JSONException("guard");
            }
            int pairStatus=-2;
            if(data.has("p")){
                if(!(data.opt("p") instanceof Integer) || !data.has("phones"))throw new JSONException("pair");
                pairStatus=data.getInt("p");
                if(pairStatus< -1 || pairStatus>255)throw new JSONException("pair");
            }
            CarSession parsed=new CarSession(phase,mobile,key,data.getBoolean("paired"),data.getString("board"),
                    data.has("phones")?new PhoneList(data.getString("phones")):null,Boolean.TRUE.equals(data.opt("monitor")),
                    Boolean.TRUE.equals(data.opt("state_only")),Boolean.TRUE.equals(data.opt("unlock_any")),
                    Boolean.TRUE.equals(data.opt("trend")),Boolean.TRUE.equals(data.opt("timing")),
                    Boolean.TRUE.equals(data.opt("side_ack")),Boolean.TRUE.equals(data.opt("prep")),Boolean.TRUE.equals(data.opt("seq")),Boolean.TRUE.equals(data.opt("rest")),Boolean.TRUE.equals(data.opt("far2")),Boolean.TRUE.equals(data.opt("warm")),Boolean.TRUE.equals(data.opt("far3")),
                    Boolean.TRUE.equals(data.opt("solo")),data.getBoolean("automatic"),Boolean.TRUE.equals(data.opt("hold")),data.optInt("n22",0),data.optInt("m23",0),guard,pairStatus,Integer.valueOf(1).equals(data.opt("q")),
                    data.opt("t") instanceof Integer?data.getInt("t"):-1);
            if(requested!=null)requested.capture(key,data.opt("vin_tail"));
            return parsed;
        }catch(JSONException|ClassCastException e){
            throw new IOException("车辆状态无效，请核对 C3 固件后刷新");
        }
    }
    static CarSession request(Port port,String bound,Action action)throws IOException{
        if(bound==null || !bound.matches("[A-F0-9]{8}"))throw new IOException("请先绑定 C3");
        Profile current;
        try{current=Profile.parse(port.exchange("KGET?"));}
        catch(IllegalArgumentException e){throw new IOException("板号读取失败，请重新读取板上参数");}
        if(!bound.equals(current.id) || current.kind=='P')throw new IOException("板号不符或仍在维护，请重新读取板上参数");
        CarSession before=parse(port.exchange("KCAR?"));
        // Check the live session on this same USB handle. Never retry a lost action.
        if(action==Action.CONNECT && before.connectable())return startScan(port,before);
        if(action==Action.DISCONNECT && before.ready())return parse(port.exchange("KCAR DISCONNECT"));
        return before;
    }
    private static CarSession startScan(Port port,CarSession before)throws IOException{
        CarSession result=parse(port.exchange("KCAR CONNECT"));
        if(!before.board.equals(result.board))throw new IOException("C3 已变化，请重新读取");
        result.startedScan="SCANNING".equals(result.state);
        return result;
    }
    // Only a confirmed empty scan may start another search. No retry after a lost
    // reply, a connection attempt, an authentication failure or another operation.
    static CarSession followScan(Port port,String bound,String radio,java.util.function.BooleanSupplier live)throws IOException{
        CarSession current=request(port,bound,Action.STATUS);
        if(!current.board.equals(radio))throw new IOException("C3 已变化，请重新读取");
        if(current.key && "CAR_NOT_FOUND".equals(current.state) &&
                (current.phones==null || !current.phones.busy() && !"UNCERTAIN".equals(current.phones.phase)) &&
                live.getAsBoolean())return startScan(port,current);
        return current;
    }
    boolean ready(){return "READY".equals(state);}
    boolean pending(){
        switch(state){
            case "SCANNING":case "FOUND":case "CONNECTING":case "SERVICES":
            case "CHARACTERISTICS":case "DESCRIPTORS":case "NOTIFICATIONS":case "SUBSCRIBING":
            case "WAKING":case "RANDOM":case "AUTHENTICATING":return true;
            default:return false;
        }
    }
    boolean connectable(){
        if(!key)return false;
        switch(state){
            case "IDLE":case "DISCONNECTED":case "CAR_NOT_FOUND":case "TIMEOUT":
            case "SCAN_FAILED":case "CONNECT_FAILED":
            case "AUTH_REJECTED":case "SESSION_EXHAUSTED":case "SERVICE_MISSING":
            case "CHARACTERISTIC_MISSING":case "NOTIFICATION_MISSING":case "WRITE_FAILED":
            case "PROTOCOL_ERROR":case "OVERFLOW":case "ERROR":return true;
            default:return false;
        }
    }
    String description(){
        switch(state){
            case "PREPARING":return "微动正在预连接";
            case "PREPARED":return "微动已就绪，等待按压";
            case "IDLE":return "车辆未连接";
            case "DISCONNECTED":return "车辆连接已断开";
            case "SCAN_FAILED":return "C3 未能启动蓝牙扫描。请结束其他蓝牙操作后再试，未发起车辆认证。";
            case "CONNECT_FAILED":return "已收到车辆广播，但蓝牙连接未建立。请断开占用车辆钥匙的设备后再试。";
            case "NO_KEY":return "C3 未配置车辆钥匙";
            case "KEY_STORAGE_ERROR":return "C3 无法读取车辆钥匙";
            case "SCANNING":return "C3 正在搜索已授权车辆的钥匙广播…";
            case "FOUND":case "CONNECTING":return "已找到车辆，正在连接…";
            case "WAKING":return "正在唤醒车辆蓝牙…";
            case "RANDOM":case "AUTHENTICATING":return "正在验证车辆钥匙…";
            case "READY":return "车辆认证成功，请先断开再测微动";
            case "CAR_NOT_FOUND":return "C3 未收到目标车辆的钥匙广播。请靠近车辆，暂时断开其他手机的原车蓝牙钥匙，再点「连接车辆」。仍搜不到请核对授权车辆。";
            case "AUTH_REJECTED":return "车辆拒绝认证，请核对钥匙授权和目标车辆";
            case "CONTROL":return "车辆操作进行中，请稍后刷新";
            case "TIMEOUT":return "连接超时，请检查车辆状态后重试";
            case "SERVICES":return "正在查找车辆蓝牙服务…";
            case "CHARACTERISTICS":return "正在查找蓝牙收发通道…";
            case "DESCRIPTORS":case "NOTIFICATIONS":case "SUBSCRIBING":return "正在订阅车辆蓝牙通知…";
            case "SERVICE_MISSING":return "未找到车辆钥匙服务，请核对车型和 C3 固件";
            case "CHARACTERISTIC_MISSING":return "蓝牙收发通道不匹配，请核对 C3 固件";
            case "NOTIFICATION_MISSING":return "找不到蓝牙通知描述符，请核对 C3 固件是否为 0.6.2 或更新版本";
            case "WRITE_FAILED":return "车辆蓝牙写入失败，请检查连接后重试";
            case "PROTOCOL_ERROR":return "C3 蓝牙通信异常，请核对固件并刷新";
            case "OVERFLOW":return "C3 蓝牙消息过多，请稍后重连";
            case "SESSION_EXHAUSTED":return "本次连接已到上限，请重新连接";
            case "ERROR":return "C3 连接异常，请刷新状态后重试";
            default:return "状态未知，请检查 C3 固件";
        }
    }
    String microStatus(){
        if(!key)return "KEY_STORAGE_ERROR".equals(state)?"车辆钥匙读取失败":"未配置车辆钥匙";
        if(ready())return "请先断开手动车辆连接";
        if(phones!=null){
            if(phones.count==0)return "请先配对手机";
            if("NEW_LINK".equals(phone))return "手机已保存，等待安全回连";
            if("RECONNECT".equals(phone) || "ENCRYPTED".equals(phone))return "手机身份核验中";
            if(phones.active==0 || !"KNOWN_LINK".equals(phone))return "等待手机回连";
            return phones.count==1?"手机已连接":"手机 "+phones.active+" 已连接";
        }
        if(!paired)return "请先配对手机";
        return "KNOWN_LINK".equals(phone)?"手机已连接":"等待手机回连";
    }
    String details(){
        String mobile=!paired?"手机未配对":"KNOWN_LINK".equals(phone)?"原手机已回连":
                "NEW_LINK".equals(phone)?"手机配对已保存":"等待原手机回连";
        if(phones!=null && phones.count>0)mobile="已绑定 "+phones.count+" 部"+
                (phones.active>0 && "KNOWN_LINK".equals(phone)?"，手机 "+phones.active+" 已连接":"，等待安全回连");
        return (key?"已存车辆钥匙":"未读取到钥匙")+"  ·  "+mobile;
    }
}

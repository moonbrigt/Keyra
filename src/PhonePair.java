package cn.keyra.community;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Locale;

/** One user-initiated pairing window on a single USB-bound C3. No key material. */
final class PhonePair {
    enum Action { CHECK, OPEN, REMOVE, POLL, CONFIRM, CANCEL }
    static final long WINDOW_MS=110000;
    private final String id,sid;
    private String name,shown;
    private boolean started,accepted;
    private long deadline;
    private final PhoneList prior;
    final int remove;
    private int slot;
    private boolean applied;
    PhonePair(String board){this(board,null,0);}
    PhonePair(String board,PhoneList prior,int remove){
        this.prior=prior;this.remove=remove;
        id=board;
        sid=String.format(Locale.ROOT,"%012X",new SecureRandom().nextLong() & 0xffffffffffffL);
    }

    boolean managed(){return prior!=null;}
    String oldLabel(){return prior.pref(id,remove);}

    static final class Result {
        final CarSession status;
        final String phase,number;
        final long end;
        Result(CarSession status,String phase,String number,long end){
            this.status=status;this.phase=phase;this.number=number;this.end=end;
        }
        boolean waiting(){return end>0;}
        boolean compare(){return waiting() && "COMPARE".equals(phase) && number!=null;}
        boolean canStop(){return waiting() && !"WAIT".equals(phase) && !"SAVING".equals(phase);}
        boolean canManage(){
            return status.phones!=null && !waiting() && !status.phones.busy() &&
                    !"UNCERTAIN".equals(status.phones.phase) && available(status);
        }
        boolean canStart(){
            if(status.phones==null)return !status.paired && !waiting() && idle(phase) && available(status);
            return canManage() && status.phones.free!=0 && (idle(status.phone) || "WAIT_PHONE".equals(status.phone));
        }
        private boolean retrying(){
            return status.pairStatus==-1 && ("OPEN".equals(phase) || "WAIT_PHONE".equals(phase));
        }
        String phoneTitle(){
            if(retrying())return "C3 正在恢复蓝牙广播";
            if("PRESS".equals(phase) || "ARMED".equals(phase))return "请短按一下 C3 的 BOOT 键";
            if("REMOVED".equals(phase))return "已解除手机 "+status.phones.target+" 的绑定";
            if("ADDED".equals(phase))return "手机 "+status.phones.target+" 配对已保存";
            if("UNCERTAIN".equals(phase))return "保存结果待核实，请重启 C3 后刷新";
            if(status.phones!=null && !waiting() && status.phones.busy())return "其他配对操作进行中";
            if(status.phones!=null && "CANCEL".equals(phase))return "操作已取消";
            if(status.phones!=null && "EXPIRED".equals(phase))return "操作已超时";
            if(status.phones!=null && "STORAGE".equals(phase))return "未能保存手机，请核对现有绑定";
            if(status.phones!=null && "DROPPED".equals(phase))return "新手机已断开，未完成配对";
            if(status.phones!=null && "UNSUPPORTED".equals(phase))return "手机未提供数字核对，未完成配对";
            if(status.phones!=null && phase.matches("REJECTED|ERROR"))return "手机配对未通过，请核对两端的绑定记录";
            if(!waiting() && "NEW_LINK".equals(status.phone))return "配对已保存，等待安全回连";
            if(!waiting() && "RECONNECT".equals(status.phone))return "手机正在回连";
            if(!waiting() && "ENCRYPTED".equals(status.phone))return "手机已连接，身份尚未核实";
            if(status.phones!=null && !waiting() && status.phones.count>0)
                return status.phones.active==0?"已配对，等待手机回连":"手机 "+status.phones.active+
                    ("KNOWN_LINK".equals(status.phone)?" 已安全回连":" 已配对，请断开后回连");
            if(status.paired){
                switch(status.phone){
                    case "KNOWN_LINK":return "原手机已安全回连";
                    case "NEW_LINK":return "手机配对已保存";
                    case "ENCRYPTED":return "已配对，手机身份待确认";
                    case "RECONNECT":return "手机正在回连";
                    default:return "已配对，等待手机回连";
                }
            }
            if(!waiting() && !idle(phase))return "已有配对正在进行";
            switch(phase){
                case "OPEN":return "请在手机蓝牙中搜索";
                case "LINK":return "手机已连接，等待数字";
                case "COMPARE":return "核对两端的六位数字";
                case "WAIT":return "请在手机上确认配对";
                case "SAVING":return "正在保存配对";
                case "CANCEL":return "已取消配对";
                case "EXPIRED":return "配对已超时";
                case "DROPPED":return "手机连接已断开";
                case "STORAGE":return "C3 未能保存配对";
                case "UNSUPPORTED":return "手机未提供数字确认";
                case "REJECTED":return "手机配对未通过";
                case "ERROR":return "C3 配对异常";
                default:return "尚未配对手机";
            }
        }
        String hint(){
            PhoneList list=status.phones;
            if(retrying())return "C3 正在自动重试。若持续无信号，点下方「检查版本、配对与车辆尾号」，驻车后可重启原板。无需重新配对。";
            if("PRESS".equals(phase) || "ARMED".equals(phase))
                return "正在"+(list.has(list.target)?"解除":"添加")+"手机 "+list.target+"。按下后松开，勿长按或断电。";
            if(list!=null && !waiting()){
                if("UNCERTAIN".equals(list.phase))return "本次写入未确认，已暂停授权。请勿重复增删。";
                if(list.busy())return "请等待当前操作结束，再刷新。";
                if(!available(status))return "请先结束车辆连接或联动，再刷新状态。";
                if("NEW_LINK".equals(status.phone) || "ADDED".equals(phase) && !"KNOWN_LINK".equals(status.phone))
                    return status.pairStatus>=-1?"C3 保存后会断开一次以核验原手机。若没有自动回连，请在手机已配对列表点上方设备，无需重新添加。":
                            "请在手机蓝牙中断开后重新连接上方设备，等待安全回连。无需解除绑定。";
                if("ENCRYPTED".equals(status.phone))return "尚未验证已保存的手机，暂不用于感应。请在手机蓝牙中重新连接上方设备。";
                if("RECONNECT".equals(status.phone))return "请保持手机蓝牙开启，等身份核验完成后再测试感应。";
                if(list.phase.matches("REJECTED|DROPPED|UNSUPPORTED|ERROR") && list.active==0){
                    int flags=status.pairStatus;
                    String step=flags<=0?"":(flags&2)==0?"数字核对前已中断。":(flags&4)==0?"数字已生成，车机尚未确认。":"车机已确认，手机安全配对未完成。";
                    return step+"若提示 PIN 或密钥错误，请核对设备名。仅在确认旧配对已失效后，在手机端忽略该设备再配对。无需输入固定 PIN。";
                }
                if(list.free==0)return "已满 4 部。如需添加，请先解除一部。";
                if(!canStart())return "添加前请先在已连接的手机上断开蓝牙。无需解除绑定。";
                return status.directPair()?"点「配对手机」后用手机搜索上方设备名，无需按 BOOT。只在两端数字一致时确认。":
                        "此版添加手机需按 BOOT。更新 C3 至 0.6.36 后可直接配对。";
            }
            if(status.paired)return "当前固件只支持一部手机。请先更新 C3 固件，再管理其他手机。";
            if(!waiting() && !idle(phase))return "请等待原配对结束后刷新。";
            if(!waiting() && !available(status))return "请先结束车辆连接或联动，再刷新状态。";
            switch(phase){
                case "OPEN":return "在手机系统蓝牙的「配对新设备」中刷新，选择上方设备名。搜不到时先断开其他手机的蓝牙。";
                case "LINK":return "手机已连上 C3，等待安全配对。请保持手机蓝牙页面打开，核对两端的六位数字。";
                case "COMPARE":return "只在两端数字完全相同时确认。未看到或不一致请取消。";
                case "WAIT":return "车机已确认，等待手机和 C3 完成配对。";
                case "SAVING":return "请保持 USB 连接，等待读回结果。";
                default:return "点「添加手机」，再用手机系统蓝牙搜索这块 C3。";
            }
        }
    }
    private static boolean idle(String phase){
        switch(phase){
            case "IDLE":case "EXPIRED":case "DROPPED":case "CANCEL":case "STORAGE":
            case "UNSUPPORTED":case "REJECTED":case "ERROR":return true;
            default:return false;
        }
    }
    private static boolean available(CarSession v){
        return "NO_KEY".equals(v.state) || "KEY_STORAGE_ERROR".equals(v.state) || v.connectable();
    }
    private static final class Reply {
        final String phase,session;
        Reply(String line,String name)throws IOException{
            if(line==null || !line.matches("KC3/1 Keyra-C3-[0-9A-F]{6} [A-Z_]{2,20} (-|[0-9A-F]{12})"))
                throw new IOException("配对响应不完整，请检查合并固件");
            String[] bits=line.split(" ");
            if(!bits[1].equals(name))throw new IOException("蓝牙设备名已变化，请重新读取 C3");
            phase=bits[2];session=bits[3];
            if(!idle(phase) && !phase.matches("OPEN|LINK|COMPARE|WAIT|SAVING|PAIRED"))
                throw new IOException("未知配对状态，请检查合并固件");
        }
    }
    private Result finish(CarSession v,String phase){
        shown=null;started=false;return new Result(v,phase,null,0);
    }
    private String number(CarSession.Port port)throws IOException{
        String line=port.exchange("KC3 COMPARE "+sid);
        if(line==null || !line.matches("KC3/C "+sid+" [0-9]{6}"))
            throw new IOException("配对数字已失效，请刷新后重试");
        return line.substring(line.length()-6);
    }

    private CarSession managedReply(CarSession v)throws IOException{
        if(!name.equals(v.board) || v.phones==null || !sid.equals(v.phones.session) ||
                slot!=v.phones.target)throw PhoneList.invalid();
        return v;
    }
    private Result manage(CarSession.Port port,Action action,String displayed,long now,CarSession v)throws IOException{
        PhoneList list=v.phones;
        if(action==Action.CHECK)return finish(v,"UNCERTAIN".equals(list.phase)?"UNCERTAIN":v.phone);
        if(prior==null)throw PhoneList.invalid();
        if(action==Action.OPEN || action==Action.REMOVE){
            boolean deleting=action==Action.REMOVE;
            Result current=new Result(v,v.phone,null,0);
            if(started || !prior.version.equals(list.version) ||
                    !(deleting?current.canManage() && list.has(remove):current.canStart() && remove==0))
                throw PhoneList.invalid();
            slot=deleting?remove:list.free;
            boolean direct=!deleting && v.directPair();
            started=true;deadline=now+(direct?WINDOW_MS:30000);
            v=managedReply(CarSession.parse(port.exchange(prior.request(deleting?"REMOVE":direct?"PAIR":"ADD",id,slot,sid))));
            if(direct){
                if(!v.directPair() || !"PAIR".equals(v.phones.phase) || !v.phone.matches("OPEN|LINK|COMPARE"))
                    throw new IOException("配对窗口未确认，请刷新状态");
                applied=true;
            }
        }
        if(!started)throw PhoneList.invalid();
        managedReply(v);
        list=v.phones;
        if(!list.busy()){
            if("UNCERTAIN".equals(list.phase))return finish(v,list.phase);
            if(list.phase.matches("ADDED|REMOVED")){
                if(!applied || !prior.confirmed(list,slot,remove!=0) || v.paired!=(list.count>0))
                    throw PhoneList.invalid();
            }else if(!list.version.equals(prior.version) || !idle(list.phase))throw PhoneList.invalid();
            return finish(v,list.phase);
        }
        if(!list.version.equals(prior.version))throw PhoneList.invalid();
        if(action==Action.CANCEL || now>=deadline){
            if(accepted || "SAVING".equals(v.phone) || "WAIT".equals(v.phone))
                throw new IOException("确认已提交，请刷新核对结果");
            CarSession end=managedReply(CarSession.parse(port.exchange(prior.request("CANCEL",id,slot,sid))));
            if(!"CANCEL".equals(end.phones.phase) || !prior.version.equals(end.phones.version))throw PhoneList.invalid();
            return finish(end,now>=deadline?"EXPIRED":"CANCEL");
        }
        if("PRESS".equals(list.phase))return new Result(v,"PRESS",null,deadline);
        if("ARMED".equals(list.phase)){
            if(applied || action!=Action.POLL)throw PhoneList.invalid();
            applied=true;
            CarSession result=managedReply(CarSession.parse(port.exchange(prior.request("APPLY",id,slot,sid))));
            if(remove!=0){
                CarSession readback=managedReply(CarSession.request(port,id,CarSession.Action.STATUS));
                if(!prior.confirmed(result.phones,slot,true) || !prior.confirmed(readback.phones,slot,true)
                        || readback.paired!=(readback.phones.count>0))throw PhoneList.invalid();
                return finish(readback,"REMOVED");
            }
            if(!"PAIR".equals(result.phones.phase) || !result.phones.version.equals(prior.version))
                throw PhoneList.invalid();
            v=result;deadline=now+WINDOW_MS;
        }
        if(!applied || remove!=0 || v.paired)throw PhoneList.invalid();
        String phase=v.phone;
        if(action==Action.CONFIRM){
            if(accepted || !"COMPARE".equals(phase) || shown==null || !shown.equals(displayed)
                    || !shown.equals(number(port)))throw new IOException("配对数字已变化，未确认");
            accepted=true;shown=null;
            Reply reply=new Reply(port.exchange("KC3 YES "+sid),name);
            if(!sid.equals(reply.session) || !reply.phase.matches("WAIT|SAVING|PAIRED"))
                throw new IOException("确认结果未知，请刷新状态");
            phase="PAIRED".equals(reply.phase)?"SAVING":reply.phase;
        }
        if(!phase.matches("OPEN|LINK|COMPARE|WAIT|SAVING"))throw PhoneList.invalid();
        if("COMPARE".equals(phase)){
            String fresh=number(port);
            if(accepted || (shown!=null && !shown.equals(fresh)))throw new IOException("数字已变化，请取消并重试");
            shown=fresh;
        }else shown=null;
        return new Result(v,phase,shown,deadline);
    }

    // Called serially on MainActivity.io. Every action rechecks the board on the same USB handle.
    Result step(CarSession.Port port,Action action,String displayed,long now)throws IOException{
        CarSession v=CarSession.request(port,id,CarSession.Action.STATUS);
        if(name==null)name=v.board;
        if(!name.equals(v.board))throw new IOException("开发板已变化，请重新读取");
        if(v.phones!=null)return manage(port,action,displayed,now,v);
        if(prior!=null || action==Action.REMOVE)throw PhoneList.invalid();
        Reply reply=new Reply(port.exchange("KC3?"),name);
        if("PAIRED".equals(reply.phase) && !v.paired)
            v=CarSession.parse(port.exchange("KCAR?")); // NVS save completed between samples.
        if(!name.equals(v.board) || v.paired!="PAIRED".equals(reply.phase))
            throw new IOException("手机状态正在变化，请刷新核对");
        if(v.paired || action==Action.CHECK)return finish(v,reply.phase);
        if(action==Action.OPEN){
            if(started || !idle(reply.phase) || !available(v))return new Result(v,reply.phase,null,0);
            started=true;deadline=now+WINDOW_MS;
            reply=new Reply(port.exchange("KC3 OPEN "+sid),name);
        }
        if(!started || !sid.equals(reply.session))throw new IOException("配对已结束或会话已变化，请刷新状态");
        if(idle(reply.phase))return finish(v,reply.phase);
        boolean expired=now>=deadline;
        if(action==Action.CANCEL || expired){
            if(!accepted && !"SAVING".equals(reply.phase) && !"WAIT".equals(reply.phase)){
                Reply stop=new Reply(port.exchange("KC3 CANCEL "+sid),name);
                if(!sid.equals(stop.session) || !"CANCEL".equals(stop.phase))throw new IOException("取消未确认，请刷新状态");
                return finish(v,expired?"EXPIRED":"CANCEL");
            }
            throw new IOException("配对结果待确认，请刷新状态");
        }
        if(action==Action.CONFIRM){
            if(accepted || !"COMPARE".equals(reply.phase) || shown==null ||
                    !shown.equals(displayed) || !shown.equals(number(port)))
                throw new IOException("配对数字已变化，未确认，请重新配对");
            accepted=true;shown=null;
            reply=new Reply(port.exchange("KC3 YES "+sid),name);
            if(!sid.equals(reply.session) || !reply.phase.matches("WAIT|SAVING|PAIRED"))
                throw new IOException("确认结果未知，请刷新状态");
        }
        if("PAIRED".equals(reply.phase)){
            CarSession saved=CarSession.parse(port.exchange("KCAR?"));
            if(!saved.paired || !name.equals(saved.board))throw new IOException("未能核实保存结果，请刷新状态");
            return finish(saved,"PAIRED");
        }
        if("COMPARE".equals(reply.phase)){
            String fresh=number(port);
            if(accepted || (shown!=null && !shown.equals(fresh)))throw new IOException("数字已变化，请取消并重试");
            shown=fresh;
        }else shown=null;
        return new Result(v,reply.phase,shown,deadline);
    }
}

package cn.keyra.community;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** USB carries the press and a read-only snapshot. It never accepts a command from another app. */
final class HandleEvent {
    interface Port {
        String exchange(String line)throws IOException;
        String snapshot(String challenge);
        default VehicleState.Reading postOff(String id){return new VehicleState.Reading(snapshot(id));}
        default boolean stateOnly(){return false;}
        default boolean farGuard(){return false;}
        default boolean farSettle(){return false;}
        default boolean farDirect(){return false;}
        default boolean departureV2(){return false;}
        default String exitProof(){return "";}
        default String reviewLock(){return "";}
        default void doorInterrupted(String report){}
        default void conditionInterrupted(String report){}
        default boolean sideAck(){return false;}
        default boolean unlockAny(){return false;}
        boolean live();
        long now();
        void update(String status);
        void pause()throws InterruptedException;
    }
    static boolean validVin(String vin){
        return vin!=null && vin.matches("[A-HJ-NPR-Z0-9]{17}") && !vin.matches("(.)\\1{16}");
    }
    static String scope(String challenge,String vin){
        if(!validVin(vin))return "00000000000000000";
        try{
            byte[] hash=MessageDigest.getInstance("SHA-256").digest((challenge+vin).getBytes(StandardCharsets.US_ASCII));
            StringBuilder text=new StringBuilder("1");
            for(int i=0;i<8;i++)text.append(String.format(java.util.Locale.ROOT,"%02X",hash[i]&255));
            return text.toString();
        }catch(java.security.NoSuchAlgorithmException e){return "00000000000000000";}
    }
    static String checked(String id,String answer)throws IOException{
        String prefix="KHA "+id+" ";
        if(answer==null || !answer.startsWith(prefix) || !answer.substring(prefix.length()).matches("[A-Z_]{3,24}"))
            throw new IOException("本次微动回执不匹配，结果未知");
        return answer.substring(prefix.length());
    }
    static String result(String status,boolean committed,String first,int bits)throws IOException{
        if("LOCKED".equals(status) || "UNLOCKED".equals(status) || "SENT".equals(status)){
            if(!committed)throw new IOException("收到未提交的车辆回执");
            if("LOCKED".equals(status) && (!first.startsWith("U") || (bits&Micro.LOCK)==0))
                throw new IOException("车辆回执与原始锁态不符");
            if("UNLOCKED".equals(status) && (!first.startsWith("L") || (bits&Micro.UNLOCK)==0))
                throw new IOException("车辆回执与原始锁态不符");
        }
        return status;
    }
    static String send(Port port,String board,int bits,long stamp)throws IOException,InterruptedException{
        if(bits==0 || Micro.options(bits)!=bits || !port.live())throw new IOException("本次微动已取消");
        String id=Press.request(board,port.exchange("KHM?")).substring(4);
        long begin=port.now();
        String first=port.snapshot(id);
        if(!port.live() || port.now()-begin>550 || port.now()-stamp>1500 || port.now()<stamp)
            throw new IOException("按压或车况已过期，本次未发送");
        String status=checked(id,port.exchange("KHM "+id+" "+bits+" "+first));
        boolean committed=false;
        port.update(result(status,false,first,bits));
        while("CONNECTING".equals(status) || "PROXIMITY".equals(status) || "VERIFY".equals(status) || "SENT".equals(status)){
            committed|="SENT".equals(status);
            if(!port.live() || port.now()-begin>12500){
                if(!committed)port.exchange("KHX "+id);
                return committed?"UNCONFIRMED":"CANCELLED";
            }
            if("VERIFY".equals(status)){
                // Only a second, freshly sampled report may complete a pending press.
                long at=port.now();
                String latest=port.snapshot(id);
                if(committed || !port.live() || port.now()-at>500 || port.now()-begin>5000){
                    port.exchange("KHX "+id);
                    return committed?"UNCONFIRMED":"EXPIRED";
                }
                committed=true;
                status=checked(id,port.exchange("KHF "+id+" "+bits+" "+latest));
            }else{
                port.pause();
                status=checked(id,port.exchange("KHS "+id));
            }
            port.update(result(status,committed,first,bits));
        }
        return status;
    }
    static String describe(String code){
        switch(code){
            case "NO_KEY":return "C3 尚无可用车辆钥匙";
            case "STORAGE":return "C3 无法读取已保存的钥匙";
            case "NO_PHONE":return "等待已绑定手机安全回连";
            case "STANDBY":return "已识别手机和钥匙，按压时再验证车辆";
            case "NO_RANGE":return "按压后未收到当前手机的新信号";
            case "CONNECTING":return "C3 正在验证车辆";
            case "PROXIMITY":return "正在核实当前手机的新信号";
            case "VERIFY":return "正在复核本次车况";
            case "SENT":return "C3 已提交，等待车辆确认";
            case "LOCKED":return "车辆已回执锁车成功";
            case "UNLOCKED":return "车辆已回执解锁成功";
            case "REJECTED":return "车辆未接受本次请求";
            case "UNKNOWN":return "锁态或电源读数未确认，请查看实时车况";
            case "NO_SCOPE":return "车机未提供车辆标识，已跳过";
            case "MISMATCH":return "车机与钥匙对应的车辆不同";
            case "NOT_PARKED":return "未确认 P 挡、零速和全部车门关闭";
            case "POWERED":return "未确认下电，不执行解锁";
            case "OFF_UNSUPPORTED":return "钥匙不支持下电，本次未锁车";
            case "AUTH_FAILED":return "车辆未连接或认证未通过";
            case "CHANGED":return "车况、绑定或手机连接变化，已取消";
            case "EXPIRED":return "微动或车况已过期";
            case "CANCELLED":return "本次微动已取消";
            case "DISABLED":return "对应的微动选项未开启";
            case "BUSY":return "已有其他会话。若手动连过车，请回阈值调节刷新状态并断开车辆";
            case "PRESS_WAIT":return "上次微动刚完成，间隔 1 秒后才能反向操作";
            case "COOLDOWN":return "仍在 30 秒防重复期，本次未执行";
            default:return "执行结果未确认，请核对实车";
        }
    }
}

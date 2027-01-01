package cn.keyra.community;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Local diagnostics only; no saved event can be used as an action ticket. */
final class DepartureTiming {
    private final LongSupplier clock;
    private final long start;
    private long changed;
    private String stage="条件检查",end="",cause="";
    private final Map<String,Long> elapsed=new LinkedHashMap<>();
    private int raw,threshold,reused=-1,retries=-1;
    DepartureTiming(long at,LongSupplier clock){start=changed=at;this.clock=clock;}
    void trigger(String value){if(value!=null && value.matches("-[0-9]{1,3}")){int r=Integer.parseInt(value);if(r>=-127 && r<0)raw=r;}}
    static String group(String code){
        switch(code){
            case "DOOR_WAIT":return "等待关门及重新确认";
            case "DOOR_READY":return "条件检查";
            case "CONNECTING":return "连接认证";
            case "RETRY_WAIT":return "补试等待";
            case "RETRY_CHECK":return "补试前车况";
            case "VERIFY":case "BEFORE":case "OFF_ACK":case "OFF_SKIP":case "OFF_DENIED":case "OFF_UNKNOWN":
            case "WIN_ACK":case "WIN_DENIED":return "车况检查";
            case "POWERING":return "下电回执";
            case "WINDOWING":return "关窗回执";
            case "LOCKING":return "锁车回执";
            case "VERIFY_LOCK":return "锁态回读";
            default:return "";
        }
    }
    void sample(String code){
        if(!end.isEmpty())return;
        String next=group(code);
        long now=clock.getAsLong();
        if(next.equals(stage))return;
        elapsed.put(stage,elapsed.getOrDefault(stage,0L)+Math.max(0,now-changed));
        changed=now;
        if(next.isEmpty())end=code.matches("LOCKED|FINAL_LOCK|FINAL_OFF")?"流程完成":"停止位置："+stage;
        else stage=next;
    }
    String decode(String id,String answer)throws IOException{
        String prefix="KDT5 "+id+" ";
        if(answer==null || !answer.startsWith(prefix))throw new IOException("远离诊断回执不符");
        String[] f=answer.substring(prefix.length()).split(" ");
        if(f.length!=6 || !f[0].matches("[A-Z_]{3,28}") || !f[1].matches("[012]") || !f[2].matches("[01]")
                || !f[3].matches("-[0-9]{1,3}") || !f[4].matches("-[0-9]{1,3}")
                || !f[5].matches("NONE|TIMEOUT|CAR_NOT_FOUND|BUSY"))throw new IOException("远离诊断格式不符");
        int r=Integer.parseInt(f[3]),t=Integer.parseInt(f[4]);
        if(r< -127 || r>=0 || t< -127 || t>=0)throw new IOException("远离诊断信号无效");
        reused=Integer.parseInt(f[1]);retries=Integer.parseInt(f[2]);raw=r;threshold=t;
        cause=f[5].equals("TIMEOUT")?"连接超时":f[5].equals("CAR_NOT_FOUND")?"未发现车辆":f[5].equals("BUSY")?"连接占用":"";
        return "KHA2 "+id+" "+f[0];
    }
    String detail(){
        long now=clock.getAsLong();
        StringBuilder out=new StringBuilder("触发信号 ").append(raw==0?"未知":raw+" dBm")
                .append(" / 阈值 ").append(threshold==0?"未知":threshold+" dBm")
                .append("；连接：").append(reused<0?"未取得诊断":reused==1?"复用已认证连接":reused==2?"接续待命认证":"重新连接认证")
                .append("；补试 ").append(retries<0?"未知":retries+" 次");
        if(!cause.isEmpty())out.append("（").append(cause).append("）");
        for(Map.Entry<String,Long> item:elapsed.entrySet()){
            long value=item.getValue()+(end.isEmpty() && item.getKey().equals(stage)?Math.max(0,now-changed):0);
            out.append("；").append(item.getKey()).append(' ').append(value).append(" ms");
        }
        if(end.isEmpty() && !elapsed.containsKey(stage))out.append("；").append(stage).append(' ').append(Math.max(0,now-changed)).append(" ms");
        return out.append("；总计 ").append(Math.max(0,now-start)).append(" ms；")
                .append(end.isEmpty()?"当前步骤："+stage:end).toString();
    }
}

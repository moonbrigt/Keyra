package cn.keyra.community;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Local evidence for a single screen-off interval. No entry point into the key state machine. */
final class DarkTrace {
    static final long LIMIT=300000, START_LIMIT=10000, GAP=15000;
    static final int MAX_PRESSES=8;
    static java.io.File consent(java.io.File dir,long start){return new java.io.File(dir,"keyra-dark-"+start+".armed");}
    static final class Edge {
        private int last=HandleBaseline.UNKNOWN;
        // Only a verified low followed by a new high. A high at registration is not a press.
        void begin(int initial){last=initial==0?0:HandleBaseline.UNKNOWN;}
        boolean accept(int level){
            boolean pressed=last==0 && level==1;
            last=level==0 || level==1?level:HandleBaseline.UNKNOWN;
            return pressed;
        }
    }

    long start=-1,boot=-1,dark=-1,last=-1;
    boolean ready,baseline;
    String end="";
    final ArrayList<Long> times=new ArrayList<>(), offsets=new ArrayList<>();
    boolean active(){return start>=0 && end.isEmpty();}
    static String header(long start,long boot){return "D1 "+start+" "+boot+"\n";}
    static String row(long at,String kind,long time){
        return "T1 "+at+" "+kind+(kind.equals("PRESS")?" "+time:"")+"\n";
    }
    static DarkTrace read(String data,long now,int currentBoot){
        DarkTrace r=new DarkTrace();
        if(data.isEmpty())return r;
        try{
            // Ignore a partially appended last line. A truncated session never reports success.
            String[] lines=data.substring(0,data.lastIndexOf('\n')+1).split("\n");
            String[] h=lines[0].split(" ");
            if(h.length!=3 || !"D1".equals(h[0]))throw new IllegalArgumentException();
            r.start=r.last=Long.parseLong(h[1]); r.boot=Long.parseLong(h[2]);
            if(r.start<0 || r.boot<0)throw new IllegalArgumentException();
            for(int n=1;n<lines.length && r.active();n++){
                if(!lines[n].startsWith("T1 "))continue;
                String[] p=lines[n].split(" ");
                long at=Long.parseLong(p[1]);
                if(at<r.last || at-r.start>LIMIT || p.length!=("PRESS".equals(p[2])?4:3))
                    throw new IllegalArgumentException();
                switch(p[2]){
                    case "WAIT":
                        if(r.ready || at-r.start>START_LIMIT)throw new IllegalArgumentException();
                        r.ready=true;break;
                    case "DARK":
                        if(!r.ready || r.dark>=0)throw new IllegalArgumentException();
                        r.dark=at;break;
                    case "LOW":
                        if(r.dark<0)throw new IllegalArgumentException();
                        r.baseline=true;break;
                    case "PULSE":
                        if(!r.ready)throw new IllegalArgumentException();
                        break;
                    case "PRESS":
                        long wall=Long.parseLong(p[3]);
                        if(!r.baseline || wall<=0 || at-r.start>=LIMIT || r.times.size()>=MAX_PRESSES)
                            throw new IllegalArgumentException();
                        r.times.add(wall);r.offsets.add(at-r.dark);break;
                    case "WAKE":case "FULL":case "LIMIT":case "CANCEL":
                    case "PARK":case "FAIL":case "GAP":
                        if("WAKE".equals(p[2]) && r.dark<0 || "FULL".equals(p[2]) && r.times.size()!=MAX_PRESSES)
                            throw new IllegalArgumentException();
                        r.end=p[2];break;
                    default:throw new IllegalArgumentException();
                }
                r.last=at;
            }
            if(r.active() && (currentBoot!=r.boot || now<r.last || now-r.start>=LIMIT ||
                    now-r.last>(r.ready?GAP:START_LIMIT)))r.end="GAP";
        }catch(RuntimeException invalid){
            r=new DarkTrace();r.end="BAD";
        }
        return r;
    }
    String label(){
        if("BAD".equals(end))return "记录不完整，请重新测试。";
        if(start<0)return "默认关闭。仅记录下一次黑屏期间的主驾把手按压。";
        String status;
        switch(end){
            case "PARK":status="驻车或车门条件未通过，已停止";break;
            case "FAIL":status="未能完成监听，请检查 ROOT 和车身接口";break;
            case "GAP":status="监听中断，记录可能不完整";break;
            case "CANCEL":status="已取消";break;
            case "FULL":status="已记录 "+MAX_PRESSES+" 次，监听结束";break;
            case "WAKE":status="已亮屏，监听结束";break;
            case "LIMIT":status=dark<0?"5 分钟内未等到黑屏":"已到 5 分钟，监听结束";break;
            default:status=!ready?"正在核对驻车条件…":dark<0?"等待黑屏，请在黑屏后按把手":"正在监听黑屏按压";
        }
        if(dark>=0){
            status+="\n黑屏监听 "+duration(last-dark)+" 秒";
            if(!baseline)status+=" · 未确认把手已松开";
            else if(times.isEmpty())status+=active()?" · 等待按压":" · 未收到按压信号";
            else status+=" · 收到 "+times.size()+" 次按压";
        }
        if(!times.isEmpty()){
            SimpleDateFormat clock=new SimpleDateFormat("HH:mm:ss.SSS",Locale.ROOT);
            for(int i=0;i<times.size();i++)
                status+="\n"+clock.format(new Date(times.get(i)))+"  ·  黑屏后 "+duration(offsets.get(i))+" 秒";
        }
        return status;
    }
    private static String duration(long delta){
        return String.format(Locale.ROOT,"%d.%03d",delta/1000,delta%1000);
    }
}

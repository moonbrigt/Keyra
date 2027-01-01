package cn.keyra.community;

import java.io.IOException;
import java.util.Arrays;

/** One second per bucket. Never interpolate missing samples or persist a phone identifier. */
final class SignalHistory {
    static final int CAPACITY=600;
    static final SignalHistory live=new SignalHistory();
    static volatile boolean visible;
    private final long[] times=new long[CAPACITY];
    private final int[] values=new int[CAPACITY];
    // Successful actions have their own time axis. Never substitute an RSSI reading
    // for an action, or interpolate a signal across a vehicle session.
    private final long[] actions=new long[CAPACITY];
    private final int[] kinds=new int[CAPACITY];
    synchronized void confirmed(String state,long now){
        int kind=Press.unlocked(state)?Micro.UNLOCK:
                ("LOCKED".equals(state)||"LOCKED_OFF".equals(state)||"WINDOW_ACCEPTED".equals(state))?Micro.LOCK:0;
        if(kind==0 || now<0)return;
        long second=now/1000;
        int index=(int)(second%CAPACITY);
        if(actions[index]!=second)kinds[index]=0;
        kinds[index]|=kind;actions[index]=second;
    }
    synchronized void markers(long now,int[] out){
        for(int i=0;i<out.length;i++){
            long second=now/1000-out.length+1+i;
            int slot=(int)Math.max(0,second%CAPACITY);
            out[i]=second>=0 && actions[slot]==second?kinds[slot]:0;
        }
    }
    synchronized String recent(long now){
        long second=now/1000;
        for(int i=0;i<60 && second>=i;i++){
            int slot=(int)((second-i)%CAPACITY);
            if(actions[slot]!=second-i || kinds[slot]==0)continue;
            String what=kinds[slot]==Micro.LOCK?"锁车":kinds[slot]==Micro.UNLOCK?"解锁":"锁车和解锁";
            return (i==0?"刚刚":i+" 秒前")+"已确认"+what;
        }
        return "";
    }
    private String owner;
    private long last=-1,series;
    synchronized long series(){return series;}
    synchronized long sampledAt(){return last;}
    // Only the display path is filtered. Control always uses the original C3 frame.
    private int latest,raw,previous;
    private int median(int value){
        if(raw==0)return value;
        if(previous==0)return Math.round((raw+value)/2f);
        return Math.max(Math.min(previous,raw),Math.min(value,Math.max(previous,raw)));
    }
    synchronized void clear(){Arrays.fill(kinds,0);owner=null;clearSamples();}
    private void clearSamples(){series++;last=-1;latest=raw=previous=0;Arrays.fill(values,0);}
    synchronized void add(String link,long at,int rssi){
        if(link==null || "-".equals(link)){clearSamples();return;}
        if(!link.equals(owner)){if(owner!=null)clear();owner=link;}
        if(rssi>=0 || rssi< -100 || at<0){series++;latest=raw=previous=0;return;}
        if(last>=0 && at-last<100)return;
        int index=(int)((at/1000)%CAPACITY);
        if(last>=0 && at-last>1500){series++;previous=raw=0;}
        times[index]=at/1000;values[index]=latest=median(rssi);
        previous=raw;raw=rssi;last=at;
    }
    synchronized int current(long now){return last>=0 && now>=last && now-last<=1500?latest:0;}
    synchronized int raw(long now){return current(now)==0?0:raw;}
    synchronized void copy(long now,int[] out){
        for(int i=0;i<out.length;i++){
            long second=now/1000-out.length+1+i;
            int slot=(int)Math.max(0,second%CAPACITY);
            out[i]=second>=0 && times[slot]==second?values[slot]:0;
        }
    }
    static String[] parse(String board,String nonce,String reply)throws IOException{
        String[] f=reply.split(" ",-1);
        if(f.length!=9 || !"KOBS".equals(f[0]))throw new IOException("信号回执不完整");
        Proximity.parse(board,nonce,"KRNG "+String.join(" ",Arrays.copyOfRange(f,1,6)));
        boolean idle="-".equals(f[3]),empty="0".equals(f[5]);
        if(!(idle?"-".equals(f[6]):f[6].matches("[0-9A-F]{12}"))
                || !(empty?"-1".equals(f[7]):f[7].matches("[0-9]{1,4}") && Integer.parseInt(f[7])<=1500)
                || !f[8].matches("[01]") || ("1".equals(f[8]) && (empty || Integer.parseInt(f[7])>900 || "NEAR".equals(f[4]))))
            throw new IOException("信号回执无效");
        return f;
    }
    static String[] observe(BoardLink.Usb usb,String board,String client,String request)throws IOException{
        return observe(usb,board,client,request,false);
    }
    static String[] parseTrend(String board,String request,String line)throws IOException{
        // Never accept a standard response as evidence of enhanced-mode support.
        int cut=line==null?-1:line.lastIndexOf(' ');
        if(cut<6 || !line.startsWith("KTRD "))throw new IOException("增强信号回执不完整");
        String[] f=Arrays.copyOf(parse(board,request,"KOBS "+line.substring(5,cut)),10);
        f[9]=line.substring(cut+1);
        if(!("BASE".equals(f[9]) || ("BOOST".equals(f[9]) && "MID".equals(f[4]) && "0".equals(f[8]))
                || ("ASSIST".equals(f[9]) && "NEAR".equals(f[4]))))throw new IOException("增强信号状态不匹配");
        return f;
    }
    static String[] observe(BoardLink.Usb usb,String board,String client,String request,boolean trend)throws IOException{
        long start=android.os.SystemClock.elapsedRealtime();
        String reply=usb.exchange((trend?"KTRD? ":"KOBS? ")+board+" "+client+" "+request,320);
        String[] f=trend?parseTrend(board,request,reply):parse(board,request,reply);
        long at=start-Integer.parseInt(f[7]);
        live.add(f[6],at,Integer.parseInt(f[5]));
        return f;
    }
}

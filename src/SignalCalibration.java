package cn.keyra.community;

import java.util.Arrays;

/** One foreground minute, three stationary samples. Never writes a board or changes a switch. */
final class SignalCalibration {
    static final String[] SPOTS={"主驾门旁","希望解锁的位置","希望锁车的位置"};
    private final long start,series;
    private long last=-1;
    private final int[][] bins=new int[3][20];
    private final int[] counts=new int[3],median=new int[3];
    private final long[] first={-1,-1,-1},end={-1,-1,-1};
    int near,far;
    String failure="";
    SignalCalibration(long start,long series){this.start=start;this.series=series;}
    boolean ready(){return far!=0 && failure.isEmpty();}
    boolean done(){return ready() || !failure.isEmpty();}
    void sample(long now,long epoch,long at,int raw){
        if(done())return;
        if(epoch!=series || now<start || raw>=0 || raw< -100 || at>now || now-at>1500){
            failure="信号中断或手机变化，请重新标定。";return;
        }
        long elapsed=at-start;
        if(elapsed>=0 && elapsed<60000 && elapsed%20000>=10000 && at-last>=450){
            int i=(int)(elapsed/20000);
            if(counts[i]<bins[i].length){
                bins[i][counts[i]++]=-raw;
                if(first[i]<0)first[i]=at;
                end[i]=last=at;
            }
        }
        if(now-start>=60000)finish();
    }
    private void finish(){
        for(int i=0;i<3;i++){
            int n=counts[i];
            if(n<5 || end[i]-first[i]<4000){failure=SPOTS[i]+"有效读数不足，请重测。";return;}
            int[] values=bins[i];
            Arrays.sort(values,0,n);
            if(values[3*n/4]-values[n/4]>6){
                failure=SPOTS[i]+"信号波动过大，请保持手机位置不变再测。";return;
            }
            median[i]=values[n/2];
        }
        int n=median[1],f=median[2];
        if(median[0]>n || !Profile.valid(n,f) || f>97){
            failure="三个位置难以区分或信号接近下限。请调整 C3 位置或标定距离后重测。";return;
        }
        near=n;far=f;
    }
    String label(long now){
        if(!failure.isEmpty())return failure;
        if(ready())return "门旁 −"+median[0]+" dBm · 建议解锁 −"+near+" / 锁车 −"+far+" dBm";
        int sec=(int)Math.min(59,Math.max(0,now-start)/1000);
        int i=sec/20;
        return "第 "+(i+1)+" / 3 步 · "+SPOTS[i]+"\n"+(sec%20<10?"移动到位":"请站定 · 已采集 "+counts[i]+" 次")+" · 余 "+(10-sec%10)+" 秒";
    }
}

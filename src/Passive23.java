package cn.keyra.community;

import android.content.SharedPreferences;
import android.os.SystemClock;
import java.util.concurrent.*;
import org.json.*;

/** Private, bounded telemetry. A stalled writer only loses diagnostic samples. */
final class Passive23 {
    static final String FILE="passive23-lab",KEY="snapshot";
    private final CarProbeService service;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(32),r->new Thread(r,"Keyra-passive23"),new ThreadPoolExecutor.DiscardPolicy());
    private int generation=-1;
    private PassiveTrace trace;
    private long saved=-1,published=-1;
    private volatile String latest;
    Passive23(CarProbeService service){this.service=service;}
    void close(){worker.shutdownNow();}
    private static String acc(){
        try{
            String value=VehicleRead.property("sys.acc_status");
            if("OFF".equals(value) || "ON".equals(value))return value;
        }catch(ReflectiveOperationException|RuntimeException|LinkageError ignored){}
        return "?";
    }
    static JSONObject read(String data){
        try{if(data!=null && data.length()<32768)return new JSONObject(data);}catch(JSONException ignored){}
        return new JSONObject();
    }
    static JSONObject view(MainActivity a){
        CarProbeService s=CarProbeService.current();
        String value=s==null?null:s.comparison.latest;
        JSONObject data=read(value==null?a.getSharedPreferences(FILE,0).getString(KEY,null):value);
        return data.optInt("generation",-1)==a.prefs.getInt(CarProbeService.GENERATION,0)?data:new JSONObject();
    }
    void reference(int gen,long at){enqueue(gen,at,0,null,null);}
    void report(int gen,long start,long end,String phase,String raw){enqueue(gen,start,end,phase,raw);}
    private void enqueue(int gen,long start,long end,String phase,String raw){
        try{worker.execute(()->{
            try{
                if(CarProbeService.current()!=service || gen!=service.generation())return;
                PassiveTrace.Sample sample=phase==null?null:new PassiveTrace.Sample(phase,raw,start,end);
                SharedPreferences store=service.getSharedPreferences(FILE,0);
                if(trace==null || generation!=gen){
                    JSONObject old=read(store.getString(KEY,null));
                    trace=new PassiveTrace(gen,old.optLong("run",0)+1,old);
                    generation=gen;saved=-1;
                }
                long now=SystemClock.elapsedRealtime(),wall=System.currentTimeMillis();
                String power=acc();
                boolean changed=true;
                if(sample==null)trace.usb(start,wall-(now-start),now-start<=3500?power:"?");
                else changed=trace.sample(sample,wall-(now-sample.at),power);
                if(CarProbeService.current()!=service || gen!=service.generation())return;
                if(changed || published<0 || now-published>=1500){
                    String data=trace.snapshot(wall,power).toString();
                    latest=data;published=now;
                    if(sample==null || saved<0 || now-saved>=30000 || trace.important ||
                            (changed && now-saved>=5000)){
                        store.edit().putString(KEY,data).apply();saved=now;
                    }
                }
            }catch(Exception|LinkageError ignored){/* Never retry, transmit, wake, or affect the main listener. */}
        });}catch(RuntimeException ignored){}
    }
}

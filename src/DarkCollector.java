package cn.keyra.community;

import android.content.Context;
import android.hardware.bydauto.BYDAutoEventValue;
import android.hardware.bydauto.bodywork.AbsBYDAutoBodyworkListener;
import android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.io.File;

/** A single explicit, bounded observation. Stdout is an app-owned evidence file, never a key input. */
public final class DarkCollector extends AbsBYDAutoBodyworkListener {
    private final DarkTrace.Edge edge=new DarkTrace.Edge();
    private final long start;
    private Context context;
    private PowerManager power;
    private BYDAutoBodyworkDevice body;
    private File consent;
    private Handler main;
    private long nextCheck,lastPulse;
    private boolean registered,watching,low,done;
    private int presses;

    private DarkCollector(long start){this.start=start;}
    private static long now(){return SystemClock.elapsedRealtime();}
    private void emit(long at,String kind,long wall){
        System.out.print(DarkTrace.row(at,kind,wall));
        System.out.flush();
    }
    private synchronized void end(String why){
        if(done)return;
        done=true;
        // The app owns the cancellation timestamp. Revocation stops this reader without a second row.
        if(!"CANCEL".equals(why))emit(Math.min(now(),start+DarkTrace.LIMIT),why,0);
        if(main!=null)main.post(()->{
            try{if(registered)body.unregisterListener(this);}catch(Throwable ignored){}
            System.exit(0);
        });
    }
    private boolean valid(long at){
        if(done)return false;
        if(at<start || at-start>=DarkTrace.LIMIT-500){end("LIMIT");return false;}
        if(!consent.isFile()){end("CANCEL");return false;}
        if(lastPulse>0 && at-lastPulse>DarkTrace.GAP){end("GAP");return false;}
        if(watching && power.isInteractive()){end("WAKE");return false;}
        return true;
    }
    private void open()throws Exception{
        Looper.prepareMainLooper();
        main=new Handler(Looper.getMainLooper());
        context=RootCollector.systemContext();
        String dir=context.getPackageManager().getApplicationInfo("cn.keyra.community",0).dataDir;
        consent=DarkTrace.consent(new File(dir,"no_backup"),start);
        power=(PowerManager)context.getSystemService(Context.POWER_SERVICE);
        if(!valid(now()))return;
        if(!VehicleRead.maintenance(context)){end("PARK");return;}
        body=BYDAutoBodyworkDevice.getInstance(context);
        lastPulse=now();
        if(body==null || power==null || lastPulse-start>DarkTrace.START_LIMIT){end("FAIL");return;}
        emit(lastPulse,"WAIT",0);
        poll();
    }
    private synchronized void poll(){
        try{
            long at=now();
            if(!valid(at))return;
            if(!watching && !power.isInteractive()){
                // A door may have opened as the driver got out. Start only once shut and parked.
                if(!VehicleRead.maintenance(context)){end("PARK");return;}
                BYDAutoBodyworkDevice.class.getMethod("registerListener",AbsBYDAutoBodyworkListener.class)
                        .invoke(body,this);
                registered=true;
                int initial=HandleBaseline.fromBody(body);
                if(!valid(now()))return;
                if(power.isInteractive()){end("GAP");return;}
                watching=true;
                edge.begin(initial);
                emit(now(),"DARK",0);
                if(initial==0){low=true;emit(now(),"LOW",0);}
            }
            if(at>=nextCheck){
                boolean parked=watching?VehicleRead.maintenance(context):"P".equals(VehicleRead.motion(context));
                if(!parked){
                    end("PARK");return;
                }
                nextCheck=at+2000;
            }
            if(!valid(now()))return;
            if(at-lastPulse>=5000){lastPulse=now();emit(lastPulse,"PULSE",0);}
            main.postDelayed(this::poll,400);
        }catch(Throwable failure){end("FAIL");}
    }
    @Override public synchronized void onDataEventChanged(int id,BYDAutoEventValue value){
        if(done || !watching || id!=HandleBaseline.FEATURE)return;
        try{
            long at=now(),wall=System.currentTimeMillis();
            if(!valid(at))return;
            int level=value==null?HandleBaseline.UNKNOWN:value.intValue;
            if(!low && level==0){low=true;emit(at,"LOW",0);}
            if(!edge.accept(level))return;
            if(!VehicleRead.maintenance(context)){end("PARK");return;}
            if(!valid(now()))return;
            emit(at,"PRESS",wall);
            if(++presses>=DarkTrace.MAX_PRESSES)end("FULL");
        }catch(Throwable failure){end("FAIL");}
    }
    public static void main(String[] args){
        if(android.os.Process.myUid()!=0 || args.length!=1 || !args[0].matches("[0-9]{1,15}")){
            System.exit(2);return;
        }
        final long start=Long.parseLong(args[0]);
        if(now()<start || now()-start>DarkTrace.START_LIMIT){System.exit(2);return;}
        Thread deadline=new Thread(()->{
            for(;;){
                long remaining=start+DarkTrace.LIMIT-now();
                if(remaining<=0){android.os.Process.killProcess(android.os.Process.myPid());return;}
                SystemClock.sleep(Math.min(250,remaining));
            }
        },"keyra-dark-limit");
        deadline.setDaemon(true);deadline.start();
        DarkCollector collector=new DarkCollector(start);
        try{collector.open();Looper.loop();}
        catch(Throwable failure){collector.end("FAIL");}
        System.exit(1);
    }
}

package cn.keyra.community;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** App owns the single local record and the revocable, never auto-renewed observation. */
final class DarkWatch {
    static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final AtomicInteger revision=new AtomicInteger();
    private static final String LOG="keyra-dark-v1.log";
    private static int boot(Context c){
        return Settings.Global.getInt(c.getContentResolver(),Settings.Global.BOOT_COUNT,-1);
    }
    private static void write(File file,String value,boolean append)throws IOException{
        try(FileOutputStream out=new FileOutputStream(file,append)){
            out.write(value.getBytes(StandardCharsets.US_ASCII));
        }
    }
    static DarkTrace load(Context c){
        try{
            File dir=c.getNoBackupFilesDir();
            File log=new File(dir,LOG);
            if(!log.exists())return new DarkTrace();
            long size=log.length();
            if(size<=0 || size>8192)throw new IOException();
            byte[] data=new byte[(int)size];
            try(DataInputStream input=new DataInputStream(new FileInputStream(log))){input.readFully(data);}
            DarkTrace record=DarkTrace.read(new String(data,StandardCharsets.US_ASCII),SystemClock.elapsedRealtime(),boot(c));
            if(record.start>=0){
                File marker=DarkTrace.consent(dir,record.start);
                if(record.active() && !marker.isFile())record.end="CANCEL";
                // The activity may have been stopped at screen-off. Retire the spent file on return.
                if(!record.active() && marker.isFile())marker.delete();
            }
            return record;
        }catch(IOException|RuntimeException e){
            DarkTrace bad=new DarkTrace();bad.end="BAD";return bad;
        }
    }
    static int version(){return revision.get();}
    static void cancel(Context context){
        revision.incrementAndGet();
        Context app=context.getApplicationContext();
        IO.execute(()->{
            DarkTrace r=load(app);
            if(r.start<0)return;
            File dir=app.getNoBackupFilesDir();
            File marker=DarkTrace.consent(dir,r.start);
            if(!r.active() || !marker.delete())return;
            try{
                write(new File(dir,LOG),DarkTrace.row(Math.min(r.start+DarkTrace.LIMIT,SystemClock.elapsedRealtime()),"CANCEL",0),true);
            }catch(IOException ignored){} // A missing marker is itself sufficient to end observation.
        });
    }

    static String start(Context c,String board,int expected,long requested){
        if(expected!=version() || !allowed(c,board))return "条件已变化，请核对原板和监听状态。";
        if(!RootSensorBridge.parkedForTest(c))return "请确认 P 挡、零速和五门关闭后重试。";
        if(!allowed(c,board) || expected!=version())return "已取消本次监听。";
        int boot=boot(c);
        if(boot<0)return "无法确认本次开机，未启动监听。";
        DarkTrace previous=load(c);
        if(previous.active())return "";
        if(previous.start==requested)return "请稍后重试。";
        long checked=SystemClock.elapsedRealtime();
        long start=requested;
        if(checked<requested || checked-requested>3000)return "驻车核对超时，请重试。";
        File dir=c.getNoBackupFilesDir(),log=new File(dir,LOG);
        File marker=DarkTrace.consent(dir,start);
        try{
            if(previous.start>=0 && previous.start!=start){
                File old=DarkTrace.consent(dir,previous.start);
                if(!old.delete() && old.exists())throw new IOException();
            }
            if(!marker.createNewFile())throw new IOException();
            // Replace the inode. A late write from the prior process cannot enter the new session.
            File tmp=new File(dir,LOG+".new");
            write(tmp,DarkTrace.header(start,boot),false);
            if(!tmp.renameTo(log))throw new IOException();
            if(expected!=version() || !allowed(c,board)){marker.delete();return "本次监听已取消。";}
            String path=c.getApplicationInfo().sourceDir;
            Process job=new ProcessBuilder("su","-c","CLASSPATH='"+path.replace("'","'\\''")
                    +"' exec app_process /system/bin cn.keyra.community.DarkCollector "+start)
                    .redirectInput(new File("/dev/null")).redirectError(new File("/dev/null"))
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start();
            Thread wait=new Thread(()->{
                try{
                    if(!job.waitFor(DarkTrace.LIMIT+1000,TimeUnit.MILLISECONDS))job.destroy();
                }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                IO.execute(()->finish(c,start,marker,log));
            },"keyra-dark-result");
            wait.setDaemon(true);wait.start();
            return "";
        }catch(IOException|RuntimeException failure){
            finish(c,start,marker,log);
            marker.delete();
            return "监听未启动，请检查 ROOT 和本机存储。";
        }
    }
    private static void finish(Context c,long start,File marker,File log){
        DarkTrace result=load(c);
        if(result.start!=start)return;
        if(result.active())try{
            write(log,DarkTrace.row(Math.min(start+DarkTrace.LIMIT,SystemClock.elapsedRealtime()),
                    result.ready?"GAP":"FAIL",0),true);
        }catch(IOException ignored){}
        marker.delete();
    }
    private static boolean allowed(Context c,String board){
        android.content.SharedPreferences prefs=c.getSharedPreferences(CarProbeService.CONTROL,0);
        return !board.isEmpty() && board.equals(prefs.getString(CarProbeService.BOARD,""))
                && !prefs.getBoolean(CarProbeService.MANUAL_STOP,false) && AccessMode.ready(c)
                && !BoardUpdate.installing && !CarProbeService.pressPending();
    }
}

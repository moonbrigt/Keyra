package cn.keyra.community;

import android.content.SharedPreferences;
import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** One worker per enabled foreground listener, independent of press, maintenance and USB queues. */
final class MediaKeeper implements Runnable,AutoCloseable {
    static final String PREF="micro-media-acc-v1";
    interface Client extends AutoCloseable {
        boolean ping() throws IOException,InterruptedException;
        void close();
    }
    interface Factory { Client open() throws IOException; }
    private final Factory factory;
    private final Thread worker=new Thread(this,"media-acc");
    private volatile boolean stopped;
    private volatile String state="正在等待 ROOT 监听就绪";
    private volatile long confirmed=-1;
    private volatile boolean released;
    String releaseStatus(){
        return worker.isAlive()?"正在释放 Keyra 的 ACC 锁…":
                released?"多媒体保活已关闭 · 已释放 Keyra 的 ACC 锁":"多媒体保活已关闭 · ACC 锁释放未确认";
    }

    MediaKeeper(Factory factory){this.factory=factory;}
    static boolean wanted(SharedPreferences p){
        return p.getBoolean(PREF,false) && p.getBoolean(AccessMode.KEY,false)
                && !p.getBoolean(CarProbeService.MANUAL_STOP,false)
                && !p.getString(CarProbeService.BOARD,"").isEmpty();
    }
    void start(){worker.start();}
    @Override public void close(){
        stopped=true;
        worker.interrupt();
    }
    String status(long now){
        long at=confirmed;
        if(stopped)return "已停止";
        if(at<0)return state;
        return now>=at && now-at<10000?"已持有 ACC 锁":"保活回执超时";
    }
    void session(Client client)throws IOException,InterruptedException {
        try(Client owner=client){
            while(!stopped){
                if(!owner.ping()){
                    state="未取得 ACC 锁，请检查车型支持和 ROOT 权限";
                    return;
                }
                confirmed=SystemClock.elapsedRealtime();
                Thread.sleep(4000);
            }
        }finally{confirmed=-1;released=client instanceof Pipe && ((Pipe)client).released;}
    }
    @Override public void run(){
        while(!stopped){
            try{
                if(RootSensorBridge.ready()){
                    state="正在申请 ACC 锁";
                    session(factory.open());
                    return;
                }
                Thread.sleep(1500);
            }catch(InterruptedException done){return;}
            catch(IOException | RuntimeException failure){
                state="保活连接中断，等待重试";
                try{Thread.sleep(15000);}catch(InterruptedException done){return;}
            }
        }
    }

    static final class Pipe implements Client {
        private final java.lang.Process process;
        private final OutputStream input;
        private final InputStream output;
        private boolean released;
        Pipe(String apk)throws IOException{
            String path="'"+apk.replace("'","'\\''")+"'";
            process=new ProcessBuilder("su","-c","CLASSPATH="+path+
                    " exec app_process /system/bin cn.keyra.community.MediaOwner")
                    .redirectErrorStream(true).start();
            input=process.getOutputStream();output=process.getInputStream();
        }
        @Override public boolean ping()throws IOException,InterruptedException{
            input.write('P');input.flush();
            StringBuilder line=new StringBuilder();
            long deadline=SystemClock.elapsedRealtime()+8000;
            while(SystemClock.elapsedRealtime()<deadline){
                if(output.available()==0){
                    if(!process.isAlive())throw new EOFException();
                    Thread.sleep(80);continue;
                }
                int ch=output.read();
                if(ch<0)throw new EOFException();
                if(ch=='\n'){
                    if("MEDIA_HELD".contentEquals(line))return true;
                    if("MEDIA_FAILED".contentEquals(line))return false;
                    line.setLength(0);
                }else if(ch!='\r' && line.length()<64)line.append((char)ch);
            }
            throw new IOException("ACC reply timeout");
        }
        @Override public void close(){
            boolean interrupted=Thread.interrupted();
            try{input.write('X');input.flush();}catch(IOException ignored){}
            try{input.close();}catch(IOException ignored){}
            try{
                if(!process.waitFor(2500,TimeUnit.MILLISECONDS))process.destroy();
                else if(process.exitValue()==0){
                    BufferedReader lines=new BufferedReader(new InputStreamReader(output,StandardCharsets.US_ASCII));
                    for(String line;(line=lines.readLine())!=null;)if("MEDIA_OFF".equals(line))released=true;
                }
            }catch(IOException ignored){}
            catch(InterruptedException stop){process.destroy();interrupted=true;}
            try{output.close();}catch(IOException ignored){}
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
}

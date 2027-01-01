package cn.keyra.community;

import android.os.Looper;
import android.os.SystemClock;
import java.io.InputStream;

/** The foreground listener alone renews this lease. EOF or a stale pipe drops the Binder owner. */
public final class MediaOwner {
    static final long STALE_MS=20000;
    private static volatile long last;
    private MediaOwner(){}
    static boolean expired(long now,long beat){return now<beat || now-beat>=STALE_MS;}

    public static void main(String[] args){
        if(args.length!=0 || android.os.Process.myUid()!=0){System.exit(2);return;}
        last=SystemClock.elapsedRealtime();
        Thread guard=new Thread(()->{
            while(!expired(SystemClock.elapsedRealtime(),last))SystemClock.sleep(1000);
            // Binder death is also the fallback if the parent dies with a blocked pipe.
            System.exit(3);
        },"media-lease-limit");
        guard.setDaemon(true);guard.start();
        int result=1;
        try{
            Looper.prepareMainLooper();
            InputStream pipe=System.in;
            if(pipe.read()=='P'){
                try(AccLease lock=AccLease.create(RootCollector.systemContext())){
                    lock.start();
                    do{
                        last=SystemClock.elapsedRealtime();
                        if(!lock.held())throw new IllegalStateException();
                        System.out.println("MEDIA_HELD");
                        System.out.flush();
                    }while(!System.out.checkError() && pipe.read()=='P');
                }
                System.out.println("MEDIA_OFF");
                result=0;
            }
        }catch(Exception | LinkageError failure){
            System.out.println("MEDIA_FAILED");
        }
        System.exit(result);
    }
}

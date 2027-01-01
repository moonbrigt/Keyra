package cn.keyra.community.usb;

import android.content.Context;
import android.content.pm.PackageManager;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** Local facade over the retained USB power implementation; no remote endpoint. */
public final class UsbParking {
    private static long last=-1;
    private static boolean checking;
    static synchronized boolean reserve(Context app,long now){
        if(!Parking.requestedOn(app) || checking || (last>=0 && now-last<30000))return false;
        last=now;checking=true;return true;
    }
    static synchronized void release(){checking=false;}

    /** One extra check on service start or a granted attachment, independent of the OS job queue. */
    public static void recheck(Context context){
        Context app=context.getApplicationContext();
        if(!reserve(app,android.os.SystemClock.elapsedRealtime()))return;
        new Thread(()->{
            try{Parking.checkEnabled(app);}
            finally{release();}
        },"usb-parking-check").start();
    }
    public static boolean managed(Context context){return Parking.managed(context);}
    public static String run(Context context,String action){return Parking.run(context,Parking.Action.valueOf(action)).name();}
    public static boolean hasBodyPermission(Context context){
        return context.checkSelfPermission("android.permission.BYDAUTO_BODYWORK_COMMON")==PackageManager.PERMISSION_GRANTED;
    }
    public interface Progress { void show(String stage); }
    public static String authorize(Context context,Socket socket,Progress progress){
        String stage="CONNECT";
        try{
            socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),5555),2500);
            stage="IDENTITY";progress.show(stage);
            AdbIdentity identity=new AdbIdentity();
            stage="HANDSHAKE";progress.show(stage);
            try(AdbConnection adb=new AdbConnection(socket,identity,true,()->progress.show("WAIT"))){
                stage="SHELL";progress.show(stage);
                String uid=command(adb,"id -u");
                if(!"2000".equals(uid))return uid.matches("[0-9]+")?"WRONG_UID":"SHELL";
                // The ADB power switch only depends on a verified shell. Check body permission separately.
                if(hasBodyPermission(context))return "GRANTED";
                stage="GRANT";progress.show(stage);
                command(adb,"pm grant cn.keyra.community android.permission.BYDAUTO_BODYWORK_COMMON");
                return hasBodyPermission(context)?"GRANTED":"DENIED";
            }
        }catch(AdbConnection.AuthorizationPendingException error){return "NEED_AUTH";}
         catch(java.security.GeneralSecurityException error){return "IDENTITY";}
         catch(Exception error){return stage;}
    }
    private static String command(AdbConnection adb,String command)throws IOException{
        try(AdbConnection.Stream stream=adb.open("shell:"+command,5000)){
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] part=new byte[256];int n;
            while((n=stream.read(part))!=-1){if(out.size()+n>2048)throw new IOException();out.write(part,0,n);}
            return new String(out.toByteArray(),StandardCharsets.UTF_8).trim();
        }
    }
}

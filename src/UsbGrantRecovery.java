package cn.keyra.community;

import android.content.*;
import android.hardware.usb.*;
import java.io.*;
import java.util.concurrent.TimeUnit;
import java.net.*;
import java.util.Timer;
import java.util.TimerTask;
import cn.keyra.community.usb.AdbConnection;
import cn.keyra.community.usb.AdbIdentity;

/** No boot-time permission requests. Persist only a user-authorised, verified original board. */
final class UsbGrantRecovery {
    static volatile String status="";
    static boolean enabled(Context context){
        SharedPreferences p=context.getSharedPreferences(CarProbeService.CONTROL,0);
        return AccessMode.root(context) && !p.getBoolean(CarProbeService.MANUAL_STOP,false)
                && p.getString(CarProbeService.BOARD,"").matches("[0-9A-F]{8}")
                && ((p.getBoolean(CarProbeService.LIVE,false) && Micro.options(p.getInt(CarProbeService.OPTIONS,0))!=0)
                    || p.getBoolean(FreezeReview.KEY,false) || Proximity.options(p.getInt(Proximity.KEY,0))!=0
                    || MediaKeeper.wanted(p));
    }
    static boolean eligible(Context c,String board){
        return board!=null && board.matches("[0-9A-F]{8}") &&
                board.equals(c.getSharedPreferences(CarProbeService.CONTROL,0).getString(CarProbeService.BOARD,""));
    }
    static void remember(MainActivity a,Profile profile){
        if(profile==null || profile.kind=='P' || a.air || a.isDestroyed() || !eligible(a,profile.id) || BoardUpdate.installing)return;
        final int gen=a.usbGeneration();
        final Context c=a.getApplicationContext();
        final boolean root=AccessMode.root(c);
        status="正在核对原板 USB 授权…";
        new Thread(()->{
            boolean ok=false;
            try{
                UsbManager m=c.getSystemService(UsbManager.class);
                UsbDevice d;
                String serial;
                synchronized(BoardLink.Usb.LOCK){
                    if(gen!=a.usbGeneration() || BoardUpdate.installing || CarProbeService.pressPending())throw new IOException();
                    d=BoardLink.find(m);
                    if(!m.hasPermission(d))throw new IOException();
                    serial=d.getSerialNumber();
                    if(!UsbMemory.matches(serial,profile.id))throw new IOException();
                    try(BoardLink.Usb u=new BoardLink.Usb(m,d)){
                        if(!profile.same(u.read()))throw new IOException();
                    }
                }
                if(gen==a.usbGeneration() && eligible(c,profile.id) && d.equals(BoardLink.find(m)) && m.hasPermission(d)
                        && root==AccessMode.root(c) && !BoardUpdate.installing){
                    byte[] request=(android.os.Process.myUid()+" "+profile.id+" "+serial+" "+d.getDeviceName()+"\n").getBytes("US-ASCII");
                    ok=root?saveRoot(c,request):saveAdb(c,request);
                }
            }catch(Exception|LinkageError ignored){}
            if(gen==a.usbGeneration() && eligible(c,profile.id) && root==AccessMode.root(c))
                status=ok?"已记住原板 USB 授权":"本次 USB 读取已完成，未确认系统记住授权"+(root?"":"，请检查本机 ADB 授权及系统支持");
            else status="";
        },"keyra-usb-permission").start();
    }
    static String adbCommand(String apk)throws IOException{
        return "shell,v2,raw:[ \"$(/system/bin/id -u)\" = 2000 ] || exit 1; CLASSPATH="+
                AdbTail.checkedApk(apk)+" /system/bin/timeout 5 /system/bin/app_process /system/bin "+
                UsbMemory.class.getName()+" 2>/dev/null";
    }
    static boolean acknowledged(InputStream pipe)throws IOException{
        return "USB_SAVED".equals(AdbTail.output(pipe,10)) && AdbTail.size(pipe,3)==1 && pipe.read()==0;
    }
    private static boolean saveAdb(Context c,byte[] request)throws Exception{
        AdbIdentity identity=AdbIdentity.existing();
        if(identity==null || request.length>128)return false;
        try(Socket socket=new Socket()){
            Timer guard=new Timer("keyra-usb-timeout",true);
            guard.schedule(new TimerTask(){
                public void run(){try{socket.close();}catch(IOException ignored){}}
            },8000);
            try{
                socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),5555),1500);
                try(AdbConnection adb=new AdbConnection(socket,identity,false);
                    AdbConnection.Stream pipe=adb.open(adbCommand(c.getPackageCodePath()),2000)){
                    if(AccessMode.root(c))return false;
                    byte[] payload=new byte[10+request.length];
                    payload[1]=(byte)request.length;
                    System.arraycopy(request,0,payload,5,request.length);
                    payload[5+request.length]=4;
                    pipe.write(payload);
                    return acknowledged(pipe);
                }
            }finally{guard.cancel();}
        }
    }
    private static boolean saveRoot(Context c,byte[] request)throws Exception{
        String apk=c.getPackageCodePath().replace("'","'\\''");
        Process p=new ProcessBuilder("su","-c","CLASSPATH='"+apk+"' exec app_process /system/bin "+UsbMemory.class.getName())
                .redirectErrorStream(true).start();
        try{
            try(OutputStream out=p.getOutputStream()){
                out.write(request);
            }
            if(!p.waitFor(8,TimeUnit.SECONDS) || p.exitValue()!=0)return false;
            try(BufferedReader r=new BufferedReader(new InputStreamReader(p.getInputStream(),"US-ASCII"))){
                for(String line;(line=r.readLine())!=null;)if("USB_SAVED".equals(line))return true;
            }
            return false;
        }finally{p.destroy();}
    }
}

package cn.keyra.community;

import android.content.Context;
import android.os.SystemClock;
import cn.keyra.community.usb.AdbConnection;
import cn.keyra.community.usb.AdbIdentity;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;

/** Single manual comparison over the car's own authorized, non-PTY ADB transport. */
public final class AdbTail {
    private static final String HELLO="KVT1 SHELL";
    private static final int LIMIT_MS=5000;
    private AdbTail(){}
    static final class Reply {
        final TailCheck.Verdict result;
        final String issue;
        Reply(TailCheck.Verdict value){result=value;issue=null;}
        Reply(String problem){result=null;issue=problem;}
    }
    static String checkedApk(String apk)throws IOException{
        // No supplied command, vehicle value, board value or session ID in argv.
        if(apk==null || !apk.matches("/(?:data/app|mnt/expand/[A-Za-z0-9-]+/app)/(?:[A-Za-z0-9_~+=.-]+/)?cn\\.keyra\\.community-[A-Za-z0-9_~+=.-]+/base\\.apk")
                || apk.contains("/../") || apk.contains("/./"))throw new IOException();
        return apk;
    }
    static String command(String apk)throws IOException{
        checkedApk(apk);
        return "shell,v2,raw:[ \"$(/system/bin/id -u)\" = 2000 ] || { echo KVT1 WRONG; exit 1; }; "+
                "CLASSPATH="+apk+" /system/bin/timeout 4 /system/bin/app_process /system/bin "+
                "cn.keyra.community.AdbTail 2>/dev/null";
    }
    static Reply check(Context context,String tail){
        if(!TailCheck.valid(tail))return new Reply(TailCheck.Verdict.INVALID);
        try{
            AdbIdentity identity=AdbIdentity.existing();
            if(identity==null)return new Reply("请到权限供电页授权本机 ADB");
            String apk=context.getApplicationInfo().sourceDir;
            try(Socket socket=new Socket()){
                Timer guard=new Timer("keyra-adb-tail-timeout",true);
                long start=SystemClock.elapsedRealtime();
                guard.schedule(new TimerTask(){
                    public void run(){try{socket.close();}catch(IOException ignored){}}
                },LIMIT_MS);
                try{
                    socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),5555),1500);
                    try(AdbConnection adb=new AdbConnection(socket,identity,false)){
                        Reply reply=exchange(adb,apk,tail);
                        return expired(start)?new Reply("ADB 读取超时"):reply;
                    }
                }catch(IOException e){
                    if(expired(start) || e instanceof SocketTimeoutException)return new Reply("ADB 读取超时");
                    throw e;
                }finally{guard.cancel();}
            }
        }catch(AdbConnection.AuthorizationPendingException e){return new Reply("请到权限供电页重新授权本机 ADB");}
        catch(ConnectException e){return new Reply("本机 ADB 未连接，请检查调试服务");}
        catch(java.security.GeneralSecurityException e){return new Reply("请到权限供电页检查 ADB 授权");}
        catch(Exception|LinkageError e){return new Reply("ADB 未返回有效核对结果");}
    }
    private static boolean expired(long start){
        long age=SystemClock.elapsedRealtime()-start;
        return age<0 || age>=LIMIT_MS;
    }
    // Shell v2 frames carry one stream ID and an unsigned little-endian size.
    // Read exactly the requested stdout line, including fragmented deliveries.
    static int size(InputStream input,int type)throws IOException{
        if(input.read()!=type)throw new IOException();
        int n=input.read();
        if(n<0 || input.read()!=0 || input.read()!=0 || input.read()!=0)throw new IOException();
        return n;
    }
    static String output(InputStream input,int length)throws IOException{
        byte[] line=new byte[length];
        int used=0;
        while(used<length){
            int n=size(input,1);
            if(n==0 || n>length-used)throw new IOException();
            while(n-->0){
                int b=input.read();
                if(b<0 || (used<length-1?(b<32 || b>126):b!='\n'))throw new IOException();
                line[used++]=(byte)b;
            }
        }
        return new String(line,0,length-1,StandardCharsets.US_ASCII);
    }
    interface Write { void send(byte[] bytes)throws IOException; }
    static Reply exchange(AdbConnection adb,String apk,String tail)throws IOException{
        if(!TailCheck.valid(tail))throw new IOException();
        try(AdbConnection.Stream pipe=adb.open(command(apk),2000)){
            return compare(pipe,pipe::write,tail);
        }
    }
    static Reply compare(InputStream pipe,Write write,String tail)throws IOException{
        if(!TailCheck.valid(tail))throw new IOException();
        String hello=output(pipe,HELLO.length()+1);
        if("KVT1 WRONG".equals(hello))return new Reply("ADB 未使用普通 shell 身份");
        if(!HELLO.equals(hello))throw new IOException();
        String tag=UUID.randomUUID().toString().replace("-","").substring(0,16);
        byte[] query=(tag+" "+tail+"\n").getBytes(StandardCharsets.US_ASCII);
        // Send one stdin message, then close only stdin. Wait for a clean exit
        // before accepting either a match or a mismatch. Never request a PTY.
        byte[] payload=new byte[10+query.length];
        payload[1]=(byte)query.length;
        System.arraycopy(query,0,payload,5,query.length);
        payload[5+query.length]=4;
        write.send(payload);
        String response=output(pipe,20);
        if(!response.startsWith(tag+" ") || size(pipe,3)!=1 || pipe.read()!=0)throw new IOException();
        TailCheck.Verdict value=TailCheck.Verdict.decode(response.substring(17));
        if(value==null || value==TailCheck.Verdict.VIRTUAL)throw new IOException();
        return new Reply(value);
    }
    static String line(InputStream in)throws IOException{
        StringBuilder data=new StringBuilder();
        while(data.length()<=23){
            int c=in.read();
            if(c=='\n')return data.toString();
            if(c<32 || c>126)throw new IOException();
            data.append((char)c);
        }
        throw new IOException();
    }
    // Only the shell reads the original property. The app receives a short result.
    static String answer(String query,VehicleRead.Property source)throws IOException{
        if(query==null || query.length()!=23 || !query.substring(0,17).matches("[0-9a-f]{16} ")
                || !TailCheck.valid(query.substring(17)))throw new IOException();
        return query.substring(0,17)+VehicleRead.registeredTail(query.substring(17),source).code;
    }
    public static void main(String[] args){
        if(args.length!=0 || android.os.Process.myUid()!=2000){System.exit(2);return;}
        try{
            System.out.println(HELLO);
            System.out.flush();
            System.out.println(answer(line(System.in),VehicleRead::property));
            System.out.flush();
        }catch(Exception|LinkageError failure){System.exit(1);return;}
        System.exit(0);
    }
}

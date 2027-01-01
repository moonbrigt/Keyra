package cn.keyra.community.usb;


import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Small ADB device-protocol client. Its Socket must already be pinned/authenticated by the transport. */
public final class AdbConnection implements Closeable {
    public interface Identity { byte[] sign(byte[] token) throws Exception; byte[] publicKey() throws Exception; }
    public static final class AuthorizationPendingException extends IOException {
        private static final long serialVersionUID = 1L;
        AuthorizationPendingException(){super("ADB 尚未授权，请在车机确认 Keyra 车载钥匙的调试授权");}
    }
    static final int CNXN=command("CNXN"),AUTH=command("AUTH"),OPEN=command("OPEN"),OKAY=command("OKAY"),WRTE=command("WRTE"),CLSE=command("CLSE");
    static final int VERSION=0x01000000,MAX_PAYLOAD=65536;
    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;
    private final Object writeLock=new Object();
    private final ConcurrentHashMap<Integer,Stream> streams=new ConcurrentHashMap<>();
    private final AtomicInteger nextId=new AtomicInteger(1);
    private volatile boolean closed;
    private volatile int peerMax=4096;
    private Thread reader;

    public AdbConnection(Socket socket,Identity identity,boolean requestAuthorization) throws Exception {
        this(socket,identity,requestAuthorization,()->{});
    }
    AdbConnection(Socket socket,Identity identity,boolean requestAuthorization,Runnable waiting) throws Exception {
        if(socket==null||identity==null)throw new IllegalArgumentException("ADB 连接参数不完整");
        this.socket=socket;input=socket.getInputStream();output=socket.getOutputStream();
        try {
            socket.setSoTimeout(requestAuthorization?30000:3000);
            send(CNXN,VERSION,MAX_PAYLOAD,"host::usb-parking\0".getBytes(StandardCharsets.UTF_8));
            boolean signed=false,published=false;
            for(int n=0;n<5;n++) {
                final Packet p;
                try{p=read(input);}
                catch(java.net.SocketTimeoutException timeout){if(published)throw new AuthorizationPendingException();throw timeout;}
                if(p.command==CNXN){
                    if(p.arg0<VERSION||p.arg1<4096||p.arg1>1024*1024)throw new IOException("不支持的 ADB 协议参数");
                    peerMax=Math.min(p.arg1,MAX_PAYLOAD);socket.setSoTimeout(0);
                    reader=new Thread(this::readLoop,"mobile-adb-reader");reader.setDaemon(true);reader.start();return;
                }
                if(p.command!=AUTH||p.arg0!=1||p.data.length!=20)throw new IOException("车机返回了无效的 ADB 授权响应");
                if(!signed){send(AUTH,2,0,identity.sign(p.data));signed=true;}
                else if(!published && requestAuthorization){send(AUTH,3,0,identity.publicKey());published=true;waiting.run();}
                else throw new AuthorizationPendingException();
            }
            throw new IOException("ADB 授权未完成，请在车机确认本机调试授权");
        } catch(Exception error){close();throw error;}
    }
    public Stream open(String service,int timeoutMs)throws IOException {
        if(service==null||service.isEmpty()||service.indexOf('\0')>=0||service.getBytes(StandardCharsets.UTF_8).length>2047)
            throw new IllegalArgumentException("ADB 服务名无效");
        if(closed)throw new IOException("ADB 连接已关闭");
        int id=nextId.getAndIncrement();if(id<=0)throw new IOException("ADB 会话编号已用尽，请重新连接");
        Stream stream=new Stream(id);streams.put(id,stream);
        try {
            send(OPEN,id,0,(service+'\0').getBytes(StandardCharsets.UTF_8));
            if(!stream.opened.await(timeoutMs,TimeUnit.MILLISECONDS))throw new IOException("车机未及时接受 ADB 通道");
            if(stream.remoteId==0)throw new IOException("车机尚未开放所需 ADB 通道");
            return stream;
        }catch(InterruptedException error){Thread.currentThread().interrupt();stream.close();throw new IOException("ADB 操作已取消");}
        catch(IOException error){stream.close();throw error;}
    }
    private void readLoop(){
        try {
            while(!closed){
                Packet p=read(input);Stream stream=streams.get(p.arg1);
                if(p.command!=OKAY&&p.command!=WRTE&&p.command!=CLSE)throw new IOException("ADB 返回了未知数据包");
                if(stream==null){if(p.command!=CLSE&&p.arg0>0)send(CLSE,p.arg1,p.arg0,new byte[0]);continue;}
                if(p.command==OKAY){
                    if(p.arg0<=0)throw new IOException("ADB 通道编号无效");
                    if(stream.remoteId==0){stream.remoteId=p.arg0;stream.writeReady.release();stream.opened.countDown();}
                    else {if(stream.remoteId!=p.arg0)throw new IOException("ADB 通道归属不匹配");if(stream.writeOutstanding.compareAndSet(true,false))stream.writeReady.release();}
                }else if(p.command==WRTE){
                    if(stream.remoteId==0||stream.remoteId!=p.arg0)throw new IOException("ADB 数据不属于当前通道");
                    if(!stream.received.offer(p.data,2,TimeUnit.SECONDS)){stream.close();continue;}
                    send(OKAY,stream.localId,stream.remoteId,new byte[0]);
                }else{
                    if(stream.remoteId!=0&&stream.remoteId!=p.arg0)throw new IOException("ADB 关闭信息不属于当前通道");
                    boolean localEnded=stream.ended;stream.finish();streams.remove(stream.localId);
                    if(!localEnded&&p.arg0>0)send(CLSE,stream.localId,p.arg0,new byte[0]);
                }
            }
        }catch(Exception ignored){}

        finally{close();}
    }
    private void send(int command,int arg0,int arg1,byte[] data)throws IOException {
        if(data==null)data=new byte[0];
        if(data.length>MAX_PAYLOAD)throw new IOException("ADB 数据包超过限制");
        synchronized(writeLock){
            if(closed)throw new IOException("ADB 连接已关闭");
            ByteBuffer h=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            h.putInt(command).putInt(arg0).putInt(arg1).putInt(data.length).putInt(checksum(data)).putInt(command^-1);
            output.write(h.array());output.write(data);output.flush();
        }
    }
    public boolean isClosed(){return closed;}
    @Override public void close(){
        if(closed)return;closed=true;
        try{socket.close();}catch(IOException ignored){}
        if(reader!=null)reader.interrupt();
        for(Stream stream:streams.values())stream.finish();streams.clear();
    }
    public final class Stream extends InputStream {
        private final int localId;
        private volatile int remoteId;
        private final CountDownLatch opened=new CountDownLatch(1);
        private final Semaphore writeReady=new Semaphore(0);
        private final AtomicBoolean writeOutstanding=new AtomicBoolean();
        private final ArrayBlockingQueue<byte[]> received=new ArrayBlockingQueue<>(8);
        private volatile boolean ended;
        private byte[] current;
        private int cursor;
        private Stream(int id){localId=id;}
        public void write(byte[] bytes,int offset,int length)throws IOException {
            if(offset<0||length<0||offset+length>bytes.length)throw new IndexOutOfBoundsException();
            while(length>0){
                try{if(!writeReady.tryAcquire(15000,TimeUnit.MILLISECONDS))throw new IOException("ADB 写入确认超时");}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("ADB 写入已取消");}
                if(ended||closed)throw new IOException("ADB 通道已关闭");
                int n=Math.min(peerMax,length);writeOutstanding.set(true);
                send(WRTE,localId,remoteId,Arrays.copyOfRange(bytes,offset,offset+n));offset+=n;length-=n;
            }
        }
        public void write(byte[] bytes)throws IOException{write(bytes,0,bytes.length);}
        /** Wait for adbd to acknowledge its last WRTE before an orderly stream close. */
        public void flush(int timeoutMs)throws IOException{
            try{if(!writeReady.tryAcquire(timeoutMs,TimeUnit.MILLISECONDS))throw new IOException("ADB 写入确认超时");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("ADB 写入已取消");}
            if(ended||closed)throw new IOException("ADB 通道已关闭");writeReady.release();
        }
        @Override public int read()throws IOException{byte[] one=new byte[1];int n=read(one,0,1);return n<0?-1:one[0]&255;}
        @Override public int read(byte[] bytes,int offset,int length)throws IOException {
            if(offset<0||length<0||offset+length>bytes.length)throw new IndexOutOfBoundsException();
            if(length==0)return 0;
            while(current==null||cursor==current.length){
                if(ended&&received.isEmpty())return -1;
                try{current=received.poll(30,TimeUnit.SECONDS);cursor=0;}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("ADB 读取已取消");}
                if(current==null){if(ended)return -1;throw new IOException("ADB 数据读取超时");}
                if(current.length==0){current=null;if(ended)return -1;}
            }
            int n=Math.min(length,current.length-cursor);System.arraycopy(current,cursor,bytes,offset,n);cursor+=n;return n;
        }
        private void finish(){ended=true;opened.countDown();writeReady.release();received.offer(new byte[0]);}
        @Override public void close(){
            if(ended)return;ended=true;streams.remove(localId);opened.countDown();writeReady.release();received.clear();received.offer(new byte[0]);
            if(remoteId>0)try{send(CLSE,localId,remoteId,new byte[0]);}catch(IOException ignored){}
        }
    }
    static int command(String value){byte[] bytes=value.getBytes(StandardCharsets.US_ASCII);return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt();}
    static int checksum(byte[] bytes){int sum=0;for(byte b:bytes)sum+=b&255;return sum;}
    static byte[] fully(InputStream input,int count)throws IOException{
        byte[] bytes=new byte[count];int used=0;while(used<count){int n=input.read(bytes,used,count-used);if(n<0)throw new EOFException("ADB 数据提前结束");used+=n;}return bytes;
    }
    static final class Packet{final int command,arg0,arg1;final byte[] data;Packet(int command,int arg0,int arg1,byte[] data){this.command=command;this.arg0=arg0;this.arg1=arg1;this.data=data;}}
    static Packet read(InputStream input)throws IOException{
        ByteBuffer h=ByteBuffer.wrap(fully(input,24)).order(ByteOrder.LITTLE_ENDIAN);
        int command=h.getInt(),arg0=h.getInt(),arg1=h.getInt(),length=h.getInt(),sum=h.getInt(),magic=h.getInt();
        if(magic!=(command^-1)||length<0||length>MAX_PAYLOAD)throw new IOException("ADB 包头或长度无效");
        byte[] data=fully(input,length);if(checksum(data)!=sum)throw new IOException("ADB 数据校验失败");
        return new Packet(command,arg0,arg1,data);
    }
}

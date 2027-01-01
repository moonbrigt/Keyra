package cn.keyra.community;

import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Context;
import android.hardware.usb.*;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

abstract class BoardLink implements AutoCloseable {
    // 0.6.33 through 0.6.38 have identical KRV, KD29 and KNET formats. Flash and
    // rollback checks must always verify the exact image, not this feature set.
    static boolean supportsDiagnostics(String version){
        return "0.6.33-test".equals(version) || "0.6.34-test".equals(version) ||
                "0.6.35-test".equals(version) || "0.6.36-test".equals(version) || "0.6.37-test".equals(version) ||
                "0.6.38-test".equals(version);
    }
    static boolean matchesDiagnostics(String target,String request,String reply){
        if(target==null || request==null || reply==null ||
                !target.matches("[0-9A-F]{8}") || !request.matches("[0-9A-F]{12}"))return false;
        String prefix="KVER/1 "+request+" "+target+" KC3_DK ";
        return reply.startsWith(prefix) && supportsDiagnostics(reply.substring(prefix.length()));
    }
    abstract Profile read() throws Exception;
    abstract void send(String c) throws Exception;
    abstract public void close();
    interface Prompt {void confirm();}
    final Profile transact(Profile expected,int near,int far,Prompt prompt) throws Exception {
        Profile original=read();
        if(original.kind=='P')throw new IOException("已有未确认的调节，请等本次维护结束再重试");
        if(expected==null)return original;
        if(!expected.same(original))throw new IOException("设备或板上参数已经改变，请重新读取");
        if(original.saved(original,near,far))return original;
        if(Thread.interrupted())throw new InterruptedException();
        send(original.command(near,far));
        boolean pending=false;
        long end=SystemClock.elapsedRealtime()+28000;
        do{
            if(this instanceof Radio)Thread.sleep(pending?450:240);
            Profile current=read();
            if(original.saved(current,near,far))return current;
            if(current.kind=='P' && current.id.equals(original.id) && current.rev==original.rev && current.near==near && current.far==far){
                if(!pending){pending=true;prompt.confirm();}
            }else if(!(this instanceof Radio) || pending || !original.same(current)){
                throw new IOException("未确认写入，请重新读取板上参数");
            }
        }while(SystemClock.elapsedRealtime()<end);
        throw new IOException("等待确认超时，请重新读取");
    }

    static final class UsbUnavailable extends IOException {
        final String skipped;
        UsbUnavailable(String detail,String reason){super(detail);skipped=reason+"，未发送";}
    }
    static final String GRANT_HINT="C3 未获 USB 授权。点下方读取按钮，在系统弹窗允许 Keyra 访问原板。重接时可选「一律打开」。";
    static UsbDevice find(UsbManager manager) throws IOException{
        UsbDevice found=null;
        if(manager!=null)for(UsbDevice device:manager.getDeviceList().values()){
            if(device.getVendorId()==0x303a && device.getProductId()==0x1001){
                if(found!=null)throw new UsbUnavailable("检测到多块 C3，请只连接已绑定的那块","检测到多块 C3");
                found=device;
            }
        }
        if(found==null)throw new UsbUnavailable("未发现 C3，请检查 USB 数据线和车机主机接口","未发现 C3");
        return found;
    }

    static final class Usb extends BoardLink {
        static final Object LOCK=new Object();
        UsbDeviceConnection conn;
        UsbInterface data;
        UsbEndpoint in,out;
        Usb(UsbManager manager,UsbDevice device) throws IOException{
            if(!manager.hasPermission(device))throw new UsbUnavailable(GRANT_HINT,"C3 未获 USB 授权");
            for(int i=0;i<device.getInterfaceCount();i++){
                UsbInterface d=device.getInterface(i);
                if(d.getInterfaceClass()!=UsbConstants.USB_CLASS_CDC_DATA)continue;
                data=d;
                for(int j=0;j<d.getEndpointCount();j++){
                    UsbEndpoint p=d.getEndpoint(j);
                    if(p.getType()==UsbConstants.USB_ENDPOINT_XFER_BULK){
                        if(p.getDirection()==UsbConstants.USB_DIR_IN)in=p;else out=p;
                    }
                }
                break;
            }
            if(in==null || out==null)throw new IOException("未找到 C3 的 USB 串口");
            conn=manager.openDevice(device);
            if(conn==null || !(conn.claimInterface(data,false) || conn.claimInterface(data,true))){
                if(conn!=null)conn.close();
                throw new IOException("USB 接口被占用，请退出其他串口工具");
            }
        }
        // Vehicle status spans multiple CDC packets. Never parse a truncated frame.
        static final class Reply {
            final boolean car,pair,key;
            final String expected;
            final StringBuilder line=new StringBuilder();
            boolean invalid,press,far;
            Reply(boolean car){this(car,false);}
            Reply(boolean car,boolean pair){this(car,pair,false);}
            Reply(boolean car,boolean pair,boolean key){this(car,pair,key,null);}
            Reply(String request){
                this(request.startsWith("KCAR") || request.startsWith("KPH "),request.startsWith("KC3"),request.startsWith("KKEY"),
                    request.startsWith("KHM2?")?"KHT2 ":
                    request.startsWith("KHM2 ") || request.startsWith("KHF2 ") ||
                    request.startsWith("KHS2 ") || request.startsWith("KHX2 ")?"KHA2 ":
                    request.startsWith("KNET ")?"KNET ":
                    request.startsWith("KVER? ")?"KVER/1 ":
                    request.startsWith("KBOOT? ")?"KBOOT/1 ":
                    request.startsWith("KD29? ")?"KD29 ":
                    request.startsWith("KDT5 ")?"KDT5 ":
                    request.startsWith("KTS2 ")?"KTS2 ":
                    request.startsWith("KRV ")?"KRV ":
                    request.startsWith("KREST ")?"KREST ":
                    request.startsWith("KFD? ")?"KFD ":
                      request.startsWith("KPRE ")?"KPRE ":
                    request.startsWith("KTRD? ")?"KTRD ":
                    request.startsWith("KOBS? ")?"KOBS ":request.startsWith("KRNG? ")?"KRNG ":
                    request.equals("KHB?")?"KHB ":request.equals("KHT?") || request.equals("KHM?")?"KHT ":
                    request.startsWith("KH")?"KHA ":request.startsWith("KGET") || request.startsWith("KSET")?"K1":null);
                press="KHM2? PRESS".equals(request);
                far=request.startsWith("KHM2? FAR ") || request.startsWith("KHM2? FAR3 ") || request.startsWith("KHM2? FAR4 ") || request.startsWith("KHM2? FAR5 ") || request.startsWith("KHM2? AGAIN ");
            }
            private Reply(boolean car,boolean pair,boolean key,String expected){
                this.car=car;this.pair=pair;this.key=key;this.expected=expected;
            }
            String feed(int ch)throws IOException{
                if(ch!='\r' && ch!='\n'){
                    if(ch<32 || ch>=127 || line.length()>=(car?CarSession.MAX_FRAME:(key || "KREST ".equals(expected))?512:96))invalid=true;
                    else line.append((char)ch);
                    return null;
                }
                String value=line.toString();line.setLength(0);
                boolean bad=invalid;invalid=false;
                if(bad){
                    if(key && value.startsWith("KKEY/"))throw new IOException("钥匙响应不完整，请重新读取 C3");
                    if(pair && value.startsWith("KC3/"))throw new IOException("配对响应不完整，请重试");
                    if(car && value.startsWith("KCAR/"))throw new IOException("车辆状态不完整，请刷新状态");
                    return null;
                }
                if(expected!=null?value.startsWith(expected):
                    key?value.startsWith("KKEY/1 "):pair?(value.startsWith("KC3/1 ") || value.startsWith("KC3/C ")):
                    car?value.startsWith("KCAR/1 "):
                    value.startsWith("K1")||value.startsWith("KHT ")||value.startsWith("KHA ")||value.startsWith("KHB ")||
                    value.startsWith("KHT2 ")||value.startsWith("KHA2 "))return value;
                if(far && (value.equals("KERR EXIT") || value.equals("KERR STALE")))return value;
                if(value.equals("KERR STALE") && press)throw new IOException("请将 C3 更新到 0.6.5 或更新版本，微动需要新手机信号");
                if(value.equals("KERR STALE"))throw new IOException("按压已过期");
                if(value.equals("KERR STORE"))throw new IOException("板上保存失败，请重新读取");
                if(value.equals("KERR CHECK"))throw new IOException("板号、版本或阈值不一致，请重新读取");
                if(value.equals("KERR BUSY"))throw new IOException("C3 正忙，请等联动或蓝牙维护结束后刷新");
                if(value.startsWith("KERR"))throw new IOException("板端拒绝请求，请退出蓝牙维护并重新读取");
                return null;
            }
        }
        Profile sample()throws IOException{return Profile.parse(exchange("KGET?",320));}
        String exchange(String command) throws IOException{return exchange(command,2400);}
        String exchange(String command,int timeout) throws IOException{
            byte[] req=(command+"\n").getBytes(StandardCharsets.US_ASCII);
            if(conn.bulkTransfer(out,req,req.length,Math.min(1200,timeout))!=req.length)throw new IOException("USB 发送未完成");
            byte[] buffer=new byte[Math.max(in.getMaxPacketSize(),64)];
            Reply reply=new Reply(command);
            long until=SystemClock.elapsedRealtime()+timeout;
            while(SystemClock.elapsedRealtime()<until){
                int size=conn.bulkTransfer(in,buffer,buffer.length,Math.min(350,timeout));
                for(int i=0;i<size;i++){
                    String value=reply.feed(buffer[i]&255);
                    if(value!=null)return value;
                }
            }
            if(reply.key)throw new IOException("C3 未响应钥匙配置，请先用新版电脑烧录器升级至 0.6.0 固件，并检查 USB 数据线");
            if(reply.pair)throw new IOException("C3 未响应配对请求，请检查 USB 后刷新状态");
            if(reply.car)throw new IOException("未收到车辆状态，请检查 USB 和合并固件，先刷新状态");
            if(command.startsWith("KH") || command.startsWith("KRNG") || command.startsWith("KTRD"))throw new IOException("未收到对应的 C3 联动回执");
            throw new IOException("没有调参响应，请核对 C3 固件和 USB 数据口");
        }
        Profile read() throws IOException {return Profile.parse(exchange("KGET?"));}
        void send(String command) throws IOException {Profile.parse(exchange(command));}
        public void close(){try{conn.releaseInterface(data);}finally{conn.close();}}
    }

    static final class Radio extends BoardLink {
        static final UUID SERVICE=UUID.fromString("d173f570-15d2-4d8d-9783-0d78c949561e");
        static final UUID VALUE=UUID.fromString("d173f571-15d2-4d8d-9783-0d78c949561e");
        private final BlockingQueue<String> events=new LinkedBlockingQueue<>();
        BluetoothGatt g;
        BluetoothGattCharacteristic point;
        final BluetoothGattCallback callback=new BluetoothGattCallback(){
            private boolean online;
            public synchronized void onConnectionStateChange(BluetoothGatt gatt,int status,int state){
                if(status==0 && state==BluetoothProfile.STATE_CONNECTED){
                    if(!online){online=true;events.offer("online");}
                }
                else if(status!=0 || state==BluetoothProfile.STATE_DISCONNECTED)events.offer("error:"+status);
            }
            public void onServicesDiscovered(BluetoothGatt gatt,int status){events.offer(status==0?"services":"error:"+status);}
            public void onCharacteristicRead(BluetoothGatt gatt,BluetoothGattCharacteristic c,int status){
                receive(c,c==null?null:c.getValue(),status);
            }
            @Override public void onCharacteristicRead(BluetoothGatt gatt,BluetoothGattCharacteristic c,byte[] value,int status){
                // Android 13+ supplies the snapshot for this request. The old
                // characteristic can already hold another value on a busy stack.
                receive(c,value,status);
            }
            private void receive(BluetoothGattCharacteristic c,byte[] value,int status){
                events.offer(status==0 && c!=null && VALUE.equals(c.getUuid()) && value!=null?
                        new String(value,StandardCharsets.US_ASCII):"error");
            }
            public void onCharacteristicWrite(BluetoothGatt gatt,BluetoothGattCharacteristic c,int status){
                events.offer(status==0 && VALUE.equals(c.getUuid())?"sent":"error");
            }
        };
        String waitFor(String name,int seconds)throws Exception{
            String event=events.poll(seconds,TimeUnit.SECONDS);
            if(event==null || event.startsWith("error") || (name!=null && !name.equals(event))){
                String stage="online".equals(name)?"建立连接":"services".equals(name)?"查询服务":"sent".equals(name)?"写入":"读取";
                String code=event==null?"超时":event.startsWith("error:")?"失败（"+event.substring(6)+"）":"中断";
                String message="C3 蓝牙"+stage+code+"，请重新读取或用 USB 直连";
                if(("online".equals(name) || "services".equals(name)) &&
                        (event==null || event.matches("error:(0|8|62|133)")))throw new TransientFailure(message);
                throw new IOException(message);
            }
            return event;
        }
        static final class TransientFailure extends IOException {
            TransientFailure(String message){super(message);}
        }
        interface Attempt {Radio open()throws Exception;}
        static Radio establish(Attempt attempt)throws Exception{
            try{return attempt.open();}
            catch(TransientFailure first){
                Thread.sleep(600);
                return attempt.open();
            }
        }
        static Radio open(Context context)throws Exception{
            BluetoothManager mgr=context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter=mgr==null?null:mgr.getAdapter();
            if(adapter==null || !adapter.isEnabled())throw new IOException("请先打开车机蓝牙");
            BluetoothLeScanner scan=adapter.getBluetoothLeScanner();
            if(scan==null)throw new IOException("当前车机未提供 BLE 扫描");
            BluetoothDevice device=new MaintenanceScan().find(scan);
            // Each attempt owns its GATT callback and queue. Never replay a transaction.
            return establish(()->new Radio(context,device));
        }
        private Radio(Context context,BluetoothDevice device)throws Exception{
            try{
                g=device.connectGatt(context,false,callback,BluetoothDevice.TRANSPORT_LE);
                if(g==null)throw new TransientFailure("无法建立 BLE 连接，请改用 USB");
                waitFor("online",10);
                if(!g.discoverServices())throw new TransientFailure("无法查询调参服务");
                waitFor("services",7);
                BluetoothGattService service=g.getService(SERVICE);
                point=service==null?null:service.getCharacteristic(VALUE);
                int required=BluetoothGattCharacteristic.PROPERTY_READ|BluetoothGattCharacteristic.PROPERTY_WRITE;
                if(point==null || (point.getProperties()&required)!=required)
                    throw new IOException("未发现配套调参读写服务，请重新开启维护模式或改用 USB");
            }catch(Exception failure){close();throw failure;}
        }
        Profile read()throws Exception{
            if(!g.readCharacteristic(point))throw new IOException("蓝牙读取失败");
            return Profile.parse(waitFor(null,4));
        }
        void send(String command)throws Exception{
            byte[] value=command.getBytes(StandardCharsets.US_ASCII);
            int type=BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
            if(android.os.Build.VERSION.SDK_INT>=33){
                int code=g.writeCharacteristic(point,value,type);
                if(code!=BluetoothStatusCodes.SUCCESS)throw new IOException("蓝牙写入未受理（"+code+"），请重新读取");
            }else{
                point.setWriteType(type);
                if(!point.setValue(value) || !g.writeCharacteristic(point))throw new IOException("蓝牙发送失败");
            }
            waitFor("sent",4);
        }
        public void close(){
            if(g==null)return;
            try{g.disconnect();}catch(RuntimeException ignored){}
            try{g.close();}catch(RuntimeException ignored){}
            g=null;
        }
    }
}

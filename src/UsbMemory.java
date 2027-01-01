package cn.keyra.community;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.os.*;
import java.io.*;
import java.util.Locale;

/** Android's persistent USB permission, scoped to the current Keyra UID and one serial. */
public final class UsbMemory {
    private static final String PACKAGE="cn.keyra.community";
    private UsbMemory(){}
    static boolean matches(String serial,String board){
        return serial!=null && board!=null && board.matches("[0-9A-F]{8}") &&
                serial.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}") &&
                serial.replace(":","").toUpperCase(Locale.ROOT).endsWith(board);
    }
    private static String field(File dir,String name)throws IOException{
        try(BufferedReader f=new BufferedReader(new FileReader(new File(dir,name)))){return f.readLine();}
    }
    private static boolean samePort(UsbDevice device,String serial)throws IOException{
        File[] nodes=new File("/sys/bus/usb/devices").listFiles();
        if(nodes==null)return false;
        for(File node:nodes){
            if(!node.getName().matches("[0-9]+-[0-9.]+") || !"303a".equals(field(node,"idVendor")) ||
                    !"1001".equals(field(node,"idProduct")))continue;
            String path=String.format(Locale.ROOT,"/dev/bus/usb/%03d/%03d",
                    Integer.parseInt(field(node,"busnum")),Integer.parseInt(field(node,"devnum")));
            if(path.equals(device.getDeviceName()) && serial.equalsIgnoreCase(field(node,"serial")))return true;
        }
        return false;
    }
    // Separate entry point: no startup dialog, no grant for a VID/PID alone, no
    // editing Android's private files. Only an existing user grant may be saved.
    public static void main(String[] args){
        int self=android.os.Process.myUid();
        if(args.length!=0 || (self!=0 && self!=2000)){System.exit(2);return;}
        try{
            Looper.prepareMainLooper();
            String[] request=new BufferedReader(new InputStreamReader(System.in,"US-ASCII")).readLine().split(" ",-1);
            if(request.length!=4 || !matches(request[2],request[1]))throw new IOException();
            Class<?> api=Class.forName("android.hardware.usb.IUsbManager");
            Object binder=Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,"usb");
            Object service=Class.forName("android.hardware.usb.IUsbManager$Stub").getMethod("asInterface",IBinder.class).invoke(null,binder);
            Bundle devices=new Bundle();
            api.getMethod("getDeviceList",Bundle.class).invoke(service,devices);
            UsbDevice found=null;
            for(String key:devices.keySet()){
                UsbDevice d=devices.getParcelable(key);
                if(d.getVendorId()!=0x303a || d.getProductId()!=0x1001)continue;
                if(found!=null)throw new IOException();
                found=d;
            }
            if(found==null || !found.getDeviceName().equals(request[3]) || !samePort(found,request[2]))throw new IOException();
            // Unparcel the USB service's remote device before acquiring the system context.
            Context ctx=RootCollector.systemContext();
            int uid=ctx.getPackageManager().getPackageUid(PACKAGE,0);
            if(uid<10000 || uid>=100000 || !Integer.toString(uid).equals(request[0]))throw new IOException();
            api.getMethod("setDevicePersistentPermission",UsbDevice.class,int.class,UserHandle.class,boolean.class)
                    .invoke(service,found,uid,UserHandle.getUserHandleForUid(uid),true);
            System.out.println("USB_SAVED");
            System.exit(0);
        }catch(Exception|LinkageError e){
            System.out.println("USB_UNAVAILABLE");
            System.exit(1);
        }
    }
}

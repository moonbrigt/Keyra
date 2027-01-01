package cn.keyra.community;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.*;
import android.os.ParcelUuid;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** One bounded scan per user request. Keep no names, addresses or unrelated advertisements. */
final class MaintenanceScan extends ScanCallback {
    private static final ParcelUuid SERVICE=new ParcelUuid(BoardLink.Radio.SERVICE);
    private final CountDownLatch first=new CountDownLatch(1);
    private BluetoothDevice device;
    private boolean multiple,closed,received;
    private int error;

    // A malformed scan response can make Android discard the parsed UUID list.
    // Only accept complete 128-bit entries inside an actual AD service list.
    static boolean advertisesService(byte[] packet){
        if(packet==null)return false;
        ByteBuffer data=ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        while(data.hasRemaining()){
            int length=data.get()&255;
            if(length==0 || length>data.remaining())return false;
            int end=data.position()+length;
            int type=data.get()&255;
            if((type==6 || type==7) && (length-1)%16==0){
                while(data.position()<end){
                    long low=data.getLong(),high=data.getLong();
                    if(BoardLink.Radio.SERVICE.equals(new UUID(high,low)))return true;
                }
            }
            data.position(end);
        }
        return false;
    }
    @Override public synchronized void onScanResult(int type,ScanResult result){
        if(closed || result==null || result.getDevice()==null)return;
        received=true;
        ScanRecord record=result.getScanRecord();
        if(record==null)return;
        List<ParcelUuid> ids=record.getServiceUuids();
        if((ids==null || !ids.contains(SERVICE)) && !advertisesService(record.getBytes()))return;
        BluetoothDevice hit=result.getDevice();
        if(device==null)device=hit;
        else if(!device.equals(hit))multiple=true;
        first.countDown();
    }
    @Override public synchronized void onBatchScanResults(List<ScanResult> results){
        if(results!=null)for(ScanResult result:results)onScanResult(0,result);
    }
    @Override public synchronized void onScanFailed(int code){
        if(!closed){error=code;first.countDown();}
    }
    synchronized BluetoothDevice finish()throws IOException{
        closed=true;
        if(error==6)throw new IOException("车机限制了扫描频率，请等 30 秒再试，或用 USB 直连");
        if(error!=0)throw new IOException("车机 BLE 扫描失败（"+error+"），请检查附近设备权限或用 USB 直连");
        if(multiple)throw new IOException("附近有多块板处于维护模式，请只保留一块");
        if(device==null)throw new IOException(received?
                "收到周围蓝牙广播，未找到 C3 维护广播。先断开已回连的手机，板子空闲时长按 BOOT 2 秒再松开。":
                "未收到任何 BLE 广播，请检查车机蓝牙和扫描权限，旧系统需开启定位。也可用 USB 直连。");
        return device;
    }
    BluetoothDevice find(BluetoothLeScanner scanner)throws Exception{
        // Filter locally: some controllers silently drop 128-bit hardware filters.
        ScanSettings settings=new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try{
            scanner.startScan(null,settings,this);
            if(first.await(10000,TimeUnit.MILLISECONDS))Thread.sleep(900);
            return finish();
        }finally{
            synchronized(this){closed=true;}
            scanner.stopScan(this);
        }
    }
}

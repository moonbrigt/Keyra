package cn.keyra.community;

import android.content.*;
import android.hardware.usb.*;
import android.os.SystemClock;
import java.io.IOException;

/** USB is held exclusively for this foreground operation. Recovery requires a separate same-board check. The bound-board preferences and normal listener stay intact. */
final class FirstUsb implements FirstFlash.Host,AutoCloseable {
    private final MainActivity a;
    private final FirstPanel ui;
    private final int generation,deviceId;
    private final UsbManager manager;
    private final SharedPreferences journal;
    private final long until=SystemClock.elapsedRealtime()+240000;
    private RootSensorBridge parking;
    private long checked=-1;
    private boolean packageLoaded;
    private static final String PENDING="pending-"+FirstFiles.PROGRAM;

    FirstUsb(FirstPanel panel,int device,int session){
        ui=panel;a=ui.a;generation=session;deviceId=device;
        manager=a.getSystemService(UsbManager.class);
        journal=store(a);
    }
    static SharedPreferences store(Context a){return a.getSharedPreferences("first-c3-v1",Context.MODE_PRIVATE);}
    static String pendingId(Context a){
        String id=store(a).getString(PENDING,"");
        return id.matches("[0-9A-F]{8}")?id:"";
    }
    @Override public String bound(){return a.bound();}
    @Override public int checkpoint(String key){return journal.getInt(key,-1);}
    @Override public void save(String key,int index)throws IOException{
        if(!journal.edit().putInt(key,index).commit())throw new IOException("中断位置未保存，已停止");
    }
    @Override public void pending(String key,String id)throws IOException{
        if(!journal.edit().putString(PENDING,id).putString(PENDING+"-part",key).commit())
            throw new IOException("整板已核对，未能保存待复查标记");
    }
    @Override public void progress(String text){a.main.post(()->{if(ui==a.firstPanel && ui.running)ui.note.setText(text);});}
    private void foreground()throws IOException{
        if(a.firstPanel!=ui || !a.resumed || !ui.running || ui.interrupted || !BoardUpdate.installing ||
                a.isDestroyed() || a.isFinishing() || Thread.currentThread().isInterrupted() ||
                SystemClock.elapsedRealtime()>=until)throw new IOException("页面已离开或检查超时");
        if(CarProbeService.boardInUse())throw new IOException("微动、远离或复核进行中，请稍后再试");
    }
    private UsbDevice same()throws IOException{
        UsbDevice d=BoardLink.find(manager);
        if(d.getDeviceId()!=deviceId || a.usbGeneration()!=generation || !manager.hasPermission(d))
            throw new IOException("USB 连接或权限已变化");
        return d;
    }
    private void checkSource()throws IOException{
        foreground();
        if(a.usbGeneration()!=generation)throw new IOException("USB 连接已中断或更换");
        if(AccessMode.root(a)!=(parking!=null))throw new ParkingCheck.Failure("车况权限模式已变化，请重新检查");
    }
    @Override public void guard(boolean fresh)throws IOException{
        checkSource();
        long now=SystemClock.elapsedRealtime();
        if(!fresh && checked>=0 && now>=checked && now-checked<350)return;
        if(checked<0 && parking!=null){
            same();
            progress("正在启动 ROOT 车况采集，最多等待 5 秒…");
            parking.awaitParkingStart();
            checkSource();
        }
        if(checked<0)progress("正在检查两路 P 挡、车速和五门状态…");
        same();
        // Start freshness at the read, never at process launch or after a slow sample.
        long at=SystemClock.elapsedRealtime();
        String report=parking!=null?parking.parkingReport():VehicleRead.parkingReport(a);
        checkSource();
        same();
        ParkingCheck.require(report,SystemClock.elapsedRealtime()-at);
        checked=at;
    }
    static final class Serial implements C3Rom.Port {
        final BoardLink.Usb u;
        Serial(BoardLink.Usb usb){u=usb;}
        @Override public long now(){return SystemClock.elapsedRealtime();}
        @Override public int write(byte[] data,int offset,int count,int ms){
            return u.conn.bulkTransfer(u.out,data,offset,count,ms);
        }
        @Override public int read(byte[] packet,int ms){return u.conn.bulkTransfer(u.in,packet,packet.length,ms);}
    }
    FirstFlash.Ticket check(FirstFlash.Ticket ticket,String code,boolean recovery)throws Exception{
        if(ticket!=null && ticket.recovery!=recovery)throw new IOException("烧录用途不符");
        if(recovery && (!code.isEmpty() || !pendingId(a).isEmpty()))throw new IOException("请先完成上次启动复查");
        foreground();
        parking=RootSensorBridge.openParking(a);
        guard(true);
        progress("驻车检查通过，正在核对 C3 芯片…");
        try(BoardLink.Usb usb=new BoardLink.Usb(manager,same())){
            FirstFlash job=new FirstFlash(this,(chip,empty)->{
                if(ticket!=null){
                    if(!ticket.id.equals(chip.id))throw new IOException("板号已变化，请重新检查");
                    return ticket.approvedImage;
                }
                if(!recovery && !empty){
                    boolean own=false;
                    for(String key:journal.getAll().keySet())if(key.startsWith(chip.stamp+"-"))own=true;
                    if(!own)throw new IOException("板上有未核实的数据，未申请授权。已有 Keyra 请用原板更新。");
                }
                progress(recovery?"正在核对本车原板授权并校验完整恢复包…":"正在联网核对授权并校验首烧包…");
                FirstImage image=(recovery?ui.recoveryLoader:ui.loader).load(chip.id,code);
                packageLoaded=true;
                return image;
            },new Serial(usb),recovery);
            if(ticket==null){
                try{return job.inspect();}
                catch(IOException|RuntimeException stopped){
                    job.discardPreview();
                    if(packageLoaded && stopped instanceof ParkingCheck.Failure)
                        throw new IOException((recovery?"已取得恢复包":"已取得首烧包")+"，驻车复查未通过，未写入\n"+stopped.getMessage(),stopped);
                    throw stopped;
                }
            }
            try{job.install(ticket);}
            catch(Exception stopped){
                if(!job.verified){
                    if(job.started){
                        String reason=stopped instanceof IOException && stopped.getMessage()!=null?stopped.getMessage():"USB 或车况检查未通过";
                        throw new IOException("烧录中断 · "+reason+"。\n停车后让同一块板重新进入烧录模式，再点"+(recovery?"「检查原板并准备擦除」。":"「检查新板」。"),stopped);
                    }
                    throw stopped;
                }
                if(stopped instanceof ParkingCheck.Failure)
                    throw new IOException("已写入并校验，启动前驻车复查未通过\n"+stopped.getMessage()+"。请驻车后复查启动。",stopped);
                // A reset can detach USB before the FLASH_END response arrives.
            }
        }
        return null;
    }
    static Profile booted(CarSession.Port port,String id)throws Exception{
        BoardUpdate.Snapshot s=new BoardUpdate.Snapshot(port,id,null);
        if(s.image!=BoardFirmware.TARGET || !s.offline || s.key || s.count!=0 || s.auto ||
                s.profile.kind!='D' || s.standby)throw new IOException("新板版本或初始状态不符");
        return s.profile;
    }
    Profile verify(String id,boolean wait)throws IOException{
        // Re-enumeration is accepted only for this read-only confirmation, never during writing.
        if(!id.equals(pendingId(a)) || id.isEmpty())throw new IOException("没有待复查的烧录记录");
        for(int i=0;i<(wait?9:1);i++){
            if(wait)SystemClock.sleep(i==0?3300:800);
            if(a.isDestroyed() || a.isFinishing() || !a.resumed || a.firstPanel!=ui || CarProbeService.boardInUse())break;
            try{
                UsbDevice d=BoardLink.find(manager);
                if(!manager.hasPermission(d))break;
                int snapshot=a.usbGeneration();
                try(BoardLink.Usb usb=new BoardLink.Usb(manager,d)){
                    Profile profile=booted(request->usb.exchange(request,650),id);
                    if(a.usbGeneration()!=snapshot || d.getDeviceId()!=BoardLink.find(manager).getDeviceId())break;
                    if(!id.equals(pendingId(a)))break;
                    String last=journal.getString(PENDING+"-part","");
                    SharedPreferences.Editor done=journal.edit().remove(PENDING).remove(PENDING+"-part");
                    if(last.startsWith("recover-")){
                        if(!id.equals(bound()) || !a.prefs.edit().remove(RestHistory.CURSOR).commit())break;
                    }
                    if(last.matches("(recover-)?[a-f0-9]{64}-[a-f0-9]{64}"))done.remove(last);
                    if(!done.commit())break;
                    return profile;
                }
            }catch(Exception retry){/* only retry read-only Keyra requests */}
        }
        throw new IOException("闪存已核对，尚未确认启动。松开 BOOT，短按 RST 或重新插线，授权后点「复查启动」。");
    }
    @Override public void close(){if(parking!=null)parking.stop();}
}

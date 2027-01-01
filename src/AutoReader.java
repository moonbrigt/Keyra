package cn.keyra.community;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import java.io.IOException;

/** Visible USB pages only. Never retries a write, pairing, or vehicle command. */
final class AutoReader implements Runnable {
    interface Source { Profile read() throws IOException; }
    private final MainActivity a;
    private boolean visible, inFlight;
    private volatile int generation;
    private int misses;
    boolean monitor,trend,prep,lockLast,solo,autonomous;
    int soloTrend=-1;
    private final String client=Proximity.nonce();
    private CarSession session;
    private CarSession visiblePhone;
    private long phoneAt=-1;
    CarSession phoneStatus(long now){
        return a.signalTab && !a.air && a.current!=null && a.current.id.equals(a.bound())
                && phoneAt>=0 && now>=phoneAt && now-phoneAt<4500?visiblePhone:null;
    }
    private String vehicle;
    private boolean graph;
    Source source=this::sample;
    AutoReader(MainActivity host){a=host;}
    void resume(){visible=true;soon();}
    void pause(){visible=false;a.adbCheck.schedule(false);invalidate();a.main.removeCallbacks(this);}
    void detached(){a.micro.live.setText("等待重新读取车况");clearCapabilities();SignalHistory.live.clear();misses=0;soon();}
    private void clearCapabilities(){
        monitor=trend=prep=lockLast=solo=autonomous=false;
        soloTrend=-1;
    }
    void invalidate(){generation++;visiblePhone=null;phoneAt=-1;}
    void soon(){
        invalidate();a.adbCheck.schedule(visible);
        a.main.removeCallbacks(this);
        if(visible && !a.air && !a.powerTab)a.main.postDelayed(this,160);
    }
    void afterPress(){
        if(visible && !a.air && !a.powerTab){
            a.main.removeCallbacks(this);
            a.main.postDelayed(this,80);
        }
    }
    private boolean eligible(){
        return visible && !CarProbeService.pressPending() && !a.air && !a.powerTab && !a.busy && !a.awaitUsb && !a.awaitBle
                && !a.car.reading && !a.car.manualPoll && !a.micro.reading
                && !a.phone.keys.isWriting() && !a.isFinishing() && !a.isDestroyed();
    }
    static final class NeedGrant extends IOException {
        final int id;
        NeedGrant(int id){this.id=id;}
    }
    private Profile sample()throws IOException{
        UsbManager m=a.getSystemService(UsbManager.class);
        UsbDevice d=BoardLink.find(m);
        if(!m.hasPermission(d))throw new NeedGrant(d.getDeviceId());
        try(BoardLink.Usb usb=new BoardLink.Usb(m,d)){
            // Give a recovering board extra time on the visible page. Do not
            // change deadlines for presses, background actions or writes.
            Profile got=misses>0?Profile.parse(usb.exchange("KGET?",700)):usb.sample();
            if(got.kind=='P')throw new IOException("开发板正在维护，稍后自动刷新");
            if(got.id.equals(a.bound())){
                try{
                    session=CarSession.parse(usb.exchange("KCAR?",340));
                    if(graph && SignalHistory.visible && session.monitor &&
                            !(AccessMode.ready(a) && (a.prefs.getInt(Proximity.KEY,0)!=0 || a.prefs.getBoolean(FreezeReview.KEY,false))))
                        SignalHistory.observe(usb,got.id,client,Proximity.nonce());
                }catch(IOException unsupported){/* Preserve the successful profile read. */}
            }
            return got;
        }
    }
    public void run(){
        a.main.removeCallbacks(this);
        if(!visible || a.air || a.powerTab || a.isDestroyed())return;
        a.main.postDelayed(this,a.signalTab?1000:2000);
        if(inFlight || !eligible())return;
        inFlight=true;graph=a.signalTab;session=null;vehicle=null;
        int ticket=generation;
        Profile original=a.current;
        a.io.execute(()->{
            try{
                if(ticket==generation && AccessMode.ready(a))
                    vehicle=VehicleState.brief(RootSensorBridge.vehicleReport("00000000 000000000000",true));
                Profile next;
                synchronized(BoardLink.Usb.LOCK){
                    next=ticket==generation && !CarProbeService.pressPending()?source.read():null;
                }
                a.main.post(()->complete(ticket,original,next,null));
            }catch(Exception e){
                a.main.post(()->complete(ticket,original,null,e));
            }
        });
    }
    private void complete(int ticket,Profile original,Profile next,Exception error){
        inFlight=false;
        if(ticket!=generation || original!=a.current || !eligible())return;
        visiblePhone=error==null && next!=null && next.id.equals(a.bound()) && graph?session:null;
        phoneAt=visiblePhone==null?-1:android.os.SystemClock.elapsedRealtime();
        if(a.handleTab)a.micro.showLive(vehicle,error==null && next!=null && next.id.equals(a.bound())?session:null);
        if(error instanceof NeedGrant){
            UsbGrantRecovery.status="";
            clearCapabilities();a.car.clear();a.phone.reset(false);SignalHistory.live.clear();
            a.failed(BoardLink.GRANT_HINT);
            return;
        }
        if(error!=null || next==null){
            if(++misses>=2 && (a.current!=null || misses==2)){
                clearCapabilities();SignalHistory.live.clear();
                a.car.clear();a.phone.reset(false);
                if(error instanceof BoardLink.UsbUnavailable)a.failed(error.getMessage());
                else if(error instanceof SecurityException)a.failed(BoardLink.GRANT_HINT);
                else a.failed("USB 读取中断，请检查数据线或串口占用，正在自动重试");
            }
            return;
        }
        misses=0;
        monitor=session!=null && session.monitor;
        solo=session!=null && session.solo;
        autonomous=solo && session.autonomous;
        soloTrend=session==null?-1:session.soloTrend;
        trend=solo?soloTrend>=0:session!=null && session.trend;
        prep=session!=null && session.prep;
        lockLast=session!=null && session.lockLast;
        if(original!=null && original.same(next))a.phone.observe();
        else{
            if(original!=null)SignalHistory.live.clear();
            a.car.clear();a.phone.reset(false);a.accept(next,false,false);
        }
        if(a.car.matched() && !a.car.reading){
            a.car.last=session;
            a.car.message=session==null?"等待 C3 车辆状态":session.description();
            a.car.sample="";
            a.car.refresh();
        }
        if(a.signalTab)a.bluetooth.refresh();
    }
}

package cn.keyra.community;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import org.json.JSONObject;

/** Consent, review and one-shot USB provisioning. No camera, storage or background service. */
final class KeyPanel {
    interface UsbTask<T>{T run(CarSession.Port usb)throws Exception;}
    interface UsbTransport {<T>T call(UsbTask<T> task)throws Exception;}
    UsbTransport transport;
    final MainActivity a;
    final TextView state;
    final ImageView qr;
    final Button start,cancel,write;
    private volatile int generation;
    private volatile VehicleKeyProvider client;
    private volatile KeyProvision provision;
    private JSONObject material;
    private boolean owned,writing,secureBefore;
    private AlertDialog confirmation;
    private long expires;
    private final Runnable timeout=()->expire();
    private static final String MISSING="此版本未接入第三方专有加密库及授权组件，无法扫码写入。已配置钥匙的 C3 仍可使用。";
    private static final String HELP="扫码写入使用第三方专有加密库。请驻车后联网，用比亚迪官方 App 扫码并确认授权。";
    private String message=QrBinding.linked()?HELP:MISSING;

    KeyPanel(MainActivity activity,LinearLayout box){
        a=activity;
        transport=new UsbTransport(){
            public <T>T call(UsbTask<T> task)throws Exception{
                synchronized(BoardLink.Usb.LOCK){
                    UsbManager m=a.getSystemService(UsbManager.class);
                    try(BoardLink.Usb usb=new BoardLink.Usb(m,BoardLink.find(m))){return task.run(usb::exchange);}
                }
            }
        };
        state=a.text(message,16,false);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        state.setSaveEnabled(false);
        a.put(box,state,0,12);
        qr=new ImageView(a);
        qr.setBackgroundColor(android.graphics.Color.WHITE);
        qr.setAdjustViewBounds(true);
        qr.setMaxHeight(a.dp(280));
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qr.setSaveEnabled(false);
        qr.setContentDescription("车辆钥匙授权二维码，请用比亚迪官方 App 扫描");
        a.put(box,qr,0,12);
        start=a.button("扫码添加车辆钥匙",this::begin);
        write=a.button("核对车辆并写入 C3",this::confirm);
        cancel=a.button("取消扫码授权",()->reset(true));
        for(Button b:new Button[]{start,write,cancel}){
            b.setFilterTouchesWhenObscured(true);
            a.put(box,b,0,12);
        }
        a.style(start,true);
        a.style(write,true);
        refresh();
    }

    boolean isWriting(){return writing;}
    private boolean matched(){
        return a.resumed && a.setupTab && !a.air && a.current!=null
                && a.current.id.equals(a.bound()) && !a.isFinishing() && !a.isDestroyed();
    }
    void refresh(){
        boolean enabled=QrBinding.linked();
        if(!message.contentEquals(state.getText()))state.setText(message);
        start.setVisibility(enabled && !owned?View.VISIBLE:View.GONE);
        a.enable(start,enabled && !owned && matched() && !a.busy);
        qr.setVisibility(qr.getDrawable()!=null?View.VISIBLE:View.GONE);
        write.setVisibility(material!=null && !writing?View.VISIBLE:View.GONE);
        a.enable(write,material!=null && !writing && matched());
        cancel.setVisibility(owned && !writing?View.VISIBLE:View.GONE);
        a.enable(cancel,owned && !writing);
    }
    private void clearScreen(){
        a.main.removeCallbacks(timeout);
        expires=0;
        qr.setImageDrawable(null);
        qr.setVisibility(View.GONE);
        if(confirmation!=null){confirmation.dismiss();confirmation=null;}
    }
    private void release(){
        if(!owned)return;
        owned=false;
        if(!BoardUpdate.installing)a.busy=false;
        if(!secureBefore)a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private static void close(VehicleKeyProvider source){
        if(source!=null)try{source.close();}catch(RuntimeException|LinkageError ignored){}
    }
    private void cancelBoard(KeyProvision target){
        if(target==null)return;
        try{transport.call(usb->{target.cancel(usb);return null;});}catch(Exception ignored){}
    }
    void reset(boolean boardCancel){
        if(!owned)return;
        ++generation;
        clearScreen();
        VehicleKeyProvider current=client;
        client=null;
        close(current);
        material=null;
        KeyProvision previous=provision;
        provision=null;
        if(writing){
            message="写入已开始，请保持供电。完成后请重新读取 C3。";
        }else{
            release();
            message="扫码已结束，可重新获取二维码。";
            if(boardCancel && previous!=null && !a.io.isShutdown())a.io.execute(()->cancelBoard(previous));
        }
        refresh();
    }
    private boolean live(int ticket){
        return ticket==generation && owned && a.phone!=null && a.phone.keys==this && matched();
    }
    private void check(int ticket,String bound)throws IOException{
        if(ticket!=generation || !bound.equals(a.bound()))throw new IOException("CANCELLED");
    }
    private void arm(long end){
        expires=end;
        a.main.removeCallbacks(timeout);
        a.main.postDelayed(timeout,Math.max(0,end-SystemClock.elapsedRealtime()));
    }
    private void expire(){
        if(!owned || writing || expires==0)return;
        if(SystemClock.elapsedRealtime()<expires){arm(expires);return;}
        reset(true);
        message="扫码或核对时间已过，请重新扫码。";
        a.refresh();
    }
    void begin(){
        if(!QrBinding.linked() || !matched() || owned || a.busy)return;
        owned=true;
        a.busy=true;
        final int ticket=++generation;
        final String bound=a.bound();
        secureBefore=(a.getWindow().getAttributes().flags&WindowManager.LayoutParams.FLAG_SECURE)!=0;
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        message="正在核对 C3 并获取二维码…";
        final long deadline=SystemClock.elapsedRealtime()+110000;
        arm(deadline);
        a.refresh();
        a.io.execute(()->request(ticket,bound,deadline));
    }
    private void request(int ticket,String bound,long deadline){
        VehicleKeyProvider source=null;
        KeyProvision target=null;
        try{
            check(ticket,bound);
            source=QrBinding.open(a);
            client=source;
            check(ticket,bound);
            target=transport.call(usb->{check(ticket,bound);return KeyProvision.open(usb,bound);});
            check(ticket,bound);
            final KeyProvision current=target;
            Bitmap image=QrBinding.render(source.createQr());
            check(ticket,bound);
            a.main.post(()->{
                if(!live(ticket))return;
                provision=current;
                qr.setImageBitmap(image);
                message="请用比亚迪官方 App 扫码，并在手机上确认授权。";
                refresh();
                qr.post(()->{if(live(ticket))qr.requestRectangleOnScreen(
                        new android.graphics.Rect(0,0,qr.getWidth(),qr.getHeight()),true);});
            });
            boolean approved=false;
            while(SystemClock.elapsedRealtime()<deadline){
                Thread.sleep(2000);
                check(ticket,bound);
                if(source.ownerApproved()){approved=true;break;}
            }
            if(!approved || SystemClock.elapsedRealtime()>=deadline)throw new IOException("QR_EXPIRED");
            check(ticket,bound);
            a.main.post(()->{
                if(!live(ticket))return;
                qr.setImageDrawable(null);
                message="手机已确认，正在核对车辆…";
                refresh();
            });
            JSONObject reviewed=KeyProvision.reviewed(source.authorizedVehicle());
            check(ticket,bound);
            transport.call(usb->{check(ticket,bound);current.verify(usb);return null;});
            check(ticket,bound);
            a.main.post(()->{
                if(!live(ticket))return;
                if(SystemClock.elapsedRealtime()>=deadline){expire();return;}
                arm(SystemClock.elapsedRealtime()+60000);
                material=reviewed;
                message="已授权车辆尾号 "+reviewed.optString("vin").substring(11)+
                    (current.hadKey?"\n将替换板上尾号 "+current.previousTail+" 的车辆钥匙。":"\n请核对车辆后写入 C3。");
                refresh();
            });
        }catch(Exception|LinkageError error){
            cancelBoard(target);
            String reason=explain(error);
            a.main.post(()->{
                if(ticket!=generation)return;
                reset(false);
                message=reason;
                a.refresh();
            });
        }finally{
            if(client==source)client=null;
            close(source);
        }
    }
    private void confirm(){
        if(material==null || provision==null || writing || !matched() || confirmation!=null)return;
        if(SystemClock.elapsedRealtime()>=expires){expire();return;}
        String tail=material.optString("vin").substring(11);
        final int ticket=generation;
        final KeyProvision target=provision;
        AlertDialog dialog=(target.hadKey?new KeyraDialog(a).destructive():new KeyraDialog(a))
            .setTitle("写入车辆尾号 "+tail+"？")
            .setMessage("目标 C3  "+target.board+(target.hadKey?"\n将替换板上尾号 "+target.previousTail+" 的车辆钥匙。":"")+
                    "\n手机绑定和信号阈值保留。请保持 USB 连接。")
            .setNegativeButton("返回核对",null)
            .setPositiveButton("确认写入",(d,w)->{if(live(ticket) && provision==target)save();}).create();
        confirmation=dialog;
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d->{if(confirmation==dialog)confirmation=null;});
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
    }
    private void save(){
        if(material==null || provision==null || writing || !matched())return;
        if(SystemClock.elapsedRealtime()>=expires){expire();return;}
        final JSONObject key=material;
        final KeyProvision target=provision;
        final int ticket=generation;
        final long end=expires;
        material=null;
        writing=true;
        clearScreen();
        message="正在写入并回读，请勿拔线…";
        refresh();
        a.io.execute(()->{
            boolean success=false;
            try{
                transport.call(usb->{
                    check(ticket,target.board);
                    if(SystemClock.elapsedRealtime()>=end)throw new IOException("CANCELLED");
                    target.write(request->{
                        check(ticket,target.board);
                        if(request.startsWith("KKEY WRITE ") && SystemClock.elapsedRealtime()>=end)
                            throw new IOException("CANCELLED");
                        return usb.exchange(request);
                    },key);
                    return null;
                });
                success=true;
            }catch(Exception error){cancelBoard(target);}
            final boolean saved=success;
            a.main.post(()->{
                boolean same=live(ticket);
                writing=false;
                provision=null;
                release();
                if(a.isDestroyed())return;
                message=same && saved?"板内保存和 USB 回读通过。请驻车后单独检查车辆认证。":
                    "未确认写入结果，请先重新读取 C3，避免重复写入。";
                a.refresh();
                if(same)a.phone.inspect();
            });
        });
    }
    private static String explain(Throwable e){
        if(e instanceof LinkageError || e instanceof UnsupportedOperationException)
            return "第三方专有加密库或授权组件不可用，请检查组件与车机架构。";
        if("VEHICLE_INVALID".equals(e.getMessage()))return "授权资料无效，请选择一辆支持的车辆重新扫码。";
        if("QR_EXPIRED".equals(e.getMessage()))return "二维码已过期，请重新扫码。";
        if(e instanceof IOException && e.getMessage()!=null && e.getMessage().startsWith("KEY_"))
            return "C3 状态已变化，请重新读取原板后再扫码。";
        return "扫码授权未完成，请检查网络、授权组件和 USB 连接。";
    }
}

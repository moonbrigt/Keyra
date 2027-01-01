package cn.keyra.community;

import android.app.*;
import android.hardware.usb.*;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.io.IOException;

/** Manual entry only. A USB broadcast, replug, or permission grant never starts a write. */
final class FirstPanel {
    final MainActivity a;
    final LinearLayout box;
    final Button check,apply,verify,recover;
    final TextView heading,warning;
    private boolean recovery;
    boolean recovering(){return recovery && preparing();}
    final EditText activation;
    interface Loader {FirstImage load(String board,String code)throws IOException;}
    private String receipt="";
    Loader loader=(board,code)->fetch(board,"first",code);
    Loader recoveryLoader=(board,code)->fetch(board,"recover","");
    private FirstImage fetch(String board,String kind,String code)throws IOException{
        try(FirmwareSource.Bundle pkg=FirmwareSource.fetch(a,board,kind,code)){
            FirstImage image=pkg.image();
            receipt=pkg.ref;
            return image;
        }
    }
    final TextView note;
    volatile boolean running,interrupted;
    private FirstFlash.Ticket ticket;
    private int deviceId,generation;
    private AlertDialog confirmation;
    private String completed="";
    private long expiry;
    private final Runnable expirePreview=()->{if(ticket!=null)refresh();};
    private static final String INTRO="仅限原生 USB、4 MB 空白 ESP32-C3。按住 BOOT 接入车机数据口，插好再松开。";
    private static final String PENDING="上次已写入，待确认启动。松开 BOOT，短按 RST 或重新插线。";

    FirstPanel(MainActivity activity,LinearLayout device){
        a=activity;
        box=a.row(true);a.put(device,box,0,16);
        View divider=new View(a);a.appearance.divider(divider);
        box.addView(divider,new LinearLayout.LayoutParams(-1,a.dp(1)));
        heading=a.text("新板首次烧录",19,true);
        a.put(box,heading,0,14);
        note=a.text(FirstUsb.pendingId(a).isEmpty()?INTRO:PENDING,16,false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(box,note,0,8);
        activation=FirmwareSource.field(a);
        a.put(box,activation,0,8);
        check=a.button("检查新板并联网授权",()->begin(null,"",false));
        warning=a.text("原板恢复将清空钥匙、手机和参数。请带好原车钥匙，按住 BOOT 接入 USB，松开后检查授权。",16,false);
        recover=a.button("检查原板并准备擦除",()->begin(null,"",true));
        recover.setFilterTouchesWhenObscured(true);
        apply=a.button("烧录新板",this::confirm);
        verify=a.button("复查启动",()->{String id=FirstUsb.pendingId(a);if(!id.isEmpty())begin(null,id,false);});
        for(Button b:new Button[]{verify,apply,check}){
            b.setFilterTouchesWhenObscured(true);
            a.put(box,b,0,10);
        }
        a.put(box,warning,0,14);
        a.put(box,recover,0,10);
        a.style(apply,true);
        apply.setVisibility(View.GONE);verify.setVisibility(View.GONE);
    }
    private boolean idle(){
        return a.firstPanel==this && a.setupTab && !a.air && !a.busy && !a.awaitUsb && !a.awaitBle &&
                !running && !BoardUpdate.installing && !a.isDestroyed() && !a.isFinishing() &&
                !a.phone.keys.isWriting() && !a.maintenance.trial.running;
    }
    private boolean fresh(){
        return ticket!=null && generation==a.usbGeneration() && SystemClock.elapsedRealtime()<expiry &&
                ticket.attached.equals(a.bound()) && a.current==null && a.setupTab && !a.air;
    }
    boolean preparing(){return a.setupTab && (running || fresh());}
    String startedId(){return completed;}
    private void clearTicket(){
        a.main.removeCallbacks(expirePreview);
        if(ticket!=null)ticket.approvedImage.clear();
        ticket=null;
        if(confirmation!=null){confirmation.dismiss();confirmation=null;}
        check.setText("检查新板并联网授权");
    }
    void leave(){
        interrupted=true;
        if(ticket!=null){clearTicket();note.setText("连接或页面已变化，请重新检查。");}
    }
    void cableChanged(){
        if(ticket!=null){clearTicket();note.setText("USB 已变化，请重新检查。");}
        if(!completed.isEmpty()){completed="";note.setText(INTRO);}
    }
    void refresh(){
        if(!FirmwareSource.available()){box.setVisibility(View.GONE);return;}
        if(ticket!=null && !fresh()){clearTicket();note.setText("检查结果已失效，请重新检查。");}
        boolean pending=!FirstUsb.pendingId(a).isEmpty();
        boolean bound=a.bound().matches("[0-9A-F]{8}") && (a.current==null || a.bound().equals(a.current.id));
        boolean show=a.setupTab && !a.air && (bound || running || a.current==null || pending || completed.equals(a.current.id));
        boolean offer=bound && !pending && completed.isEmpty() && ticket==null && !running;
        heading.setText(recovering()?"原板擦除并重烧":bound?"C3 烧录与恢复":"新板首次烧录");
        warning.setVisibility(offer?View.VISIBLE:View.GONE);
        recover.setVisibility(offer?View.VISIBLE:View.GONE);
        note.setVisibility(offer && a.current!=null?View.GONE:View.VISIBLE);
        box.setVisibility(show?View.VISIBLE:View.GONE);
        boolean idle=idle() && show;
        apply.setVisibility(ticket!=null?View.VISIBLE:View.GONE);
        verify.setVisibility(pending && ticket==null?View.VISIBLE:View.GONE);
        boolean canCheck=a.current==null && completed.isEmpty() && !recovering();
        a.enable(recover,idle && offer && a.current==null);
        check.setVisibility(canCheck?View.VISIBLE:View.GONE);
        activation.setVisibility(canCheck && ticket==null && !pending?View.VISIBLE:View.GONE);
        activation.setEnabled(idle);
        a.enable(check,idle && canCheck);a.enable(apply,idle && fresh());a.enable(verify,idle && pending);
    }
    void granted(boolean ok){
        clearTicket();
        note.setText(ok?"USB 已授权。请再次点检查或复查，授权不会自动烧录。":"USB 未获授权，请重新连接并允许访问。");
    }
    void preview(FirstFlash.Ticket view,int id,int session){
        clearTicket();
        recovery=view.recovery;
        ticket=view;deviceId=id;generation=session;expiry=SystemClock.elapsedRealtime()+120000;
        a.main.postDelayed(expirePreview,120000);
        if(view.recovery){
            note.setText("本车原板  ·  "+view.id+"  ·  4 MB\n已校验恢复包 "+BoardFirmware.VERSION+
                    (view.resume()?"，已核对中断位置。":"。")+"继续将删除板上全部数据。");
            apply.setText(view.resume()?"继续擦除并重烧":"擦除并重烧");
            return;
        }
        note.setText("ESP32-C3  ·  "+view.id+"  ·  4 MB\n"+(view.resume()?"与上次中断记录一致":"已确认整板空白")+
                "，可安装 "+BoardFirmware.VERSION+"。");
        apply.setText(view.resume()?"继续烧录":"烧录新板");
        check.setText("重新检查");
    }
    void confirm(){
        if(!idle() || !a.resumed || !fresh() || (confirmation!=null && confirmation.isShowing()))return;
        FirstFlash.Ticket shown=ticket;
        AlertDialog dialog=new KeyraDialog(a).destructive().setTitle(shown.recovery?"清空原板并重新烧录？":shown.resume()?"继续这块新板的烧录？":"确认首次烧录？")
            .setMessage("C3  ·  "+shown.id+"    "+BoardFirmware.VERSION+
                "\n保持 P 挡、五门关闭和供电。请勿拔线或离开此页。"+
                (shown.recovery?"\n\n将永久删除板上的车辆钥匙、手机绑定、参数和程序。请随身带好原车钥匙。重烧后需重新写入钥匙并配对手机。":
                "\n\n请带好原车钥匙。烧录期间 USB 暂停钥匙通信。只装系统和 Keyra，不复制钥匙、配对或更改车机绑定。"))
            .setNegativeButton("取消",null)
            .setPositiveButton(shown.recovery?"确认擦除并重烧":"确认烧录",(d,which)->{
                if(ticket==shown && fresh() && ((Dialog)d).getWindow().getDecorView().hasWindowFocus())begin(shown,"",shown.recovery);
            }).show();
        confirmation=dialog;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus();
    }
    private void begin(FirstFlash.Ticket approval,String verifyId,boolean restore){
        if(!idle() || !a.resumed || (approval!=null && (approval!=ticket || !fresh())))return;
        if(verifyId.isEmpty() && (a.current!=null || !completed.isEmpty()))return;
        if(restore && (!a.bound().matches("[0-9A-F]{8}") || !FirstUsb.pendingId(a).isEmpty()))return;
        recovery=restore;
        if(approval!=null)ticket=null; // Transfer ownership to the write job.
        clearTicket();completed="";
        try{launch(approval,verifyId);}
        finally{if(approval!=null && !running)approval.approvedImage.clear();}
    }
    private void launch(FirstFlash.Ticket approval,String verifyId){
        if(CarProbeService.boardInUse()){note.setText("当前有微动、远离或复核任务，请稍后再试。");refresh();return;}
        int session=a.usbGeneration(),id;
        try{
            UsbManager manager=a.getSystemService(UsbManager.class);
            UsbDevice device=BoardLink.find(manager);
            id=device.getDeviceId();
            if(approval!=null && (session!=generation || deviceId!=id))throw new IOException("USB 已变化，请重新检查。");
            if(!manager.hasPermission(device)){
                note.setText("请允许 Keyra 访问 USB。授权后仍需手动操作。");
                a.requestUsb(manager,device,true);
                return;
            }
        }catch(BoardLink.UsbUnavailable e){
            note.setText(e.skipped.startsWith("检测到多块")?"检测到多块 C3，请只接一块板。":"未发现 C3，请用 USB 数据线直连车机和 C3 的原生 USB 口。");
            refresh();return;
        }catch(IOException unavailable){note.setText(unavailable.getMessage());refresh();return;}
        catch(RuntimeException denied){a.failed("无法申请 USB 权限");note.setText("请检查车机 USB 授权。");return;}
        synchronized(BoardUpdate.class){
            if(BoardUpdate.installing)return;
            BoardUpdate.installing=true;
        }
        interrupted=false;running=true;a.autoReader.invalidate();a.busy=true;
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        note.setText(!verifyId.isEmpty()?"正在回读启动状态…":approval==null?"正在检查驻车状态和芯片…":"正在复查驻车、板号和闪存…");
        a.refresh();
        final String code=recovery?"":FirmwareSource.take(activation);
        if(approval==null)receipt="";
        new Thread(()->run(approval,verifyId,id,session,code),"Keyra-new-C3").start();
    }
    private void run(FirstFlash.Ticket approval,String verifyId,int id,int session,String code){
        FirstFlash.Ticket preview=null;
        String completedId="";
        String result="未确认完成，请重新检查。";
        try(FirstUsb usb=new FirstUsb(this,id,session)){
            synchronized(BoardLink.Usb.LOCK){
                if(verifyId.isEmpty())preview=usb.check(approval,code,recovery);
                if(approval!=null || !verifyId.isEmpty()){
                    String target=approval!=null?approval.id:verifyId;
                    Profile started=usb.verify(target,approval!=null);
                    completedId=started.id;
                    result="烧录成功  ·  "+started.id+"  ·  "+BoardFirmware.VERSION+
                            "\n已启动，未写入钥匙或手机。"+(a.bound().isEmpty()?"请核对板号后手动绑定。":"原车机绑定已保留。");
                }
            }
        }catch(ParkingCheck.Failure e){
            result=(approval!=null?"烧录前驻车复查未通过，未写入":
                    code.isEmpty()?"驻车检查未通过，尚未申请授权":"驻车检查未通过，邀请码未提交")+"\n"+e.getMessage();
        }catch(IOException e){if(e.getMessage()!=null)result=e.getMessage();}
        catch(Exception ignored){result="检查中断，请核对车机权限、驻车状态和 USB 连接。";}
        finally{
            if(approval!=null){
                approval.approvedImage.clear();
                FirmwareSource.report(approval.id,approval.recovery?"recover":"first",receipt,completedId.isEmpty()?"unconfirmed":"ok");
            }
            final String text=result,successId=completedId;
            final FirstFlash.Ticket checked=preview;
            running=false;
            BoardUpdate.installing=false;
            a.main.post(()->{
                if(a.isDestroyed()){if(checked!=null)checked.approvedImage.clear();return;}
                a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                a.busy=false;
                FirstPanel panel=a.firstPanel;
                if(checked!=null){
                    if(panel==this && !interrupted && a.resumed && a.usbGeneration()==session)preview(checked,id,session);
                    else{checked.approvedImage.clear();panel.note.setText("页面或连接已变化，请重新检查。");}
                }else{
                    panel.completed=successId;
                    panel.showResult(text);
                }
                a.refresh();a.autoReader.soon();
            });
        }
    }
    private void showResult(String message){
        int split=message.indexOf('\n');
        android.text.SpannableString content=new android.text.SpannableString(message);
        if(split>0)content.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                0,split,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        note.setText(content);
        note.post(()->{
            if(a.firstPanel==this && a.resumed && a.setupTab && !running && note.isShown())
                note.requestRectangleOnScreen(new android.graphics.Rect(0,0,note.getWidth(),note.getHeight()),true);
        });
    }
}

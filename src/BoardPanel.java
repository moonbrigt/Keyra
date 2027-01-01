package cn.keyra.community;

import android.content.Intent;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.io.IOException;

/** Download before confirmation. Only APK-pinned bytes can be staged. */
final class BoardPanel {
    final MainActivity a;
    final TextView note;
    final Button check,repair,apply,restart;
    private long retrySince=-1;
    final EditText activation;
    final HotspotTrial trial;
    BoardUpdate.Snapshot seen;
    private String id="";
    private int checking=-1;
    private boolean repairOnly;
    BoardPanel(MainActivity activity,LinearLayout panel){
        a=activity;
        a.put(panel,a.text("C3 维护与配对诊断",19,true),0,22);
        note=a.text("配套固件 "+BoardFirmware.VERSION+" · 仅在本机检查。",16,false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(panel,note,0,8);
        restart=a.button("重启原板恢复蓝牙",this::confirmRestart);
        restart.setFilterTouchesWhenObscured(true);
        a.put(panel,restart,0,8);
        restart.setVisibility(View.GONE);
        check=a.button("检查版本、配对与车辆尾号",this::inspect);
        repair=a.button("一键修复车辆尾号",()->inspect(true));
        repair.setFilterTouchesWhenObscured(true);
        a.style(repair,true);
        apply=a.button("更新 C3",this::confirm);
        apply.setFilterTouchesWhenObscured(true);
        activation=FirmwareSource.field(a);
        a.put(panel,check,0,12);
        a.put(panel,repair,0,10);
        a.put(panel,a.text("无法核对时，重新读取原板和原车车架号并交叉核对。仅在本机比对，不改钥匙或绑定。",14,false),0,6);
        a.put(panel,activation,0,8);a.put(panel,apply,0,10);
        activation.setVisibility(View.GONE);
        apply.setVisibility(View.GONE);
        trial=new HotspotTrial(this,panel);
    }
    boolean available(){
        return a.maintenance==this && a.setupTab && !a.air && a.current!=null && a.current.id.equals(a.bound()) &&
                !a.busy && !BoardUpdate.installing && !a.isDestroyed() && !a.isFinishing();
    }
    void refresh(){
        boolean ready=available();
        if(checking>=0 && checking!=a.usbGeneration()){
            checking=-1;
            note.setText("连接已变化，请重新检查 C3");
        }
        if(!BoardUpdate.installing && seen!=null && (a.current==null || !seen.profile.same(a.current) || !id.equals(a.bound()))){
            seen=null;note.setText("连接已变化，请重新检查 C3");
        }
        trial.refresh(ready);
        boolean retry=seen!=null && seen.retrying && seen.image==BoardFirmware.TARGET && a.phone.advertisingRetry();
        if(!retry)retrySince=-1;
        else if(retrySince<0)retrySince=SystemClock.elapsedRealtime();
        restart.setVisibility(retry?View.VISIBLE:View.GONE);
        a.enable(restart,ready && retry && !trial.running && SystemClock.elapsedRealtime()-retrySince>=5000);
        a.enable(check,ready && !trial.running);
        a.enable(repair,ready && !trial.running);
        activation.setVisibility(FirmwareSource.available() && !repairOnly && seen!=null && seen.image!=BoardFirmware.TARGET?View.VISIBLE:View.GONE);
        activation.setEnabled(ready && !trial.running);
        apply.setVisibility(seen==null || repairOnly || (!FirmwareSource.available() && seen.image!=BoardFirmware.TARGET)?View.GONE:View.VISIBLE);
        a.enable(apply,ready && seen!=null && !repairOnly && !trial.running);
    }
    BoardLink.Usb open()throws IOException{
        UsbManager manager=a.getSystemService(UsbManager.class);
        return new BoardLink.Usb(manager,BoardLink.find(manager));
    }
    BoardUpdate.Snapshot read(String board)throws Exception{
        try(BoardLink.Usb u=open()){return new BoardUpdate.Snapshot(u,board);}
    }
    void inspect(){inspect(false);}
    private void inspect(boolean fix){
        if(!available() || trial.running || !a.resumed)return;
        repairOnly=fix;
        id=a.bound();seen=null;retrySince=-1;
        String board=id;
        boolean root=AccessMode.root(a);
        int generation=a.usbGeneration();
        checking=generation;
        a.busy=true;note.setText(fix?"正在重新读取原板和车辆钥匙状态…":"正在读取 C3 版本、配对和车辆尾号…");a.refresh();
        a.io.execute(()->{
            BoardUpdate.Snapshot value=null;
            TailCheck tail=new TailCheck();
            String status="无法核对 · 本次车况读取中断";
            try{
                synchronized(BoardLink.Usb.LOCK){
                    try(BoardLink.Usb u=open()){value=new BoardUpdate.Snapshot(u::exchange,board,tail);}
                }
                // Never hold the USB lock while opening the optional read-only lease.
                if(generation==a.usbGeneration() && a.resumed && board.equals(a.bound())){
                    a.main.post(()->{
                        if(!a.isDestroyed() && a.maintenance==this && checking==generation && generation==a.usbGeneration())
                            note.setText(fix?"正在通过原车接口交叉核对车辆尾号…":"已读取原板，正在核对车辆尾号…");
                    });
                    status=root==AccessMode.root(a)?tail.finish(a,fix):"无法核对 · 读取模式已变化";
                }
            }catch(Exception ignored){value=null;}
            BoardUpdate.Snapshot result=value;
            String comparison=status;
            a.main.post(()->showInspection(board,generation,result,root==AccessMode.root(a)?comparison:"无法核对 · 读取模式已变化"));
        });
    }
    void showInspection(String board,int generation,BoardUpdate.Snapshot result,String comparison){
        if(a.isDestroyed() || generation!=a.usbGeneration() || generation!=checking)return;
        checking=-1;
        a.busy=false;
        if(a.maintenance==this && a.resumed && a.setupTab && !a.air && board.equals(a.bound()) && result!=null && result.profile.same(a.current)){
            seen=result;
            boolean latest=result.image==BoardFirmware.TARGET;
            note.setText(inspectionText(result,comparison));
            apply.setText(latest?"仅清理更早版本":"联网核对授权并准备更新");
        }else note.setText("请检查原板 USB、授权和版本，结束配对、断开车辆后再试。");
        a.refresh();
    }
    static String inspectionText(BoardUpdate.Snapshot result,String comparison){
        return "当前 "+result.version+" · 已绑定 "+result.count+" 部手机\n车辆尾号"+comparison+"\n"+
                (result.retrying?"C3 正在恢复蓝牙广播。若持续 5 秒以上，可驻车重启原板。":result.trace)+
                (result.image==BoardFirmware.TARGET?"":"\n配套版本 "+BoardFirmware.VERSION);
    }
    private void confirmRestart(){
        if(!available() || !a.resumed || !restart.isEnabled() || seen==null || !seen.retrying || !a.phone.advertisingRetry())return;
        final BoardUpdate.Snapshot before=seen;
        final int gen=a.usbGeneration();
        android.app.AlertDialog dialog=new KeyraDialog(a).setTitle("重启原板恢复蓝牙？")
                .setMessage("请挂 P 挡、停稳、关闭五门，保持供电并随身带好原车钥匙。重启期间蓝牙和微动暂不可用。保留配对、钥匙和固件，不清理文件。")
                .setNegativeButton("取消",null).setPositiveButton("确认重启",(d,w)->{
                    if(available() && a.resumed && seen==before && a.phone.advertisingRetry() && gen==a.usbGeneration()
                            && restart.isEnabled() && !CarProbeService.boardInUse() &&
                            ((android.app.Dialog)d).getWindow().getDecorView().hasWindowFocus())
                        start(before,null,true);
                }).show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
    }
    void confirm(){
        if(!available() || seen==null || repairOnly)return;
        BoardUpdate.Snapshot before=seen;
        boolean clean=before.image==BoardFirmware.TARGET;
        if(clean){confirmation(true,()->{if(seen==before)start(before,null);});return;}
        String board=id,code=FirmwareSource.take(activation);
        int generation=a.usbGeneration();
        a.busy=true;note.setText("正在核对授权与更新包，尚未暂停监听…");a.refresh();
        a.io.execute(()->{
            FirmwareSource.Bundle downloaded=null;
            String problem="未完成授权，请稍后再试。";
            try{downloaded=FirmwareSource.fetch(a,board,"update",code);}
            catch(IOException e){problem=e.getMessage();}
            FirmwareSource.Bundle pkg=downloaded;
            String reason=problem;
            a.main.post(()->{
                if(a.isDestroyed()){if(pkg!=null)pkg.close();return;}
                a.busy=false;a.refresh();
                if(!available() || !a.resumed || seen!=before || generation!=a.usbGeneration()){
                    if(pkg!=null)pkg.close();
                    note.setText("连接或页面变化，请重新检查");return;
                }
                if(pkg==null){note.setText(reason);return;}
                long until=SystemClock.elapsedRealtime()+120000;
                note.setText("已验证更新包 · "+board+" · "+BoardFirmware.VERSION);
                final boolean[] handedOff={false};
                android.app.AlertDialog prompt=confirmation(false,()->{
                    if(seen==before && generation==a.usbGeneration() && SystemClock.elapsedRealtime()<until)
                        handedOff[0]=start(before,pkg);
                    else note.setText("更新确认已失效，请重新检查");
                });
                Runnable expire=()->{if(prompt.isShowing())prompt.dismiss();};
                prompt.setOnDismissListener(d->{
                    a.main.removeCallbacks(expire);
                    if(!handedOff[0])pkg.close();
                });
                a.main.postDelayed(expire,120000);
            });
        });
    }
    android.app.AlertDialog confirmation(boolean clean,Runnable confirmed){
        android.app.AlertDialog dialog=new KeyraDialog(a).setTitle(clean?"清理更早的 C3 程序？":"更新 C3 至 "+BoardFirmware.VERSION+"？")
            .setMessage(notice(clean))
            .setNegativeButton("取消",null)
            .setPositiveButton(clean?"确认清理":"确认更新",(d,w)->{
                if(available() && a.resumed && ((android.app.Dialog)d).getWindow().getDecorView().hasWindowFocus())confirmed.run();
            }).show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        return dialog;
    }
    static String notice(boolean clean){
        return "请挂 P 挡、停稳、关闭五门并保持供电，随身带好原车钥匙。操作会暂停监听并重启 C3，请勿拔线或离开此页。"
                +(clean?"\n\n保留当前版和最近一份完整备份，只清理核对通过的更早固件。":
                        "\n\n先备份当前版并核对，再清理已核实的更早固件，最后写入新版。即使更新中断，已清理的历史版本也不会恢复。"+
                        "\n\n新版明确报告启动失败时，复查驻车、原板和文件后自动恢复上一版。USB 超时不会触发恢复。")
                +"\n\n保留钥匙、配对、设置和记录。";
    }
    static String restoredMessage(BootFailure problem,String version){
        return "新版未启用。已恢复 "+version+"，绑定、钥匙状态及阈值一致。\n"+problem.detail()+"。请暂勿重装本版。";
    }
    private BoardUpdate.Snapshot verifyRestart(BoardUpdate job)throws Exception{
        // A successful normal read always takes priority. A port failure never counts as a boot report.
        int checks=0;
        while(checks<10){
            int i=checks++;
            SystemClock.sleep(i==0?3600:1100);
            try{return read(id);}catch(Exception unavailable){/* allow the board to finish starting */}
            if((i==0 || i==3 || i==8) && job.canRestore()){
                BoardLink.Usb connection;
                try{connection=open();}catch(IOException disconnected){continue;}
                try(BoardLink.Usb live=connection){
                    if(job.restoreIfFailed(live))checks=0; // One fresh read cycle, after closing this connection.
                }
            }
        }
        return null;
    }
    private RootSensorBridge parking;
    boolean parked(){
        return !a.isDestroyed() && !a.isFinishing() && id.equals(a.bound()) &&
                (parking!=null ? AccessMode.root(a) && parking.freshParking() : !AccessMode.root(a) && VehicleRead.maintenance(a));
    }
    boolean start(BoardUpdate.Snapshot before,FirmwareSource.Bundle pkg){
        return start(before,pkg,false);
    }
    private boolean start(BoardUpdate.Snapshot before,FirmwareSource.Bundle pkg,boolean radio){
        synchronized(BoardUpdate.class){
            if(BoardUpdate.installing)return false;
            BoardUpdate.installing=true;
        }
        DarkWatch.cancel(a);
        a.busy=true;
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        boolean resume=CarProbeService.active;
        note.setText("正在复查原板和驻车条件…");a.refresh();
        new Thread(()->perform(before,resume,pkg,radio),"Keyra-board-maintenance").start();
        return true;
    }
    void perform(BoardUpdate.Snapshot before,boolean resume,FirmwareSource.Bundle pkg,boolean radio){
        String result="未确认 P 挡、零速和五门全关，已停止";
        boolean paused=false;
        BoardUpdate job=null;
        boolean ok=false;
        try{
            BoardUpdate.require(before.image==BoardFirmware.TARGET || pkg!=null);
            parking=RootSensorBridge.openParking(a);
            BoardUpdate.require(parked() && !CarProbeService.pressPending());
            synchronized(BoardLink.Usb.LOCK){
                result="原板、版本或配对状态变化，请重新检查";
                BoardUpdate.Snapshot pre=read(id);
                BoardUpdate.require(pre.same(before) && pre.image==before.image && pre.auto==before.auto);
                if(radio)BoardUpdate.require(pkg==null && before.retrying && pre.retrying && a.resumed);
                if(pre.auto && !resume){result="请先恢复钥匙监听，再操作";throw new IOException();}
            }
            if(!radio){
                paused=true;
                a.stopService(new Intent(a,CarProbeService.class));
                long until=SystemClock.elapsedRealtime()+5000;
                while(CarProbeService.active && SystemClock.elapsedRealtime()<until)SystemClock.sleep(100);
            }
            result="未能安全暂停钥匙监听，已停止";
            BoardUpdate.require((radio?!CarProbeService.boardInUse():!CarProbeService.active) && parked());
            synchronized(BoardLink.Usb.LOCK){
                if(before.auto)BoardUpdate.require(RestHistory.disable(a,id));
                try(BoardLink.Usb u=open()){
                    result="车辆蓝牙仍在使用或原板状态变化，请保持停车，稍后重新检查";
                    long releasedBy=SystemClock.elapsedRealtime()+5200;
                    BoardUpdate.Snapshot fresh;
                    do{
                        fresh=new BoardUpdate.Snapshot(u,id);
                        BoardUpdate.require(fresh.same(before) && fresh.image==before.image && !fresh.auto && parked());
                        if(!fresh.standby)break;
                        SystemClock.sleep(300);
                    }while(SystemClock.elapsedRealtime()<releasedBy);
                    BoardUpdate.require(!fresh.standby);
                    job=new BoardUpdate(u,note, id,()->parked() && (radio?a.resumed && !CarProbeService.boardInUse():!CarProbeService.active));
                    if(pkg!=null)job.payload=pkg.items;
                    if(radio){
                        job.message("正在重启原板并复查蓝牙广播，请保持供电…");
                        job.restartRadio(fresh);
                    }else job.run(fresh);
                }
                job.step="重启后核对版本和绑定";
                BoardUpdate.Snapshot after=verifyRestart(job);
                int expected=job.triedRestore?before.image:BoardFirmware.TARGET;
                if(after==null && !job.triedRestore && before.image!=BoardFirmware.TARGET){
                    job.step="未收到完整回读，未自动回退";
                }
                BoardUpdate.require(after!=null && after.same(before) && after.image==expected);
                if(expected==BoardFirmware.TARGET && !after.offline){
                    job.step="已读到 "+after.version+"，离线监听未就绪";
                    throw new IOException();
                }
                result=radio?"原板已重启 · 绑定、钥匙状态及阈值一致。"+(after.retrying?"蓝牙广播仍在重试，请检查手机和供电。":"请查看手机安全回连状态。"):
                        job.triedRestore?restoredMessage(job.failure,after.version):
                        after.version+" 已回读 · 绑定、钥匙状态及阈值一致。"+
                        (before.image==after.image?"":"已保留上一版 "+before.version+"。")+"清理 "+job.removed+" 版"+
                        (job.skipped>0?"，有未通过核对的文件已保留":"")+"。";
                ok=true;
            }
        }catch(Exception failed){
            if(job!=null)result="维护未确认完成 · "+job.step+"。请保持供电，重新检查 C3 版本和监听。";
        }finally{
            if(pkg!=null)pkg.close();
            if(parking!=null){parking.stop();parking=null;}
            BoardUpdate.installing=false;
            if(resume && paused){
                try{a.startForegroundService(new Intent(a,CarProbeService.class));}
                catch(RuntimeException ignored){}
                for(int i=0;i<40 && !CarProbeService.active;i++)SystemClock.sleep(150);
                result+=CarProbeService.active?(ok?" 监听已启动。":" 车机监听已启动，板端仍待核对。"):" 监听未恢复，请手动启动。";
            }
            if(resume && (paused || radio) && before.auto){
                    boolean restored=false;
                    for(int i=0;i<6 && CarProbeService.active && !restored;i++){
                        SystemClock.sleep(900);
                        try{synchronized(BoardLink.Usb.LOCK){restored=read(id).auto;}}catch(Exception ignored){}
                    }
                    result+=restored?" 自动靠近已恢复。":" 请核对自动靠近是否恢复。";
            }
            if(pkg!=null)FirmwareSource.report(before.profile.id,"update",pkg.ref,ok?(job.triedRestore?"restored":"ok"):"unconfirmed");
            final String text=result;
            final boolean verified=ok;
            a.main.post(()->{
                if(a.isDestroyed())return;
                a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                a.busy=false;a.maintenance.seen=null;a.maintenance.note.setText(text);
                a.refresh();
                if(radio){a.phone.reset(false);a.autoReader.soon();}
                if(verified && a.setupTab && a.current!=null)a.phone.observe();
            });
        }
    }
}

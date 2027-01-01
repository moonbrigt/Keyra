package cn.keyra.community;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.widget.*;
import java.io.*;

/** Manual, user-confirmed app updates. No USB traffic, startup checks or silent installs. */
final class UpdatePanel {
    final MainActivity a;
    final Button check;
    final TextView state;
    private boolean running;
    private int epoch;
    private Thread worker;
    private String installed="当前版本暂不可读";
    private long code=-1;
    UpdatePanel(MainActivity host,LinearLayout box){
        a=host;
        try{
            PackageInfo info=a.getPackageManager().getPackageInfo(a.getPackageName(),0);
            code=AppRelease.number(info);installed="当前版本 "+info.versionName;
        }catch(Exception ignored){}
        a.put(box,a.text("应用更新",22,true),0,0);
        state=a.text(installed,16,false);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(box,state,0,10);
        check=a.button("检查更新",this::query);
        check.setFilterTouchesWhenObscured(true);
        a.put(box,check,0,10);
        if(AppRelease.SITE.isEmpty())check.setVisibility(android.view.View.GONE);
    }
    boolean visible(){return a.resumed && a.powerTab && a.powerPanel!=null && a.powerPanel.updates==this && !a.isFinishing() && !a.isDestroyed();}
    boolean idle(){return !a.busy && !BoardUpdate.installing && !CarProbeService.boardInUse();}
    void refresh(){
        if(running && !visible())cancel();
        a.enable(check,!running && idle());
    }
    void cancel(){
        ++epoch;
        if(worker!=null)worker.interrupt();
        if(running)state.setText(installed+" · 已取消");
        worker=null;running=false;
    }
    private interface Task {Runnable run(int ticket)throws Exception;}
    private void work(String text,Task task){
        if(running || !visible())return;
        if(!idle()){state.setText("请等微动、锁车复核或 C3 维护结束后再试");return;}
        int ticket=++epoch;
        running=true;state.setText(text);refresh();
        worker=new Thread(()->{
            Runnable done;
            try{done=task.run(ticket);}
            catch(Exception e){
                String msg=(e.getClass()==IOException.class || e instanceof ParkingCheck.Failure) &&
                        e.getMessage()!=null && e.getMessage().matches("^[\\u4e00-\\u9fff].{0,150}$")?
                        e.getMessage():"无法完成更新，请检查网络或稍后重试";
                done=()->state.setText(msg);
            }
            final Runnable result=done;
            a.main.post(()->{
                if(epoch!=ticket)return;
                worker=null;running=false;refresh();
                if(visible())result.run();
            });
        },"keyra-update");
        worker.start();
    }
    void query(){work("正在检查更新…",id->{
        AppRelease r=AppRelease.latest();
        return ()->present(r);
    });}
    void present(AppRelease r){
        if(code<1){state.setText("无法识别本机版本，请重新打开应用");return;}
        boolean upgrade=r.code>code;
        if(r.code<code){state.setText(installed+" · 高于云端版本");return;}
        String title=upgrade?"发现新版 "+r.version:"已是最新版 "+r.version;
        state.setText(upgrade?installed+" · 可更新至 "+r.version:installed+" · 已是最新版");
        KeyraDialog dialog=new KeyraDialog(a);
        dialog.setTitle(title).setMessage(r.notes+(upgrade?
                "\n\n下载完成后检查驻车状态，由系统确认安装。更新期间钥匙监听会短暂中断，请随身带好原车钥匙。":""))
                .setNegativeButton(upgrade?"暂不更新":"知道了",null);
        if(upgrade)dialog.setPositiveButton("下载并校验",(d,w)->begin(r));
        dialog.show();
    }
    private void begin(AppRelease release){
        if(!visible())return;
        if(!a.getPackageManager().canRequestPackageInstalls()){
            state.setText("允许安装应用后，返回这里重新检查更新");
            new KeyraDialog(a).setTitle("需要安装权限")
                    .setMessage("请在系统设置中允许 Keyra 安装应用。只在你确认更新时使用。")
                    .setNegativeButton("取消",null).setPositiveButton("打开设置",(d,w)->{
                        try{a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:"+a.getPackageName())));}
                        catch(RuntimeException unavailable){state.setText("请在系统设置中允许 Keyra 安装应用");}
                    }).show();
            return;
        }
        work("正在下载…",id->{
            File file=AppRelease.download(a.getApplicationContext(),release,p->a.main.post(()->{
                if(id==epoch && running)state.setText(p<100?"正在下载 "+p+"%":"正在核验安装包…");
            }));
            a.main.post(()->{if(id==epoch && running)state.setText("正在检查 P 挡、车速和五门…");});
            boolean root=AccessMode.root(a);
            RootSensorBridge source=RootSensorBridge.openParking(a);
            try{
                if(source!=null)source.awaitParkingStart();
                long at=SystemClock.elapsedRealtime();
                String report=source==null?VehicleRead.parkingReport(a):source.parkingReport();
                ParkingCheck.require(report,SystemClock.elapsedRealtime()-at);
                return ()->install(file,root,at);
            }finally{if(source!=null)source.stop();}
        });
    }
    void install(File file,boolean root,long at){
        long elapsed=SystemClock.elapsedRealtime()-at;
        if(!visible() || !idle() || root!=AccessMode.root(a) || elapsed<0 || elapsed>ParkingCheck.FRESH_MS){
            state.setText("车况或操作状态已变化，请驻车后重试");return;
        }
        try{
            Intent install=new Intent(Intent.ACTION_VIEW).setDataAndType(UpdateFile.uri(file),UpdateFile.MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            a.startActivity(install);
            state.setText("已交给系统安装器，请核对安装结果");
        }catch(RuntimeException unavailable){state.setText("无法打开安装器，请检查系统安装权限");}
    }
}

package cn.keyra.community;

import android.app.AlertDialog;
import android.content.Intent;
import android.view.View;
import android.widget.*;

final class PowerPanel {
    final MainActivity a;
    final UpdatePanel updates;
    final Button adb,root,permission,apply,revert,read,release,authorizeAdb,micro,signal;
    final LinearLayout links;
    final TextView scope,status,auth,adbState,supplyHint;
    final TextView usbState,mediaState;
    final Button recover,mediaOff;
    boolean selected;
    PowerPanel(MainActivity owner,LinearLayout box){
        a=owner;selected=AccessMode.root(a);
        adb=a.button("ADB 权限",()->choose(false));root=a.button("ROOT 权限",()->choose(true));
        LinearLayout access=a.card(),power=a.card();
        a.put(box,access,a.wide?10:0,0);a.put(box,power,a.wide?13:0,16);
        a.put(access,a.text("权限管理",22,true),0,0);
        scope=a.text("",16,false);a.put(access,scope,0,10);
        auth=a.text("",16,false);a.put(access,auth,0,14);
        permission=a.button("",this::authorize);a.style(permission,true);a.put(access,permission,0,10);
        usbState=a.text("",15,false);a.put(access,usbState,0,12);
        recover=a.button("检查并恢复 USB",()->{
            if(a.busy || !a.resumed)return;
            a.current=null;
            a.openSetup();
            if(!a.busy)a.begin(false);
        });
        recover.setFilterTouchesWhenObscured(true);a.put(access,recover,0,8);
        LinearLayout shortcuts=a.row(a.narrow);a.put(access,shortcuts,0,10);
        signal=a.button("蓝牙感应设置",a::openSignal);a.put(shortcuts,signal,a.narrow?0:1,0);
        micro=a.button("主驾微动设置",()->a.tab(true));a.put(shortcuts,micro,a.narrow?0:1,8);
        links=shortcuts;
        adbState=a.text("",16,false);a.put(access,adbState,0,16);
        authorizeAdb=a.button("",()->a.adbCheck.toggle());a.put(access,authorizeAdb,0,8);
        updates=new UpdatePanel(a,power);
        a.put(power,a.text("多媒体保活",20,true),0,16);
        mediaState=a.text("",15,false);a.put(power,mediaState,0,6);
        mediaOff=a.button("关闭多媒体保活",()->{
            CarProbeService.disableMedia(a.prefs);
            a.refresh();
        });
        mediaOff.setFilterTouchesWhenObscured(true);
        a.put(power,mediaOff,0,8);
        a.put(power,a.text("ADB 供电保活",22,true),0,24);
        supplyHint=a.text("",16,false);a.put(power,supplyHint,0,10);
        status=a.text("",16,false);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);a.put(power,status,0,12);
        read=a.button("读取供电状态",()->run("STATUS"));a.put(power,read,0,10);
        release=a.button("关闭原有 ADB 开关",this::confirmRelease);a.put(power,release,0,10);
        apply=a.button("启用供电保活",()->confirm("APPLY"));a.put(power,apply,0,10);
        revert=a.button("回退供电保活",()->confirm("REVERT"));a.put(power,revert,0,10);
        a.put(power,a.text("启用后会尝试在开机时补设。锁车后的供电和耗电需实测。",15,false),0,14);
        resetSupply();refresh();
    }
    boolean supplyBusy(){return a.busy || a.adbCheck.running();}
    private boolean external;
    void resetSupply(){
        external=false;release.setVisibility(View.GONE);
        status.setText("正在检查普通 ADB 及供电状态…");
    }
    void showResult(String result){
        external="UNMANAGED".equals(result);
        release.setVisibility(external?View.VISIBLE:View.GONE);
        status.setText(UsbPower.describe(result));
        refresh();
    }
    void confirmRelease(){
        if(!external || supplyBusy())return;
        new KeyraDialog(a).destructive()
            .setTitle("关闭原有 ADB 开关？")
            .setMessage("旧版应用已不存在，无法确认是谁打开了系统开关。仅在驻车且确认其他功能不依赖它时继续。关闭可能影响运动检测和 USB 供电，不改 ROOT 模块，不自动重试。")
            .setNegativeButton("取消",null)
            .setPositiveButton("确认关闭",(d,w)->{
                if(a.powerPanel==this && external)run("RELEASE");
            }).show();
    }
    void choose(boolean value){
        if(a.busy)return;
        if(selected==value){a.openPower();return;}
        if(a.adbCheck.running())a.adbCheck.toggle();
        RestHistory.beforeOff(a,()->{
            AccessMode.select(a,value);selected=value;
            resetSupply();a.openPower();
        });
    }
    static String rootStatus(boolean ready,boolean active,String status){
        if(ready && active)return "已获取 ROOT 权限，微动无需 ADB。";
        return active?"ROOT 采集 · "+status:"尚未启动 ROOT 采集。";
    }
    void refresh(){
        updates.refresh();
        selected=AccessMode.root(a);a.segment(adb,!selected);a.segment(root,selected);
        for(Button b:new Button[]{adb,root,permission,signal,micro,authorizeAdb})a.enable(b,!a.busy);
        for(Button b:new Button[]{read,release})a.enable(b,!supplyBusy());
        for(Button b:new Button[]{apply,revert})a.enable(b,!supplyBusy() && !external);
        for(View v:new View[]{links,signal,micro,adbState,authorizeAdb})v.setVisibility(selected?View.VISIBLE:View.GONE);
        String action=a.adbCheck.running()?"取消 ADB 检查":"授权并检查 ADB 权限";
        permission.setText(selected?(CarProbeService.active?(RootSensorBridge.ready()?"查看 ROOT 采集状态":"重新检查 ROOT 采集"):"授权并启动 ROOT 采集"):action);
        a.enable(recover,!a.busy);
        usbState.setText((UsbGrantRecovery.status.isEmpty()?"USB 访问与 ADB 权限独立。":UsbGrantRecovery.status+"。")+
                (selected?"允许访问后核对并记住原板，启动时不主动弹窗。":"允许访问后用已授权的本机 ADB 尝试记住原板，无需 ROOT。"));
        boolean keeping=a.prefs.getBoolean(MediaKeeper.PREF,false);
        mediaOff.setVisibility(keeping?View.VISIBLE:View.GONE);
        a.enable(mediaOff,keeping && !BoardUpdate.installing);
        mediaState.setText((keeping?"已开启 · "+CarProbeService.mediaStatus():CarProbeService.mediaOffStatus())+
                "\n仅控制 Keyra 的 ACC 锁，USB 供电单独设置。");
        authorizeAdb.setText(action);
        auth.setText(selected?rootStatus(RootSensorBridge.ready(),CarProbeService.active,CarProbeService.sensorStatus):a.adbCheck.message());
        adbState.setText("USB 保活和尾号核对可用普通 ADB\n"+a.adbCheck.message());
        scope.setText(selected?"蓝牙感应和主驾微动共用 ROOT 车况采集，各自独立开启。":
            "支持原板绑定、USB 直连、蓝牙调参、供电和尾号核对。蓝牙感应和主驾微动需 ROOT 车况采集。");
        supplyHint.setText("通过普通 ADB 保留 USB 供电，可能推迟休眠。启用前会检查系统支持情况。");
    }
    void authorize(){
        if(a.busy)return;
        if(!selected){a.adbCheck.toggle();return;}
        if(CarProbeService.active){
            if(RootSensorBridge.ready())a.tab(true);else CarProbeService.retryCollector();
            return;
        }
        a.prefs.edit().putBoolean(CarProbeService.MANUAL_STOP,false).apply();
        try{a.startForegroundService(new Intent(a,CarProbeService.class));}
        catch(RuntimeException error){
            a.prefs.edit().putBoolean(CarProbeService.MANUAL_STOP,true).apply();
            Toast.makeText(a,"车机未允许启动采集服务",Toast.LENGTH_LONG).show();
        }
    }
    void confirm(String action){
        if(supplyBusy())return;
        String detail="APPLY".equals(action)?
            "通过普通 ADB 启用 USB 保电开关，并保存开机补设。会同时影响运动检测，可能推迟休眠并增加耗电。":
            "取消自动补设，并回退本应用启用的开关。若 ADB 不在线，将保留待回退状态。";
        new KeyraDialog(a)
            .setTitle("APPLY".equals(action)?"启用 ADB 供电保活？":"回退 ADB 供电保活？")
            .setMessage(detail).setNegativeButton("取消",null).setPositiveButton("确认",(d,w)->{if(a.powerPanel==this)run(action);}).show();
    }
    void run(String action){
        if(supplyBusy())return;
        if("RELEASE".equals(action) && (!external))return;
        a.adbCheck.invalidate();resetSupply();
        a.busy=true;a.refresh();status.setText("STATUS".equals(action)?"正在读取供电状态…":"正在执行并回读…");
        a.io.execute(()->{
            String result=UsbPower.run(a.getApplicationContext(),action);
            a.main.post(()->{if(a.isDestroyed())return;a.busy=false;a.refresh();a.powerPanel.showResult(result);});
        });
    }
}

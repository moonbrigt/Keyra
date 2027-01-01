package cn.keyra.community;

import android.app.AlertDialog;
import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Diagnostic only. All storage, parking reads and process creation stay off the UI thread. */
final class DarkPanel {
    final MainActivity a;
    final TextView status;
    final Button action;
    private DarkTrace record;
    private String failure="";
    private boolean pending,loading;
    private long next;
    private int revision=-1;

    DarkPanel(MainActivity host,LinearLayout into){
        a=host;
        a.put(into,a.text("黑屏微动测试",19,true),0,20);
        a.put(into,a.text("只记按压时间，不发车控。等待黑屏也计入 5 分钟。",15,false),0,6);
        status=a.text("正在读取上次记录…",16,false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setFontFeatureSettings("tnum");
        a.put(into,status,0,8);
        action=a.button("开始一次监听",this::choose);
        action.setFilterTouchesWhenObscured(true);
        action.setSingleLine(false);
        a.put(into,action,0,10);
    }
    private boolean visible(){
        return !a.isFinishing() && !a.isDestroyed() && a.resumed && a.handleTab
                && a.micro!=null && a.micro.dark==this && AccessMode.root(a);
    }
    private boolean eligible(){
        return visible() && AccessMode.ready(a) && !a.busy && !a.air && a.current!=null
                && a.current.id.equals(a.bound()) && !BoardUpdate.installing && !CarProbeService.pressPending()
                && !a.prefs.getBoolean(CarProbeService.MANUAL_STOP,false);
    }
    void refresh(){
        if(!visible())return;
        long now=SystemClock.elapsedRealtime();
        if(!loading && !pending && (record==null || revision!=DarkWatch.version() || record.active() && now>=next)){
            loading=true;
            reload(null);
        }
        render();
    }
    private void reload(String message){
        Context app=a.getApplicationContext();
        DarkWatch.IO.execute(()->{
            int version=DarkWatch.version();
            DarkTrace r=DarkWatch.load(app);
            a.main.post(()->{
                if(a.isDestroyed() || a.micro.dark!=this)return;
                loading=false;
                if(message!=null){failure=message;pending=false;}
                if(version==DarkWatch.version()){
                    revision=version;
                    next=SystemClock.elapsedRealtime()+900;
                    show(r);
                }
            });
        });
    }
    void show(DarkTrace r){record=r;render();}
    private void render(){
        boolean active=record!=null && record.active();
        a.enable(action,!pending && record!=null && (active || eligible()));
        String caption=pending?"处理中…":active?"取消本次监听":"开始一次监听";
        if(!caption.contentEquals(action.getText()))action.setText(caption);
        String msg=record==null?"正在读取上次记录…":record.label();
        if(!active && !eligible())msg+="\n请连接已绑定的 C3，启动 ROOT 监听。";
        if(!failure.isEmpty())msg=failure+"\n"+msg;
        if(!msg.contentEquals(status.getText()))status.setText(msg);
    }
    private void choose(){
        if(!visible() || record==null || pending)return;
        if(record.active()){
            pending=true;render();
            DarkWatch.cancel(a);
            reload("");return;
        }
        if(!eligible())return;
        String board=a.bound();
        int version=DarkWatch.version();
        AlertDialog d=new KeyraDialog(a).setTitle("开始一次黑屏监听？")
            .setMessage("P 挡停稳，关好五门。黑屏后再按主驾把手，亮屏或满 5 分钟即结束。"
                +"\n\n使用 ROOT，可能增加耗电。本机只留最近一轮，最多 "+DarkTrace.MAX_PRESSES+" 次。不亮屏，原有联动照常。")
            .setNegativeButton("取消",null)
            .setPositiveButton("开始监听",(dialog,which)->{
                if(!eligible() || pending || record.active() || !board.equals(a.bound())
                        || !((android.app.Dialog)dialog).getWindow().getDecorView().hasWindowFocus())return;
                pending=true;failure="";render();
                long requested=SystemClock.elapsedRealtime();
                Context app=a.getApplicationContext();
                DarkWatch.IO.execute(()->{
                    String message;
                    try{message=DarkWatch.start(app,board,version,requested);}
                    catch(RuntimeException e){message="未能启动，请检查监听状态。";}
                    reload(message);
                });
            }).show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
    }
}

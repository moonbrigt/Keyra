package cn.keyra.community;

import android.os.SystemClock;
import android.view.View;
import android.widget.*;
import java.io.IOException;

/** Controls always describe the result, including an unconfirmed USB transition. */
final class ModePanel {
    final MainActivity a;
    final TextView state,note;
    final Button log,stay,resume,verify;
    private final int boot;
    private String result="";
    private long checked;
    ModePanel(MainActivity host,LinearLayout body,boolean stack){
        a=host;
        boot=android.provider.Settings.Global.getInt(a.getContentResolver(),"boot_count",-1);
        state=a.text("",17,true);
        a.put(body,state,0,10);
        LinearLayout line=a.row(stack);a.put(body,line,0,8);
        log=a.button("仅记录演练",()->confirm(DrivePause.LOG));
        stay=a.button("临时驻留",()->confirm(DrivePause.STAY));
        resume=a.button("恢复正常联动",()->confirm(DrivePause.NORMAL));
        verify=a.button("核验门锁状态",this::read);
        a.put(line,log,stack?0:1,0);a.put(line,stay,stack?0:1,8);
        a.put(line,resume,stack?0:1,0);
        a.put(body,verify,0,8);
        note=a.text("",15,false);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(body,note,0,5);
        for(Button button:new Button[]{log,stay,resume,verify})button.setFilterTouchesWhenObscured(true);
    }
    private boolean linked(){
        return a.current!=null && a.current.id.equals(a.bound()) && !a.air &&
                CarProbeService.active && AccessMode.ready(a);
    }
    void refresh(){
        long now=SystemClock.elapsedRealtime();
        boolean off=DrivePause.active(a.prefs);
        state.setText(DrivePause.status(a.prefs,boot,now,System.currentTimeMillis()));
        log.setVisibility(off?View.GONE:View.VISIBLE);stay.setVisibility(log.getVisibility());
        resume.setVisibility(off?View.VISIBLE:View.GONE);
        boolean ready=linked() && !a.busy && !DrivePause.busy() && !CarProbeService.pressPending();
        a.enable(log,ready);a.enable(stay,ready);a.enable(resume,ready);
        a.enable(verify,!a.busy && AccessMode.ready(a));
        note.setText(!result.isEmpty() && now>=checked && now-checked<20000?result:
                !linked()?"请接入已绑定的 C3，启动 ROOT 监听。":
                off?"多媒体保活不受影响。退出后不补发旧动作。":"核验只读取五门锁态，不发送开关锁指令。");
    }
    void confirm(int mode){
        if(a.busy || !linked())return;
        int[] durations={10,30,60,120};
        int[] selected={1};
        String board=a.bound();
        int before=DrivePause.get(a.prefs);
        KeyraDialog dialog=new KeyraDialog(a);
        dialog.setTitle(mode==DrivePause.NORMAL?"恢复正常联动？":mode==DrivePause.LOG?"开启仅记录演练？":"临时驻留 · 离车请手动锁车");
        if(mode==DrivePause.STAY)
            dialog.setSingleChoiceItems(new String[]{"10 分钟","30 分钟","60 分钟","120 分钟"},1,(d,i)->selected[0]=i);
        else dialog.setMessage(mode==DrivePause.LOG?
                "只记录靠近、远离和主驾微动的判断。不会解锁、锁车、下电或关窗，直到手动恢复。离车请手动锁车。":
                "继续使用原来的感应和微动设置。不会补发旧动作，远离锁车会等待手机重新靠近。");
        dialog.setNegativeButton("取消",null).setPositiveButton(mode==DrivePause.STAY?"暂停联动":mode==DrivePause.LOG?"开始演练":"恢复联动",
                (d,w)->{
                    if(a.resumed && a.signalTab && linked() && board.equals(a.bound()) && before==DrivePause.get(a.prefs))
                        set(mode,mode==DrivePause.STAY?durations[selected[0]]:0);
                });
        dialog.show();
    }
    private void set(int mode,int minutes){
        if(a.busy)return;
        CarProbeService service=CarProbeService.current();
        if(service==null)return;
        a.busy=true;result="正在核对驻车状态和原板…";checked=SystemClock.elapsedRealtime();a.refresh();
        a.io.execute(()->{
            String out;
            try{
                if(!a.resumed || !a.signalTab)throw new IOException("已离开页面，未切换");
                DrivePause.change(service,mode,minutes,false);
                out=mode==DrivePause.NORMAL?"已恢复，等待新信号。":"已暂停实际联动。多媒体保活保持原设置。";
            }catch(IOException e){out=e.getMessage();}
            catch(Exception problem){out="请核对 USB 和 C3 状态";}
            done(out);
        });
    }
    private void read(){
        if(a.busy)return;
        a.busy=true;result="正在两次读取五门锁态…";checked=SystemClock.elapsedRealtime();a.refresh();
        a.io.execute(()->{
            try{
                String value=DoorProof.check(a);
                ActionLog.note(a.prefs,a.bound(),"门锁核验",0,ActionLog.SKIP,value+" · 只读检查");
                done("刚才核验 · "+value);
            }catch(Exception e){done("锁态读取失败，请核实车况权限");}
        });
    }
    private void done(String value){
        a.main.post(()->{
            if(a.isDestroyed())return;
            a.busy=false;result=value==null?"操作未确认":value;checked=SystemClock.elapsedRealtime();a.refresh();
        });
    }
}

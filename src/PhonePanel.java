package cn.keyra.community;

import android.app.AlertDialog;
import android.widget.EditText;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import static cn.keyra.community.PhonePair.Action;
import static cn.keyra.community.PhonePair.Result;

/** Local USB pairing with the phone's system Bluetooth settings. */
final class PhonePanel {
    interface Transport {
        Result exchange(PhonePair task,String board,Action action,String displayed,int generation)throws IOException;
    }
    Transport transport=this::transfer;
    final MainActivity a;
    final LinearLayout body,keyBox,rows;
    final TextView count;
    private AlertDialog dialog;
    private String rendered="";
    final Button[] rename=new Button[5],unlink=new Button[5];
    final TextView state,device,number,hint,key,keyHint,timer;
    final Button open,confirm,cancel,check,vehicle;
    final KeyPanel keys;
    final Runnable poll=()->run(Action.POLL);
    private volatile int generation;
    private PhonePair session;
    private RootSensorBridge pairingParking;
    private String board="";
    private Result last;
    private String problem="";
    private boolean working,ownsBusy,protectedWindow,observing;
    private Action queued;

    PhonePanel(MainActivity a,LinearLayout left,LinearLayout right){
        this.a=a;body=right;
        keyBox=a.row(true);a.put(left,keyBox,0,14);
        View divider=new View(a);a.appearance.divider(divider);
        keyBox.addView(divider,new LinearLayout.LayoutParams(-1,a.dp(1)));
        a.put(keyBox,a.text("车辆钥匙",19,true),0,14);
        key=a.text("",17,true);a.put(keyBox,key,0,8);
        keyHint=a.text("",15,false);a.put(keyBox,keyHint,0,6);
        vehicle=a.button("前往连接检查",()->a.tab(false));a.put(keyBox,vehicle,0,12);
        LinearLayout header=a.row(a.narrow);a.put(body,header,0,0);
        a.put(header,a.text("手机蓝牙配对",21,true),a.narrow?0:1,0);
        timer=a.text("",15,false);a.put(header,timer,0,6);
        count=a.text("",18,true);a.put(body,count,0,14);
        state=a.text("",18,true);state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(body,state,0,6);
        device=a.text("",20,true);a.put(body,device,0,10);
        number=a.text("",36,true);number.setLetterSpacing(.14f);number.setSaveEnabled(false);
        number.setGravity(android.view.Gravity.CENTER);a.appearance.bar(number);
        number.setPadding(a.dp(6),a.dp(10),a.dp(6),a.dp(10));a.put(body,number,0,14);
        hint=a.text("",16,false);a.put(body,hint,0,10);
        check=a.button("刷新配对和钥匙状态",()->run(Action.CHECK));
        open=a.button("添加手机",()->run(Action.OPEN));
        confirm=a.button("数字一致，确认配对",()->run(Action.CONFIRM));
        cancel=a.button("取消配对",()->run(Action.CANCEL));
        for(Button b:new Button[]{confirm,cancel,open})a.put(body,b,0,12);
        rows=a.row(true);a.put(body,rows,0,6);
        a.put(body,check,0,12);
        open.setFilterTouchesWhenObscured(true);confirm.setFilterTouchesWhenObscured(true);
        a.style(open,true);a.style(confirm,true);
        a.put(body,a.text("配对仅绑定手机，不会添加车辆钥匙或改变微动设置。",14,false),0,16);
        keys=new KeyPanel(a,keyBox);
    }
    boolean matched(){
        return a.setupTab && !a.air && a.current!=null && a.current.id.equals(a.bound());
    }
    boolean advertisingRetry(){
        return matched() && last!=null && !last.waiting() && !working && last.status.advertisingRetry();
    }
    private void protect(boolean on){
        if(on==protectedWindow)return;
        protectedWindow=on;
        if(on)a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    void reset(boolean stop){resetPhone(stop);keys.reset(stop);}
    private synchronized void releaseParking(){
        if(pairingParking!=null)pairingParking.stop();
        pairingParking=null;
    }
    private void resetPhone(boolean stop){
        ++generation;a.main.removeCallbacks(poll);
        releaseParking();
        if(dialog!=null){dialog.dismiss();dialog=null;}
        PhonePair old=session;String bound=board;
        boolean cancelOld=stop && old!=null && ownsBusy;
        last=null;problem="";queued=null;working=observing=false;session=null;board="";
        if(ownsBusy)a.busy=false;
        ownsBusy=false;
        number.setText("");number.setVisibility(View.GONE);protect(false);
        if(cancelOld && !a.io.isShutdown())a.io.execute(()->{
            try{transport.exchange(old,bound,Action.CANCEL,null,-1);}catch(Exception ignored){
                // The board also closes its own 110-second window. Never resend a confirmation.
            }
        });
    }
    void inspect(){
        if(matched() && !a.busy)run(Action.CHECK);
    }
    // Piggyback on the visible USB page timer. Never reopen a pairing session.
    void observe(){
        if(last==null && !observing && dialog==null){inspect();return;}
        if(observing || !matched() || a.busy || dialog!=null || last==null || last.status.phones==null)return;
        int ticket=generation;
        String bound=board;
        observing=true;
        a.io.execute(()->{
            Result result=null;
            try{result=transport.exchange(new PhonePair(bound),bound,Action.CHECK,null,ticket);}
            catch(IOException ignored){/* AutoReader handles a missing USB device. */}
            final Result fresh=result;
            a.main.post(()->{
                if(ticket!=generation)return;
                observing=false;
                if(a.phone!=this || !matched() || a.busy || dialog!=null || last==null || fresh==null)return;
                CarSession old=last.status,next=fresh.status;
                PhoneList x=old.phones,y=next.phones;
                if(y==null || !old.board.equals(next.board)){resetPhone(false);refresh();return;}
                if(!x.version.equals(y.version) || x.active!=y.active || !x.phase.equals(y.phase)
                        || !old.phone.equals(next.phone) || old.pairStatus!=next.pairStatus || old.key!=next.key || !old.state.equals(next.state)){
                    last=fresh;refresh();
                }
            });
        });
    }
    private static void show(View view,boolean visible){view.setVisibility(visible?View.VISIBLE:View.GONE);}
    private String label(PhoneList list,int i){
        String nick=a.prefs.getString(list.pref(board,i),"");
        return "手机 "+i+(nick.isEmpty()?"":" · "+nick);
    }
    private boolean valid(Result captured){
        return matched() && a.phone==this && !a.busy && last==captured &&
                board.equals(a.bound()) && !a.isFinishing() && !a.isDestroyed();
    }
    private void edit(Result captured,int i,boolean deleting){
        if(!valid(captured) || dialog!=null || (deleting && !captured.canManage()))return;
        PhoneList list=captured.status.phones;
        String pref=list.pref(board,i);
        AlertDialog.Builder b=(deleting?new KeyraDialog(a).destructive():new KeyraDialog(a)).setNegativeButton("取消",null);
        if(deleting){
            b.setTitle("解除"+label(list,i)+"的绑定？")
             .setMessage("仅移除这部手机的 C3 授权"+(list.active==i?"，并断开它的连接":"")+
                    "。其他手机、车辆钥匙和阈值保留。确认后还需短按 C3 的 BOOT 键。")
             .setPositiveButton("继续解除",(d,w)->{if(valid(captured))run(Action.REMOVE,i);});
        }else{
            EditText input=new EditText(b.getContext());
            input.setSingleLine();input.setSaveEnabled(false);input.setHint("仅保存在这台车机，最多 16 个字");
            input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(16)});
            input.setText(a.prefs.getString(pref,""));input.selectAll();
            b.setTitle("备注手机 "+i).setView(input).setPositiveButton("保存",(d,w)->{
                if(!valid(captured))return;
                String value=input.getText().toString().replaceAll("[\\p{Cc}\\p{Cf}]","").trim();
                if(value.isEmpty())a.prefs.edit().remove(pref).apply();
                else a.prefs.edit().putString(pref,value).apply();
                rendered="";refresh();
            });
        }
        AlertDialog shown=b.create();dialog=shown;
        shown.setOnDismissListener(d->{if(dialog==shown)dialog=null;});
        shown.show();
    }
    private void roster(Result r,boolean linked){
        PhoneList list=r==null?null:r.status.phones;
        count.setText(r==null?"正在核对手机数量":list==null?"已绑定 "+(r.status.paired?1:0)+" 部 · 旧版固件":
                "UNCERTAIN".equals(list.phase)?"绑定数量待核实":"已绑定 "+list.count+" / 4 部");
        show(count,r!=null);
        boolean visible=list!=null && list.count>0 && !r.waiting() && !"UNCERTAIN".equals(list.phase);
        show(rows,visible);
        if(!visible){rendered="";rows.removeAllViews();return;}
        String signature=board+list.version+list.active+r.status.phone+(linked && !a.busy)+r.canManage();
        if(signature.equals(rendered))return;
        rendered=signature;rows.removeAllViews();
        for(int i=1;i<=4;i++)if(list.has(i)){
            final int slot=i;
            LinearLayout row=a.row(a.narrow);a.put(rows,row,0,10);
            LinearLayout title=a.row(true);a.put(row,title,a.narrow?0:1,0);
            a.put(title,a.text(label(list,i),17,true),0,0);
            a.put(title,a.text(list.active!=i?"未连接":"KNOWN_LINK".equals(r.status.phone)?"当前安全回连":"已配对，待回连",14,false),0,2);
            LinearLayout actions=a.row(false);a.put(row,actions,0,6);
            rename[i]=a.button("备注",()->edit(last,slot,false));
            unlink[i]=a.button("解除",()->edit(last,slot,true));
            rename[i].setContentDescription("备注"+label(list,i));
            unlink[i].setContentDescription("解除"+label(list,i)+"绑定");
            a.put(actions,rename[i],a.narrow?1:0,0);a.put(actions,unlink[i],a.narrow?1:0,8);
            a.enable(rename[i],linked && !a.busy);
            a.enable(unlink[i],linked && !a.busy && r.canManage());
        }
    }
    void refresh(){
        show(body,a.setupTab);show(keyBox,a.setupTab);
        if(!a.setupTab)return;
        boolean linked=matched();
        if(!board.isEmpty() && (!linked || !board.equals(a.bound())))reset(true);
        Result r=last;
        boolean active=r!=null && r.waiting(),compare=active && r.compare();
        long seconds=active?Math.max(0,(r.end-SystemClock.elapsedRealtime()+999)/1000):0;
        roster(r,linked);
        show(timer,active);timer.setText(seconds+" 秒");
        String title=!problem.isEmpty()?problem:working && !active?"正在读取 C3…":
                r==null?"等待检查":r.phoneTitle();
        if(!title.contentEquals(state.getText()))state.setText(title);
        show(device,r!=null);device.setText(r==null?"":r.status.board);
        show(number,compare);number.setText(compare?r.number:"");
        String help=a.current==null?"先用 USB 数据线连接 C3，读取板号。":
                !linked?"请核对板号，绑定当前 C3 后即可检查。":"请刷新状态，确认板上是否已有手机绑定。";
        hint.setText(r==null?help:r.hint());
        show(check,!active);a.enable(check,linked && !a.busy);
        open.setText(r!=null && r.status.directPair()?"配对手机":"添加手机");
        a.enable(open,linked && !a.busy && r!=null && r.canStart());
        show(confirm,compare);a.enable(confirm,compare && seconds>0 && queued==null);
        cancel.setText(active && r.status.phones!=null?"取消操作":"取消配对");
        show(cancel,active && r.canStop());a.enable(cancel,active && queued==null);
        boolean saved=r!=null && r.status.key,broken=r!=null && "KEY_STORAGE_ERROR".equals(r.status.state);
        key.setText(r==null?"等待检查":saved?"C3 已保存车辆钥匙":broken?"无法读取车辆钥匙":"C3 未配置车辆钥匙");
        keyHint.setText(r==null?"从板上读取保存状态，不连接车辆。":
                r.status.ready()?"上次检查时车辆已通过认证，请先断开车辆再测微动。":
                "AUTH_REJECTED".equals(r.status.state)?"上次认证被车辆拒绝，请核对车辆和授权。":
                saved?"仅确认已保存。需驻车后单独连接，才能验证车辆是否接受。":
                broken?"请保留原板，联系安装方检查。":"配对手机不会自动添加车辆钥匙。");
        show(vehicle,saved && !active);a.enable(vehicle,linked && !a.busy);
        keys.refresh();
    }

    // On a fresh install the main listener may not exist yet. Start the existing
    // read-only parking collector outside the USB lock, only in selected ROOT mode.
    private RootSensorBridge parkingFor(PhonePair task,Action action,int ticket)throws IOException{
        if(ticket<0 || action==Action.CHECK || action==Action.CANCEL || !task.managed())return null;
        boolean cold=(action==Action.OPEN || action==Action.REMOVE) && !AccessMode.ready(a) &&
                AccessMode.root(a) && VehicleRead.directStopped(a)==null;
        synchronized(this){
            if(ticket!=generation)throw new IOException("配对页面已变化");
            if(cold)pairingParking=RootSensorBridge.openParking(a);
            return pairingParking;
        }
    }
    private Result transfer(PhonePair task,String bound,Action action,String code,int ticket)throws IOException{
        RootSensorBridge parking=parkingFor(task,action,ticket);
        if(parking!=null && (action==Action.OPEN || action==Action.REMOVE))parking.awaitParkingStart();
        synchronized(BoardLink.Usb.LOCK){
            UsbManager manager=a.getSystemService(UsbManager.class);
            try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                return task.step(line->{
                    if((ticket!=-1 && ticket!=generation) || !bound.equals(a.bound()))throw new IOException("配对页面或绑定已变化");
                    if((line.startsWith("KPH PAIR ") || line.startsWith("KPH ADD ") || line.startsWith("KPH REMOVE ") ||
                            line.startsWith("KPH APPLY ") || (task.managed() && line.startsWith("KC3 YES "))) &&
                            !VehicleRead.stopped(a,parking))throw new IOException("未确认 P 挡和零速，请驻车并核对车况权限后重试");
                    if((ticket!=-1 && ticket!=generation) || !bound.equals(a.bound()))throw new IOException("配对页面或绑定已变化");
                    return usb.exchange(line);
                },action,code,SystemClock.elapsedRealtime());
            }
        }
    }
    void run(Action action){run(action,0);}
    private void run(Action action,int remove){
        if(!matched() || a.phone!=this || a.isFinishing() || a.isDestroyed())return;
        boolean start=action==Action.CHECK || action==Action.OPEN || action==Action.REMOVE;
        if(start){
            if(a.busy || (action==Action.OPEN && (last==null || !last.canStart())))return;
            if(action==Action.REMOVE && (last==null || !last.canManage() || !last.status.phones.has(remove)))return;
            PhoneList prior=action==Action.CHECK?null:last.status.phones;
            resetPhone(false);board=a.bound();session=new PhonePair(board,prior,remove);
            a.busy=ownsBusy=true;protect(action!=Action.CHECK);
        }else{
            if(!ownsBusy || last==null || !last.waiting())return;
            if(action==Action.CONFIRM && !last.compare())return;
            if(action==Action.CANCEL && !last.canStop())return;
            if(working){
                if(action!=Action.POLL && queued==null){queued=action;refresh();}
                return;
            }
        }
        a.main.removeCallbacks(poll);
        final int ticket=generation;
        final PhonePair task=session;
        final String displayed=last==null?null:last.number,bound=board;
        working=true;
        if(action==Action.CONFIRM || action==Action.CANCEL)queued=action;
        if(start)a.refresh();else refresh();
        a.io.execute(()->{
            try{
                Result result=transport.exchange(task,bound,action,displayed,ticket);
                a.main.post(()->done(ticket,action,result,""));
            }catch(Exception e){
                String reason=e instanceof IOException?e.getMessage():"USB 状态异常，请重新读取板号";
                a.main.post(()->done(ticket,action,null,reason));
            }
        });
    }
    private void done(int ticket,Action action,Result value,String error){
        if(ticket!=generation || a.phone!=this || a.isDestroyed())return;
        if(!matched()){reset(true);a.refresh();return;}
        Action pending=action==Action.POLL?queued:null;
        String oldNumber=last==null?null:last.number;
        queued=null;working=false;
        if(value==null){
            resetPhone(true);problem=error;a.refresh();return;
        }
        last=value;
        if(!value.waiting()){
            releaseParking();
            if("REMOVED".equals(value.phase))a.prefs.edit().remove(session.oldLabel()).apply();
            a.busy=ownsBusy=false;session=null;a.refresh();protect(false);return;
        }
        refresh();
        if(pending==Action.CANCEL && value.canStop()){run(Action.CANCEL);return;}
        if(pending==Action.CONFIRM && value.compare() && value.number.equals(oldNumber)){run(Action.CONFIRM);return;}
        a.main.postDelayed(poll,650);
    }
}

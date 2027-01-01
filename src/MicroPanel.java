package cn.keyra.community;

import android.os.SystemClock;
import android.widget.*;

final class MicroPanel {
    final MainActivity a;
    final LinearLayout pair;
    final Switch unlock,lock,power,prepare,media;
    final TextView mediaNote;
    private long usbReplyAt=-1;
    final TextView prepNote;
    final TextView state,report,help,live;
    final Button query,timing,history,comparison;
    final Button link;
    final Button off;
    final DarkPanel dark;
    int bits;
    boolean changing,reading;
    long sampled=-1;

    MicroPanel(MainActivity host,LinearLayout box,LinearLayout pair){
        this.a=host;this.pair=pair;
        bits=Micro.options(a.prefs.getInt(CarProbeService.OPTIONS,0));
        boolean stack=a.narrow || a.getResources().getConfiguration().fontScale>1.2f;
        LinearLayout heading=a.row(stack);heading.setGravity(android.view.Gravity.CENTER_VERTICAL);
        a.put(heading,a.text("C3 微动联动",21,true),stack?0:1,0);
        history=a.button("微动开关锁记录",()->ActionHistory.HANDLE.show(a));
        comparison=a.button("蓝牙对照",()->PassivePanel.show(a));
        a.put(heading,history,0,8);a.put(heading,comparison,0,8);a.put(box,heading,0,0);
        help=a.text("",15,false);a.put(box,help,0,6);
        unlock=toggle(box,"微动解锁",Micro.UNLOCK);
        lock=toggle(box,"微动锁车",Micro.LOCK);
        power=toggle(box,"锁车后整车下电",Micro.OFF);
        prepare=ActionSwitch.create(a,"微动常驻待命");
        prepare.setOnCheckedChangeListener((v,on)->{
            if(changing)return;
            if(on && (!canPrepare() || !a.autoReader.prep)){refresh();return;}
            a.prefs.edit().putBoolean(MicroPrep.PREF,on).apply();
            MicroPrep.status="";refresh();
        });
        a.put(box,prepare,0,0);
        prepNote=a.text("",15,false);a.put(box,prepNote,0,0);
        media=ActionSwitch.create(a,"多媒体保活");
        media.setFilterTouchesWhenObscured(true);
        media.setOnCheckedChangeListener((button,checked)->{
            if(changing)return;
            if(!checked)CarProbeService.disableMedia(a.prefs);
            else if(canKeepMedia())a.prefs.edit().putBoolean(MediaKeeper.PREF,true).apply();
            refresh();
        });
        a.put(box,media,0,8);
        mediaNote=a.text("",15,false);
        mediaNote.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(box,mediaNote,0,0);
        link=a.button("开启联动",this::toggleBridge);a.put(box,link,0,8);
        a.put(box,a.button("查看判断条件",this::criteria),0,8);
        a.put(box,a.text("车况回读",19,true),0,18);
        live=a.text("正在获取车况…",16,false);a.put(pair,live,0,10);
        dark=new DarkPanel(a,pair);
        state=a.text("可手动检查联动握手",16,false);a.put(box,state,0,6);
        query=a.button("检查 C3 与车况",this::read);a.put(box,query,0,10);
        off=a.button("整车下电",this::powerOff);a.put(box,off,0,10);
        report=a.text("",15,false);a.put(box,report,0,10);
        timing=a.button("查看微动耗时",this::showTiming);a.put(box,timing,0,10);
    }

    void showLive(String vehicle,CarSession session){
        usbReplyAt=session!=null?SystemClock.elapsedRealtime():-1;
        String text=vehicle==null?"车况暂不可用":vehicle;
        if(session!=null)text+=" · "+session.microStatus();
        if(android.text.TextUtils.equals(live.getText(),text))return;
        android.text.SpannableString display=new android.text.SpannableString(text);
        int first=text.indexOf('\n');
        if(first>0)display.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                0,first,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        live.setText(display);
    }

    Switch toggle(LinearLayout container,String name,int bit){
        Switch v=ActionSwitch.create(a,name);
        v.setOnCheckedChangeListener((button,checked)->{
            if(changing || !AccessMode.root(a))return;
            bits=Micro.options(checked?bits|bit:bits&~bit);
            if(!a.bound().isEmpty()){
                a.prefs.edit().putInt(CarProbeService.OPTIONS,bits).putBoolean(CarProbeService.LIVE,false)
                    .putInt(CarProbeService.GENERATION,a.prefs.getInt(CarProbeService.GENERATION,0)+1).apply();
                CarProbeService.observation="选项已更新，联动已关闭";CarProbeService.observedAt=-1;
            }
            refresh();
        });
        a.put(container,v,0,0);return v;
    }

    void reset(){usbReplyAt=-1;bits=0;sampled=-1;state.setText("尚未读取车况");}
    void arm(boolean on){
        if(on && !AccessMode.ready(a))return;
        a.prefs.edit().putBoolean(CarProbeService.LIVE,on)
            .putInt(CarProbeService.GENERATION,a.prefs.getInt(CarProbeService.GENERATION,0)+1).apply();
        CarProbeService.last=on?"已开启，等待主驾实际按压":"联动已关闭，已发出的动作无法撤回";
        CarProbeService.observation="等待按压";CarProbeService.observedAt=-1;refresh();
    }
    void toggleBridge(){
        if(!AccessMode.root(a))return;
        if(a.prefs.getBoolean(CarProbeService.LIVE,false)){arm(false);return;}
        if(!AccessMode.ready(a) || a.bound().isEmpty() || bits==0 || a.air || a.current==null || !a.bound().equals(a.current.id))return;
        new KeyraDialog(a)
            .setTitle("允许按压触发 C3 蓝牙钥匙？")
            .setMessage("按压后须取得当前安全回连手机的新信号读数。微动锁车和解锁不检查距离，手机隔墙也可能被他人按把手解锁。开启“锁车后整车下电”时，会先确认五门闭锁，再复核驻车条件并请求下电。请驻车并随身带好原车钥匙。")
            .setNegativeButton("取消",null).setPositiveButton("开启联动",(d,w)->arm(true)).show();
    }
    boolean canPrepare(){
        return bits!=0 && a.prefs.getBoolean(CarProbeService.LIVE,false) && AccessMode.ready(a)
                && !a.air && a.current!=null && a.current.id.equals(a.bound());
    }
    private boolean canKeepMedia(){
        return !a.busy && !a.air && AccessMode.ready(a) && a.current!=null
                && !a.bound().isEmpty() && a.bound().equals(a.current.id)
                && !a.prefs.getBoolean(CarProbeService.MANUAL_STOP,false);
    }
    String mediaText(long now){
        if(!media.isChecked())return CarProbeService.mediaOffStatus()+
                (canKeepMedia()?"。开启后熄火仍耗电。":"。开启需 ROOT 监听和已绑定的原板。")+
                "\nUSB 供电和其他应用可能仍在运行，车机由系统决定何时休眠。";
        if(!MediaKeeper.wanted(a.prefs) || !CarProbeService.active)return "已开启，监听停止期间暂停保活。";
        boolean usb=usbReplyAt>=0 && now>=usbReplyAt && now-usbReplyAt<5500 &&
                !a.air && a.current!=null && a.bound().equals(a.current.id);
        return CarProbeService.mediaStatus()+(usb?" · USB 已应答":" · 等待 USB 应答")+
                "\n无需哨兵。熄火后持续耗电，关闭仅释放 Keyra 的锁。";
    }
    void refresh(){
        dark.refresh();
        changing=true;
        unlock.setChecked((bits&Micro.UNLOCK)!=0);lock.setChecked((bits&Micro.LOCK)!=0);
        power.setEnabled(lock.isChecked());power.setAlpha(lock.isChecked()?1f:.55f);
        power.setChecked((bits&Micro.OFF)!=0);
        boolean selected=a.prefs.getBoolean(MicroPrep.PREF,false);
        prepare.setChecked(selected);
        boolean usable=canPrepare() && a.autoReader.prep;
        a.enable(prepare,!a.busy && (selected || usable));
        String hint=selected && usable?(MicroPrep.status.isEmpty()?"等待手机安全回连":MicroPrep.status):
                !canPrepare()?"需启用微动联动并连接已绑定的 C3":
                !a.autoReader.prep?"需配套 C3 0.6.14 或更新版":"手机回连后为微动提前认证，配套新版可与靠近解锁共用";
        prepNote.setText(hint+"。按把手才触发微动，可能增加耗电。");
        media.setChecked(a.prefs.getBoolean(MediaKeeper.PREF,false));
        a.enable(media,media.isChecked() || canKeepMedia());
        String mediaState=mediaText(SystemClock.elapsedRealtime());
        if(!android.text.TextUtils.equals(mediaNote.getText(),mediaState))mediaNote.setText(mediaState);
        changing=false;
        boolean armed=a.prefs.getBoolean(CarProbeService.LIVE,false);
        boolean same=AccessMode.ready(a) && !a.bound().isEmpty() && a.current!=null && !a.air && a.bound().equals(a.current.id);
        link.setText(armed?"关闭微动联动":"开启微动联动");
        a.enable(link,armed || (same && bits!=0 && !a.busy));
        a.enable(off,same && !a.busy);
        a.enable(query,AccessMode.ready(a) && !a.busy && !reading);
        if(!Boolean.valueOf(armed).equals(link.getTag())){a.style(link,!armed);link.setTag(armed);}
        help.setText("ROOT 权限 · "+(armed?(!CarProbeService.active?"联动已选，监听未启动。请点「启动监听」。":
                !AccessMode.ready(a)?"联动已选，等待 ROOT 采集就绪。":"联动开关已开启，修改选项会关闭联动。"):
                !AccessMode.ready(a)?"请在权限供电页授权并启动 ROOT 采集。":same?"当前只核验。确认开启后由 C3 处理按压。":"先用 USB 读取并绑定 C3。")+
            (power.isChecked()?"锁车回读后再请求下电；电源状态连续确认后才显示完成。":""));
        long now=SystemClock.elapsedRealtime();
        if(sampled>=0 && now-sampled>2000){sampled=-1;state.setText("上次读取  ·  "+state.getText());}
        boolean history=CarProbeService.observedAt>=0 && now-CarProbeService.observedAt>2000;
        PressTiming event=CarProbeService.lastTiming;
        timing.setVisibility(event==null?android.view.View.GONE:android.view.View.VISIBLE);
        if(event!=null && timing.getTag()!=event){timing.setText(event.title());timing.setTag(event);}
        if(event==null)timing.setTag(null);
        report.setText((history?"上次记录  ·  ":"")+CarProbeService.observation);
    }

    String checkBoard(String expected){
        if(expected.isEmpty())return "请先绑定 C3";
        synchronized(BoardLink.Usb.LOCK){
            android.hardware.usb.UsbManager m=a.getSystemService(android.hardware.usb.UsbManager.class);
            try(BoardLink.Usb usb=new BoardLink.Usb(m,BoardLink.find(m))){
                String response=usb.exchange("KHB?");
                String prefix="KHB "+expected+" ";
                if(!response.startsWith(prefix))return "板号与绑定不符";
                String status=HandleEvent.describe(response.substring(prefix.length()));
                // Challenge only. Never submit a vehicle report or start authentication here.
                try{
                    boolean compact=CarSession.parse(usb.exchange("KCAR?",360)).stateOnly;
                    PowerEvent.ticket(expected,usb.exchange(PowerEvent.request("KHM2? PRESS",compact)));
                    return status+(compact?" · 联动握手通过，无需比对车架号":" · 旧版联动握手通过，仍需比对车架号");
                }
                catch(java.io.IOException missing){return status+" · 微动信号检查未就绪，请核对 C3 0.6.5 或更新版";}
            }catch(Exception error){return "未收到 C3 联动状态，请检查 USB 授权和固件版本";}
        }
    }
    void read(){
        if(!AccessMode.ready(a))return;
        reading=true;query.setEnabled(false);sampled=-1;state.setText("正在读取…");
        int revision=a.prefs.getInt(CarProbeService.GENERATION,0);
        String target=a.bound();
        a.io.execute(()->{
            String device=checkBoard(target);
            Micro.Snapshot value=VehicleState.sample(a);
            a.main.post(()->{
                if(a.isDestroyed() || a.micro!=this)return;
                reading=false;query.setEnabled(AccessMode.ready(a));
                if(a.prefs.getInt(CarProbeService.GENERATION,0)!=revision){state.setText("设置已变化，请重新读取");return;}
                sampled=value.sampled;state.setText(device+"\n"+value.label()+
                   (value.doors==Micro.Doors.UNKNOWN || value.power==Micro.Power.UNKNOWN?"\n部分数据不可用，请核对车机接口和权限。":""));
                refresh();
            });
        });
    }

    void powerOff(){
        if(!AccessMode.ready(a))return;
        if(a.busy || a.air || a.current==null || !a.current.id.equals(a.bound()))return;
        new KeyraDialog(a).destructive()
            .setTitle("确认驻车后整车下电？")
            .setMessage("将由 C3 请求整车下电、退出 READY。需要已绑定手机安全回连，并核实 P 挡、零速和五门关闭。请确认当前已安全驻车。")
            .setNegativeButton("取消",null).setPositiveButton("整车下电",(d,w)->runPowerOff()).show();
    }
    void runPowerOff(){
        if(!AccessMode.ready(a))return;
        if(a.busy || a.air || a.current==null || !a.current.id.equals(a.bound()))return;
        final String target=a.bound();
        final int revision=a.prefs.getInt(CarProbeService.GENERATION,0);
        final long requested=SystemClock.elapsedRealtime();
        a.busy=true;sampled=-1;a.refresh();state.setText("正在核实整车下电条件…");
        a.io.execute(()->{
            String result;
            try{
                synchronized(BoardLink.Usb.LOCK){
                    android.hardware.usb.UsbManager manager=a.getSystemService(android.hardware.usb.UsbManager.class);
                    try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                        boolean compact=CarSession.parse(usb.exchange("KCAR?",360)).stateOnly;
                        String status=PowerEvent.send(new HandleEvent.Port(){
                            public String exchange(String line)throws java.io.IOException{return usb.exchange(line);}
                            public long now(){return SystemClock.elapsedRealtime();}
                            public boolean live(){return !a.isDestroyed() && !a.isFinishing() && target.equals(a.bound()) &&
                                revision==a.prefs.getInt(CarProbeService.GENERATION,0);}
                            public boolean stateOnly(){return compact;}
                            public String snapshot(String challenge){return VehicleState.report(a,challenge,false,compact);}
                            public void pause()throws InterruptedException{Thread.sleep(150);}
                            public void update(String status){a.main.post(()->{if(live())state.setText(PowerEvent.describe(status));});}
                        },target,8,requested);
                        result=PowerEvent.describe(status);
                    }
                }
            }catch(InterruptedException error){Thread.currentThread().interrupt();result="等待已结束，已发送动作的结果需核对实车";}
             catch(Exception error){result="下电结果未确认："+(error instanceof java.io.IOException?error.getMessage():"请检查 USB 与车况读取权限");}
            final String text=result;
            a.main.post(()->{
                if(a.isDestroyed())return;
                a.busy=false;a.refresh();
                if(a.micro==this){sampled=SystemClock.elapsedRealtime();state.setText(text);}
            });
        });
    }

    private void timingRow(LinearLayout into,String[] item,boolean detail){
        LinearLayout line=a.row(false);
        line.setPadding(0,a.dp(4),0,a.dp(4));
        TextView k=a.text(item[0],detail?15:16,false);
        TextView v=a.text(item[1],detail?15:16,!detail);
        v.setFontFeatureSettings("tnum");v.setGravity(android.view.Gravity.END);
        a.put(line,k,1,0);a.put(line,v,0,8);a.put(into,line,0,0);
    }

    void showTiming(){
        PressTiming event=CarProbeService.lastTiming;
        if(event==null)return;
        LinearLayout content=a.card();
        ScrollView sc=new ScrollView(a);sc.addView(content);
        LinearLayout summary=a.row(a.narrow);a.appearance.bar(summary);
        summary.setPadding(a.dp(14),a.dp(12),a.dp(14),a.dp(12));
        for(String[] item:event.summaryRows()){
            if(a.narrow){timingRow(summary,item,false);continue;}
            LinearLayout column=a.row(true);
            a.put(column,a.text(item[0],15,false),0,0);
            a.put(column,a.text(item[1],21,true),0,3);
            a.put(summary,column,1,6);
        }
        a.put(content,summary,0,0);
        a.put(content,a.text("分段耗时",17,true),0,18);
        String[][] radio=event.radioRows();
        for(String[] item:event.stageRows()){
            timingRow(content,item,false);
            if(item[0].equals("搜索、连接和认证") && radio.length>0){
                LinearLayout detail=a.row(true);a.appearance.bar(detail);
                detail.setPadding(a.dp(14),a.dp(8),a.dp(14),a.dp(8));
                for(String[] step:radio)timingRow(detail,step,true);
                a.put(content,detail,0,4);
            }
        }
        a.put(content,a.text("从本次按下信号到达采集端开始计时，含传递与排队。监听停止期间及此前未收到的按压无法计时。蓝牙分项由 C3 计时，横线表示无读数。门锁动作以实车为准。",15,false),0,14);
        a.sheet("上次微动耗时",sc).show();
    }

    void criteria(){
        LinearLayout content=a.card();
        ScrollView sc=new ScrollView(a);sc.addView(content);
        a.put(content,a.text("按压前提",17,true),0,0);
        a.put(content,a.text("需要已绑定手机安全回连、P 挡、零速和五门关闭。按压后，锁车和解锁都要取得这部手机的新信号读数，不使用远近阈值。手机隔墙时也可能被他人按把手解锁。",16,false),0,5);
        a.put(content,a.text("微动常驻待命",17,true),0,16);
        a.put(content,a.text("手机安全回连后提前认证一次，微动锁车和解锁共用。配套 C3 0.6.19 起，已开启的靠近解锁也能复用这条连接。两端连接有效时持续待命。换手机、断连或认证失败即失效，不会循环唤醒车辆。按把手时仍核对手机新信号、P 挡、零速和五门关闭。待命可能增加耗电、占用车辆蓝牙或影响休眠。",16,false),0,4);
        a.put(content,a.text("微动解锁",17,true),0,16);
        a.put(content,a.text((bits&Micro.UNLOCK)==0?"微动解锁已关闭":"五门全锁且按压后收到当前手机的新信号才可解锁。配套 C3 0.6.9 起无需下电。",16,false),0,4);
        a.put(content,a.text("微动锁车",17,true),0,16);
        a.put(content,a.text((bits&Micro.LOCK)==0?"微动锁车已关闭":(bits&Micro.OFF)!=0?
                "先收到锁车回执并回读五门闭锁，再重新核实 P 挡、零速和关门状态，最后请求整车下电。两次电源 OFF 采样才算完成；缺少任一步时不继续。":"锁车不附带下电指令。",16,false),0,4);
        a.put(content,a.text("C3 0.6.6 起，未满足解锁条件时，锁态混合或未知也可按设置锁车，可能重复上锁。发出前方向变化则取消。锁后须确认五门全锁。同方向 30 秒内不重复执行。反向操作需等上一次微动确认满 1 秒。配套 C3 0.6.13 收到解锁成功回执，连续两次确认四侧门已解锁、后背门仍锁时，也可在 1 秒后再按锁车，无需先开门。",15,false),0,16);
        a.sheet("微动判断条件",sc).show();
    }
}

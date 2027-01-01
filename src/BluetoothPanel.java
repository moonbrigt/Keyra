package cn.keyra.community;

import android.widget.*;

/** The board measures the paired phone. No physical handle event is required. */
final class BluetoothPanel {
    final MainActivity a;
    final SignalAssist assist;
    final ModePanel modes;
    final LinearLayout pair;
    final Switch approach,depart,autoOff,windows,review,wake;
    final TextView strength,raw,legend,reviewState,wakeState;
    final SignalChart chart;
    private static final int REVIEW=32;
    final TextView autoStatus,thresholds,orderHint;
    final Button start,history;
    boolean changing;

    BluetoothPanel(MainActivity host,LinearLayout panel,LinearLayout source){
        a=host;pair=panel;
        boolean stack=a.narrow || a.getResources().getConfiguration().fontScale>1.2f;
        LinearLayout heading=a.row(stack);heading.setGravity(android.view.Gravity.CENTER_VERTICAL);
        a.put(heading,a.text("手机蓝牙信号 · 平滑值",19,true),stack?0:1,0);
        history=a.button("开关锁记录",()->ActionHistory.BLUETOOTH.show(a));a.put(heading,history,0,8);
        a.put(source,heading,0,0);
        LinearLayout readings=a.row(stack);
        strength=a.text("— dBm",28,true);a.put(readings,strength,0,0);
        raw=a.text("原始值 — dBm",15,false);a.put(readings,raw,0,stack?0:18);
        a.put(source,readings,0,4);
        chart=new SignalChart(a);a.put(source,chart,0,6);
        legend=a.text("",14,false);a.put(source,legend,0,4);
        LinearLayout tools=a.row(false);a.put(source,tools,0,8);
        a.put(tools,a.button("缩小",()->chart.range(chart.span()*2,chart.viewEnd())),1,0);
        a.put(tools,a.button("实时",chart::reset),1,8);
        a.put(tools,a.button("放大",()->chart.range(chart.span()/2,chart.viewEnd())),1,8);
        a.put(source,a.text("左右拖动看历史，双指缩放，双击回到最近 2 分钟",14,false),0,6);
        autoStatus=a.text("",16,false);a.put(source,autoStatus,0,6);
        start=a.button("启动车况监听",()->{if(!CarProbeService.active)a.toggleListen();});
        a.put(source,start,0,10);
        a.put(pair,a.text("蓝牙感应",21,true),0,0);
        modes=new ModePanel(a,pair,stack);
        thresholds=a.text("",15,false);a.put(pair,thresholds,0,6);
        approach=automatic("靠近解锁",Micro.UNLOCK);
        depart=automatic("远离锁车",Micro.LOCK);
        a.put(pair,a.text("配套 C3 0.6.27 起，稳定达到远离阈值后不再复查信号，仍检查 P 挡、零速和关门。只判断当前安全回连的手机，另一部手机在车内也可能锁车。",15,false),0,6);
        assist=new SignalAssist(this,source);
        a.put(pair,a.text("远离联动",17,true),0,14);
        autoOff=automatic("熄火下电",Micro.OFF);
        windows=automatic("关车窗",Proximity.WINDOWS);
        orderHint=a.text("",15,false);a.put(pair,orderHint,0,8);
        a.put(pair,a.text("未记录到侧门或后备厢先开再关时，仅锁车。车内留人或宠物时请勿开启。",15,false),0,6);
        a.put(pair,a.text("锁车复核",17,true),0,14);
        a.put(pair,a.text("每次微动后自动感应暂停 2 分钟。开启复核后，离车和微动锁车结束 2 分钟后检查一次。",15,false),0,6);
        review=automatic("复核下电、关窗和锁车",REVIEW);
        reviewState=a.text("",15,false);a.put(pair,reviewState,0,4);
        a.put(pair,a.text("离车前车况待确认时每 2 秒复查，最长 60 秒。断连后不补发车控。C3 0.6.33 起支持休眠只读复核。",15,false),0,6);
        wake=ActionSwitch.create(a,"仅下次复核保活");
        wake.setOnCheckedChangeListener((button,on)->{
            if(changing)return;
            ReviewWake trial=CarProbeService.trial();
            if(!on && trial!=null)trial.cancel(android.os.SystemClock.elapsedRealtime(),"手动关闭保活");
            if(on && (!canWake() || !CarProbeService.requestWake(a.bound())))
                android.widget.Toast.makeText(a,"请在监听正常、没有待处理复核时开启",Toast.LENGTH_SHORT).show();
            refresh();
        });
        a.put(pair,wake,0,8);
        a.put(pair,a.text("默认关闭。安排复核后尝试维持 CPU 运行最多 150 秒，屏幕可熄灭。会增加耗电，系统仍可能停止监听。",15,false),0,4);
        wakeState=a.text("",15,false);
        wakeState.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(pair,wakeState,0,4);
    }
    private boolean canWake(){
        return reviewing() && CarProbeService.active && CarProbeService.trial()!=null
                && AccessMode.ready(a) && !a.air && !a.busy && a.current!=null && a.current.id.equals(a.bound());
    }
    int autoBits(){return Proximity.options(a.prefs.getInt(Proximity.KEY,0));}
    void setAuto(int value){
        a.prefs.edit().putInt(Proximity.KEY,Proximity.options(value))
            .putInt(Proximity.REVISION,a.prefs.getInt(Proximity.REVISION,0)+1).apply();
        Proximity.status="等待新的手机信号";refresh();
    }
    boolean reviewing(){return a.prefs.getBoolean(FreezeReview.KEY,false);}
    void review(boolean enabled){
        ReviewWake trial=CarProbeService.trial();
        if(!enabled && trial!=null)trial.cancel(android.os.SystemClock.elapsedRealtime(),"锁车复核已关闭");
        a.prefs.edit().putBoolean(FreezeReview.KEY,enabled)
            .putInt(Proximity.REVISION,a.prefs.getInt(Proximity.REVISION,0)+1).apply();
        FreezeReview.status="";refresh();
    }
    static String consent(int bit){
        if(bit==REVIEW)return "配套 C3 0.6.19 起，自动离车或微动锁车结束后，未完成项保留 2 分钟复核。自动离车锁车成功后会先只读核对。按各自的下电开关、共用的自动关窗开关补缺项，已受理的下电和关窗不重复发。C3 0.6.33 可在车机休眠时短时连接车辆只读检查，可能增加耗电。上次锁车被拒或未确认且四侧门仍明确未锁时可补锁。须同一手机在线、持续远离、任一侧门或后备厢开过再关、五门关闭、P 挡和零速。解锁、开门、断连、折返即取消。关窗有夹人风险，车内有人或宠物时请勿开启。";
        String parked="仅在 P 挡、车速为 0、五门关好时执行。";
        String radio="只看当前安全回连手机的信号和板上阈值，断连或没有有效读数时跳过。请随身携带原车钥匙。";
        if(bit==Micro.UNLOCK)return "C3 0.6.21 起，已绑定手机信号稳定达标后，板子独立请求解锁。车机休眠也可触发，无需门锁回报。检测到非 P 挡或车速大于零时暂停，休眠时无法持续获取车速。车内、隔墙也可能触发。旧板仍需车机确认车况。请随身携带原车钥匙。";
        if(bit==Micro.LOCK)return "已绑定手机从近到远持续达到锁车阈值时自动锁车。配套 C3 在发送首条指令前发现车门或后备厢打开时，最多等待 60 秒。关好后重新检查驻车、门锁和手机远离状态，折返或断连即取消。车辆未下电、车内有人或留有其他手机时也可能上锁。信号波动可能误锁。"+parked+radio;
        return "任一侧门或后备厢开过再关，五门全部关好后，按已选动作执行。配套 C3 0.6.15 起先下电、再关窗、最后锁车。单项被拒仍继续，断连可能未锁。旧板先锁车。"+
            parked+(bit==Micro.OFF?"下电可能中断空调。":"关窗有夹人风险，原车受理不代表已关严。")+
            "不检测乘客。车内留人或宠物时请勿开启。";
    }
    Switch automatic(String name,int bit){
        Switch v=ActionSwitch.create(a,name);
        v.setOnCheckedChangeListener((button,on)->{
            if(changing)return;
            if(!on){
                if(bit==REVIEW)review(false);
                else if(bit==Micro.UNLOCK)RestHistory.beforeOff(a,()->setAuto(autoBits()&~bit));
                else setAuto(autoBits()&~bit);
                return;
            }
            refresh();
            if((bit&Proximity.EXTRAS)!=0 && (autoBits()&Micro.LOCK)==0)return;
            Profile current=a.current;
            int gen=a.prefs.getInt(Proximity.REVISION,0);
            if(!AccessMode.ready(a) || current==null || !current.id.equals(a.bound()) || a.air || a.busy)return;
            String message=consent(bit);
            if(bit==Micro.UNLOCK && assist.selected())message+=a.autoReader.solo
                    ?"\n趋势辅助只在走近时加快采样，解锁阈值不变。":"\n旧版 C3 的趋势辅助最多放宽 3 dB。";
            new KeyraDialog(a)
                .setTitle("开启"+name+"？")
                .setMessage(message)
                .setNegativeButton("取消",null).setPositiveButton("确认开启",(d,w)->{
                    if(a.bluetooth==this && a.signalTab && AccessMode.ready(a) && !a.busy && !a.air && current.same(a.current)
                            && current.id.equals(a.bound()) && gen==a.prefs.getInt(Proximity.REVISION,0))
                        {if(bit==REVIEW)review(true);else setAuto(autoBits()|bit);}
                }).show();
        });
        a.put(pair,v,0,0);return v;
    }
    void refresh(){
        assist.refresh();modes.refresh();
        changing=true;
        int automatic=autoBits();
        approach.setChecked((automatic&Micro.UNLOCK)!=0);depart.setChecked((automatic&Micro.LOCK)!=0);
        windows.setChecked((automatic&Proximity.WINDOWS)!=0);autoOff.setChecked((automatic&Micro.OFF)!=0);
        review.setChecked(reviewing());
        ReviewWake trial=CarProbeService.trial();
        wake.setChecked(trial!=null && trial.selected());
        a.enable(wake,wake.isChecked() || canWake());
        String trialState=trial==null?"":trial.detail();
        wakeState.setText(!trialState.isEmpty()?trialState:!reviewing()?"请先开启锁车复核":
                !canWake()?"请连接已绑定的 C3 并启动监听":"本次未预约保活");
        String current=reviewing()?FreezeReview.status:"已关闭";
        changing=false;
        boolean same=AccessMode.ready(a) && !a.bound().isEmpty() && a.current!=null && !a.air && a.bound().equals(a.current.id);
        a.enable(review,review.isChecked() || (same && !a.busy && a.autoReader.monitor));
        if(!reviewing() && same && !a.autoReader.monitor)current="等待确认 C3 支持，完整复核需 0.6.19 或更新版";
        String record=FreezeReview.display(a.prefs,current);
        reviewState.setText(record.isEmpty()?"等待自动离车或微动锁车":record);
        a.enable(approach,approach.isChecked() || (same && !a.busy));
        a.enable(depart,depart.isChecked() || (same && !a.busy));
        a.enable(windows,windows.isChecked() || (same && !a.busy && depart.isChecked()));
        a.enable(autoOff,autoOff.isChecked() || (same && !a.busy && depart.isChecked()));
        boolean match=a.current!=null && !a.air && a.current.id.equals(a.bound());
        orderHint.setText(!match || !a.autoReader.monitor?"配套 C3 0.6.15 起按所选动作执行，最后锁车。":
                a.autoReader.lockLast?"下电 → 关窗 → 锁车。跳过未选项，单项被拒仍继续。断连可能未锁。":
                "旧 C3 先锁车，再按选择关窗、下电。更新 C3 后可最后锁车。");
        thresholds.setText(match?"靠近 ≥ −"+a.current.near+" dBm    远离 ≤ −"+a.current.far+" dBm":"请通过 USB 读取并绑定 C3，再设置感应。");
        if(a.signalTab){
            long now=android.os.SystemClock.elapsedRealtime();
            int db,instant;
            synchronized(SignalHistory.live){
                db=match?SignalHistory.live.current(now):0;
                instant=match?SignalHistory.live.raw(now):0;
            }
            raw.setText(instant==0?"原始值 — dBm":"原始值 −"+(-instant)+" dBm");
            strength.setText(db==0?"— dBm":"−"+(-db)+" dBm");
            String recent=match?SignalHistory.live.recent(now):"";
            legend.setText(!match?"等待已绑定的 C3":"实线  解锁 −"+a.current.near+"    虚线  锁车 −"+a.current.far+" dBm"
                    +"\n● 解锁  ■ 锁车  "+(ActionHistory.BLUETOOTH.showFailures(a.prefs)?"× 被拒  ○ 未确认  ":"")+"— 跳过"
                    +(recent.isEmpty()?"":"\n"+recent));
            chart.setContentDescription((chart.live()?"最近 ":"历史 ")+chart.span()+" 秒手机信号平滑值，"+(db==0?"暂无新读数":db+" dBm")+"。"+legend.getText());
            chart.invalidate();
        }
        start.setVisibility(!CarProbeService.active && AccessMode.root(a)?android.view.View.VISIBLE:android.view.View.GONE);
        start.setEnabled(!a.busy);
        String last=Proximity.lastDecision,timing=ApproachTiming.latest;
        String missing="";
        if(a.signalTab && match && a.autoReader.monitor && SignalHistory.live.raw(android.os.SystemClock.elapsedRealtime())==0){
            CarSession s=a.autoReader.phoneStatus(android.os.SystemClock.elapsedRealtime());
            if(s!=null)missing=s.advertisingRetry()?"C3 正在恢复蓝牙广播。若持续无信号，请到「设备配对」检查原板。":
                    !s.paired?"手机尚未配对，请到「设备配对」添加。":
                    "ENCRYPTED".equals(s.phone)?"手机已加密连接，绑定身份未确认，暂停感应。":
                    "NEW_LINK".equals(s.phone)?"手机刚配对，请断开后重新连接。":
                    !"KNOWN_LINK".equals(s.phone)?"手机尚未安全回连，暂无信号。":"手机已回连，等待 C3 返回有效信号。";
        }
        autoStatus.setText(DrivePause.active(a.prefs)?DrivePause.label(DrivePause.get(a.prefs))+" · 不执行自动车控":
                !missing.isEmpty()?missing:!match?"等待已绑定的 C3":!a.autoReader.monitor?"信号图需要 C3 0.6.6 或更新版":
                !same || (automatic==0 && !reviewing())?"仅在此页查看信号，空白表示没有新读数。":
                (CarProbeService.pressPending()?"微动处理中，暂停采样":
                (a.autoReader.solo && (automatic&Micro.UNLOCK)!=0?(a.autoReader.autonomous?"C3 自主解锁已开启 · ":"等待 C3 同步 · "):"")+Proximity.status)+(last.isEmpty()?"":"\n"+last)+(timing.isEmpty()?"":"\n"+timing));
    }
}

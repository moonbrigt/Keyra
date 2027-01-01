package cn.keyra.community;

import android.app.AlertDialog;
import android.os.SystemClock;
import android.view.View;
import android.widget.*;

/** Enhanced unlock is opt-in. Calibration only consumes the visible chart's raw stream. */
final class SignalAssist {
    final MainActivity a;
    final BluetoothPanel panel;
    final Switch mode;
    final Button measure,draft;
    final TextView note,progress;
    private Profile board;
    private SignalCalibration run;
    private boolean syncing;
    SignalAssist(BluetoothPanel panel,LinearLayout source){
        this.panel=panel;a=panel.a;
        mode=ActionSwitch.create(a,"趋势辅助解锁");
        mode.setOnCheckedChangeListener((v,on)->{
            if(syncing)return;
            if(!on){save(false);return;}
            refresh();
            Profile original=a.current;
            int rev=a.prefs.getInt(Proximity.REVISION,0);
            if(!canEnable())return;
            boolean solo=a.autoReader.solo;
            dialog().setTitle("开启趋势辅助解锁？")
                .setMessage(solo?"配合靠近解锁使用。持续走近时，C3 会短暂加快采样，解锁阈值不变。仍需信号稳定和手机认证。\n\n不会单独解锁，不改变微动或远离锁车。":
                    "开启靠近解锁后，持续走近时短暂加快采样，过滤孤立跳变。信号最多比解锁线弱 3 dB 时也可能解锁。认证后仍核对手机新信号和车况。\n\n隔墙、车内或较远处可能误解锁，耗电略增。微动和远离条件不变。")
                .setNegativeButton("取消",null).setPositiveButton("确认开启",(d,w)->{
                    if(canEnable() && solo==a.autoReader.solo && original.same(a.current) && rev==a.prefs.getInt(Proximity.REVISION,0))save(true);
                }).show();
        });
        a.put(panel.pair,mode,0,0);
        note=a.text("",15,false);a.put(panel.pair,note,0,2);
        measure=a.button("实车信号标定",this::begin);
        a.put(source,measure,0,12);
        progress=a.text("",15,false);a.put(source,progress,0,6);
        draft=a.button("带入阈值草稿",this::apply);
        a.put(source,draft,0,8);
    }
    private AlertDialog.Builder dialog(){
        return new KeyraDialog(a);
    }
    private boolean bound(){
        return a.bluetooth==panel && a.resumed && a.signalTab && !a.busy && !a.air
                && a.current!=null && a.current.id.equals(a.bound()) && a.autoReader.monitor;
    }
    private boolean canEnable(){
        return bound() && AccessMode.ready(a) && a.autoReader.trend
                && (!a.autoReader.solo || !DrivePause.active(a.prefs));
    }
    boolean selected(){return a.prefs.getBoolean(a.autoReader.solo?Proximity.SOLO_TREND:Proximity.TREND,false);}
    private void save(boolean on){
        if(a.autoReader.solo){
            // RestHistory synchronizes this preference on its normal USB poll.
            // Do not invalidate a live departure or an in-progress lock review.
            a.prefs.edit().putBoolean(Proximity.SOLO_TREND,on).apply();
            refresh();
            return;
        }
        a.prefs.edit().putBoolean(Proximity.TREND,on)
            .putInt(Proximity.REVISION,a.prefs.getInt(Proximity.REVISION,0)+1).apply();
        Proximity.status="等待新的手机信号";refresh();
    }
    private boolean eligible(){
        return bound() && panel.autoBits()==0 && !panel.reviewing() && !CarProbeService.pressPending();
    }
    void cancel(){run=null;board=null;}
    private void begin(){
        if(run!=null && !run.done()){cancel();refresh();return;}
        if(!eligible())return;
        Profile original=a.current;
        dialog().setTitle("实车信号标定 · 60 秒")
            .setMessage("驻车后随身带好原车钥匙。手机保持平时的携带方式。\n\n依次前往主驾门旁、希望解锁处、希望锁车处。每处 20 秒，前 10 秒移动，后 10 秒站定。可用手表计时或请同伴看屏幕。\n\n请保持此页打开，不按把手。只生成建议，不写入 C3。")
            .setNegativeButton("取消",null).setPositiveButton("开始计时",(d,w)->{
                if(!eligible() || !original.same(a.current))return;
                synchronized(SignalHistory.live){
                    long now=SystemClock.elapsedRealtime();
                    if(SignalHistory.live.raw(now)==0){refresh();return;}
                    board=original;run=new SignalCalibration(now,SignalHistory.live.series());
                }
                refresh();
            }).show();
    }
    private void apply(){
        if(!eligible() || run==null || !run.ready() || !board.same(a.current))return;
        SignalCalibration proposal=run;
        Profile original=board;
        dialog().setTitle("将建议带入草稿？").setMessage(proposal.label(0)+"\n将替换当前草稿。仍需在阈值调节页点「写入并回读」并确认才会生效。")
            .setNegativeButton("取消",null).setPositiveButton("带入草稿",(d,w)->{
                if(!eligible() || run!=proposal || !original.same(a.current))return;
                cancel();a.edit(proposal.near,proposal.far);a.tab(false);
            }).show();
    }
    private String samplingNote(boolean on){
        if(!bound())return "请连接已绑定的 C3，等待读取手机信号。";
        if(!AccessMode.ready(a))return "请先启动 ROOT 车况监听。";
        if(DrivePause.active(a.prefs))return "自动联动已暂停，恢复后可使用趋势采样。";
        if(!a.autoReader.trend)return "自主靠近的趋势采样需 C3 0.6.38 或更新版。";
        if(!on)return a.autoReader.soloTrend==1?"等待 C3 关闭加速采样。":"持续走近时加快采样，解锁阈值不变。";
        if((panel.autoBits()&Micro.UNLOCK)==0)return "已保存，开启靠近解锁后生效。";
        return a.autoReader.soloTrend==1?"C3 已启用趋势采样，解锁阈值不变。":"等待 C3 同步趋势采样。";
    }
    void refresh(){
        boolean on=selected();
        syncing=true;
        try{mode.setChecked(on);}finally{syncing=false;}
        a.enable(mode,on || canEnable());
        note.setText(!a.autoReader.monitor?"请连接已绑定的 C3，等待读取手机信号。":
            a.autoReader.solo?samplingNote(on):!a.autoReader.trend?(on?"增强未生效，沿用原阈值。":"")+"需连接 C3 0.6.11 或更新版。":
            !on?"持续走近时加速采样，过滤跳变。最多放宽 3 dB。":
            (panel.autoBits()&Micro.UNLOCK)==0?"随靠近解锁生效，不会单独解锁。":
            "持续走近最低 −"+(a.current==null?"—":a.current.near+3)+" dBm · 认证后仍复核");
        if(!a.signalTab || !a.resumed){cancel();return;}
        if(run!=null && (!eligible() || !board.same(a.current)))cancel();
        long now=SystemClock.elapsedRealtime();
        boolean fresh;
        synchronized(SignalHistory.live){
            SignalHistory h=SignalHistory.live;
            int raw=h.raw(now);fresh=raw!=0;
            if(run!=null)run.sample(now,h.series(),h.sampledAt(),raw);
        }
        boolean collecting=run!=null && !run.done();
        measure.setText(collecting?"取消标定":run==null?"实车信号标定":"重新标定");
        a.enable(measure,collecting || (eligible() && fresh));
        draft.setVisibility(run!=null && run.ready()?View.VISIBLE:View.GONE);
        String message=run!=null?run.label(now):!bound()?"连接已绑定的 C3 后可标定。":
                panel.autoBits()!=0 || panel.reviewing()?"标定需走近和离车，请先关闭靠近、远离和锁车复核，避免自动控车。":
                !fresh?"等待手机新信号后可标定。":"三处各 20 秒 · 仅生成建议";
        progress.setText(message);
    }
}

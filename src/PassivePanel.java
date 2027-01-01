package cn.keyra.community;

import android.app.AlertDialog;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.*;

/** Read-only view. Opening or closing it never starts a connection. */
final class PassivePanel {
    private static String link(String state){
        switch(state){
            case "READY":return "车辆蓝牙已就绪";
            case "WAIT":return "等待已绑定手机";
            case "BUSY":return "车辆蓝牙认证中";
            case "DONE":return "本轮待命已结束";
            case "IDLE":return "尚未就绪";
            default:return "缺少连接记录";
        }
    }
    private static String power(String value){
        return "OFF".equals(value)?"ACC 关闭":"ON".equals(value)?"ACC 开启":"ACC 未知";
    }
    static String describe(JSONArray events,int i)throws JSONException{
        JSONObject e=events.getJSONObject(i);
        String type=e.getString("type");
        if("C".equals(type))return "车控期间为高，已排除";
        if("H".equals(type))return "蓝牙高电平，缺少前置低电平";
        int peer=PassiveTrace.match(events,i);
        if("B".equals(type))return peer>=0?"":(peer==-2?"蓝牙变化 · 时间有歧义":"蓝牙变化 · 未配到 USB");
        String pre=e.optString("pre");
        String result="USB 按压 · ";
        if(peer>=0){
            JSONObject b=events.getJSONObject(peer);
            long dt=b.getLong("at")-e.getLong("at");
            boolean same="READY".equals(pre) && e.optInt("link",-1)==b.getInt("link");
            result+="蓝牙"+(dt<0?"早约 ":dt>0?"晚约 ":"相差约 ")+Math.abs(dt)+" ms（±"+b.optInt("radius")+" ms）";
            if(!same)result+="\n按前未确认同一连接";
        }else if(peer==-2)result+="时间接近，无法唯一配对";
        else if(!e.has("end"))result+="缺少后续采样";
        else if(!"OK".equals(e.optString("end")))result+="采样不完整";
        else if(!"READY".equals(pre))result+="按前未就绪";
        else if(e.optInt("links")>0)result+="窗口内有重连";
        else if(e.optInt("deltaN")==0)result+="附近未收到蓝牙通知";
        else result+=e.optInt("delta23")==0?"附近无 0x23":"未配到有效蓝牙变化";
        result+="\n按前"+link(pre);
        if(e.has("deltaN"))result+=" · 附近 0x23 "+e.getInt("delta23")+" 帧，0x3D "+e.getInt("delta3D")+" 帧";
        return result;
    }
    static String recent(JSONArray events)throws JSONException{
        StringBuilder text=new StringBuilder();
        SimpleDateFormat fmt=new SimpleDateFormat("MM-dd HH:mm:ss.SSS",Locale.CHINA);
        int shown=0;
        for(int i=events.length()-1;i>=0 && shown<16;i--){
            JSONObject e=events.getJSONObject(i);
            String detail=describe(events,i);
            if(detail.isEmpty())continue;
            if(shown++>0)text.append("\n\n");
            text.append(fmt.format(new Date(e.getLong("time")))).append(" · ")
                    .append(power(e.optString("acc"))).append('\n').append(detail);
        }
        return shown==0?"暂无对照记录。按压仍会执行原有 USB 联动。":text.toString();
    }
    static void show(MainActivity a){
        ScrollView scroll=new ScrollView(a);
        LinearLayout box=a.row(true);
        scroll.addView(box);
        TextView headline=a.text("",18,true),counts=a.text("",16,false),history=a.text("",16,false);
        a.put(box,headline,0,0);a.put(box,counts,0,6);
        a.put(box,a.text("蓝牙只记录。微动仍走 USB，按压可能开锁或锁车。",16,false),0,10);
        a.put(box,a.text("最近对照",18,true),0,18);
        a.put(box,a.text("按下前后 1 秒内唯一的 0 → 1 变化才配对。时间差为估算值。",15,false),0,4);
        a.put(box,history,0,12);
        AlertDialog dialog=a.sheet("蓝牙与 USB 微动对照",scroll).show();
        Runnable update=new Runnable(){
            public void run(){
                if(!dialog.isShowing() || a.isFinishing() || a.isDestroyed())return;
                JSONObject data=Passive23.view(a);
                long age=System.currentTimeMillis()-data.optLong("saved",-1);
                boolean stale=age<0 || age>5000 || !CarProbeService.active;
                String name="等待采样",detail="需配套 C3 0.6.37 和微动常驻待命。";
                if(data.has("phase")){
                    name=(stale?"上次采样 · ":"")+link(data.optString("phase"))+" · "+power(data.optString("acc"));
                    detail="板端累计 "+data.optInt("n")+" 帧 · 0x23 "+data.optInt("f")+" 帧 · 0x3D "+data.optInt("d")+" 帧";
                    if(data.optInt("gaps")>0)detail+="\n出现采样缺口，部分按压无法核对。";
                }
                set(headline,name);set(counts,detail);
                JSONArray events=data.optJSONArray("events");
                try{set(history,recent(events==null?new JSONArray():events));}
                catch(JSONException ignored){set(history,"记录暂不可用");}
                scroll.postDelayed(this,1000);
            }
            void set(TextView view,String value){
                if(!android.text.TextUtils.equals(view.getText(),value))view.setText(value);
            }
        };
        dialog.setOnDismissListener(d->scroll.removeCallbacks(update));
        update.run();
    }
}

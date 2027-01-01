package cn.keyra.community;

import android.content.SharedPreferences;
import android.view.View;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.util.*;

/** Two independent views of the existing journal. Display choices never affect logging. */
enum ActionHistory {
    BLUETOOTH("蓝牙开关锁记录","history-fail-ble-v1","蓝牙感应"),
    HANDLE("微动开关锁记录","history-fail-handle-v1","主驾微动");

    final String title,key,channel;
    ActionHistory(String title,String key,String channel){this.title=title;this.key=key;this.channel=channel;}
    boolean showFailures(SharedPreferences prefs){return prefs.getBoolean(key,true);}
    boolean includes(ActionLog.Entry row){
        // The stored source is a fixed event name. Do not search the outcome:
        // Bluetooth events can mention a handle press as a cancellation reason.
        boolean handle=row.source.contains("微动") || "冻结复核".equals(row.source);
        return handle==(this==HANDLE);
    }
    boolean visible(ActionLog.Entry row,boolean failures){
        return includes(row) && (failures || (row.result!=ActionLog.DENIED && row.result!=ActionLog.UNKNOWN));
    }
    void show(MainActivity a){
        ScrollView scroll=new ScrollView(a);
        LinearLayout content=a.row(true),rows=a.row(true);
        scroll.addView(content);
        Switch toggle=ActionSwitch.create(a,"显示失败");
        toggle.setChecked(showFailures(a.prefs));
        a.put(content,toggle,0,0);
        TextView count=a.text("",15,false);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        a.put(content,count,0,0);
        a.put(content,rows,0,4);
        String board=a.bound();
        List<ActionLog.Entry> recent=ActionLog.recent(a.prefs);
        Runnable render=()->{
            rows.removeAllViews();
            if(!board.equals(a.bound())){count.setText("绑定已更换，请重新打开记录。");return;}
            boolean failures=toggle.isChecked();
            int hidden=0,shown=0;
            SimpleDateFormat time=new SimpleDateFormat("MM-dd HH:mm:ss",Locale.CHINA);
            for(ActionLog.Entry e:recent){
                if(!includes(e))continue;
                if(!visible(e,failures)){hidden++;continue;}
                shown++;
                LinearLayout row=a.row(true);
                row.setPadding(a.dp(14),a.dp(12),a.dp(14),a.dp(12));
                row.setBackground(a.shape(a.fill,14));
                a.put(row,a.text(e.when==0?"C3 时间未同步":time.format(new Date(e.when)),14,false),0,0);
                a.put(row,a.text(e.title(),18,true),0,3);
                a.put(row,a.text(e.detail+(e.result==ActionLog.ACTIVE && !ReviewWake.SOURCE.equals(e.source)?
                        "。未收到最终结果，请核对实车":""),16,false),0,5);
                a.put(rows,row,0,10);
            }
            count.setText("显示 "+shown+" 条"+(failures?" · 含被拒和未确认":" · 已隐藏 "+hidden+" 条被拒或未确认记录"));
            if(shown==0)a.put(rows,a.text(hidden==0?"暂无"+channel+"记录。":"打开「显示失败」可查看已隐藏的记录。",16,false),0,12);
        };
        toggle.setOnCheckedChangeListener((button,on)->{
            a.prefs.edit().putBoolean(key,on).apply();
            render.run();
            if(this==BLUETOOTH && a.bluetooth!=null)a.bluetooth.refresh();
        });
        render.run();
        a.sheet(title,scroll).show();
    }
}

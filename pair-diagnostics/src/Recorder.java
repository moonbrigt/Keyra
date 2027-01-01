package cn.keyra.paircheck;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.util.regex.Pattern;

/** Observe public broadcasts only. Do not request pairing, scan, respond to or abort broadcasts. */
public final class Recorder extends Service {
    static final String CHANNEL="pair",ID="android.bluetooth.device.";
    static final String ENC=ID+"action.ENCRYPTION_CHANGE";
    static final String[] ACTIONS={BluetoothDevice.ACTION_ACL_CONNECTED,BluetoothDevice.ACTION_ACL_DISCONNECTED,
            BluetoothDevice.ACTION_BOND_STATE_CHANGED,BluetoothDevice.ACTION_PAIRING_REQUEST,ENC};
    static final Pattern TARGET=Pattern.compile("Keyra-(C3|P)-[A-Fa-f0-9]{6}",Pattern.CASE_INSENSITIVE);
    static final int LIMIT=90000;
    static Recorder active;
    static String issue="";
    static boolean starting;
    long start;
    boolean registered;
    BluetoothDevice target;
    final Handler main=new Handler(Looper.getMainLooper());
    final StringBuilder history=new StringBuilder();
    int count;
    boolean capped,request,denied;
    static SharedPreferences local(Context c){return c.getSharedPreferences("capture",MODE_PRIVATE);}
    static String last(Context c){return local(c).getString("report","");}
    static boolean matches(String s){return s!=null && TARGET.matcher(s).matches();}
    static int number(Intent i,String label){
        int code=i.getIntExtra(ID+"extra."+label,-1);
        return code>=0 && code<=255?code:-1;
    }
    static String field(Intent i,String label,String title){
        int code=number(i,label);
        return code<0?"":" · "+title+" "+code;
    }
    static String state(int code){
        switch(code){
            case BluetoothDevice.BOND_NONE:return "未绑定";
            case BluetoothDevice.BOND_BONDING:return "配对中";
            case BluetoothDevice.BOND_BONDED:return "已绑定";
            default:return "未知";
        }
    }
    // Only return constant text and bounded system status codes. No extras dump or arbitrary text.
    static String summary(Intent i){
        String action=i.getAction();
        if(ACTIONS[0].equals(action))return "蓝牙已连接"+field(i,"TRANSPORT","通道");
        if(ACTIONS[1].equals(action))return "蓝牙已断开"+field(i,"TRANSPORT","通道");
        if(ACTIONS[2].equals(action)){
            int prev=number(i,"PREVIOUS_BOND_STATE"),next=number(i,"BOND_STATE");
            String row=state(prev)+" → "+state(next);
            if(next==BluetoothDevice.BOND_NONE){
                String why=field(i,"REASON","原因码")+field(i,"BOND_LOSS_REASON","绑定丢失码");
                row+=why.isEmpty()?" · 系统未提供原因码":why;
            }
            return row;
        }
        if(ACTIONS[3].equals(action))return "收到系统配对请求"+field(i,"PAIRING_VARIANT","方式")+field(i,"PAIRING_ALGORITHM","算法编号");
        if(ENC.equals(action))return "加密状态变化"+field(i,"ENCRYPTION_STATUS","控制器状态")+
                (i.hasExtra(ID+"extra.ENCRYPTION_ENABLED")?(i.getBooleanExtra(ID+"extra.ENCRYPTION_ENABLED",false)?" · 已加密":" · 未加密"):"");
        return "";
    }
    final BroadcastReceiver receiver=new BroadcastReceiver(){
        public void onReceive(Context c,Intent i){
            if(active!=Recorder.this || elapsed()>=LIMIT)return;
            try{
                BluetoothDevice d=i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if(d==null || (target!=null && !target.equals(d)))return;
                if(target==null && !matches(d.getName()))return;
                String event=summary(i);
                if(event.isEmpty())return;
                target=d;
                if(count>=80){capped=true;return;}
                if(ACTIONS[3].equals(i.getAction()))request=true;
                if(ACTIONS[2].equals(i.getAction()) && number(i,"BOND_STATE")==BluetoothDevice.BOND_NONE)denied=true;
                history.append("\n+").append(elapsed()).append(" ms  ").append(event);
                count++;
                save("上次采集中断，以下为部分记录");
            }catch(SecurityException ex){issue="附近设备权限已关闭";stopSelf();}
            catch(RuntimeException malformed){/* Ignore malformed broadcasts. */}
        }
    };
    long elapsed(){return Math.max(0,SystemClock.elapsedRealtime()-start);}
    String report(String status){
        return "Keyra 配对诊断 1.0 · Android API "+Build.VERSION.SDK_INT+"\n"+status+" · "+count+" 条事件\n"+
            (count==0?"未收到可识别的 Keyra 事件，无法判断失败阶段。":
            (request?"系统发出了配对请求，是否显示弹窗需看手机。":"未观察到配对请求。系统可能未向应用转发。")+
            (denied?" 观察到未绑定状态。":""))+history+(capped?"\n仅保留前 80 条。":"");
    }
    void save(String status){local(this).edit().putString("report",report(status)).apply();}
    public int onStartCommand(Intent intent,int flags,int id){
        starting=false;
        if(active!=null)return START_NOT_STICKY;
        try{
            if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)throw new SecurityException();
            NotificationManager n=getSystemService(NotificationManager.class);
            n.createNotificationChannel(new NotificationChannel(CHANNEL,"配对诊断",NotificationManager.IMPORTANCE_LOW));
            PendingIntent back=PendingIntent.getActivity(this,0,new Intent(this,Main.class),PendingIntent.FLAG_IMMUTABLE);
            startForeground(19,new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("正在记录 Keyra 配对状态").setContentText("点此返回，最长 90 秒后停止").setOngoing(true)
                .setContentIntent(back).build());
            IntentFilter filter=new IntentFilter();
            for(String action:ACTIONS)filter.addAction(action);
            if(Build.VERSION.SDK_INT>=33)registerReceiver(receiver,filter,Context.RECEIVER_EXPORTED);
            else registerReceiver(receiver,filter);
            registered=true;start=SystemClock.elapsedRealtime();active=this;
            main.postDelayed(()->stopSelf(),LIMIT);
        }catch(RuntimeException e){
            issue="未能开始。请允许附近设备访问并在前台重试。";stopSelf();
        }
        return START_NOT_STICKY;
    }
    public void onDestroy(){
        main.removeCallbacksAndMessages(null);
        if(registered)unregisterReceiver(receiver);
        if(active==this){
            save(issue.isEmpty()?"采集结束":issue);
            active=null;
        }
        starting=false;target=null;stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
    }
    public IBinder onBind(Intent i){return null;}
}

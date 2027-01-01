package cn.keyra.paircheck;

import android.Manifest;
import android.app.*;
import android.bluetooth.BluetoothManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.io.*;

public final class Main extends Activity {
    final Handler h=new Handler(Looper.getMainLooper());
    LinearLayout page;
    TextView status,desc,report,caption;
    Button run,settings,save,share,clear;
    ProgressBar progress;
    int fg,dim,blue,bg,soft;
    boolean dark;
    String pending;
    int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    void add(View view,int top){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.topMargin=dp(top);page.addView(view,lp);
    }
    TextView label(String s,int sp,int color,int top,boolean strong){
        TextView t=new TextView(this);
        t.setTextSize(sp);t.setTextColor(color);t.setText(s);t.setLineSpacing(dp(3),1);
        if(strong)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        add(t,top);return t;
    }
    Button action(String text,boolean primary,Runnable onClick){
        Button b=new Button(this);
        b.setText(text);b.setAllCaps(false);b.setTextSize(17);b.setMinHeight(dp(54));
        b.setPadding(dp(12),dp(11),dp(12),dp(11));b.setTextColor(primary?(dark?bg:Color.WHITE):blue);
        GradientDrawable shape=new GradientDrawable();shape.setCornerRadius(dp(15));shape.setColor(primary?blue:soft);
        b.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x28808080),shape,null));
        b.setOnClickListener(v->onClick.run());
        b.setOnFocusChangeListener((v,f)->shape.setStroke(f?dp(3):0,primary?(dark?bg:0xff14254d):blue));
        add(b,primary?22:10);return b;
    }
    public void onCreate(Bundle state){
        super.onCreate(state);
        dark=(getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
        bg=dark?0xff101722:0xfff8fafc;fg=dark?0xfff4f7ff:0xff172335;
        dim=dark?0xffbcc9dc:0xff475569;blue=dark?0xff9dc0ff:0xff174ec8;
        soft=dark?0xff1b2e49:0xffe5edff;
        getWindow().setDecorFitsSystemWindows(false);
        ScrollView scroll=new ScrollView(this);
        scroll.setBackgroundColor(bg);scroll.setFillViewport(true);
        scroll.setOnApplyWindowInsetsListener((v,in)->{
            Insets x=in.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(x.left,x.top,x.right,x.bottom);return in;
        });
        page=new LinearLayout(this);page.setOrientation(LinearLayout.VERTICAL);
        int side=Math.max(dp(22),(getResources().getDisplayMetrics().widthPixels-dp(560))/2);
        page.setPadding(side,dp(26),side,dp(38));
        scroll.addView(page,new ScrollView.LayoutParams(-1,-2));
        setContentView(scroll);
        WindowInsetsController ctl=getWindow().getInsetsController();
        int bars=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if(ctl!=null)ctl.setSystemBarsAppearance(dark?0:bars,bars);
        label("KEYRA    /    蓝牙工具",14,blue,0,true);
        label("手机配对诊断",30,fg,10,true).setAccessibilityHeading(true);
        status=label("",21,fg,26,true);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setMax(90);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(blue));add(progress,8);
        desc=label("",16,dim,8,false);
        run=action("开始采集",true,this::toggle);
        settings=action("打开系统蓝牙",false,this::bluetooth);
        caption=label("本机脱敏报告",18,fg,22,true);
        report=label("",15,dim,8,false);report.setTextIsSelectable(true);
        save=action("保存报告到手机",false,this::save);
        share=action("分享脱敏文字",false,this::share);
        clear=action("清除本次报告",false,()->{
            Recorder.local(this).edit().clear().apply();Recorder.issue="";render();
        });
        label("只记录这次 Keyra 配对的状态、系统错误码和相对时间。不会记录配对数字、蓝牙地址或设备名称。无网络权限。",14,dim,22,false);
        if(state!=null)pending=state.getString("pending");
        render();
    }
    protected void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);b.putString("pending",pending);}
    void tip(String text){Toast.makeText(this,text,Toast.LENGTH_LONG).show();}
    void bluetooth(){
        try{startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));}
        catch(RuntimeException e){tip("请手动打开系统蓝牙设置");}
    }
    void toggle(){
        if(Recorder.active!=null){stopService(new Intent(this,Recorder.class));return;}
        if(Recorder.starting)return;
        if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT},19);return;
        }
        try{
            if(!getSystemService(BluetoothManager.class).getAdapter().isEnabled()){
                tip("请先打开蓝牙，再开始采集");bluetooth();return;
            }
            Recorder.issue="";Recorder.starting=true;
            startForegroundService(new Intent(this,Recorder.class));render();
        }catch(RuntimeException e){Recorder.starting=false;tip("请检查蓝牙和附近设备权限");}
    }
    public void onRequestPermissionsResult(int code,String[] names,int[] grants){
        super.onRequestPermissionsResult(code,names,grants);
        if(code!=19)return;
        if(grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED)toggle();
        else new AlertDialog.Builder(this).setTitle("需要附近设备权限").setMessage("允许后才能查看蓝牙配对状态。可在系统应用设置里开启。")
                .setNegativeButton("取消",null).setPositiveButton("打开应用设置",(d,w)->{
                    try{startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,android.net.Uri.parse("package:"+getPackageName())));}
                    catch(RuntimeException e){tip("请在应用管理里允许附近设备权限");}
                }).show();
    }
    void render(){
        Recorder r=Recorder.active;
        boolean live=r!=null;
        String text=live?r.report("采集中"):Recorder.last(this);
        boolean any=!text.isEmpty();
        String headline=live?"正在采集":Recorder.starting?"正在启动…":any?"采集已结束":"准备开始";
        if(!headline.contentEquals(status.getText()))status.setText(headline);
        progress.setVisibility(live?View.VISIBLE:View.GONE);
        if(live)progress.setProgress(Math.min(90,(int)(r.elapsed()/1000)));
        String detail=live?"剩余 "+Math.max(0,90-r.elapsed()/1000)+" 秒。点下方「打开系统蓝牙」，选择车机上同名的 Keyra 设备。出现结果后回到这里结束采集。":
            any?"只需分享下方脱敏报告。再次采集将替换本次结果。":
            "在车机点「添加手机」，按提示短按 BOOT。显示“请在手机蓝牙中搜索”后，在这里开始采集并允许附近设备访问。";
        desc.setText(Recorder.issue.isEmpty()?detail:Recorder.issue+"\n"+detail);
        run.setText(live?"结束采集":any?"重新采集":"开始采集 · 90 秒");
        run.setEnabled(!Recorder.starting);run.setAlpha(Recorder.starting?.55f:1f);
        settings.setVisibility(live?View.VISIBLE:View.GONE);
        if(!text.contentEquals(report.getText()))report.setText(text);report.setVisibility(any?View.VISIBLE:View.GONE);caption.setVisibility(any?View.VISIBLE:View.GONE);
        for(Button b:new Button[]{save,share,clear})b.setVisibility(any&&!live&&!Recorder.starting?View.VISIBLE:View.GONE);
    }
    final Runnable update=new Runnable(){public void run(){render();h.postDelayed(this,600);}};
    public void onResume(){super.onResume();h.removeCallbacks(update);update.run();}
    public void onPause(){h.removeCallbacks(update);super.onPause();}
    void share(){
        try{startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT,Recorder.last(this)),"分享脱敏报告"));}
        catch(RuntimeException e){tip("没有可用的分享应用，请保存报告");}
    }
    void save(){
        pending=Recorder.last(this);
        try{startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"Keyra-配对诊断.txt"),20);}
        catch(RuntimeException e){tip("无法打开保存页面，请直接分享脱敏文字");}
    }
    public void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=20 || result!=RESULT_OK || data==null || data.getData()==null || pending==null)return;
        String saved=pending;pending=null;
        new Thread(()->{
            try(OutputStream stream=getContentResolver().openOutputStream(data.getData(),"wt")){
                if(stream==null)throw new IOException();
                stream.write(saved.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }catch(Exception e){h.post(()->tip("未保存，请重试或直接分享"));return;}
            h.post(()->tip("已保存脱敏报告"));
        }).start();
    }
}

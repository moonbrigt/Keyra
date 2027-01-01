package cn.keyra.community;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.*;
import android.hardware.usb.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    static final String APP_NAME="Keyra 车载钥匙";
    static final String GRANT="cn.keyra.community.TUNE_USB";
    final ExecutorService io=Executors.newSingleThreadExecutor();
    final Handler main=new Handler(Looper.getMainLooper());
    final Runnable update=new Runnable(){public void run(){refresh();main.postDelayed(this,600);}};
    SharedPreferences prefs;
    final Appearance appearance=new Appearance(this);
    private Configuration geometry;
    Profile current;
    boolean air,busy,handleTab,signalTab,powerTab,requestedWrite,wide,dark,narrow,awaitUsb,awaitBle;
    int usbId;
    private volatile int connectionGeneration;
    int usbGeneration(){return connectionGeneration;}
    volatile FirstPanel firstPanel;
    boolean firstGrant,waitingForMaintenance;
    final Runnable grantTimeout=()->{if(awaitUsb || awaitBle)failed("授权等待超时，请重新读取");};
    // Some head units return to the app before (or without) delivering the USB
    // permission intent. Only resume a read, never a write or a first flash.
    final Runnable verifyGrant=new Runnable(){
        public void run(){
            if(!awaitUsb || !busy || !resumed || air || firstGrant || requestedWrite || isDestroyed())return;
            try{
                UsbManager m=getSystemService(UsbManager.class);
                UsbDevice d=BoardLink.find(m);
                if(d.getDeviceId()!=usbId){failed("USB 连接已变化，请重新读取原板");return;}
                if(m.hasPermission(d)){grant.onReceive(MainActivity.this,new Intent(GRANT));return;}
            }catch(IOException|RuntimeException changed){failed("请检查原板连接并重新授权 USB");return;}
            main.postDelayed(this,650);
        }
    };
    MicroPanel micro;
    BluetoothPanel bluetooth;
    CarPanel car;
    PhonePanel phone;
    boolean setupTab;
    volatile boolean resumed;
    Button setup;
    LinearLayout channels;
    PowerPanel powerPanel;
    final AdbCheck adbCheck=new AdbCheck(this);
    final AutoReader autoReader=new AutoReader(this);
    ScrollView scroll;
    Button undo;
    int near=70,far=80,ink,quiet,canvas,panel,fill,blue;
    String info="将 C3 接入车机 USB 数据口，先读取板上参数。";
    TextView title,detail,nearText,farText,summary,pressStatus,pressDetail,identity,sub;
    Button usb,ble,read,write,bind,start,rangeTab,signalButton,microTab,powerTabButton,nearDown,nearUp,farDown,farUp,defaults;
    LinearLayout tuneCard,microCard,deviceCard,powerCard,signalCard,signalSource;
    ThresholdScale scale;
    final BroadcastReceiver detach=new BroadcastReceiver(){
        public void onReceive(Context c,Intent i){
            if(air)return;
            UsbDevice dev=i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if(dev==null || dev.getVendorId()!=0x303a || dev.getProductId()!=0x1001)return;
            if(UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction()))usbDetached();
            else if(UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(i.getAction()))autoReader.soon();
        }
    };
    void usbDetached(){
        UsbGrantRecovery.status="";
        firstGrant=false;
        if(firstPanel!=null)firstPanel.cableChanged();
        autoReader.detached();
        ++connectionGeneration;current=null;phone.reset(false);car.clear();
        awaitUsb=awaitBle=false;main.removeCallbacks(grantTimeout);
        busy=phone.keys.isWriting();near=70;far=80;
        info="C3 已拔出，接回 USB 数据口后会自动读取";refresh();
    }
    final BroadcastReceiver grant=new BroadcastReceiver(){
        public void onReceive(Context c,Intent i){
            if(!GRANT.equals(i.getAction()) || !busy || !awaitUsb || air)return;
            awaitUsb=false;
            if(firstGrant){
                firstGrant=false;busy=false;main.removeCallbacks(grantTimeout);
                boolean granted=false;
                try{
                    UsbManager m=getSystemService(UsbManager.class);
                    UsbDevice d=BoardLink.find(m);
                    granted=d.getDeviceId()==usbId && m.hasPermission(d);
                }catch(Exception ignored){}
                firstPanel.granted(granted);refresh();return;
            }
            try{
                UsbManager m=getSystemService(UsbManager.class);
                UsbDevice dev=BoardLink.find(m);
                if(dev.getDeviceId()!=usbId || !m.hasPermission(dev))throw new IOException("未获 USB 授权，可点读取重试");
                cn.keyra.community.usb.UsbParking.recheck(MainActivity.this);
                perform(requestedWrite);
            }catch(Exception ex){failed("未获 USB 授权，请检查板子后重试");}
        }
    };
    int dp(int n){return Math.round(getResources().getDisplayMetrics().density*n);}
    LinearLayout row(boolean vertical){
        LinearLayout box=new LinearLayout(this);box.setOrientation(vertical?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);return box;
    }
    void put(LinearLayout into,View v,int weight,int gap){
        boolean column=into.getOrientation()==LinearLayout.VERTICAL;
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(column?-1:(weight>0?0:-2),-2,weight);
        if(column)p.topMargin=dp(gap);else p.leftMargin=dp(gap);
        into.addView(v,p);
    }
    GradientDrawable shape(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    TextView text(String content,int size,boolean bold){
        TextView v=new TextView(this);v.setText(content);v.setTextSize(size);v.setTextColor(bold?ink:quiet);
        appearance.bind(v,bold?Appearance.Role.TITLE:Appearance.Role.BODY);
        v.setTypeface(Typeface.create("sans-serif-medium",bold?Typeface.BOLD:Typeface.NORMAL));
        v.setIncludeFontPadding(true);v.setLineSpacing(dp(2),1);return v;
    }
    void style(Button b,boolean primary){
        appearance.bind(b,primary?Appearance.Role.PRIMARY:Appearance.Role.BUTTON);
        b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x260078ee),shape(primary?blue:fill,16),null));
        b.setTextColor(primary?Color.WHITE:ink);
    }
    void segment(Button b,boolean selected){
        appearance.bind(b,Appearance.Role.TAB);
        b.setSelected(selected);
        b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x260078ee),
                shape(selected?(dark?0xff53555d:Color.WHITE):Color.TRANSPARENT,12),null));
        b.setTextColor(selected?ink:quiet);
        b.setTypeface(Typeface.DEFAULT,selected?Typeface.BOLD:Typeface.NORMAL);
        b.setStateListAnimator(null);b.setElevation(selected?dp(1):0);
    }
    LinearLayout segments(Button one,Button two){
        LinearLayout bar=row(false);appearance.bar(bar);int inset=dp(4);
        bar.setPadding(inset,inset,inset,inset);put(bar,one,1,0);put(bar,two,1,2);return bar;
    }
    Button button(String label,Runnable action){
        Button b=new Button(this);b.setText(label);b.setAllCaps(false);b.setTextSize(16);b.setMinWidth(0);b.setMinimumWidth(0);
        b.setPadding(dp(12),dp(7),dp(12),dp(7));b.setMinimumHeight(dp(52));b.setMinHeight(dp(52));style(b,false);
        b.setOnClickListener(v->action.run());return b;
    }
    void enable(Button b,boolean on){b.setEnabled(on);b.setAlpha(on?1f:.46f);}
    LinearLayout card(){
        LinearLayout box=row(true);box.setPadding(dp(20),dp(18),dp(20),dp(20));box.setBackground(shape(panel,23));
        appearance.bind(box,Appearance.Role.CARD);
        return box;
    }
    String label(){return current==null?"未读取开发板":"C3  ·  "+current.id;}
    public void onCreate(Bundle state){
        super.onCreate(state);
        prefs=getSharedPreferences(CarProbeService.CONTROL,MODE_PRIVATE);
        IntentFilter cables=new IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED);
        cables.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        registerReceiver(detach,cables);
        IntentFilter filter=new IntentFilter(GRANT);
        if(Build.VERSION.SDK_INT>=33)registerReceiver(grant,filter,Context.RECEIVER_NOT_EXPORTED);else registerReceiver(grant,filter);
        if(state!=null){handleTab=state.getBoolean("tab");powerTab=state.getBoolean("power");signalTab=!powerTab && !handleTab && state.getBoolean("signal");setupTab=!powerTab && !handleTab && !signalTab && state.getBoolean("setup");air=!handleTab && !signalTab && !setupTab && state.getBoolean("radio");}
        layout();
    }
    protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);state.putBoolean("tab",handleTab);state.putBoolean("signal",signalTab);state.putBoolean("power",powerTab);state.putBoolean("radio",air);state.putBoolean("setup",setupTab);
    }
    public void onConfigurationChanged(Configuration c){
        super.onConfigurationChanged(c);
        if(geometry!=null && geometry.screenWidthDp==c.screenWidthDp && geometry.screenHeightDp==c.screenHeightDp
                && geometry.orientation==c.orientation && geometry.fontScale==c.fontScale && geometry.densityDpi==c.densityDpi){
            appearance.systemChanged(c);
            return;
        }
        int pos=scroll.getScrollY();layout();scroll.post(()->scroll.scrollTo(0,pos));
    }
    BoardPanel maintenance;
    void layout(){
        if(firstPanel!=null)firstPanel.leave();
        if(phone!=null)phone.reset(true);
        if(car!=null)car.clear();
        handleTab=handleTab && AccessMode.root(this);
        Configuration c=getResources().getConfiguration();wide=c.screenWidthDp>=830 && c.fontScale<1.3f;
        narrow=c.screenWidthDp<540 || c.fontScale>=1.3f;
        geometry=new Configuration(c);
        appearance.begin(c);
        ScrollView sc=scroll=new ScrollView(this);sc.setBackgroundColor(canvas);sc.setFillViewport(true);
        LinearLayout body=row(true);body.setGravity(Gravity.TOP);int pad=dp(wide?28:14);
        body.setPadding(pad,dp(18),pad,dp(22));sc.addView(body,new ScrollView.LayoutParams(-1,-2));
        boolean compact=c.screenWidthDp<880 || narrow;
        LinearLayout header=row(compact);put(body,header,0,0);
        LinearLayout brand=row(false);ImageView logo=new ImageView(this);logo.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        brand.addView(logo,new LinearLayout.LayoutParams(dp(46),dp(46)));
        LinearLayout labels=row(true);put(brand,labels,1,12);put(labels,text(APP_NAME,c.screenWidthDp<350?19:22,true),0,0);
        put(labels,text("C3   ·   车辆控制与调参",14,false),0,0);put(brand,appearance.control(),0,8);put(header,brand,compact?0:1,0);
        rangeTab=button("阈值调节",()->tab(false));microTab=button("主驾微动",()->tab(true));powerTabButton=button("权限供电",this::openPower);
        setup=button("设备配对",this::openSetup);
        signalButton=button("蓝牙感应",this::openSignal);
        if(narrow)for(Button tab:new Button[]{setup,rangeTab,signalButton,microTab,powerTabButton}){
            tab.setPadding(dp(3),dp(7),dp(3),dp(7));tab.setTextSize(14);
        }
        boolean wrapTabs=c.screenWidthDp<480 || (narrow && c.screenWidthDp<700);
        LinearLayout tabs=row(wrapTabs);
        LinearLayout first=segments(setup,rangeTab);
        put(first,signalButton,1,2);
        if(wrapTabs){
            put(tabs,first,0,0);
            put(tabs,segments(microTab,powerTabButton),0,8);
        }else{
            put(first,microTab,1,2);put(first,powerTabButton,1,2);
            put(tabs,first,1,0);
        }
        boolean split=c.screenWidthDp<1250 || c.fontScale>1.15f;
        LinearLayout controls=row(split && compact);
        if(split)put(body,controls,0,12);else put(header,controls,0,10);
        LinearLayout area=row(!wide);area.setGravity(Gravity.TOP);put(body,area,0,20);
        LinearLayout device=deviceCard=card();put(area,device,wide?10:0,0);
        usb=button("USB 直连",()->mode(false));ble=button("蓝牙调参",()->mode(true));
        channels=segments(usb,ble);put(device,channels,0,0);
        title=text("",22,true);put(device,title,0,18);
        detail=text("",16,false);detail.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);put(device,detail,0,8);
        sub=text("",15,false);put(device,sub,0,14);
        read=button("读取板上参数",()->begin(false));put(device,read,0,18);
        identity=text("",16,false);put(device,identity,0,12);
        bind=button("绑定当前 C3",this::bindBoard);put(device,bind,0,10);
        firstPanel=new FirstPanel(this,device);
        car=new CarPanel(this,device);
        LinearLayout pair=row(true);put(device,pair,0,12);
        pressStatus=text("",19,true);put(pair,pressStatus,0,14);
        pressDetail=text("",15,false);put(pair,pressDetail,0,6);
        start=button("启动监听",this::toggleListen);put(pair,start,0,12);
        tuneCard=card();put(area,tuneCard,wide?13:0,16);
        LinearLayout top=row(narrow);put(tuneCard,top,0,0);put(top,text("信号阈值",21,true),narrow?0:1,0);
        undo=button("撤销",()->{if(current!=null)edit(current.near,current.far);});
        defaults=button("用默认值",()->edit(70,80));
        LinearLayout actions=row(false);put(actions,undo,narrow?1:0,0);put(actions,defaults,narrow?1:0,6);put(top,actions,0,8);
        line(true);line(false);
        scale=new ThresholdScale(this);tuneCard.addView(scale,new LinearLayout.LayoutParams(-1,scale.trackHeight()));
        summary=text("",15,false);put(tuneCard,summary,0,6);
        write=button("写入并回读",()->begin(true));style(write,true);put(tuneCard,write,0,16);
        Button preview=button("模拟信号强弱",this::signalPreview);put(tuneCard,preview,0,10);
        microCard=card();put(area,microCard,wide?13:0,16);
        micro=new MicroPanel(this,microCard,pair);
        signalSource=row(true);put(device,signalSource,0,14);
        signalCard=card();put(area,signalCard,wide?13:0,16);
        bluetooth=new BluetoothPanel(this,signalCard,signalSource);
        LinearLayout setupCard=card();put(area,setupCard,wide?13:0,16);
        phone=new PhonePanel(this,device,setupCard);
        maintenance=new BoardPanel(this,setupCard);
        powerCard=row(!wide);powerCard.setGravity(Gravity.TOP);
        put(area,powerCard,wide?1:0,0);powerPanel=new PowerPanel(this,powerCard);
        LinearLayout modes=segments(powerPanel.adb,powerPanel.root);
        if(split){
            put(controls,modes,compact?0:2,0);put(controls,tabs,compact?0:3,10);
        }else{
            controls.addView(modes,new LinearLayout.LayoutParams(dp(270),-2));
            LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(dp(540),-2);
            tp.leftMargin=dp(16);controls.addView(tabs,tp);
        }
        TextView note=text("请驻车操作，随身携带原车钥匙。蓝牙感应和主驾微动可分别开启。",14,false);
        put(body,note,0,16);
        setContentView(sc);select();refresh();
    }
    void line(boolean entry){
        LinearLayout group=row(narrow);put(tuneCard,group,0,15);
        String name=entry?"开锁阈值":"锁车阈值";
        put(group,text(name,18,true),narrow?0:1,0);
        LinearLayout l=row(false);put(group,l,0,narrow?6:0);
        Button minus=button("−",()->edit(near+(entry?1:0),far+(entry?0:1)));
        Button plus=button("+",()->edit(near-(entry?1:0),far-(entry?0:1)));
        minus.setContentDescription(name+"降低 1 dBm");
        plus.setContentDescription(name+"提高 1 dBm");
        l.addView(minus,new LinearLayout.LayoutParams(dp(52),dp(52)));
        TextView t=text("",19,true);t.setGravity(Gravity.CENTER);
        l.addView(t,new LinearLayout.LayoutParams(narrow?0:dp(118),-2,narrow?1:0));
        l.addView(plus,new LinearLayout.LayoutParams(dp(52),dp(52)));
        if(entry){nearText=t;nearDown=minus;nearUp=plus;}else{farText=t;farDown=minus;farUp=plus;}
    }
    void select(){
        boolean root=AccessMode.root(this);
        if(!root)handleTab=signalTab=false;
        signalButton.setVisibility(root?View.VISIBLE:View.GONE);
        signalCard.setVisibility(signalTab?View.VISIBLE:View.GONE);
        signalSource.setVisibility(signalTab?View.VISIBLE:View.GONE);
        segment(signalButton,signalTab);
        microTab.setVisibility(root?View.VISIBLE:View.GONE);
        segment(setup,setupTab);
        channels.setVisibility(setupTab || signalTab?View.GONE:View.VISIBLE);
        segment(microTab,!powerTab && handleTab);segment(rangeTab,!setupTab && !powerTab && !handleTab && !signalTab);segment(powerTabButton,powerTab);
        segment(usb,!air);segment(ble,air);
        micro.pair.setVisibility(handleTab?View.VISIBLE:View.GONE);
        sub.setVisibility(handleTab || signalTab || setupTab?View.GONE:View.VISIBLE);
        microCard.setVisibility(!powerTab && handleTab?View.VISIBLE:View.GONE);tuneCard.setVisibility(setupTab || powerTab || handleTab || signalTab?View.GONE:View.VISIBLE);
        deviceCard.setVisibility(powerTab?View.GONE:View.VISIBLE);powerCard.setVisibility(powerTab?View.VISIBLE:View.GONE);
    }
    void openSetup(){
        if(busy)return;
        car.clear();powerTab=handleTab=signalTab=false;
        if(air)mode(false);
        setupTab=true;scroll.scrollTo(0,0);select();refresh();phone.inspect();autoReader.soon();
    }
    void openPower(){if(busy)return;phone.reset(false);setupTab=false;powerTab=true;handleTab=signalTab=false;scroll.scrollTo(0,0);select();refresh();autoReader.soon();}
    void openSignal(){
        if(busy || !AccessMode.root(this))return;
        phone.reset(false);car.clear();setupTab=powerTab=handleTab=false;
        signalTab=true;
        if(air)mode(false);
        scroll.scrollTo(0,0);select();refresh();autoReader.soon();
    }
    void tab(boolean micro){
        if(busy || (micro && !AccessMode.root(this)))return;
        phone.reset(false);setupTab=false;powerTab=false;
        signalTab=false;handleTab=micro;
        if(micro && air)mode(false);
        if(micro)this.micro.live.setText("正在获取车况…");
        scroll.scrollTo(0,0);
        select();refresh();autoReader.soon();
    }
    void mode(boolean radio){
        if(busy || setupTab || (signalTab && radio) || air==radio)return;
        air=radio;current=null;near=70;far=80;
        info=air?"仅用于调参。断开已回连的手机，板子空闲时长按 BOOT 2 秒再松开，90 秒内读取。配对手机请进「设备配对」。":"请接入 C3 并允许 USB 访问。";
        select();refresh();autoReader.soon();
    }
    String bound(){return prefs.getString(CarProbeService.BOARD,"");}
    private final CarProbeService.Observer pressObserver=finished->{
        if(!resumed)return;
        if(CarProbeService.pressPending())autoReader.invalidate();
        if(handleTab){
            pressSummary();
            micro.refresh();
        }
        if(finished)autoReader.afterPress();
    };
    private void pressSummary(){
        pressStatus.setText(DrivePause.active(prefs)?DrivePause.label(DrivePause.get(prefs))+" · 车机联动暂停":CarProbeService.sensorStatus);
        pressDetail.setText("信号  "+CarProbeService.samples+"     本次按压  "+CarProbeService.pressed+"     C3 回执  "+CarProbeService.received+"\n"+CarProbeService.last);
    }
    void refresh(){
        // A replacement Activity can appear while a previous USB task is unwinding.
        // Release only the busy state that this Activity borrowed from that task.
        if(BoardUpdate.installing){
            if(!busy)waitingForMaintenance=true;
            busy=true;
        }else if(waitingForMaintenance){
            waitingForMaintenance=false;
            if(!awaitUsb && !awaitBle && !phone.keys.isWriting())busy=false;
        }
        boolean preparing=firstPanel!=null && firstPanel.preparing();
        String justReady=setupTab && current==null && firstPanel!=null?firstPanel.startedId():"";
        title.setText(preparing?(firstPanel.recovering()?"C3 原板恢复":"C3 新板"):justReady.isEmpty()?label():"C3  ·  "+justReady);
        String status=preparing?"烧录时请保持供电，不要拔线或切换页面。":
                justReady.isEmpty()?info:"已确认 C3 启动，可以读取参数并核对绑定。";
        if(setupTab && current!=null && !awaitUsb && current.id.equals(bound()))status="USB 已连接，板号与车机绑定一致。"+
                (UsbGrantRecovery.status.isEmpty()?"":"\n"+UsbGrantRecovery.status);
        if(handleTab && current!=null && !busy)status="USB 传递按压。请核对本次连接的板号。";
        if(signalTab && current!=null && !busy)status=autoReader.solo?
                "C3 独立判断靠近，车机同步设置和记录。":"C3 通过蓝牙识别手机，车机通过 USB 核对车况。";
        detail.setText(status);
        boolean change=current!=null && (current.near!=near || current.far!=far);
        sub.setText(current==null?"读取后可调节，草稿按板号保存":(current.kind=='D'?"板上默认":"板上已存")+"   开锁 −"+current.near+"   锁车 −"+current.far+" dBm"+(change?"\n待写入   开锁 −"+near+"   锁车 −"+far+" dBm":""));
        nearText.setText(current==null?"—":"−"+near+" dBm");farText.setText(current==null?"—":"−"+far+" dBm");
        summary.setText((current==null?"两项至少相隔 5 dB":"间隔 "+(far-near)+" dB"+(far-near==5?"，已到最小间隔":""))+"。拖动左点调锁车，右点调解锁。写入后生效。");
        scale.setVisibility(current==null?View.GONE:View.VISIBLE);
        scale.sync();
        for(Button b:new Button[]{usb,read,setup,rangeTab,signalButton,microTab,powerTabButton})enable(b,!busy);
        enable(ble,!busy && !handleTab && !signalTab);
        read.setText(setupTab?"读取 USB 开发板":busy && !car.active?"处理中…":"读取板上参数");
        boolean edit=current!=null && !busy;
        enable(undo,edit && change);
        if(!Boolean.valueOf(current==null).equals(read.getTag())){style(read,current==null);read.setTag(current==null);}
        enable(nearUp,edit && Profile.valid(near-1,far));enable(nearDown,edit && Profile.valid(near+1,far));
        enable(farUp,edit && Profile.valid(near,far-1));enable(farDown,edit && Profile.valid(near,far+1));
        enable(defaults,edit && (near!=70 || far!=80));
        enable(write,edit && (change || current.kind=='D') && Profile.valid(near,far));
        String id=bound();
        identity.setVisibility(!air && !signalTab && (current!=null || !id.isEmpty())?View.VISIBLE:View.GONE);
        read.setVisibility(preparing || (signalTab && current!=null)?View.GONE:View.VISIBLE);
        bind.setVisibility(!air && current!=null && (!signalTab || !current.id.equals(id))?View.VISIBLE:View.GONE);
        identity.setText(id.isEmpty()?(current==null?"尚未绑定，先通过 USB 读取开发板。":"尚未绑定，请确认上方板号。"):
            "已绑定 C3   ·   "+id+(current!=null && !id.equals(current.id)?"\n当前接入的板子与绑定不符":""));
        bind.setText(current==null?"先读取当前 C3":id.isEmpty()?"绑定当前 C3":!id.equals(current.id)?"更换绑定的 C3":"解除车机绑定");
        enable(bind,!busy && !air && current!=null);
        SignalHistory.visible=resumed && signalTab && !air;
        car.refresh();phone.refresh();
        if(maintenance!=null)maintenance.refresh();
        if(firstPanel!=null)firstPanel.refresh();
        micro.refresh();bluetooth.refresh();
        powerPanel.refresh();
        pressSummary();
        boolean shared=bluetooth.autoBits()!=0 || prefs.getBoolean(FreezeReview.KEY,false);
        start.setText(CarProbeService.active?(shared?"停止共用监听（含蓝牙感应）":"停止监听"):"启动监听");
    }
    void bindBoard(){
        final Profile shown=current;
        String id=bound();
        final String next=current==null || id.equals(current.id)?"":current.id;
        String title=next.isEmpty()?"解除这台车机的 C3 绑定？":"绑定 C3  ·  "+next+"？";
        new KeyraDialog(this).destructive().setTitle(title).setMessage("会关闭微动和自动感应，重置选项与计数，保留手机绑定和车辆钥匙。")
          .setNegativeButton("取消",null).setPositiveButton("确认",(dialog,which)->{
              if(busy || air || shown==null || !shown.same(current) || !bound().equals(id))return;
              RestHistory.beforeOff(this,()->{
              DarkWatch.cancel(this);
              ActionLog.clear(prefs);
              prefs.edit().putString(CarProbeService.BOARD,next).remove(CarProbeService.OPTIONS).remove(CarProbeService.LIVE).remove(MicroPrep.PREF).remove(MediaKeeper.PREF).remove(Proximity.KEY).remove(Proximity.TREND).remove(Proximity.SOLO_TREND).remove(FreezeReview.KEY).remove(FreezeReview.RECENT).remove("review-stamp-v1")
                  .putInt(Proximity.REVISION,prefs.getInt(Proximity.REVISION,0)+1)
                  .putInt(CarProbeService.GENERATION,prefs.getInt(CarProbeService.GENERATION,0)+1).apply();
              UsbGrantRecovery.status="";
              if(!next.isEmpty())UsbGrantRecovery.remember(this,current);
              FreezeReview.status="";SignalHistory.live.clear();CarProbeService.resetStatus();micro.reset();phone.reset(false);refresh();phone.inspect();
              });
          }).show();
    }
    void toggleListen(){
        if(!AccessMode.root(this))return;
        if(CarProbeService.active)RestHistory.beforeOff(this,()->listen(false));
        else listen(true);
    }
    private void listen(boolean enable){
        boolean stop=!enable;
        if(stop)DarkWatch.cancel(this);
        prefs.edit().putBoolean(CarProbeService.MANUAL_STOP,stop).apply();
        Intent it=new Intent(this,CarProbeService.class);
        try{if(stop)stopService(it);else startForegroundService(it);}
        catch(RuntimeException e){CarProbeService.sensorStatus="车机未允许启动采集服务";}
        refresh();
    }
    void requestUsb(UsbManager m,UsbDevice device,boolean first){
        PendingIntent reply=PendingIntent.getBroadcast(this,9,new Intent(GRANT).setPackage(getPackageName()),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        usbId=device.getDeviceId();awaitUsb=true;firstGrant=first;busy=true;
        if(first)autoReader.invalidate();
        else info="等待 USB 授权。请在系统弹窗中允许 Keyra 访问当前 C3，可勾选「一律打开」。";
        refresh();
        main.postDelayed(grantTimeout,60000);m.requestPermission(device,reply);
        main.removeCallbacks(verifyGrant);main.postDelayed(verifyGrant,650);
    }
    private String[] radioPermissions(){
        return Build.VERSION.SDK_INT>=31?new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT}:new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }
    void begin(boolean save){
        if(busy)return;
        autoReader.invalidate();
        phone.reset(false);car.clear();busy=true;requestedWrite=save;
        info=air?"正在查找处于维护模式的 C3…":"正在检查 USB 连接…";refresh();
        try{
            if(!air){
                UsbManager m=getSystemService(UsbManager.class);
                UsbDevice device=BoardLink.find(m);
                if(!m.hasPermission(device)){
                    requestUsb(m,device,false);return;
                }
            }else{
                String[] needed=radioPermissions();
                for(String p:needed)if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED){
                    awaitBle=true;main.postDelayed(grantTimeout,60000);requestPermissions(needed,7);return;
                }
            }
            perform(save);
        }catch(IOException e){failed(e.getMessage());}
        catch(RuntimeException e){failed("该车机没有开放设备访问权限");}
    }
    public void onRequestPermissionsResult(int id,String[] p,int[] codes){
        super.onRequestPermissionsResult(id,p,codes);
        if(id!=7 || !busy || !air || !awaitBle)return;
        for(int code:codes)if(code!=PackageManager.PERMISSION_GRANTED){failed("蓝牙扫描未授权，可以改用 USB");return;}
        if(codes.length==0){failed("已取消授权");return;}
        for(String permission:radioPermissions())if(checkSelfPermission(permission)!=PackageManager.PERMISSION_GRANTED){
            failed("蓝牙扫描或连接权限不完整，请在系统中授权或改用 USB");return;
        }
        perform(requestedWrite);
    }
    void failed(String msg){
        if(firstGrant){firstGrant=false;firstPanel.granted(false);}
        awaitUsb=awaitBle=false;main.removeCallbacks(grantTimeout);
        busy=false;current=null;near=70;far=80;info=msg;refresh();
    }
    void perform(boolean save){
        awaitUsb=awaitBle=false;main.removeCallbacks(grantTimeout);
        final int connection=connectionGeneration;
        final Profile previous=save?current:null;
        final boolean radio=air;
        final int n=near,f=far;
        if(save && previous==null){failed("请先重新读取");return;}
        info=save?"正在核对板号及当前参数…":radio?"正在扫描 90 秒维护窗口内的 C3…":"正在读取板端参数…";refresh();
        BoardLink.Prompt prompt=()->main.post(()->{
            if(!isDestroyed() && connection==connectionGeneration){
                info="已核对暂存值。请在 25 秒内按住板上 BOOT 约 2 秒再松开，等待回读。";
                refresh();
            }
        });
        io.execute(()->{
            try{
                if(connection!=connectionGeneration)throw new IOException("C3 连接已变化，请重新读取");
                final Profile got;
                if(radio){
                    try(BoardLink link=BoardLink.Radio.open(getApplicationContext())){got=link.transact(previous,n,f,prompt);}
                }else synchronized(BoardLink.Usb.LOCK){
                    UsbManager m=getSystemService(UsbManager.class);
                    try(BoardLink link=new BoardLink.Usb(m,BoardLink.find(m))){got=link.transact(previous,n,f,prompt);}
                }
                main.post(()->{
                    if(isDestroyed() || connection!=connectionGeneration)return;
                    accept(got,save,radio);
                    if(!save && !radio)UsbGrantRecovery.remember(this,got);
                });
            }catch(Exception e){
                final String msg=radio && e instanceof SecurityException?"蓝牙访问被系统拒绝，请检查附近设备权限或改用 USB":
                        (e instanceof IOException || e instanceof IllegalArgumentException) && e.getMessage()!=null?e.getMessage():"无法核实结果，请检查权限并重新读取";
                main.post(()->{if(!isDestroyed() && connection==connectionGeneration)failed(msg);});
            }
        });
    }
    void edit(int n,int f){
        if(!Profile.valid(n,f) || busy || current==null)return;
        near=n;far=f;
        SharedPreferences.Editor e=prefs.edit();
        if(n==current.near && f==current.far)e.remove(current.draftKey());
        else e.putString(current.draftKey(),current.draft(n,f));
        e.apply();info=(n==current.near && f==current.far)?"与板上参数一致。":"待写入，尚未修改开发板。";refresh();
    }
    void accept(Profile got,boolean save,boolean radio){
        current=got;near=got.near;far=got.far;busy=false;
        String pending=prefs.getString(got.draftKey(),null);
        int[] restored=save?null:got.restore(pending);
        info=save?"写入成功，回读一致。":radio?"已通过蓝牙读取，请核对板号。":"已通过 USB 读取，请核对板号。";
        if(restored!=null){
            near=restored[0];far=restored[1];info+=" 已恢复这块板未写入的草稿。";
        }else if(pending!=null){
            prefs.edit().remove(got.draftKey()).apply();if(!save)info+=" 板上参数已更新，旧草稿已失效。";
        }
        refresh();phone.inspect();
    }
    AlertDialog.Builder sheet(String name,View content){
        return new KeyraDialog(this)
                .setTitle(name).setView(content).setPositiveButton("完成",null);
    }
    void signalPreview(){
        int n=near,f=far;
        LinearLayout box=card();
        put(box,text((current==null?"默认示例":current.near!=n || current.far!=f?"未写入草稿":"板上参数")+"    开锁 −"+n+"    锁车 −"+f+" dBm",16,false),0,0);
        TextView result=text("",19,true);put(box,result,0,14);
        SeekBar slider=new SeekBar(this);slider.setMax(70);slider.setMinimumHeight(dp(52));
        android.content.res.ColorStateList bright=android.content.res.ColorStateList.valueOf(dark?0xff7ebaff:blue);
        slider.setProgressTintList(bright);slider.setThumbTintList(bright);
        slider.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(dark?0xff686e79:0xffaab2bf));slider.setContentDescription("模拟信号强度");
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar b){}
            public void onStopTrackingTouch(SeekBar b){}
            public void onProgressChanged(SeekBar b,int value,boolean user){
                result.setText((value-100)+" dBm   ·   "+Profile.band(n,f,value-100));
            }
        });
        put(box,slider,0,8);slider.setProgress(100-(n+f)/2);
        put(box,text("向右拖动模拟靠近，向左模拟远离。不会读手机信号、修改参数或控制车辆。",15,false),0,8);
        sheet("模拟信号强弱",box).show();
    }
    void resumeListener(){UsbAttachActivity.resumeListener(this);}
    @Override public void onBackPressed(){if(!BoardUpdate.installing)super.onBackPressed();}
    protected void onResume(){
        super.onResume();appearance.systemChanged(getResources().getConfiguration());resumed=true;CarProbeService.observer=pressObserver;resumeListener();autoReader.resume();main.removeCallbacks(update);main.post(update);
        if(awaitUsb){main.removeCallbacks(verifyGrant);main.post(verifyGrant);}
    }
    protected void onPause(){powerPanel.updates.cancel();firstPanel.leave();bluetooth.assist.cancel();if(CarProbeService.observer==pressObserver)CarProbeService.observer=null;resumed=SignalHistory.visible=false;autoReader.pause();phone.reset(true);car.clear();main.removeCallbacks(update);super.onPause();}
    protected void onDestroy(){adbCheck.close();unregisterReceiver(grant);unregisterReceiver(detach);io.shutdownNow();main.removeCallbacksAndMessages(null);super.onDestroy();}
}

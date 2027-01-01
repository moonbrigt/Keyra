package cn.keyra.community;

import android.app.*;
import android.content.*;
import android.hardware.usb.*;
import android.os.*;
import java.util.concurrent.*;

public final class CarProbeService extends Service {
    static final String CONTROL="probe-control", MANUAL_STOP="manual-stop", BOARD="c3-tag";
    static final String STOP="cn.keyra.community.STOP", OPTIONS="micro-bridge-v2", GENERATION="binding-generation";
    static final String LIVE="forward-physical-press-v3";
    int choices(){return Micro.options(getSharedPreferences(CONTROL,0).getInt(OPTIONS,0));}
    private boolean forward(){return getSharedPreferences(CONTROL,0).getBoolean(LIVE,false);}
    static volatile String observation="等待本次按压后的车况";
    static volatile long observedAt=-1;
    private final ScheduledExecutorService checks=Executors.newSingleThreadScheduledExecutor();
    private volatile int sequence;
    private final Press.Interval interval=new Press.Interval();
    // Published on the main thread. Only the most recent press can release USB priority.
    interface Observer { void changed(boolean finished); }
    static Observer observer;
    private static volatile Object pending;
    static boolean pressPending(){return pending!=null;}
    static boolean boardInUse(){
        CarProbeService s=listener;
        return pressPending() || (s!=null && s.proximity.maintenanceBusy());
    }
    static void publish(boolean finished){if(observer!=null)observer.changed(finished);}
    static Object beginPress(){
        Object token=new Object();
        pending=token;lastTiming=null;publish(false);return token;
    }
    static void endPress(Object token){
        if(token!=pending)return;
        pending=null;publish(true);
    }
    static int pressDelay(String state){
        return PowerEvent.needsSnapshot(state)?135:45;
    }
    int generation(){return getSharedPreferences(CONTROL,0).getInt(GENERATION,0);}
    int signalGeneration(){return getSharedPreferences(CONTROL,0).getInt(Proximity.REVISION,0);}
    int pressNumber(){return sequence;}
    int epoch(){return epoch;}
    boolean trendEnabled(){return getSharedPreferences(CONTROL,0).getBoolean(Proximity.TREND,false);}
    int autoBits(){return Proximity.options(getSharedPreferences(CONTROL,0).getInt(Proximity.KEY,0));}
    boolean reviewEnabled(){return getSharedPreferences(CONTROL,0).getBoolean(FreezeReview.KEY,false);}
    private static final String FREEZE_AT="micro-press-elapsed",FREEZE_BOOT="micro-press-boot";
    private volatile long pressAt=-1;
    private int boot;
    long freezeLeft(long now){return Proximity.remaining(pressAt,now);}
    private void freeze(long now){
        pressAt=now;
        getSharedPreferences(CONTROL,0).edit().putLong(FREEZE_AT,now).putInt(FREEZE_BOOT,boot).apply();
    }
    private final Proximity proximity=new Proximity(this);
    private final RestHistory restHistory=new RestHistory();
    boolean canObserveReview(String board){return restHistory.capable(board);}
    boolean keepReview(){
        return reviewEnabled() && proximity.review.scheduled() &&
            proximity.review.selected(choices(),autoBits());
    }
    final Passive23 comparison=new Passive23(this);
    private final MicroPrep prep=new MicroPrep(this);
    String preparedApproach(String request){return prep.approach(request);}
    String preparedDeparture(String request){return prep.departure(request);}
    private DrivePause pause;
    private SharedPreferences settings;
    int bootNumber(){return boot;}
    boolean available(){return listener==this && active && !stopped() && AccessMode.ready(this);}
    boolean paused(){return settings!=null && DrivePause.active(settings);}
    static CarProbeService current(){return listener;}
    void resetForMode(){
        proximity.modeChanged();
        pause.clear();
        restHistory.resetMode();
        last="模式切换，等待新按压";
    }
    boolean prepareEnabled(){
        return active && !paused() && forward() && choices()!=0 && !stopped() && AccessMode.ready(this)
                && getSharedPreferences(CONTROL,0).getBoolean(MicroPrep.PREF,false);
    }
    static void resetStatus(){
        MicroPrep.status="";lastTiming=null;ApproachTiming.latest="";Proximity.lastDecision="";received=pressed=samples=0;last="等待按压";observation="等待本次按压后的车况";observedAt=-1;
    }
    static volatile boolean active;
    private ReviewWake trial;
    private static volatile CarProbeService listener;
    private MediaKeeper media;
    private static volatile MediaKeeper retiring;
    static String mediaOffStatus(){
        MediaKeeper prior=retiring;
        return prior==null?"多媒体保活已关闭":prior.releaseStatus();
    }
    static void disableMedia(SharedPreferences prefs){
        // Persist before releasing the lock: the head unit may sleep immediately.
        boolean saved=prefs.edit().putBoolean(MediaKeeper.PREF,false).commit();
        CarProbeService s=listener;
        if(s!=null)s.syncMedia(prefs);
        if(!saved)prefs.edit().putBoolean(MediaKeeper.PREF,false).apply();
    }
    static void retryCollector(){
        CarProbeService s=listener;
        if(s!=null && active && !s.stopped() && !RootSensorBridge.ready() && !boardInUse() && !BoardUpdate.installing)
            s.listen();
    }
    private final SharedPreferences.OnSharedPreferenceChangeListener mediaPrefs=(p,name)->{
        if(MediaKeeper.PREF.equals(name) || MANUAL_STOP.equals(name) ||
                BOARD.equals(name) || AccessMode.KEY.equals(name))syncMedia(p);
    };
    // All changes of ownership run on the main thread. The pipe never shares the USB queue.
    private void syncMedia(SharedPreferences p){
        boolean wanted=listener==this && active && MediaKeeper.wanted(p);
        if(wanted && media==null){
            retiring=null;
            String apk=getPackageCodePath();
            media=new MediaKeeper(()->new MediaKeeper.Pipe(apk));
            media.start();
        }else if(!wanted && media!=null){
            retiring=media;
            media.close();
            media=null;
        }
    }
    static String mediaStatus(){
        CarProbeService service=listener;
        MediaKeeper m=service==null?null:service.media;
        return m==null?"等待启动监听":m.status(SystemClock.elapsedRealtime());
    }
    static ReviewWake trial(){
        CarProbeService s=listener;
        return s==null?null:s.trial;
    }
    static boolean requestWake(String board){
        CarProbeService s=listener;
        return active && s!=null && !s.stopped() && s.reviewEnabled() && board.equals(s.bound())
                && s.proximity.review.requestWake(board);
    }
    static volatile String sensorStatus="未启动",last="等待按压";
    static volatile int received,pressed,samples;
    static volatile PressTiming lastTiming;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor io=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<Runnable>(8));
    private HandleSensor sensor;
    private volatile int epoch;
    private int failures;
    private final Runnable retry=()->{if(active && !stopped())listen();};
    private boolean stopped(){return !AccessMode.root(this) || getSharedPreferences(CONTROL,0).getBoolean(MANUAL_STOP,false);}
    String bound(){return getSharedPreferences(CONTROL,0).getString(BOARD,"");}
    @Override public IBinder onBind(Intent i){return null;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent!=null && STOP.equals(intent.getAction())){
            DarkWatch.cancel(this);
            getSharedPreferences(CONTROL,0).edit().putBoolean(MANUAL_STOP,true).apply();
            checks.execute(()->{
                SharedPreferences p=getSharedPreferences(CONTROL,0);
                String owner=p.getString(RestHistory.OWNER,"");
                if(!owner.isEmpty() && !RestHistory.disable(this,owner)){
                    p.edit().putBoolean(MANUAL_STOP,false).apply();
                    ui.post(()->android.widget.Toast.makeText(this,"C3 仍可能自主解锁，请接回原板后再停止监听",android.widget.Toast.LENGTH_LONG).show());
                    return;
                }
                if(!owner.isEmpty())p.edit().remove(RestHistory.OWNER).apply();
                try{restHistory.poll(this,true);}
                finally{stopSelf(id);}
            });
            return START_NOT_STICKY;
        }
        if(BoardUpdate.installing && active)return START_STICKY;
        if(BoardUpdate.installing || stopped()){stopSelf();return START_NOT_STICKY;}
        if(active)return START_STICKY;
        String channel="handle-observation";
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(channel,"车载钥匙联动",NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,2,new Intent(this,CarProbeService.class).setAction(STOP),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        startForeground(401,new Notification.Builder(this,channel).setSmallIcon(getApplicationInfo().icon)
            .setContentTitle(MainActivity.APP_NAME).setContentText("车况监听中，按设置处理蓝牙感应和微动").setOngoing(true).setContentIntent(pi)
            .addAction(new Notification.Action.Builder(null,"停止",stop).build()).build());
        boot=android.provider.Settings.Global.getInt(getContentResolver(),"boot_count",-1);
        SharedPreferences prefs=getSharedPreferences(CONTROL,0);
        settings=prefs;pause=new DrivePause(this,prefs);
        proximity.review.attach(prefs);
        trial=ReviewWake.forService(this,prefs);
        proximity.review.attachWake(trial);
        listener=this;
        if(prefs.getInt(FREEZE_BOOT,-2)==boot)pressAt=prefs.getLong(FREEZE_AT,-1);
        resetStatus();active=true;listen();
        prefs.registerOnSharedPreferenceChangeListener(mediaPrefs);
        syncMedia(prefs);
        checks.schedule(this::sampleSignal,800,TimeUnit.MILLISECONDS);
        // Allow the local ADB service time to finish starting. Never share the press or USB queue.
        ui.postDelayed(()->{if(active && !stopped())cn.keyra.community.usb.UsbParking.recheck(this);},8000);
        return START_STICKY;
    }
    private void sampleSignal(){
        try{
            if(trial!=null)trial.tick(SystemClock.elapsedRealtime());
            if(BoardUpdate.installing)return;
            if(paused())pause.poll();
            else{proximity.poll();if(!paused())prep.poll();if(!paused())restHistory.poll(this,false);}
        }
        finally{
            if(!checks.isShutdown())try{
                checks.schedule(this::sampleSignal,proximity.delay(),TimeUnit.MILLISECONDS);
            }catch(RejectedExecutionException closed){/* service stopped during poll */}
        }
    }
    private void listen(){
        if(stopped())return;
        ui.removeCallbacks(retry);
        ++epoch;
        if(sensor!=null)sensor.stop();
        final Press pulse=new Press();
        sensorStatus="正在连接车身服务";
        sensor=new HandleSensor(this,new HandleSensor.Sink(){
            public void onStatus(String code){
                boolean ok="root_registered".equals(code)||"root_listening".equals(code);
                pulse.health(ok,SystemClock.elapsedRealtime());
                if(ok){
                    if("root_registered".equals(code))android.util.Log.i("KeyraPress","listener ready");
                    failures=0;ui.removeCallbacks(retry);sensorStatus="正在监听";
                }
                else{
                    ++epoch;
                    boolean wait="root_requesting".equals(code)||"root_connecting".equals(code);
                    sensorStatus=wait?"等待 ROOT 授权与采集":"采集不可用，请检查车型和权限";
                    if(!wait && code.startsWith("root_")){
                        ui.removeCallbacks(retry);
                        ui.postDelayed(retry,Math.min(60000L,2000L<<Math.min(failures++,5)));
                    }
                }
            }
            private void recordFiltered(){
                if(pulse.filtered()!=null && active && !stopped() && forward()){
                    proximity.review.cancel();
                    ActionLog.note(getSharedPreferences(CONTROL,0),bound(),"主驾微动",0,ActionLog.SKIP,pulse.filtered()+"，未发送");
                }
            }
            public void onLevel(int value,long captured){
                samples++;
                if(BoardUpdate.installing){pulse.sample(-1,SystemClock.elapsedRealtime());return;}
                long now=SystemClock.elapsedRealtime();
                // Collector and service use the same boot clock. A delayed sample must
                // never gain freshness by waiting for IPC, main thread or USB.
                if(captured<0 || captured>now){pulse.sample(-1,now);return;}
                long at=pulse.sample(value,captured);
                recordFiltered();
                if(pulse.started() && active && !stopped()){
                    proximity.review.cancel();
                    if(pulse.awaitingInitialRepeat()){
                        // No freeze from an isolated high. Log a missing release once, in this session only.
                        int listening=epoch;
                        ui.postDelayed(()->{
                            if(epoch==listening && pulse.expireFirst(captured,SystemClock.elapsedRealtime()))recordFiltered();
                        },Math.max(0,Press.MAX_HOLD_MS+1-(now-captured)));
                    }else if(!paused())freeze(now);
                }
                if(at<0 || !active || stopped() || !AccessMode.ready(CarProbeService.this))return;
                if(now-at>Press.MAX_HOLD_MS){
                    if(forward())ActionLog.note(getSharedPreferences(CONTROL,0),bound(),"主驾微动",0,ActionLog.SKIP,
                            "从本次按下采集到处理已过 "+(now-at)+" 毫秒，按压已过期，未发送");
                    return;
                }
                if(!paused())freeze(now);
                lastTiming=null;pressed++;
                int serial=++sequence;
                final int revision=signalGeneration();
                int gen=generation();
                observedAt=-1;observation="等待本次按压后的车况";
                String target=bound();
                if(target.isEmpty()){last="检测到按压，尚未绑定 C3";publish(false);return;}
                int ticket=epoch;
                last="检测到按压，等待 USB 回执";
                int bits=choices();
                boolean live=bits!=0 && forward() && !paused();
                if(live && reviewEnabled())proximity.review.arm(serial,now,signalGeneration(),epoch);
                PressTiming timing=live?new PressTiming(at,captured,now):null;
                ActionLog entry=live?new ActionLog(getSharedPreferences(CONTROL,0),target,"主驾微动",0,System.currentTimeMillis()-(SystemClock.elapsedRealtime()-at)):null;
                Object token=beginPress();
                try{io.execute(()->{
                    try{deliver(ticket,target,at,gen,serial,bits,live,timing,entry,revision,now);}
                    finally{
                        if(entry!=null)entry.interrupted();
                        if(timing!=null)timing.finish(SystemClock.elapsedRealtime());
                        ui.post(()->{
                            if(pending==token && matches(ticket,target,gen,serial))lastTiming=timing;
                            endPress(token);
                        });
                    }
                });}
                catch(RejectedExecutionException full){
                    last="队列已满，本次未发送";
                    if(entry!=null)entry.end(ActionLog.SKIP,last);
                    proximity.review.resolved(serial,"BUSY");endPress(token);
                }
                // One-way timestamp after dispatch. Bluetooth diagnostics never call deliver().
                comparison.reference(gen,at);
            }
        },true);
        sensor.start();
    }
    private boolean currentSession(int ticket,String target,int serial){
        return active && !BoardUpdate.installing && AccessMode.ready(this) && ticket==epoch && !stopped() && target.equals(bound()) && serial==sequence;
    }
    boolean matchesSignal(int ticket,String target,int gen,int serial){
        return currentSession(ticket,target,serial) && gen==signalGeneration();
    }
    private boolean matches(int ticket,String target,int gen,int serial){
        return currentSession(ticket,target,serial) && gen==generation();
    }
    private boolean valid(int ticket,String target,long at,int gen,int serial){
        if(!matches(ticket,target,gen,serial))return false;
        if(SystemClock.elapsedRealtime()-at<=1500)return true;
        last="本次按压或回执已超时";return false;
    }
    private void observe(int ticket,String target,int gen,int serial,int bits,long at){
        if(!matches(ticket,target,gen,serial) || SystemClock.elapsedRealtime()-at>6000)return;
        Micro.Snapshot result=VehicleState.sample(this);
        ui.post(()->{
            if(!matches(ticket,target,gen,serial) || bits!=getSharedPreferences(CONTROL,0).getInt(OPTIONS,0))return;
            long now=SystemClock.elapsedRealtime();
            if(now-at>6000 || !result.fresh(now)){observation="本次车况读取超时";return;}
            observedAt=result.sampled;
            observation=result.label()+"\n"+Micro.review(bits,result,now)+"，仅为按压后采样";
            publish(false);
        });
    }
    private void deliver(int ticket,String target,long at,int gen,int serial,int bits,boolean live,PressTiming timing,ActionLog entry,int revision,long released){
        String finalResult="UNCONFIRMED";
        try{
            synchronized(BoardLink.Usb.LOCK){
                if(timing!=null)timing.acquired(SystemClock.elapsedRealtime());
                if(!valid(ticket,target,at,gen,serial)){
                    if(entry!=null)entry.end(ActionLog.SKIP,"按压已超时或监听条件变化，未发送");return;
                }
                if(paused()){
                    String detail="临时驻留 · 已忽略微动，未发车控";
                    if(DrivePause.get(settings)==DrivePause.LOG && !DrivePause.busy()){
                        UsbManager manager=getSystemService(UsbManager.class);
                        try(BoardLink.Usb usb=new BoardLink.Usb(manager,BoardLink.find(manager))){
                            CarSession state=CarSession.request(q->usb.exchange(q,390),target,CarSession.Action.STATUS);
                            String value=VehicleState.report(this,target+" "+Proximity.nonce(),true,true);
                            if(DrivePause.confirmed(state,true) && valid(ticket,target,at,gen,serial)){
                                detail=DrivePause.press(state,value,bits,forward());received++;
                            }else detail="原板暂停状态或按压时效未确认，未发车控";
                        }catch(Exception unavailable){detail="USB 原板未应答，未发车控";}
                        ActionLog.note(settings,target,"演练 · 主驾微动",0,ActionLog.SKIP,detail);
                    }else if(DrivePause.get(settings)!=DrivePause.STAY)detail="正在核实暂停状态，未发车控";
                    last=detail;return;
                }
                if(live && interval.tooSoon(at)){
                    entry.result("PRESS_WAIT",PowerEvent.describe("PRESS_WAIT"));
                    ui.post(()->{if(matches(ticket,target,gen,serial))last=PowerEvent.describe("PRESS_WAIT");});
                    return;
                }
                UsbManager m=getSystemService(UsbManager.class);
                try(BoardLink.Usb usb=new BoardLink.Usb(m,BoardLink.find(m))){
                    if(live){
                        CarSession session=CarSession.parse(usb.exchange("KCAR?",360));
                        if(!valid(ticket,target,at,gen,serial)){
                            entry.end(ActionLog.SKIP,"检查 C3 后按压已过期或条件变化");return;
                        }
                        final int[] requested={0};
                        final FreezeReview.Transfer transfer=new FreezeReview.Transfer();
                        final boolean[] sawLocked={false};
                        String result=PowerEvent.button(new HandleEvent.Port(){
                            String previous;
                            public String exchange(String line)throws java.io.IOException{
                                if(session.timing && "CONNECTING".equals(previous) && line.startsWith("KHS2 "))
                                    return timing.decode(line.substring(5),usb.exchange("KTS2 "+line.substring(5)));
                                transfer.track(line);
                                return usb.exchange(prep.request(line,session));
                            }
                            public long now(){return SystemClock.elapsedRealtime();}
                            public boolean live(){return matches(ticket,target,gen,serial) && forward() && choices()==bits;}
                            public void pause()throws InterruptedException{Thread.sleep(pressDelay(previous));}
                            public boolean stateOnly(){return session.stateOnly;}
                            public boolean unlockAny(){return session.unlockAny;}
                            public boolean sideAck(){return session.sideAck;}
                            public String snapshot(String challenge){
                                long start=now();
                                String value=VehicleState.report(CarProbeService.this,challenge,session.sideAck,session.stateOnly);
                                if(previous==null){
                                    requested[0]=PowerEvent.direction(value,bits,session.unlockAny);
                                    entry.intended(requested[0]);
                                }
                                if(requested[0]==Micro.LOCK && value.startsWith("L111"))sawLocked[0]=true;
                                timing.read(start,now());
                                return value;
                            }
                            public void update(String state){
                                if(state.equals(previous))return;
                                timing.phase(state,now());entry.stage(state);
                                boolean count=previous==null;
                                previous=state;
                                ui.post(()->{if(live()){if(count)received++;last=PowerEvent.describe(state);publish(false);}});
                            }
                        },target,bits,at,session.monitor);
                        long confirmedAt=SystemClock.elapsedRealtime();
                        timing.finish(confirmedAt);
                        interval.result(result,confirmedAt);
                        finalResult=result;
                        if(session.farGuard && reviewEnabled() && matchesSignal(ticket,target,revision,serial)
                                && requested[0]==Micro.LOCK && FreezeReview.reviewable(result)){
                            proximity.review.schedule(serial,confirmedAt,false,bits,autoBits(),
                                    sawLocked[0] || FreezeReview.confirmed(result),false);
                            if(canObserveReview(target))proximity.review.transfer(serial,transfer,target,line->usb.exchange(line,360));
                        }else if(session.farGuard && !Press.unlocked(result)){
                            proximity.review.finish(serial,"本次未形成有效锁车请求，不复核");
                        }
                        entry.result(result,PowerEvent.describe(result)+timing.logNote(session.state)+transfer.note());
                        // This was a physical press. Only Bluetooth actions belong on the signal chart.
                        ui.post(()->{
                            if(!matches(ticket,target,gen,serial))return;
                            last=PowerEvent.describe(result);
                            long receivedAt=SystemClock.elapsedRealtime();
                            checks.schedule(()->observe(ticket,target,gen,serial,bits,receivedAt),350,TimeUnit.MILLISECONDS);
                            checks.schedule(()->observe(ticket,target,gen,serial,bits,receivedAt),2400,TimeUnit.MILLISECONDS);
                        });
                        return;
                    }
                    String req=Press.request(target,usb.exchange("KHT?"));
                    if(!valid(ticket,target,at,gen,serial))return;
                    String answer=usb.exchange(req);
                    if(!valid(ticket,target,at,gen,serial))return;
                    if(!Press.receipt(req,answer)){last="回执不匹配";return;}
                    ui.post(()->{
                        if(!matches(ticket,target,gen,serial))return;
                        received++;last="C3 已收到按压，未发送车控指令";
                        if(Micro.options(bits)==0){observation="未开启核验";return;}
                        observation="正在读取按压后的车况…";
                        checks.schedule(()->observe(ticket,target,gen,serial,bits,at),350,TimeUnit.MILLISECONDS);
                        checks.schedule(()->observe(ticket,target,gen,serial,bits,at),2400,TimeUnit.MILLISECONDS);
                    });
                }
            }
        }catch(Exception error){
            if(entry!=null && error instanceof BoardLink.UsbUnavailable)entry.end(ActionLog.SKIP,((BoardLink.UsbUnavailable)error).skipped);
            ui.post(()->{
                if(matches(ticket,target,gen,serial))last=error instanceof BoardLink.UsbUnavailable?
                    "本次微动未发送 · "+error.getMessage():error instanceof IllegalArgumentException?"开发板不匹配":
                    live?"未取得完整回执，请核对实车和 C3 固件，勿立即重复按压":
                    error instanceof java.io.IOException?error.getMessage():"未收到回执，请检查 USB 连接与授权";
            });
        }finally{
            if(live)proximity.review.resolved(serial,matches(ticket,target,gen,serial)?finalResult:"CHANGED");
        }
    }
    void verifyLocks(SharedPreferences p,ActionLog.Entry row){
        String target=bound();
        int gen=generation(), serial=sequence, ticket=epoch;
        long start=SystemClock.elapsedRealtime();
        if(p!=settings || target.isEmpty() || !available() || paused())return;
        class Proof implements Runnable {
            boolean valid(){
                return available() && !paused() && ticket==epoch && gen==generation() && serial==sequence &&
                        target.equals(bound()) && ActionLog.currentProof(p,row);
            }
            void later(long delay){
                try{checks.schedule(this,delay,TimeUnit.MILLISECONDS);}catch(RejectedExecutionException ignored){}
            }
            public void run(){
                if(!valid())return;
                long at=SystemClock.elapsedRealtime();
                if(at-start>DepartureWait.LIMIT){ActionLog.verified(p,row,null,null);return;}
                String first=DoorProof.sample(CarProbeService.this);
                try{
                    checks.schedule(()->{
                        if(!valid())return;
                        String second=DoorProof.sample(CarProbeService.this);
                        long now=SystemClock.elapsedRealtime();
                        if(!valid())return;
                        boolean timely=now-at<=1600 && now-start<=DepartureWait.LIMIT;
                        boolean watchSkipped=row.result==ActionLog.SKIP && (!"L111D".equals(first) || !first.equals(second));
                        if((!timely || DoorProof.stable(first,second)=='X' || watchSkipped) && now-start<DepartureWait.LIMIT-1600
                                && RootSensorBridge.motion()!=2){
                            later(Math.max(1,Math.min(at+DepartureWait.INTERVAL-now,start+DepartureWait.LIMIT-1600-now)));return;
                        }
                        ActionLog.verified(p,row,timely?first:null,timely?second:null);
                    },480,TimeUnit.MILLISECONDS);
                }catch(RejectedExecutionException ignored){}
            }
        }
        new Proof().later(500);
    }
    @Override public void onDestroy(){
        if(listener==this)listener=null;
        getSharedPreferences(CONTROL,0).unregisterOnSharedPreferenceChangeListener(mediaPrefs);
        if(media!=null){retiring=media;media.close();media=null;}
        if(trial!=null)trial.close();
        active=false;MicroPrep.status="";pending=null;lastTiming=null;epoch++;proximity.cancelWait("监听已停止");proximity.review.clear("监听已停止，复核未完成");SignalHistory.live.clear();ui.removeCallbacksAndMessages(null);
        if(sensor!=null)sensor.stop();
        comparison.close();io.shutdownNow();checks.shutdownNow();sensorStatus="已停止";stopForeground(true);super.onDestroy();
    }
}

package cn.keyra.community;

import android.os.SystemClock;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns one lease-bound Root observer. Never performs process I/O on the UI thread. */
final class RootSensorBridge implements Runnable {
    private static volatile RootSensorBridge vehicleSource;
    static boolean ready(){
        RootSensorBridge source=vehicleSource;
        Attempt current=source==null?null:source.active;
        return current!=null && !source.stopped && current.registered && !current.cancelled.get()
            && !current.done && !current.expired && !current.terminal
            && SystemClock.elapsedRealtime()-current.receivedAt<12000;
    }
    static String vehicleReport(String challenge){return vehicleReport(challenge,false);}
    static String vehicleReport(String challenge,boolean stateOnly){
        RootSensorBridge source=vehicleSource;
        if(source==null)return null;
        Attempt current=source.active;
        return current==null?VehicleState.UNKNOWN:current.report(challenge,stateOnly?"STAT":"READ");
    }
    // A missing reply is distinguishable only for the guarded post-off path.
    static VehicleState.Reading departureReading(String challenge){
        RootSensorBridge source=vehicleSource;
        Attempt current=source==null?null:source.active;
        if(current==null || !ready())return VehicleState.Reading.invalid();
        String value=current.request(challenge,"STAT");
        if(vehicleSource!=source || source.active!=current || !ready())return VehicleState.Reading.invalid();
        return value==null?VehicleState.Reading.timeout():
                new VehicleState.Reading(value.length()==5?VehicleState.normalize(value,true):"X000X");
    }
    static int motion(){
        RootSensorBridge source=vehicleSource;
        Attempt current=source==null?null:source.active;
        if(current==null || !ready())return 0;
        String result=current.report("00000000 000000000000","MOVE");
        return "P".equals(result)?1:"M".equals(result)?2:0;
    }
    static String doorStates(){return doorStates(false);}
    static String doorStates(boolean afterPower){
        RootSensorBridge source=vehicleSource;
        Attempt current=source==null?null:source.active;
        if(current==null || !ready())return "XXXXX";
        String value=current.request("00000000 000000000000","FIVE");
        if(afterPower && value==null && ready() && vehicleSource==source && source.active==current
                && !CarProbeService.pressPending())
            value=current.request("00000000 000000000000","FIVE");
        if(afterPower && (!ready() || vehicleSource!=source || source.active!=current))return "XXXXX";
        return value!=null && value.matches("[OCX]{5}")?value:"XXXXX";
    }
    static String driverDoor(){
        RootSensorBridge source=vehicleSource;
        Attempt current=source==null?null:source.active;
        if(current==null || !ready())return "X";
        String state=current.report("00000000 000000000000","DOOR");
        return "C".equals(state)||"O".equals(state)?state:"X";
    }
    interface Sink {
        void status(String code, String detail);
        void sample(int level,long captured);
    }
    private final String apk;
    private final Sink sink;
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean stopped;
    private volatile Attempt active;
    private final boolean parkOnly;
    private final java.util.concurrent.CountDownLatch opened=new java.util.concurrent.CountDownLatch(1);
    RootSensorBridge(String apk, Sink sink){this(apk,sink,false);}
    private RootSensorBridge(String apk,Sink sink,boolean parkOnly){
        this.apk=apk;this.sink=sink;this.parkOnly=parkOnly;
    }
    // A short independent read-only lease survives pausing the normal USB listener.
    static RootSensorBridge openParking(android.content.Context ctx){
        if(!AccessMode.root(ctx))return null;
        RootSensorBridge check=new RootSensorBridge(ctx.getApplicationInfo().sourceDir,new Sink(){
            @Override public void status(String code,String detail){}
            @Override public void sample(int level,long captured){}
        },true);
        check.start();
        return check;
    }
    static boolean parkedForTest(android.content.Context ctx){
        if(!AccessMode.root(ctx))return VehicleRead.maintenance(ctx);
        RootSensorBridge source=vehicleSource;
        return source!=null && ready() && source.freshParking() && source==vehicleSource && ready();
    }
    private boolean available(Attempt current){
        return !stopped && current!=null && active==current && current.registered && !current.done &&
                !current.terminal && !current.expired && !current.cancelled.get();
    }
    // Registration establishes the channel only. A fresh sample must follow it.
    void awaitParkingStart()throws ParkingCheck.Failure{
        try{
            if(!opened.await(ParkingCheck.START_MS,TimeUnit.MILLISECONDS))
                throw new ParkingCheck.Failure("ROOT 采集启动超时（5 秒），请检查 ROOT 授权后重试");
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();
            throw new ParkingCheck.Failure("ROOT 采集启动被中断");
        }
        if(!available(active))throw new ParkingCheck.Failure("ROOT 采集未启动，请检查 ROOT 授权和车况服务");
    }
    String parkingReport()throws ParkingCheck.Failure{
        Attempt current=active;
        if(!parkOnly || !available(current))throw new ParkingCheck.Failure("ROOT 车况采集已断开，请重新检查");
        String value=current.request("00000000 000000000000",ParkingCheck.QUERY);
        if(!available(current))throw new ParkingCheck.Failure("ROOT 车况采集中断，请重新检查");
        if(value==null)throw new ParkingCheck.Failure("ROOT 车况应答超时，请保持驻车后重试");
        if(!ParkingCheck.valid(value))throw new ParkingCheck.Failure("ROOT 车况应答无效，请重新检查");
        return value;
    }
    TailCheck.Verdict tailVerdict(String tail,boolean repair)throws ParkingCheck.Failure{
        Attempt current=active;
        if(!parkOnly || !TailCheck.valid(tail) || !available(current))
            throw new ParkingCheck.Failure("ROOT 只读核对未就绪");
        long start=SystemClock.elapsedRealtime();
        String value=current.request(tail,repair?TailCheck.REPAIR:TailCheck.QUERY);
        long elapsed=SystemClock.elapsedRealtime()-start;
        if(!available(current))throw new ParkingCheck.Failure("ROOT 核对已中断，请重试");
        if(value==null || elapsed<0 || elapsed>ParkingCheck.FRESH_MS)
            throw new ParkingCheck.Failure("ROOT 读取车架号超时，请重试");
        TailCheck.Verdict verdict=TailCheck.Verdict.decode(value);
        if(verdict==null)throw new ParkingCheck.Failure("ROOT 核对应答无效，请重试");
        return verdict;
    }
    boolean freshParking(){
        try{awaitParkingStart();}catch(ParkingCheck.Failure unavailable){return false;}
        Attempt current=active;
        if(!available(current))return false;
        long at=SystemClock.elapsedRealtime();
        String value=current.report("00000000 000000000000","PARK");
        long elapsed=SystemClock.elapsedRealtime()-at;
        return "P".equals(value) && elapsed>=0 && elapsed<=ParkingCheck.FRESH_MS && available(current);
    }
    void start() {
        if (!stopped && started.compareAndSet(false, true)) new Thread(this, "handle-root-bridge").start();
    }
    void stop() {
        stopped = true;
        if(vehicleSource==this)vehicleSource=null;
        Attempt current = active;
        if (current != null) current.cancel();
    }
    @Override public void run() {
        while (!stopped) {
            Attempt attempt = new Attempt();
            active = attempt;
            attempt.run();
            active = null;
            if (!attempt.expired) return;
        }
    }
    private void status(String code, String detail) { if (!stopped) sink.status(code, detail); }
    private static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }

    // A late response must never enter a later request's queue, even if the reader
    // was descheduled between checking the request ID and offering the result.
    private static final class Query {
        final boolean tail;
        Query(boolean tail){this.tail=tail;}
        final String id=UUID.randomUUID().toString().replace("-","").substring(0,16);
        final java.util.concurrent.ArrayBlockingQueue<String> replies=new java.util.concurrent.ArrayBlockingQueue<>(1);
    }
    private final class Attempt {
        final String token = UUID.randomUUID().toString().replace("-", "");
        final RootFrames frames = new RootFrames(token);
        volatile java.lang.Process process;
        volatile boolean done, registered, seen, expired, terminal;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final Object requests=new Object();
        volatile Query pending;
        volatile long receivedAt;
        long openedAt;

        void run() {
            status("root_requesting", "source=root requesting");
            try {
                if (stopped) return;
                process = new ProcessBuilder("su", "-c", "CLASSPATH=" + quote(apk)
                        + " exec app_process /system/bin cn.keyra.community.RootCollector " + token + (parkOnly?" PARK":""))
                        .redirectErrorStream(true).start();
                openedAt = receivedAt = SystemClock.elapsedRealtime();
                Thread monitor = new Thread(this::monitor, "handle-root-lease");
                monitor.setDaemon(true);
                monitor.start();
                if (stopped) cancel();
                read(process.getInputStream());
                if (!stopped && !terminal && !expired) {
                    status(seen ? "root_disconnected" : "root_not_started", "source=root eof");
                }
            } catch (java.io.IOException | RuntimeException failure) {
                if (!terminal && !stopped) status(process == null ? "root_unavailable" : "root_disconnected", "source=root process_error");
            } finally {
                if(vehicleSource==RootSensorBridge.this)vehicleSource=null;
                done = true;
                if(parkOnly)opened.countDown();
                cancel();
            }
        }

        void monitor() {
            while (!done && !stopped && !cancelled.get()) {
                long now = SystemClock.elapsedRealtime();
                if ((!registered && now - openedAt >= 35000) || now - receivedAt >= 12000 && seen) {
                    terminal = true;
                    status("root_timeout", "source=root timeout");
                    cancel();
                    return;
                }
                try { send("PING"); }
                catch (java.io.IOException closed) { cancel(); return; }
                try { Thread.sleep(2000); }
                catch (InterruptedException stop) { return; }
            }
            if (stopped) cancel();
        }

        synchronized void send(String command) throws java.io.IOException {
            writeLine(command + " " + token);
        }

        String report(String challenge,String mode){
            String value=request(challenge,mode);
            return value==null?VehicleState.UNKNOWN:value;
        }
        // A poll timeout is distinct from an invalid response or I/O fault.
        String request(String challenge,String mode){
            synchronized(requests){
                boolean tail=TailCheck.isQuery(mode);
                if(stopped || !registered || terminal || expired ||
                        (tail ? !parkOnly || !TailCheck.valid(challenge) : !challenge.matches("[0-9A-F]{8} [0-9A-F]{12}")))return VehicleState.UNKNOWN;
                Query query=new Query(tail);
                pending=query;
                try{
                    writeLine(mode+" "+token+" "+query.id+" "+challenge);
                    String result=query.replies.poll(400,TimeUnit.MILLISECONDS);
                    if(result==null)return null;
                    if(tail)return TailCheck.Verdict.decode(result)!=null?result:"";
                    if(ParkingCheck.QUERY.equals(mode))return ParkingCheck.valid(result)?result:"";
                    return result.length()==(("DOOR".equals(mode)||"MOVE".equals(mode)||"PARK".equals(mode))?1:("STAT".equals(mode)||"FIVE".equals(mode))?5:22)?result:VehicleState.UNKNOWN;
                }catch(java.io.IOException error){return VehicleState.UNKNOWN;}
                 catch(InterruptedException error){Thread.currentThread().interrupt();return VehicleState.UNKNOWN;}
                finally{pending=null;}
            }
        }
        synchronized void writeLine(String line)throws java.io.IOException{
            java.lang.Process current=process;
            if(current==null)throw new java.io.IOException();
            current.getOutputStream().write((line+"\n").getBytes(StandardCharsets.US_ASCII));
            current.getOutputStream().flush();
        }

        void cancel() {
            final java.lang.Process current = process;
            if (current == null || !cancelled.compareAndSet(false, true)) return;
            // Pipe writes, waits, and cleanup must also stay off the Activity thread.
            Thread cleanup = new Thread(() -> {
                Thread closeInput = new Thread(() -> {
                    try { send("STOP"); current.getOutputStream().close(); }
                    catch (java.io.IOException ignored) { }
                }, "handle-root-stop-input");
                closeInput.setDaemon(true);
                closeInput.start();
                try { if (!current.waitFor(3500, TimeUnit.MILLISECONDS)) current.destroy(); }
                catch (InterruptedException ignored) { current.destroy(); }
            }, "handle-root-cleanup");
            cleanup.setDaemon(true);
            cleanup.start();
        }

        void read(InputStream input) throws java.io.IOException {
            byte[] bytes = new byte[512];
            int used = 0;
            boolean overflow = false;
            for (int next; (next = input.read()) >= 0;) {
                if (next == '\n') {
                    if (!overflow) receive(new String(bytes, 0, used, StandardCharsets.UTF_8).trim());
                    used = 0; overflow = false;
                } else if (used == bytes.length) overflow = true;
                else if (!overflow) bytes[used++] = (byte) next;
                if (stopped) return;
            }
        }

        void receive(String line) {
            if (stopped || terminal || expired) return;
            if(line.startsWith("HV1 ")){
                Query query=pending;
                if(query==null)return;
                String prefix="HV1 "+token+" "+query.id+" ";
                if(line.startsWith(prefix)){
                    String value=line.substring(prefix.length());
                    boolean valid=query.tail ? parkOnly && TailCheck.Verdict.decode(value)!=null :
                            value.matches("[LUMRX][01]{3}[DAX]([01][0-9A-F]{16})?|[OCXMP]|[OCX]{5}") ||
                            (parkOnly && ParkingCheck.valid(value));
                    query.replies.offer(valid?value:"");
                }
                return;
            }
            RootFrames.Frame frame = frames.parse(line);
            if (frame == null) return;
            seen = true;
            receivedAt = SystemClock.elapsedRealtime();
            if ("ERROR".equals(frame.kind)) {
                terminal = true;
                status("root_protocol_error", "source=root protocol_error");
                cancel();
            } else if ("SAMPLE".equals(frame.kind)) {
                sink.sample(frame.level,frame.captured);
            } else if ("HEARTBEAT".equals(frame.kind)) {
                if (registered) publish(frame.count > 0 ? "root_listening" : "root_registered", "source=root callbacks=" + frame.count);
            } else {
                switch (frame.status) {
                    case "opening": publish("root_connecting", "source=root opening"); break;
                    case "registered": registered = true; if(!parkOnly)vehicleSource=RootSensorBridge.this; opened.countDown(); publish("root_registered", "source=root registration_returned"); break;
                    case "expired": expired = true; break;
                    default:
                        terminal = true;
                        publish("sdk_unavailable".equals(frame.status) ? "sdk_unavailable" : "root_" + frame.status,
                                "source=root result=" + frame.status);
                }
            }
        }

        void publish(String code, String detail) {
            // Detail remains fresh for dumpsys; HandleSensor avoids redundant status redraws.
            status(code, detail);
        }
    }
}

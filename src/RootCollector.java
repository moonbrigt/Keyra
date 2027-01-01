package cn.keyra.community;

import android.content.Context;
import android.hardware.bydauto.BYDAutoEventValue;
import android.hardware.bydauto.bodywork.AbsBYDAutoBodyworkListener;
import android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/** Lease-bound, stdout-only Root SDK observer. No network or vehicle-write entry points. */
public final class RootCollector {
    private static final long LEASE_MS = 20000;
    private static final long LIFE_MS = 30 * 60 * 1000L;
    private static final long STOP_GRACE_MS = 3000;
    private static final Object OUTPUT = new Object();
    private static final AtomicLong allCallbacks = new AtomicLong();
    private static volatile long lastPing;
    private static volatile long stopDeadline = Long.MAX_VALUE;
    private static volatile boolean stopping;
    private static volatile String stopReason = "stopped";
    private static volatile Handler mainHandler;
    private static String token;
    private static long sequence;
    private static Session session;
    private static Context vehicleContext;
    private static boolean parkOnly;

    private RootCollector() {}

    public static void main(String[] args) {
        parkOnly=args.length==2 && "PARK".equals(args[1]);
        if ((!parkOnly && args.length != 1) || !args[0].matches("[0-9a-fA-F]{32}")) {
            System.exit(2);
            return;
        }
        token = args[0];
        lastPing = SystemClock.elapsedRealtime();
        final long lifeDeadline = lastPing + LIFE_MS;
        startWatchdog(lifeDeadline);
        if (android.os.Process.myUid() != 0) {
            requestStop("failed");
            status("failed");
            System.exit(2);
            return;
        }
        startInput();
        startHeartbeat();
        String phase = "opening";
        String result = "stopped";
        int exitCode = 0;
        try {
            status("opening");
            Looper.prepareMainLooper();
            mainHandler = new Handler(Looper.myLooper());
            checkStopped();
            phase = "system_context";
            Context context=systemContext();
            vehicleContext=context;
            checkStopped();
            if(parkOnly){
                // A maintenance lease never registers a physical press listener.
                status("registered");
            }else{
                phase = "open_service";
                session = Session.open(context);
                checkStopped();
                phase = "register_listener";
                session.register();
                checkStopped();
                session.begin();
            }
            Looper.loop();
        } catch (Completed finished) {
            result = stopReason;
        } catch (Throwable failure) {
            result = failureCode(phase, failure);
            exitCode = 1;
        } finally {
            requestStop(result);
            unregisterBounded();
        }
        status(result);
        System.exit(exitCode);
    }

    static Context systemContext()throws ReflectiveOperationException{
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Method systemMain = activityThread.getDeclaredMethod("systemMain");
        systemMain.setAccessible(true);
        Object thread = systemMain.invoke(null);
        java.lang.reflect.Method getContext = activityThread.getDeclaredMethod("getSystemContext");
        getContext.setAccessible(true);
        Context context = (Context) getContext.invoke(thread);
        if (context == null) throw new IllegalStateException();
        return context;
    }

    private static final class Completed extends RuntimeException {}

    private static void checkStopped() { if (stopping) throw new Completed(); }

    private static synchronized void requestStop(String reason) {
        if (stopping) return;
        stopReason = reason;
        stopDeadline = SystemClock.elapsedRealtime() + STOP_GRACE_MS;
        stopping = true;
        Handler handler = mainHandler;
        if (handler != null) {
            handler.post(new Runnable() {
                @Override public void run() { throw new Completed(); }
            });
        }
    }

    private static void startWatchdog(final long lifeDeadline) {
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                for (;;) {
                    long now = SystemClock.elapsedRealtime();
                    if (now >= lifeDeadline || now - lastPing >= LEASE_MS
                            || (stopping && now >= stopDeadline)) {
                        // No stdout lock, SDK call, or shutdown hook may delay the hard cutoff.
                        android.os.Process.killProcess(android.os.Process.myPid());
                        System.exit(124);
                        return;
                    }
                    if (!stopping && now >= lifeDeadline - STOP_GRACE_MS) requestStop("expired");
                    sleep(100);
                }
            }
        }, "handle-root-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    // Only a manually opened maintenance lease can compare a board suffix. The
    // request uses the private input pipe, never a launch argument or log entry.
    static boolean tailRequest(boolean maintenance,String line,String session){
        int space=line.indexOf(' ');
        if(!maintenance || space<0 || !TailCheck.isQuery(line.substring(0,space))
                || !line.startsWith(session+" ",space+1))return false;
        String data=line.substring(space+session.length()+2);
        return data.length()==23 && data.substring(0,17).matches("[0-9a-f]{16} ") && TailCheck.valid(data.substring(17));
    }

    private static void startInput() {
        Thread input = new Thread(new Runnable() {
            @Override public void run() {
                byte[] line = new byte[128];
                int used = 0;
                boolean invalid = false;
                try {
                    while (!stopping) {
                        int next = System.in.read();
                        if (next < 0) { requestStop("stopped"); return; }
                        if (next == '\n') {
                            if (!invalid) {
                                int length = used > 0 && line[used - 1] == '\r' ? used - 1 : used;
                                String command = new String(line, 0, length, StandardCharsets.US_ASCII);
                                if (command.equals("PING " + token)) lastPing = SystemClock.elapsedRealtime();
                                else if (command.equals("STOP " + token)) { requestStop("stopped"); return; }
                                else if((parkOnly && command.startsWith(ParkingCheck.QUERY+" "+token+" ")) ||
                                        tailRequest(parkOnly,command,token) ||
                                        command.startsWith("PARK "+token+" ") || command.startsWith("READ "+token+" ") || command.startsWith("STAT "+token+" ") || command.startsWith("MOVE "+token+" ") || command.startsWith("DOOR "+token+" ") || command.startsWith("FIVE "+token+" ")){
                                    boolean details=command.startsWith(ParkingCheck.QUERY+" ");
                                    boolean repair=command.startsWith(TailCheck.REPAIR+" ");
                                    boolean compare=repair || command.startsWith(TailCheck.QUERY+" ");
                                    boolean check=command.startsWith("PARK ");
                                    boolean doorOnly=command.startsWith("DOOR ");
                                    String tail=command.substring(command.indexOf(' ')+token.length()+2);
                                    if(mainHandler!=null && (compare || (!parkOnly || check || details) &&
                                            tail.matches("[0-9a-f]{16} [0-9A-F]{8} [0-9A-F]{12}"))){
                                        String request=tail.substring(0,16),challenge=tail.substring(17);
                                        mainHandler.post(()->{
                                            if(stopping || vehicleContext==null)return;
                                            String report=compare?VehicleRead.checkTail(vehicleContext,challenge,repair).code:
                                                    details?VehicleRead.parkingReport(vehicleContext):
                                                    check?(VehicleRead.maintenance(vehicleContext)?"P":"X"):
                                                    command.startsWith("FIVE ")?VehicleRead.doorStates(vehicleContext):
                                                    command.startsWith("MOVE ")?VehicleRead.motion(vehicleContext):doorOnly?VehicleRead.driverDoor(vehicleContext):VehicleRead.report(vehicleContext,command.startsWith("STAT ")?null:challenge);
                                            synchronized(OUTPUT){System.out.println("HV1 "+token+" "+request+" "+report);System.out.flush();}
                                        });
                                    }
                                }
                            }
                            used = 0;
                            invalid = false;
                        } else if (used >= line.length || (next != '\r' && (next < 32 || next > 126))) {
                            invalid = true;
                        } else if (!invalid) line[used++] = (byte) next;
                    }
                } catch (java.io.IOException failure) { requestStop("failed"); }
            }
        }, "handle-root-input");
        input.setDaemon(true);
        input.start();
    }

    private static void startHeartbeat() {
        Thread heartbeat = new Thread(new Runnable() {
            @Override public void run() {
                while (!stopping) {
                    sleep(2000);
                    synchronized (OUTPUT) {
                        if (stopping) return;
                        System.out.println("HP1 " + token + " HEARTBEAT " + SystemClock.elapsedRealtime()
                                + " " + allCallbacks.get());
                        System.out.flush();
                    }
                }
            }
        }, "handle-root-heartbeat");
        heartbeat.setDaemon(true);
        heartbeat.start();
    }

    private static void unregisterBounded() {
        final Session current = session;
        if (current == null) return;
        Thread cleanup = new Thread(new Runnable() {
            @Override public void run() {
                try { current.device.unregisterListener(current); }
                catch (Throwable ignored) { /* Process exit also releases this temporary client. */ }
            }
        }, "handle-root-unregister");
        cleanup.setDaemon(true);
        cleanup.start();
        try { cleanup.join(1200); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private static String failureCode(String phase, Throwable failure) {
        for (int i = 0; i < 6 && failure instanceof InvocationTargetException
                && failure.getCause() != null; i++) failure = failure.getCause();
        if (failure instanceof ClassNotFoundException || failure instanceof LinkageError
                || failure instanceof NoSuchMethodException) return "sdk_unavailable";
        if (failure instanceof SecurityException) {
            if ("open_service".equals(phase)) return "initial_read_denied";
            if ("register_listener".equals(phase)) return "subscription_denied";
        }
        return "failed";
    }

    private static void status(String code) {
        synchronized (OUTPUT) {
            System.out.println("HP1 " + token + " STATUS " + code);
            System.out.flush();
        }
    }

    private static void sleep(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException ignored) { }
    }

    private static final class Session extends AbsBYDAutoBodyworkListener {
        final BYDAutoBodyworkDevice device;
        static Session open(Context context) {
            BYDAutoBodyworkDevice device = BYDAutoBodyworkDevice.getInstance(context);
            if (device == null) throw new IllegalStateException();
            return new Session(device);
        }
        Session(BYDAutoBodyworkDevice device) { this.device = device; }
        void register() throws ReflectiveOperationException {
            BYDAutoBodyworkDevice.class.getMethod("registerListener", AbsBYDAutoBodyworkListener.class)
                    .invoke(device, this);
        }
        private final HandleBaseline baseline = new HandleBaseline();
        void begin() {
            int initial = HandleBaseline.fromBody(device);
            synchronized (OUTPUT) {
                if (stopping) return;
                status("registered");
                if (baseline.begin(initial)) emit(0);
            }
        }
        @Override public void onDataEventChanged(int featureId, BYDAutoEventValue value) {
            allCallbacks.incrementAndGet();
            if (stopping || featureId != HandleBaseline.FEATURE || value == null) return;
            final int level = value.intValue;
            synchronized (OUTPUT) {
                if (!stopping && baseline.accept(level)) emit(level);
            }
        }
        private void emit(int level) {
            System.out.println("HP1 " + token + " SAMPLE " + (++sequence) + " " + System.currentTimeMillis()
                    + " " + SystemClock.elapsedRealtime() + " " + level);
            System.out.flush();
        }
    }
}

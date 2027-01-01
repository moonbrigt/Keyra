package cn.keyra.community;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.bydauto.BYDAutoEventValue;
import android.hardware.bydauto.BYDAutoFeatureIds;
import android.hardware.bydauto.bodywork.AbsBYDAutoBodyworkListener;
import android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The activity starts and stops one subscription on the main thread. */
final class HandleSensor {
    private static final Pattern ANDROID_PERMISSION =
            Pattern.compile("\\bandroid\\.permission\\.[A-Z][A-Z0-9_]{1,90}\\b");
    interface Sink {
        void onStatus(String code);
        void onLevel(int level,long captured);
    }

    private final Context context;
    private final Sink sink;
    private final boolean allowRoot;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Object activeSession;
    private Runnable unregister;
    private RootSensorBridge root;
    private String diagnosis = "not_started";

    String diagnosis() { return diagnosis; }

    HandleSensor(Context context, Sink sink, boolean allowRoot) {
        this.context = context.getApplicationContext();
        this.sink = sink;
        this.allowRoot = allowRoot;
    }

    void start() {
        if (activeSession != null) {
            return;
        }
        if(allowRoot){startRoot("selected=root");return;}
        Object session = new Object();
        activeSession = session;
        diagnosis = "opening";
        String error;
        String stage = "open_service";
        try {
            OemListener listener = OemListener.create(context, this, session);
            if (listener != null) {
                unregister = listener;
                stage = "register_listener";
                listener.register();
                diagnosis = "registration_returned";
                sink.onStatus("registered");
                return;
            }
            error = "service_unavailable";
        } catch (UnsupportedOperationException unsupportedFeature) {
            error = "feature_unavailable";
        } catch (SecurityException denied) {
            String message = String.valueOf(denied.getMessage());
            Matcher permission = ANDROID_PERMISSION.matcher(message);
            String category = message.contains("You have no permission to use the feature")
                    ? "feature_not_allowed" : "permission_check";
            boolean granted = context.checkSelfPermission("android.permission.BYDAUTO_BODYWORK_COMMON")
                    == PackageManager.PERMISSION_GRANTED;
            StringBuilder frames = new StringBuilder();
            boolean readingFactoryFlags = false;
            for (StackTraceElement frame : denied.getStackTrace()) {
                String owner = frame.getClassName();
                if (owner.startsWith("cn.keyra.community.")) break;
                if (owner.equals("android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice")
                        && frame.getMethodName().equals("getDataFlag")) readingFactoryFlags = true;
                if (owner.startsWith("android.") || owner.startsWith("com.android.")
                        || owner.startsWith("com.byd.") || owner.startsWith("java.")) {
                    if (frames.length() > 0) frames.append('>');
                    frames.append(owner).append('.').append(frame.getMethodName())
                            .append('@').append(frame.getLineNumber());
                    if (frames.length() >= 650) break;
                }
            }
            diagnosis = "stage=" + stage + " selfGrant=" + granted
                    + " selfCaller=" + (android.os.Binder.getCallingUid() == android.os.Process.myUid()) + " reason=" + category
                    + " permission=" + (permission.find() ? permission.group() : "unspecified")
                    + " origin=" + frames;
            Log.w("HandleProbePerm", diagnosis);
            if (!granted) error = "bodywork_permission_missing";
            else if ("register_listener".equals(stage)) error = "subscription_denied";
            else if (readingFactoryFlags) error = "initial_read_denied";
            else error = "permission_denied";
        } catch (LinkageError missingSdk) {
            error = "sdk_unavailable";
        } catch (RuntimeException registrationFailure) {
            error = "registration_failed";
        }
        release();
        sink.onStatus(error);
    }

    private void startRoot(String reason){
        final Object rootSession = new Object();
        activeSession = rootSession;
        root = new RootSensorBridge(context.getApplicationInfo().sourceDir, new RootSensorBridge.Sink() {
            private String lastCode = "";
            @Override public void status(String code, String detail) {
                main.post(() -> {
                    if (activeSession != rootSession) return;
                    diagnosis = detail + " " + reason;
                    if (!lastCode.equals(code)) {
                        lastCode = code;
                        sink.onStatus(code);
                    }
                });
            }
            @Override public void sample(int level,long captured) { deliver(rootSession,level,captured); }
        });
        root.start();
    }

    void stop() {
        if (!release()) {
            sink.onStatus("unregistration_failed");
        }
    }

    private boolean release() {
        activeSession = null;
        RootSensorBridge previousRoot = root;
        root = null;
        if (previousRoot != null) previousRoot.stop();
        Runnable previous = unregister;
        unregister = null;
        if (previous != null) {
            try {
                previous.run();
            } catch (RuntimeException | LinkageError failure) {
                return false;
            }
        }
        return true;
    }

    private void deliver(Object session, int level) {
        deliver(session,level,android.os.SystemClock.elapsedRealtime());
    }
    private void deliver(Object session,int level,long captured) {
        main.post(() -> {
            if (activeSession == session) {
                sink.onLevel(level,captured);
            }
        });
    }

    // Load the vendor types only when opening a subscription on a supported car.
    private static final class OemListener extends AbsBYDAutoBodyworkListener implements Runnable {
        private static final int FEATURE =
                BYDAutoFeatureIds.Bodywork.BODYWORK_LF_DOOR_HANDLE_FRETTING_SIGNAL;

        private final BYDAutoBodyworkDevice device;
        private final HandleSensor sensor;
        private final Object session;

        static OemListener create(Context context, HandleSensor sensor, Object session) {
            if (FEATURE <= 0) {
                throw new UnsupportedOperationException();
            }
            BYDAutoBodyworkDevice device = BYDAutoBodyworkDevice.getInstance(context);
            return device == null ? null : new OemListener(device, sensor, session);
        }

        private OemListener(BYDAutoBodyworkDevice device, HandleSensor sensor, Object session) {
            this.device = device;
            this.sensor = sensor;
            this.session = session;
        }

        void register() {
            device.registerListener(this, new int[] {FEATURE});
        }

        @Override public void onDataEventChanged(int featureId, BYDAutoEventValue value) {
            if (featureId != FEATURE || value == null) {
                return;
            }
            int level = value.intValue;
            if (level == 0 || level == 1) {
                sensor.deliver(session, level);
            }
        }

        @Override public void run() {
            device.unregisterListener(this);
        }
    }
}

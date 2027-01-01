package cn.keyra.community.usb;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

final class Parking {
    enum Action { STATUS, APPLY, REVERT, RESTORE, RELEASE }
    enum Result { OFF, ON, OFF_MODULE, MODULE_UNKNOWN, EXTERNAL, LEGACY_INSTALLED, UNMANAGED,
        CHANGED, RELEASED, UNCONFIRMED, NEED_AUTH, OFFLINE, MISMATCH, CONFLICT, PENDING_ON, PENDING_OFF, ERROR }
    private static final String PREFS = "parking";
    private static final String MODE = "requested";
    private static final int OFF = 0, ON = 1, REVERTING = 2;
    // Only accept an active init stanza mapping the property to an existing USB node.
    static final String MAP = "FNR==1 {active=0} /^[[:space:]]*#/ {next} "
            + "/^[^[:space:]]/ {active=($1==\"on\" && $2==\"property:sys.motion_switch=*\" && NF==2); next} "
            + "active && $1==\"write\" && $2 ~ /^\\/sys\\/devices\\/[A-Za-z0-9_.\\/-]*usb[A-Za-z0-9_.\\/-]*\\/sentry_mode$/ "
            + "&& $2 !~ /\\.\\./ && $3==\"${sys.motion_switch}\" && NF==3 {print $2; exit}";
    static final String GUARD = "[ \"$(id -u)\" = 2000 ] && "
            + "node=$(awk '" + MAP + "' /vendor/etc/init/hw/*.rc /vendor/etc/init/*.rc /odm/etc/init/*.rc 2>/dev/null) "
            + "&& [ -n \"$node\" ] && [ -e \"$node\" ] || { echo wrong_target; exit 1; }; ";
    private static final String READ = "echo state_$(getprop sys.motion_switch)";
    interface Control { String execute(String operation)throws IOException; }

    static boolean managed(Context context) { return mode(context) != OFF; }

    private static int mode(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(MODE, OFF);
    }

    private static void save(Context context, int mode) throws IOException {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.edit().putInt(MODE, mode).commit()) throw new IOException("保存选择失败");
    }

    private static String control(AdbConnection connection, String operation) throws IOException {
        try (AdbConnection.Stream stream = connection.open("shell:" + GUARD + operation, 5000)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] part = new byte[256];
            int count;
            while ((count = stream.read(part, 0, part.length)) != -1) {
                if (out.size() + count > 2048) throw new IOException("意外的 ADB 回执");
                out.write(part, 0, count);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        }
    }

    static boolean requestedOn(Context context){return mode(context)==ON;}

    static synchronized Result checkEnabled(Context context){
        if(!requestedOn(context))return Result.OFF;
        try{if(!AdbIdentity.exists())return Result.NEED_AUTH;}
        catch(Exception unavailable){return Result.NEED_AUTH;}
        return run(context,Action.RESTORE);
    }

    static synchronized Result run(Context context, Action action) {
        int desired = mode(context);
        if (action == Action.RESTORE && desired == OFF) return Result.OFF;
        try {
            // Cancel future enable attempts even if ADB is temporarily unavailable.
            if (action == Action.REVERT && desired != OFF) {
                save(context, REVERTING);
                desired = REVERTING;
                RestoreJob.schedule(context);
            }
            if(action==Action.STATUS && !AdbIdentity.exists())return Result.NEED_AUTH;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),5555), 2500);
                try (AdbConnection adb = new AdbConnection(socket, new AdbIdentity(),
                        action == Action.APPLY || action == Action.REVERT)) {
                    return operate(context,action,desired,operation->control(adb,operation));
                }
            }
        } catch (AdbConnection.AuthorizationPendingException e) {
            return Result.NEED_AUTH;
        } catch (java.net.ConnectException | java.net.SocketTimeoutException e) {
            return Result.OFFLINE;
        } catch (Exception e) {
            android.util.Log.w("UsbParkingAdb", "操作未确认 " + e.getClass().getSimpleName());
            return Result.ERROR;
        }
    }

    // Only the foreground user of this firmware can release an unmanaged system switch.
    // A package lookup failure is never treated as an uninstall.
    private static final String CHECK_LEGACY =
            "[ \"$(am get-current-user)\" = 0 ] || { echo unknown; exit 1; }; "
            + "self=$(pm list packages --user 0 cn.keyra.community 2>&1) && "
            + "[ \"$self\" = package:cn.keyra.community ] || { echo unknown; exit 1; }; "
            + "old=$(pm list packages --user 0 cn.keyra.community.usb 2>&1) || { echo unknown; exit 1; }; "
            + "case \"$old\" in package:cn.keyra.community.usb) echo installed; exit 0;; "
            + "'') :;; *) echo unknown; exit 1;; esac; ";
    private static final String MODULE =
            "if [ ! -d /sys/module/fish_usb_vbus ]; then echo clear; "
            + "else case \"$(cat /sys/module/fish_usb_vbus/parameters/paused 2>/dev/null)\" in "
            + "Y) echo clear;; N) echo conflict;; *) echo unreadable;; esac; fi";
    private static final String RELEASE = CHECK_LEGACY
            + "[ \"$(getprop sys.motion_switch)\" = 1 ] || { echo changed; exit 1; }; "
            + "setprop sys.motion_switch 0 && " + READ;

    private static Result external(Control connection)throws IOException {
        String state=connection.execute(CHECK_LEGACY+"echo absent");
        if("wrong_target".equals(state))return Result.MISMATCH;
        if("installed".equals(state))return Result.LEGACY_INSTALLED;
        if("absent".equals(state))return Result.UNMANAGED;
        return Result.EXTERNAL;
    }

    static Result operate(Context context,Action action,int desired,Control connection)throws IOException {
        if(action==Action.RELEASE && (desired!=OFF || managed(context)))return Result.CHANGED;
        String value=connection.execute(READ);
        if("wrong_target".equals(value))return Result.MISMATCH;
        if(!"state_0".equals(value) && !"state_1".equals(value))return Result.ERROR;
        boolean active="state_1".equals(value);
        if(action==Action.RELEASE){
            if(!active)return Result.CHANGED;
            Result diagnosis=external(connection);
            if(diagnosis!=Result.UNMANAGED)return diagnosis;
            // Recheck in the same guarded shell as the one-shot write. Never schedule a retry.
            String result=connection.execute(RELEASE);
            if("wrong_target".equals(result))return Result.MISMATCH;
            if("installed".equals(result))return Result.LEGACY_INSTALLED;
            if("changed".equals(result))return Result.CHANGED;
            if(!"state_0".equals(result))return Result.UNCONFIRMED;
            return "state_0".equals(connection.execute(READ))?Result.RELEASED:Result.UNCONFIRMED;
        }
        if(desired==OFF && active)return external(connection);
        if(action==Action.STATUS){
            if(desired==REVERTING)return Result.PENDING_OFF;
            if(desired==ON)return active?Result.ON:Result.PENDING_ON;
            String module=connection.execute(MODULE);
            if("wrong_target".equals(module))return Result.MISMATCH;
            return "clear".equals(module)?Result.OFF:Result.OFF_MODULE;
        }
        if(action==Action.APPLY || (action==Action.RESTORE && desired==ON)){
            String module=connection.execute(MODULE);
            if("wrong_target".equals(module))return Result.MISMATCH;
            if("unreadable".equals(module))return Result.MODULE_UNKNOWN;
            if(!"clear".equals(module))return Result.CONFLICT;
        }
        if (action == Action.APPLY && desired != ON) {
            save(context, ON);
            desired = ON;
            RestoreJob.schedule(context);
        }
        boolean enable = desired == ON;
        if (enable != active) {
            String command = enable ? "setprop sys.motion_switch 1" : "setprop sys.motion_switch 0";
            if (!(enable ? "state_1" : "state_0").equals(connection.execute(command + " && " + READ)))
                return enable ? Result.PENDING_ON : Result.PENDING_OFF;
        }
        if (desired == REVERTING) save(context, OFF);
        return enable ? Result.ON : Result.OFF;
    }
}

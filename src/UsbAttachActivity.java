package cn.keyra.community;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import java.io.IOException;

/** A target for the system USB chooser. Never prompts, claims an interface or forwards actions. */
public final class UsbAttachActivity extends Activity {
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        try{
            Intent event=getIntent();
            if(event==null || !UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(event.getAction()))return;
            UsbDevice attached=event.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if(attached==null)return;
            UsbManager manager=getSystemService(UsbManager.class);
            UsbDevice current=BoardLink.find(manager);
            if(current.getDeviceId()!=attached.getDeviceId() || !current.equals(attached) ||
                    !manager.hasPermission(current))return;
            resumeListener(getApplicationContext());
            cn.keyra.community.usb.UsbParking.recheck(this);
        }catch(IOException|RuntimeException ignored){
            // Removed, ambiguous or not authorised. Never display another permission dialog.
        }finally{finish();}
    }

    static void resumeListener(Context context){
        if(CarProbeService.active || !UsbGrantRecovery.enabled(context))return;
        try{context.startForegroundService(new Intent(context,CarProbeService.class));}
        catch(RuntimeException error){CarProbeService.sensorStatus="监听未恢复，请检查后台启动权限";}
    }
}

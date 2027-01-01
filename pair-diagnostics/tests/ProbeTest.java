package cn.keyra.paircheck;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.graphics.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=33,manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ProbeTest{
    @Test public void onlyAllowedEvents(){
        assertTrue(Recorder.matches("Keyra-C3-ABC123"));
        assertTrue(Recorder.matches("Keyra-P-AB3456"));
        for(String n:new String[]{"keyra","Keyra-C3-000000xx","other","",null})assertFalse(Recorder.matches(n));
        for(String a:Recorder.ACTIONS){
            Intent i=new Intent(a).putExtra("android.bluetooth.device.extra.PAIRING_KEY",999997)
                .putExtra("android.bluetooth.device.extra.NAME","PRIVATE-MOCK")
                .putExtra("android.bluetooth.device.extra.PAIRING_VARIANT",2)
                .putExtra("android.bluetooth.device.extra.BOND_STATE",10)
                .putExtra("android.bluetooth.device.extra.REASON",999996);
            String desc=Recorder.summary(i);
            assertFalse(desc.isEmpty());assertFalse(desc.contains("99999")||desc.contains("PRIVATE"));
        }
        assertEquals("",Recorder.summary(new Intent("other")));
    }
    @Test public void reasonNotInferred(){
        Intent i=new Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED).putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE,11)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE,10);
        assertTrue(Recorder.summary(i).contains("系统未提供原因码"));
        i.putExtra("android.bluetooth.device.extra.REASON",1);
        assertEquals("配对中 → 未绑定 · 原因码 1",Recorder.summary(i));
        i.putExtra("android.bluetooth.device.extra.REASON",-1);
        assertTrue(Recorder.summary(i).contains("未提供"));
        assertTrue(Recorder.summary(new Intent(Recorder.ENC).putExtra("android.bluetooth.device.extra.ENCRYPTION_STATUS",5)).contains("控制器状态 5"));
    }
    @Test public void unknownResultIsNotSuccess(){
        Recorder rec=Robolectric.buildService(Recorder.class).create().get();
        assertTrue(rec.report("结束").contains("无法判断"));
        rec.count=1;
        assertTrue(rec.report("结束").contains("可能未向应用转发"));
        rec.request=true;
        assertTrue(rec.report("结束").contains("是否显示弹窗需看手机"));
    }
    void page(int w,int h,String name,boolean end)throws Exception{
        Main a=Robolectric.buildActivity(Main.class).setup().get();
        Recorder.local(a).edit().clear().commit();
        if(end)Recorder.local(a).edit().putString("report","Keyra 配对诊断 1.0 · Android API 37\n采集结束 · 2 条事件\n+322 ms  未绑定 → 配对中\n+515 ms  配对中 → 未绑定 · 原因码 1").commit();
        a.render();
        assertEquals(end?View.VISIBLE:View.GONE,a.save.getVisibility());
        View scroll=(View)a.page.getParent();
        scroll.measure(View.MeasureSpec.makeMeasureSpec(w,1073741824),View.MeasureSpec.makeMeasureSpec(h,1073741824));
        scroll.layout(0,0,w,h);
        for(int j=0;j<a.page.getChildCount();j++){
            View v=a.page.getChildAt(j);if(v.getVisibility()!=0)continue;
            assertTrue(v.getRight()<=w && v.getLeft()>=0);
            if(v instanceof Button)assertTrue(v.getHeight()>=a.dp(48));
            if(v instanceof TextView){
                TextView t=(TextView)v;
                assertTrue(t.getText().toString(),t.getLayout().getHeight()<=t.getHeight());
            }
        }
        Bitmap b=Bitmap.createBitmap(w,a.page.getHeight(),Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(b);canvas.drawColor(a.bg);a.page.draw(canvas);
        try(FileOutputStream f=new FileOutputStream(new File(System.getProperty("keyra.test.out"),name+".png"))){
            b.compress(Bitmap.CompressFormat.PNG,100,f);
        }
        if(end){a.clear.performClick();assertEquals("",Recorder.last(a));}
    }
    @Test @Config(qualifiers="w320dp-h600dp-port-notnight-mdpi") public void small()throws Exception{page(320,600,"compact",false);}
    @Test @Config(qualifiers="w420dp-h860dp-port-night-mdpi") public void dark()throws Exception{page(420,860,"report",true);}
    @Test @Config(qualifiers="w960dp-h600dp-land-notnight-mdpi") public void tablet()throws Exception{page(960,600,"tablet",true);}
}

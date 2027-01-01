package cn.keyra.community;

import android.content.Context;
import android.widget.EditText;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.util.Arrays;

/** No distribution provider is configured. Never grant approval locally. */
final class FirmwareSource {
    private FirmwareSource() {}
    static boolean available(){return false;}
    static EditText field(MainActivity a){
        EditText input=new EditText(a);
        input.setSaveEnabled(false);
        input.setEnabled(false);
        return input;
    }
    static String take(EditText input){input.setText("");return "";}
    static Bundle fetch(Context ctx,String board,String kind,String code)throws IOException{
        throw new IOException("未配置固件分发服务");
    }
    static void report(String board,String kind,String reference,String status){}
    static final class Bundle implements AutoCloseable {
        final String ref;
        final byte[][] items;
        Bundle(String ref,byte[][] items){this.ref=ref;this.items=items;}
        FirstImage image()throws IOException{
            return new FirstImage(name->new ByteArrayInputStream(items[name.equals("c3-first.bin")?0:1]));
        }
        public void close(){for(byte[] item:items)if(item!=null)Arrays.fill(item,(byte)0);}
    }
}

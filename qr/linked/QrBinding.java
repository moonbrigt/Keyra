package cn.keyra.community;

import android.content.Context;
import android.graphics.Bitmap;
import cn.keyra.integration.OwnerApproval;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.EncodeHintType;
import java.util.Collections;
import java.io.IOException;

/** Compiled only when a licensed SDK adapter is explicitly supplied. */
final class QrBinding {
    static boolean linked(){return true;}
    static VehicleKeyProvider open(Context context)throws Exception{
        return new OwnerApproval(context.getApplicationContext());
    }
    static Bitmap render(String value)throws Exception{
        if(value==null || value.trim().isEmpty() || value.length()>1024)throw new IOException();
        int size=512;
        BitMatrix m=new QRCodeWriter().encode(value,BarcodeFormat.QR_CODE,size,size,
                Collections.singletonMap(EncodeHintType.CHARACTER_SET,"UTF-8"));
        int[] pixels=new int[size*size];
        for(int y=0;y<size;y++)for(int x=0;x<size;x++)pixels[y*size+x]=m.get(x,y)?0xff000000:0xffffffff;
        return Bitmap.createBitmap(pixels,size,size,Bitmap.Config.ARGB_8888);
    }
}

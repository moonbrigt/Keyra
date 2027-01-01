package cn.keyra.community;

import android.content.Context;
import android.graphics.Bitmap;

/** The default build has no third-party authorization provider. */
final class QrBinding {
    static boolean linked(){return false;}
    static VehicleKeyProvider open(Context context){throw new IllegalStateException();}
    static Bitmap render(String value){throw new IllegalStateException();}
}

package android.hardware.bydauto.bodywork;

import android.content.Context;

/** Signatures only. At runtime the car supplies this class. */
public final class BYDAutoBodyworkDevice {
    private BYDAutoBodyworkDevice() {}

    public static native BYDAutoBodyworkDevice getInstance(Context context);
    public native void registerListener(AbsBYDAutoBodyworkListener listener, int[] features);
    public native void unregisterListener(AbsBYDAutoBodyworkListener listener);
}

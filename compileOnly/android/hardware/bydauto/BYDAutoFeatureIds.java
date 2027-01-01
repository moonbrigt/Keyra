package android.hardware.bydauto;

/** Resolve the field from the running car's framework without javac inlining a sample value. */
public final class BYDAutoFeatureIds {
    private BYDAutoFeatureIds() {}

    public static final class Bodywork {
        private Bodywork() {}

        public static final int BODYWORK_LF_DOOR_HANDLE_FRETTING_SIGNAL = frameworkValue();

        private static native int frameworkValue();
    }
}

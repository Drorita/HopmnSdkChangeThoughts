package io.saltosdk;

import android.util.Log;

public class SaltoSrv {

    static {
        try {
            System.loadLibrary("msrv");
            Log.d("SaltoProxy", "Library loaded");
        } catch (UnsatisfiedLinkError e) {
            Log.e("SaltoProxy", "Failed to load native library", e);
        }
    }

    // Native methods exposed by the .so
    public static native int start(String[] args);
    public static native void reload();
    public static native void stop();
}

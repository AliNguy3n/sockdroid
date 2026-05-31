package net.typeblog.socks;

import android.util.Log;

class System
{
    private static final String TAG = System.class.getSimpleName();
    private static final boolean sLoaded;

    static {
        boolean loaded = false;
        try {
            java.lang.System.loadLibrary("system");
            loaded = true;
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native library", e);
        }
        sLoaded = loaded;
    }

    public static boolean isAvailable() {
        return sLoaded;
    }

    public static native int sendfd(int fd, String sock);
    public static native void jniclose(int fd);
}

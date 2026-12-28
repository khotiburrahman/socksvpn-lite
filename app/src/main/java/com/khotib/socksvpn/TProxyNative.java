package com.khotib.socksvpn;

public final class TProxyNative {
    private static final Throwable LOAD_ERROR;

    static {
        Throwable err = null;
        try {
            System.loadLibrary("hev-socks5-tunnel");
        } catch (Throwable t) {
            err = t;
        }
        LOAD_ERROR = err;
    }

    public static boolean isLoaded() {
        return LOAD_ERROR == null;
    }

    public static void ensureLoaded() throws Throwable {
        if (LOAD_ERROR != null) {
            throw LOAD_ERROR;
        }
    }

    public static native void TProxyStartService(String configPath, int fd);
    public static native void TProxyStopService();
    public static native long[] TProxyGetStats();

    private TProxyNative() {
    }
}

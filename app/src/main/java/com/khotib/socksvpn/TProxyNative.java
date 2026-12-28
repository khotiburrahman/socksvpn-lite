package com.khotib.socksvpn;

public class TProxyNative {
    /** Error yang terjadi saat System.loadLibrary(), null jika sukses. */
    public static final Throwable LOAD_ERROR;

    static {
        Throwable err = null;
        try {
            System.loadLibrary("hev-socks5-tunnel");
        } catch (Throwable t) {
            err = t;
        }
        LOAD_ERROR = err;
    }

    public static native boolean TProxyStartService(String configPath, int fd);
    public static native boolean TProxyStopService();
    public static native boolean TProxyIsRunning();
    public static native long[] TProxyGetStats();
}
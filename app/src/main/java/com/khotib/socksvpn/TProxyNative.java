package com.khotib.socksvpn;

public final class TProxyNative {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    public static native void TProxyStartService(String configPath, int fd);
    public static native void TProxyStopService();
    public static native long[] TProxyGetStats();

    private TProxyNative() {
    }
}

package com.khotib.socksvpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

public final class NetworkHelper {

    private NetworkHelper() {
    }

    public static String getWifiGateway(Context context) {
        return getWifiGateway(context, null);
    }

    public static String getWifiGateway(Context context, Network targetNetwork) {
        ConnectivityManager cm =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;

        if (targetNetwork != null) {
            return extractGateway(cm, targetNetwork);
        }

        Network active = cm.getActiveNetwork();
        if (active != null) {
            String gw = extractGateway(cm, active);
            if (gw != null && !gw.isEmpty()) return gw;
        }

        @SuppressWarnings("deprecation")
        Network[] all = cm.getAllNetworks();
        for (Network net : all) {
            String gw = extractGateway(cm, net);
            if (gw != null && !gw.isEmpty()) return gw;
        }
        return null;
    }

    private static String extractGateway(ConnectivityManager cm, Network network) {
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return null;
        }
        LinkProperties lp = cm.getLinkProperties(network);
        if (lp == null) return null;
        for (RouteInfo route : lp.getRoutes()) {
            InetAddress gw = route.getGateway();
            if (route.isDefaultRoute() && gw instanceof Inet4Address) {
                String addr = gw.getHostAddress();
                if (addr != null && !"0.0.0.0".equals(addr)) {
                    return addr;
                }
            }
        }
        return null;
    }

    /**
     * Melakukan koneksi TCP sekaligus handshake SOCKS5 (RFC 1928)
     * agar port transparent proxy / non-SOCKS5 tidak terbaca "OK".
     */
    public static String testSocks5(String host, int port) {
        Socket socket = null;
        boolean connected = false;
        long startNs = System.nanoTime();
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 3000);
            connected = true;
            socket.setSoTimeout(3000);

            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            // Greeting SOCKS5: VER=5, NMETHODS=1, METHOD=0 (No Auth)
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();

            int ver = in.read();
            int method = in.read();
            long ms = (System.nanoTime() - startNs) / 1_000_000L;

            if (ver == 0x05 && method == 0x00) {
                return "SOCKS5 OK (" + ms + " ms)";
            } else if (ver == 0x05 && method != -1) {
                return "SOCKS5 butuh auth (" + ms + " ms)";
            } else {
                return "Bukan SOCKS5 (TCP terbuka)";
            }
        } catch (SocketTimeoutException e) {
            return connected ? "Bukan SOCKS5 (tidak merespons)" : "Gagal: timeout";
        } catch (ConnectException e) {
            return "Gagal: port tertutup";
        } catch (Exception e) {
            String msg = e.getMessage();
            return "Gagal: " + (msg != null ? msg : e.getClass().getSimpleName());
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}

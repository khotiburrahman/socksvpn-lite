package com.khotib.socksvpn;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;

import java.net.Inet4Address;
import java.net.InetAddress;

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
}
package com.khotib.socksvpn;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public class VpnTileService extends TileService
        implements SocksVpnService.StateListener {

    // PERBAIKAN: samakan dengan MainActivity
    private static final String PREFS = "socksvpn_prefs";
    private static final String KEY_AUTO = "auto_gateway";
    private static final String KEY_IP = "ip";
    private static final String KEY_PORT = "port";

    @Override
    public void onStartListening() {
        super.onStartListening();
        SocksVpnService.addListener(this);
        updateTile(SocksVpnService.getCurrentState(),
                SocksVpnService.getActiveTarget());
    }

    @Override
    public void onStopListening() {
        SocksVpnService.removeListener(this);
        super.onStopListening();
    }

    @Override
    public void onStateChanged(int state, String target, String message) {
        updateTile(state, target);
    }

    @Override
    public void onClick() {
        super.onClick();
        if (SocksVpnService.isRunning()) {
            Intent stopIntent = new Intent(this, SocksVpnService.class);
            stopIntent.setAction(SocksVpnService.ACTION_STOP);
            startService(stopIntent);
            updateTile(SocksVpnService.STATE_OFF, "");
            return;
        }

        Intent prepare = VpnService.prepare(this);
        if (prepare != null) {
            Intent mainIntent = new Intent(this, MainActivity.class);
            mainIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 34) {
                PendingIntent pi = PendingIntent.getActivity(
                        this, 0, mainIntent,
                        PendingIntent.FLAG_IMMUTABLE
                                | PendingIntent.FLAG_UPDATE_CURRENT);
                startActivityAndCollapse(pi);
            } else {
                startActivityAndCollapse(mainIntent);
            }
            return;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean auto = prefs.getBoolean(KEY_AUTO, true);
        String ip = prefs.getString(KEY_IP, "192.168.1.1");
        if (auto) {
            String gw = NetworkHelper.getWifiGateway(this);
            if (gw != null && !gw.isEmpty()) {
                ip = gw;
            }
        }
        int port;
        try {
            port = Integer.parseInt(prefs.getString(KEY_PORT, "1080"));
        } catch (NumberFormatException e) {
            port = 1080;
        }
        if (port < 1 || port > 65535) port = 1080;

        Intent startIntent = new Intent(this, SocksVpnService.class);
        startIntent.setAction(SocksVpnService.ACTION_START);
        startIntent.putExtra(SocksVpnService.EXTRA_IP, ip);
        startIntent.putExtra(SocksVpnService.EXTRA_PORT, port); // int!
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(startIntent);
        } else {
            startService(startIntent);
        }
        updateTile(SocksVpnService.STATE_CONNECTING, "");
    }

    private void updateTile(int state, String target) {
        Tile tile = getQsTile();
        if (tile == null) return;
        if (state == SocksVpnService.STATE_ON) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setLabel("VPN ON");
            if (Build.VERSION.SDK_INT >= 29) {
                tile.setSubtitle(target.isEmpty() ? "Aktif" : target);
            }
        } else if (state == SocksVpnService.STATE_CONNECTING) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setLabel("VPN ...");
            if (Build.VERSION.SDK_INT >= 29) {
                tile.setSubtitle("Menghubungkan");
            }
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel("SocksVPN");
            if (Build.VERSION.SDK_INT >= 29) {
                tile.setSubtitle("OFF");
            }
        }
        tile.updateTile();
    }
}
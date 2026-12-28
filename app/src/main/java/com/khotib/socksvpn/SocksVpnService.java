package com.khotib.socksvpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SocksVpnService extends VpnService {
    public static final String ACTION_START = "com.khotib.socksvpn.START";
    public static final String ACTION_STOP = "com.khotib.socksvpn.STOP";
    public static final String ACTION_STATUS = "com.khotib.socksvpn.STATUS";

    public static final String EXTRA_IP = "ip";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MSG = "msg";
    public static final String EXTRA_AUTO_GW = "auto_gw";

    public static final int STATE_IDLE = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_CONNECTED = 2;
    public static final int STATE_ERROR = 3;

    // Alias untuk kompatibilitas dengan VpnTileService
    public static final int STATE_OFF = STATE_IDLE;
    public static final int STATE_ON = STATE_CONNECTED;

    private static final String CHANNEL_ID = "socksvpn";
    private static final int NOTIF_ID = 1;

    public interface StateListener {
        void onStateChanged(int state, String target, String message);
    }

    private static final CopyOnWriteArrayList<StateListener> listeners =
            new CopyOnWriteArrayList<>();

    public static volatile int currentState = STATE_IDLE;
    public static volatile String currentMessage = "Siap dihubungkan";
    public static volatile String activeTarget = "";

    public static void addListener(StateListener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public static void removeListener(StateListener l) {
        listeners.remove(l);
    }

    public static int getCurrentState() {
        return currentState;
    }

    public static String getActiveTarget() {
        return activeTarget;
    }

    public static boolean isRunning() {
        return currentState == STATE_CONNECTED || currentState == STATE_CONNECTING;
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private ParcelFileDescriptor tunFd;
    private boolean started;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            executor.execute(() -> {
                stopInternal(STATE_IDLE, "Nonaktif");
                stopSelf();
            });
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            String ip = intent.getStringExtra(EXTRA_IP);
            int port = intent.getIntExtra(EXTRA_PORT, 1080);
            if (ip == null || !ip.matches("^[a-zA-Z0-9.:-]+$")
                    || port < 1 || port > 65535) {
                emit(STATE_ERROR, "Alamat atau port SOCKS5 tidak valid");
                stopSelf();
                return START_NOT_STICKY;
            }
            promoteForeground("Menghubungkan ke " + ip + ":" + port);
            emit(STATE_CONNECTING, "Menghubungkan ke " + ip + ":" + port + "...");
            executor.execute(() -> startInternal(ip, port));
        }
        return START_NOT_STICKY;
    }

    private synchronized void startInternal(String ip, int port) {
        if (started || tunFd != null) {
            stopInternal(STATE_CONNECTING, "Memulai ulang...");
        }
        try {
            if (TProxyNative.LOAD_ERROR != null) {
                String msg = "Library native gagal dimuat: " + TProxyNative.LOAD_ERROR;
                stopInternal(STATE_ERROR, msg);
                stopSelf();
                return;
            }

            Builder b = new Builder();
            b.setSession("SocksVPN");
            b.setMtu(1500);
            b.addAddress("198.18.0.1", 30);
            b.addRoute("0.0.0.0", 0);
            b.addDnsServer("8.8.8.8");
            b.addDnsServer("1.1.1.1");
            try {
                b.addDisallowedApplication(getPackageName());
            } catch (PackageManager.NameNotFoundException ignored) {
            }

            tunFd = b.establish();
            if (tunFd == null) {
                stopInternal(STATE_ERROR,
                        "Izin VPN ditolak atau interface gagal dibuat");
                stopSelf();
                return;
            }

            File cfg = writeConfig(ip, port);
            boolean ok = TProxyNative.TProxyStartService(
                    cfg.getAbsolutePath(), tunFd.getFd());
            if (!ok) {
                stopInternal(STATE_ERROR, "Engine gagal dijalankan");
                stopSelf();
                return;
            }
            started = true;
            activeTarget = ip + ":" + port;
            promoteForeground("Terhubung • " + activeTarget);
            emit(STATE_CONNECTED, "Terhubung • " + activeTarget);
        } catch (Throwable t) {
            String msg = "Error engine: " + t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
            stopInternal(STATE_ERROR, msg);
            stopSelf();
        }
    }

    private synchronized void stopInternal(int state, String message) {
        if (started) {
            try {
                if (TProxyNative.TProxyIsRunning()) {
                    TProxyNative.TProxyStopService();
                }
            } catch (Throwable ignored) {
            }
            started = false;
        }
        if (tunFd != null) {
            try {
                tunFd.close();
            } catch (IOException ignored) {
            }
            tunFd = null;
        }
        activeTarget = "";
        stopForeground(STOP_FOREGROUND_REMOVE);
        emit(state, message);
    }

    private File writeConfig(String ip, int port) throws IOException {
    String yaml =
            "tunnel:\n"
          + "  name: tun0\n"
          + "  mtu: 1500\n"
          + "  multi-queue: false\n"
          + "  ipv4: 198.18.0.1\n"
          + "\n"
          + "socks5:\n"
          + "  port: " + port + "\n"
          + "  address: '" + ip + "'\n"
          + "  udp: 'udp'\n"
          + "\n"
          + "mapdns:\n"
          + "  address: 198.18.0.2\n"
          + "  port: 53\n"
          + "  network: 240.0.0.0\n"
          + "  netmask: 240.0.0.0\n"
          + "  cache-size: 10000\n";
    File f = new File(getCacheDir(), "hev.yml");
    try (FileOutputStream out = new FileOutputStream(f, false)) {
        out.write(yaml.getBytes(StandardCharsets.UTF_8));
    }
    return f;
}

    private void promoteForeground(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder nb;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "SocksVPN", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
            nb = new Notification.Builder(this, CHANNEL_ID);
        } else {
            nb = new Notification.Builder(this);
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), piFlags);
        Intent stopIntent = new Intent(this, SocksVpnService.class)
                .setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, piFlags);

        nb.setContentTitle("SocksVPN")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_vpn)
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_power),
                        "Stop", stopPi).build());

        if (Build.VERSION.SDK_INT >= 31) {
            nb.setForegroundServiceBehavior(
                    Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return nb.build();
    }

    private void emit(int state, String msg) {
        currentState = state;
        currentMessage = msg;
        Intent i = new Intent(ACTION_STATUS)
                .setPackage(getPackageName())
                .putExtra(EXTRA_STATE, state)
                .putExtra(EXTRA_MSG, msg);
        sendBroadcast(i);
        for (StateListener l : listeners) {
            try {
                l.onStateChanged(state, activeTarget, msg);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onRevoke() {
        stopInternal(STATE_IDLE, "Izin VPN dicabut");
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (started || tunFd != null) {
            stopInternal(STATE_IDLE, "Nonaktif");
        }
        executor.shutdownNow();
        super.onDestroy();
    }
}
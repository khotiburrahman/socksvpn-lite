package com.khotib.socksvpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.service.quicksettings.TileService;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class SocksVpnService extends VpnService {

    public static final String ACTION_START = "ACTION_START";
    public static final String ACTION_STOP = "ACTION_STOP";
    public static final String EXTRA_IP = "EXTRA_IP";
    public static final String EXTRA_PORT = "EXTRA_PORT";
    public static final String EXTRA_AUTO_GW = "EXTRA_AUTO_GW";

    public static final int STATE_OFF = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_ON = 2;

    private static final String CHANNEL_ID = "socks_vpn_channel";
    private static final int NOTIF_ID = 1;

    public interface StateListener {
        void onStateChanged(int state, String target, String message);
    }

    private static final Set<StateListener> listeners = new CopyOnWriteArraySet<>();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static volatile int currentState = STATE_OFF;
    private static volatile String activeTarget = "";
    private static volatile String statusMessage = "Terputus";

    public static boolean isRunning() {
        return currentState == STATE_ON || currentState == STATE_CONNECTING;
    }

    public static int getCurrentState() {
        return currentState;
    }

    public static String getActiveTarget() {
        return activeTarget;
    }

    public static String getStatusMessage() {
        return statusMessage;
    }

    public static void addListener(StateListener listener) {
        listeners.add(listener);
    }

    public static void removeListener(StateListener listener) {
        listeners.remove(listener);
    }

    private static void publishState(int state, String target, String message) {
        currentState = state;
        activeTarget = target;
        statusMessage = message;
        mainHandler.post(() -> {
            for (StateListener l : listeners) {
                l.onStateChanged(state, target, message);
            }
        });
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicInteger startToken = new AtomicInteger(0);

    // Hanya diakses dari thread worker
    private ParcelFileDescriptor vpnPfd = null;
    private boolean tunnelActive = false;

    private volatile boolean desiredRunning = false;
    private volatile boolean autoGateway = true;
    private volatile int currentPort = 1080;

    private ConnectivityManager cm = null;
    private boolean callbackRegistered = false;

    private final ConnectivityManager.NetworkCallback wifiCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    maybeReconnectForNetwork(network);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    maybeReconnectForNetwork(network);
                }
            };

    private void maybeReconnectForNetwork(Network network) {
        if (!desiredRunning || !autoGateway || currentState != STATE_ON) return;
        String gw = NetworkHelper.getWifiGateway(this, network);
        if (gw == null || gw.isEmpty()) return;
        String newTarget = gw + ":" + currentPort;
        if (!newTarget.equals(activeTarget)) {
            int token = startToken.incrementAndGet();
            publishState(STATE_CONNECTING, newTarget, "Wi-Fi berubah, menyambung ulang...");
            updateNotification("Menyambung ulang: " + newTarget);
            final int port = currentPort;
            worker.execute(() -> startTunnelOnWorker(gw, port, token));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_START.equals(action)) {
            startForeground(NOTIF_ID, buildNotification("Menyiapkan koneksi..."));

            autoGateway = intent.getBooleanExtra(EXTRA_AUTO_GW, true);
            String rawPort = intent.getStringExtra(EXTRA_PORT);
            currentPort = parsePort(rawPort);

            String ip;
            if (autoGateway) {
                ip = NetworkHelper.getWifiGateway(this);
            } else {
                ip = intent.getStringExtra(EXTRA_IP);
                if (ip != null) ip = ip.trim();
            }

            if (ip == null || ip.isEmpty()) {
                String err = autoGateway ? "Gateway Wi-Fi tidak ditemukan" : "IP SOCKS5 kosong";
                stopVpn(false, err);
                return START_NOT_STICKY;
            }

            desiredRunning = true;
            final String targetIp = ip;
            final int targetPort = currentPort;
            final String target = targetIp + ":" + targetPort;
            final int token = startToken.incrementAndGet();

            publishState(STATE_CONNECTING, target, "Menghubungkan ke " + target + "...");
            updateNotification("Menghubungkan: " + target);
            requestTileUpdate();
            registerWifiWatcher();

            worker.execute(() -> startTunnelOnWorker(targetIp, targetPort, token));
        } else if (ACTION_STOP.equals(action)) {
            stopVpn(true, "Terputus");
        } else if (!desiredRunning && !isRunning()) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startTunnelOnWorker(String ip, int port, int token) {
        if (!desiredRunning || token != startToken.get()) return;

        stopTunnelOnWorker();

        if (!desiredRunning || token != startToken.get()) return;

        try {
            TProxyNative.ensureLoaded();
        } catch (Throwable e) {
            finishStopOnMain(token, "Error engine: " + safeMsg(e));
            return;
        }

        ParcelFileDescriptor pfd;
        try {
            Builder builder = new Builder()
                    .setSession("SocksVPN")
                    .setMtu(1500)
                    .addAddress("10.0.0.2", 32)
                    .addRoute("0.0.0.0", 0)
                    .addDnsServer("198.18.0.2")
                    .addDisallowedApplication(getPackageName());
            pfd = builder.establish();
        } catch (Exception e) {
            finishStopOnMain(token, "Error TUN: " + safeMsg(e));
            return;
        }

        if (pfd == null) {
            finishStopOnMain(token, "Gagal membuat interface TUN");
            return;
        }
        vpnPfd = pfd;

        if (!desiredRunning || token != startToken.get()) {
            stopTunnelOnWorker();
            return;
        }

        File configFile;
        try {
            configFile = writeConfig(ip, port);
        } catch (Exception e) {
            stopTunnelOnWorker();
            finishStopOnMain(token, "Gagal buat config: " + safeMsg(e));
            return;
        }

        String target = ip + ":" + port;
        try {
            TProxyNative.TProxyStartService(configFile.getAbsolutePath(), pfd.getFd());
            tunnelActive = true;
            if (!desiredRunning || token != startToken.get()) {
                stopTunnelOnWorker();
                return;
            }
            publishState(STATE_ON, target, "Terhubung ke " + target);
            updateNotification("Terhubung: " + target);
            requestTileUpdate();
        } catch (Throwable e) {
            stopTunnelOnWorker();
            finishStopOnMain(token, "Error engine: " + safeMsg(e));
        }
    }

    private void stopTunnelOnWorker() {
        if (tunnelActive && TProxyNative.isLoaded()) {
            try {
                TProxyNative.TProxyStopService();
            } catch (Throwable ignored) {
            }
        }
        tunnelActive = false;
        if (vpnPfd != null) {
            try {
                vpnPfd.close();
            } catch (Exception ignored) {
            }
            vpnPfd = null;
        }
    }

    private File writeConfig(String ip, int port) throws Exception {
        String safeIp = ip.replace("'", "");
        String yml = "tunnel:\n"
                + "  name: tun0\n"
                + "  mtu: 1500\n"
                + "  ipv4: 10.0.0.2\n"
                + "socks5:\n"
                + "  port: " + port + "\n"
                + "  address: '" + safeIp + "'\n"
                + "  udp: 'udp'\n"
                + "mapdns:\n"
                + "  address: 198.18.0.2\n"
                + "  port: 53\n"
                + "  network: 198.18.0.0\n"
                + "  netmask: 255.254.0.0\n"
                + "  cache-size: 10000\n"
                + "misc:\n"
                + "  task-stack-size: 86016\n"
                + "  tcp-read-write-timeout: 300000\n"
                + "  udp-read-write-timeout: 60000\n"
                + "  log-level: warn\n";

        File file = new File(getCacheDir(), "tun2socks.yml");
        try (FileOutputStream fos = new FileOutputStream(file, false)) {
            fos.write(yml.getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    private void stopVpn(boolean resetStatus, String message) {
        desiredRunning = false;
        final int token = startToken.incrementAndGet();
        unregisterWifiWatcher();
        publishState(STATE_OFF, "", resetStatus ? "Terputus" : message);
        requestTileUpdate();

        worker.execute(() -> {
            stopTunnelOnWorker();
            mainHandler.post(() -> {
                if (!desiredRunning && token == startToken.get()) {
                    try {
                        stopForeground(STOP_FOREGROUND_REMOVE);
                    } catch (Exception ignored) {
                    }
                    stopSelf();
                }
            });
        });
    }

    private void finishStopOnMain(int token, String message) {
        mainHandler.post(() -> {
            if (token == startToken.get()) {
                desiredRunning = false;
                unregisterWifiWatcher();
                publishState(STATE_OFF, "", message);
                requestTileUpdate();
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } catch (Exception ignored) {
                }
                stopSelf();
            }
        });
    }

    private void registerWifiWatcher() {
        if (callbackRegistered) return;
        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return;
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        try {
            cm.registerNetworkCallback(req, wifiCallback);
            callbackRegistered = true;
        } catch (Exception ignored) {
        }
    }

    private void unregisterWifiWatcher() {
        if (!callbackRegistered || cm == null) return;
        try {
            cm.unregisterNetworkCallback(wifiCallback);
        } catch (Exception ignored) {
        }
        callbackRegistered = false;
    }

    private void requestTileUpdate() {
        try {
            TileService.requestListeningState(this, new ComponentName(this, VpnTileService.class));
        } catch (Exception ignored) {
        }
    }

    private NotificationManager ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "SocksVPN Status", NotificationManager.IMPORTANCE_LOW
            ));
        }
        return nm;
    }

    private Notification buildNotification(String text) {
        ensureChannel();
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("SocksVPN")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_tile_vpn)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = ensureChannel();
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(text));
        }
    }

    private static int parsePort(String raw) {
        if (raw == null) return 1080;
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65535) ? p : 1080;
        } catch (NumberFormatException e) {
            return 1080;
        }
    }

    private static String safeMsg(Throwable e) {
        if (e == null) return "Unknown error";
        StringBuilder sb = new StringBuilder();
        sb.append(e.getClass().getSimpleName());
        String msg = e.getMessage();
        if (msg != null && !msg.isEmpty()) {
            sb.append(": ").append(msg);
        }
        Throwable cur = e;
        Throwable cause = cur.getCause();
        int depth = 0;
        while (cause != null && cause != cur && depth < 2) {
            sb.append(" (").append(cause.getClass().getSimpleName());
            String cMsg = cause.getMessage();
            if (cMsg != null && !cMsg.isEmpty()) {
                sb.append(": ").append(cMsg);
            }
            sb.append(")");
            cur = cause;
            cause = cur.getCause();
            depth++;
        }
        return sb.toString();
    }

    @Override
    public void onRevoke() {
        stopVpn(true, "Terputus");
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        desiredRunning = false;
        startToken.incrementAndGet();
        unregisterWifiWatcher();
        if (currentState != STATE_OFF) {
            publishState(STATE_OFF, "", "Terputus");
            requestTileUpdate();
        }
        worker.execute(this::stopTunnelOnWorker);
        worker.shutdown();
        super.onDestroy();
    }
}

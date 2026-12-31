package com.khotib.socksvpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class SocksVpnService extends VpnService {

    // ---------- Actions & extras ----------
    public static final String ACTION_START  = "com.khotib.socksvpn.START";
    public static final String ACTION_STOP   = "com.khotib.socksvpn.STOP";
    public static final String ACTION_STATUS = "com.khotib.socksvpn.STATUS";

    public static final String EXTRA_IP     = "ip";
    public static final String EXTRA_PORT   = "port";
    public static final String EXTRA_STATE  = "state";
    public static final String EXTRA_MSG    = "msg";
    public static final String EXTRA_AUTO_GW = "auto_gw";

    // ---------- State constants ----------
    public static final int STATE_IDLE       = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_CONNECTED  = 2;
    public static final int STATE_ERROR      = 3;

    // Alias untuk VpnTileService
    public static final int STATE_OFF = STATE_IDLE;
    public static final int STATE_ON  = STATE_CONNECTED;

    // ---------- Notification ----------
    private static final String CHANNEL_ID = "socksvpn";
    private static final int NOTIF_ID = 1;

    // ---------- Prefs ----------
    private static final String PREFS = "socksvpn_prefs";
    private static final String KEY_BYPASS_APPS = "bypass_apps";

    // ---------- Keep-alive ----------
    // 60 detik cukup untuk hotspot idle timeout 5-10 menit.
    // Turunkan ke 30 detik jika masih diputus.
    private static final long KEEP_ALIVE_INTERVAL_MS   = 60_000L;
    private static final long KEEP_ALIVE_FIRST_DELAY_MS = 5_000L;
    private static final byte[] KA_TARGET_IP = new byte[]{1, 1, 1, 1};
    private static final int KA_TARGET_PORT = 80;
    private static final String KA_HTTP =
            "HEAD / HTTP/1.1\r\n"
          + "Host: one.one.one.one\r\n"
          + "User-Agent: SocksVPN-KeepAlive\r\n"
          + "Connection: close\r\n\r\n";

    // ---------- StateListener API ----------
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
        return currentState == STATE_CONNECTED
                || currentState == STATE_CONNECTING;
    }

    // ---------- Instance fields ----------
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private ParcelFileDescriptor tunFd;
    private boolean started;

    private Handler kaHandler;
    private Runnable kaRunnable;
    private final AtomicBoolean kaRunning = new AtomicBoolean(false);
    private volatile String proxyIp;
    private volatile int proxyPort;
    private PowerManager.WakeLock persistentWakeLock;

    // ============================================================
    // onStartCommand
    // ============================================================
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
            emit(STATE_CONNECTING,
                    "Menghubungkan ke " + ip + ":" + port + "...");
            executor.execute(() -> startInternal(ip, port));
        }
        return START_NOT_STICKY;
    }

    // ============================================================
    // startInternal
    // ============================================================
    private synchronized void startInternal(String ip, int port) {
        if (started || tunFd != null) {
            stopInternal(STATE_CONNECTING, "Memulai ulang...");
        }
        try {
            if (TProxyNative.LOAD_ERROR != null) {
                String msg = "Library native gagal dimuat: "
                        + TProxyNative.LOAD_ERROR;
                stopInternal(STATE_ERROR, msg);
                stopSelf();
                return;
            }

            Builder b = new Builder();
            b.setSession("SocksVPN");
            b.setMtu(1500);
            b.addAddress("198.18.0.1", 30);
            b.addRoute("0.0.0.0", 0);
            // DNS diarahkan ke mapdns di dalam TUN, BUKAN langsung ke 8.8.8.8.
            // Ini krusial agar resolusi domain (Google, dll) lewat proxy.
            b.addDnsServer("198.18.0.2");

            try {
                b.addDisallowedApplication(getPackageName());
            } catch (PackageManager.NameNotFoundException ignored) {
            }

            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            Set<String> bypassApps = prefs.getStringSet(KEY_BYPASS_APPS, new HashSet<>());
            for (String pkg : bypassApps) {
                try {
                    b.addDisallowedApplication(pkg);
                } catch (PackageManager.NameNotFoundException ignored) {
                }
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

            // Mulai keep-alive setelah tunnel benar-benar aktif
            startKeepAlive(ip, port);

        } catch (Throwable t) {
            String msg = "Error engine: " + t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
            stopInternal(STATE_ERROR, msg);
            stopSelf();
        }
    }

    // ============================================================
    // stopInternal
    // ============================================================
    private synchronized void stopInternal(int state, String message) {
        stopKeepAlive();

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

    // ============================================================
    // writeConfig — YAML valid + mapdns untuk DNS lewat proxy
    // ============================================================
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

    // ============================================================
    // KEEP-ALIVE — cegah hotspot/ISP memutus koneksi saat idle
    // ============================================================
    private void startKeepAlive(String ip, int port) {
        this.proxyIp = ip;
        this.proxyPort = port;

        // Wajib: pegang wakelock terus selama VPN aktif agar Handler
        // tidak meleset saat HP masuk Doze (layar mati).
        if (persistentWakeLock == null) {
            PowerManager pm =
                    (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                persistentWakeLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "SocksVPN:Persistent");
                persistentWakeLock.setReferenceCounted(false);
                persistentWakeLock.acquire();
            }
        }

        if (kaRunning.getAndSet(true)) return;

        if (kaHandler == null) {
            kaHandler = new Handler(Looper.getMainLooper());
        }
        kaRunnable = new Runnable() {
            @Override
            public void run() {
                if (!kaRunning.get() || !started) return;
                executor.execute(SocksVpnService.this::performKeepAlive);
                kaHandler.postDelayed(this, KEEP_ALIVE_INTERVAL_MS);
            }
        };
        kaHandler.postDelayed(kaRunnable, KEEP_ALIVE_FIRST_DELAY_MS);
    }

    private void stopKeepAlive() {
        kaRunning.set(false);
        if (kaHandler != null) {
            kaHandler.removeCallbacksAndMessages(null);
        }
        if (persistentWakeLock != null && persistentWakeLock.isHeld()) {
            try {
                persistentWakeLock.release();
            } catch (Exception ignored) {
            }
        }
        persistentWakeLock = null;
    }

    private void performKeepAlive() {
        final String ip = proxyIp;
        final int port = proxyPort;
        if (ip == null || port <= 0) return;

        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), 3_000);
            socket.setSoTimeout(3_000);
            socket.setTcpNoDelay(true);

            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            // --- 1. SOCKS5 greeting (no auth) ---
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();

            byte[] greet = new byte[2];
            if (in.read(greet) < 2 || greet[0] != 0x05) return;
            if (greet[1] != 0x00) {
                // Server minta auth → TCP SYN/ACK sudah cukup sebagai aktivitas
                return;
            }

            // --- 2. SOCKS5 CONNECT ke 1.1.1.1:80 ---
            out.write(new byte[]{
                    0x05, 0x01, 0x00, 0x01,
                    KA_TARGET_IP[0], KA_TARGET_IP[1],
                    KA_TARGET_IP[2], KA_TARGET_IP[3],
                    (byte) (KA_TARGET_PORT >> 8),
                    (byte) (KA_TARGET_PORT & 0xff)
            });
            out.flush();

            byte[] connResp = new byte[10];
            if (in.read(connResp) < 2 || connResp[1] != 0x00) return;

            // --- 3. HTTP HEAD kecil ---
            out.write(KA_HTTP.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            // --- 4. Baca respons sebentar ---
            try {
                byte[] buf = new byte[128];
                in.read(buf);
            } catch (Exception ignored) {
            }

        } catch (Exception ignored) {
            // Gagal satu siklus → coba lagi pada siklus berikutnya
        }
    }

    // ============================================================
    // Notification
    // ============================================================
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
                    CHANNEL_ID, "SocksVPN",
                    NotificationManager.IMPORTANCE_LOW);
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

    // ============================================================
    // Status broadcast + listener notify
    // ============================================================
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

    // ============================================================
    // Lifecycle
    // ============================================================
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

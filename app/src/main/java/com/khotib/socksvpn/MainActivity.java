package com.khotib.socksvpn;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.VpnService;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_VPN   = 100;
    private static final int REQ_NOTIF = 200;
    private static final String PREFS = "socksvpn_prefs";
    private static final String KEY_AUTO = "auto_gateway";
    private static final String KEY_IP   = "ip";
    private static final String KEY_PORT = "port";
    private static final String KEY_BYPASS_APPS = "bypass_apps";

    private SharedPreferences prefs;
    private View statusDot;
    private TextView statusText;
    private View powerBtn;
    private TextView powerLabel;
    private Switch autoSwitch;
    private TextView gatewayText;
    private EditText ipInput;
    private EditText portInput;
    private Button pingBtn;
    private Button bypassBtn;

    private final ExecutorService pingExec = Executors.newSingleThreadExecutor();
    private String pendingIp;
    private int pendingPort;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int state = intent.getIntExtra(
                    SocksVpnService.EXTRA_STATE, SocksVpnService.STATE_IDLE);
            String msg = intent.getStringExtra(SocksVpnService.EXTRA_MSG);
            applyState(state, msg != null ? msg : "");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        statusDot = findViewById(R.id.status_dot);
        statusText = findViewById(R.id.status_text);
        powerBtn = findViewById(R.id.power_btn);
        powerLabel = findViewById(R.id.power_label);
        autoSwitch = findViewById(R.id.auto_gateway_switch);
        gatewayText = findViewById(R.id.gateway_text);
        ipInput = findViewById(R.id.ip_input);
        portInput = findViewById(R.id.port_input);
        pingBtn = findViewById(R.id.ping_btn);
        bypassBtn = findViewById(R.id.btn_bypass_apps);

        boolean auto = prefs.getBoolean(KEY_AUTO, true);
        ipInput.setText(prefs.getString(KEY_IP, "192.168.1.1"));
        portInput.setText(prefs.getString(KEY_PORT, "1080"));
        autoSwitch.setChecked(auto);
        updateAutoUi(auto);
        updateBypassButtonText();

        autoSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.edit().putBoolean(KEY_AUTO, isChecked).apply();
            updateAutoUi(isChecked);
        });

        powerBtn.setOnClickListener(v -> onPowerClick());
        pingBtn.setOnClickListener(v -> onPingClick());
        bypassBtn.setOnClickListener(v -> showBypassDialog());

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{"android.permission.POST_NOTIFICATIONS"},
                    REQ_NOTIF);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (autoSwitch.isChecked()) {
            refreshGateway();
        }
        IntentFilter filter = new IntentFilter(SocksVpnService.ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(statusReceiver, filter);
        }
        applyState(SocksVpnService.currentState, SocksVpnService.currentMessage);
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(statusReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        pingExec.shutdownNow();
        super.onDestroy();
    }

    private void updateBypassButtonText() {
        Set<String> selected = prefs.getStringSet(KEY_BYPASS_APPS, new HashSet<>());
        bypassBtn.setText("Bypass Aplikasi (" + selected.size() + ")");
    }

    private void showBypassDialog() {
        PackageManager pm = getPackageManager();
        String selfPkg = getPackageName();

        List<ApplicationInfo> allApps = pm.getInstalledApplications(PackageManager.GET_META_DATA);
        List<ApplicationInfo> userApps = new ArrayList<>();
        for (ApplicationInfo info : allApps) {
            if (pm.getLaunchIntentForPackage(info.packageName) != null
                    && !info.packageName.equals(selfPkg)) {
                userApps.add(info);
            }
        }

        Collections.sort(userApps, (a, b) ->
                pm.getApplicationLabel(a).toString()
                        .compareToIgnoreCase(pm.getApplicationLabel(b).toString()));

        Set<String> savedSet = new HashSet<>(
                prefs.getStringSet(KEY_BYPASS_APPS, new HashSet<>()));

        String[] names = new String[userApps.size()];
        String[] pkgs = new String[userApps.size()];
        boolean[] checked = new boolean[userApps.size()];

        for (int i = 0; i < userApps.size(); i++) {
            ApplicationInfo info = userApps.get(i);
            names[i] = pm.getApplicationLabel(info).toString();
            pkgs[i] = info.packageName;
            checked[i] = savedSet.contains(info.packageName);
        }

        new AlertDialog.Builder(this)
                .setTitle("Pilih Aplikasi Bypass")
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) -> {
                    if (isChecked) {
                        savedSet.add(pkgs[which]);
                    } else {
                        savedSet.remove(pkgs[which]);
                    }
                })
                .setPositiveButton("Simpan", (dialog, which) -> {
                    prefs.edit().putStringSet(KEY_BYPASS_APPS, savedSet).apply();
                    updateBypassButtonText();
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void onPowerClick() {
        int st = SocksVpnService.currentState;
        if (st == SocksVpnService.STATE_CONNECTED
                || st == SocksVpnService.STATE_CONNECTING) {
            startService(new Intent(this, SocksVpnService.class)
                    .setAction(SocksVpnService.ACTION_STOP));
            return;
        }
        String ip = readIp();
        int port = readPort();
        if (ip == null || port < 1) {
            applyState(SocksVpnService.STATE_ERROR,
                    "Alamat IP atau port SOCKS5 tidak valid");
            return;
        }
        saveEndpoint(ip, port);
        pendingIp = ip;
        pendingPort = port;
        Intent prep = VpnService.prepare(this);
        if (prep != null) {
            startActivityForResult(prep, REQ_VPN);
        } else {
            startVpn(ip, port);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN && resultCode == RESULT_OK && pendingIp != null) {
            startVpn(pendingIp, pendingPort);
        } else if (requestCode == REQ_VPN) {
            applyState(SocksVpnService.STATE_ERROR, "Izin VPN dibatalkan");
        }
    }

    private void startVpn(String ip, int port) {
        Intent i = new Intent(this, SocksVpnService.class)
                .setAction(SocksVpnService.ACTION_START)
                .putExtra(SocksVpnService.EXTRA_IP, ip)
                .putExtra(SocksVpnService.EXTRA_PORT, port);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    private void onPingClick() {
        String ip = readIp();
        int port = readPort();
        if (ip == null || port < 1) {
            setStatus(Color.parseColor("#F87171"),
                    Color.parseColor("#EF4444"),
                    "Alamat IP atau port SOCKS5 tidak valid");
            return;
        }
        saveEndpoint(ip, port);
        pingBtn.setEnabled(false);
        pingBtn.setText("Menguji...");
        pingExec.execute(() -> {
            long start = SystemClock.elapsedRealtime();
            int d = Color.parseColor("#EF4444");
            int c = Color.parseColor("#F87171");
            String m = "Gagal terhubung ke " + ip + ":" + port;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(ip, port), 3000);
                s.setSoTimeout(3000);
                OutputStream out = s.getOutputStream();
                out.write(new byte[]{0x05, 0x01, 0x00});
                out.flush();
                InputStream in = s.getInputStream();
                byte[] resp = new byte[2];
                int n = in.read(resp);
                long ms = SystemClock.elapsedRealtime() - start;
                if (n >= 2 && resp[0] == 0x05) {
                    d = Color.parseColor("#22C55E");
                    c = Color.parseColor("#4ADE80");
                    m = "SOCKS5 aktif • " + ms + " ms (" + ip + ":" + port + ")";
                } else {
                    d = Color.parseColor("#F59E0B");
                    c = Color.parseColor("#FBBF24");
                    m = "Port terbuka (" + ms + " ms), bukan SOCKS5";
                }
            } catch (Exception ignored) {
            }
            final int dotColor = d;
            final int textColor = c;
            final String msg = m;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                pingBtn.setEnabled(true);
                pingBtn.setText("Uji Ping");
                setStatus(textColor, dotColor, msg);
            });
        });
    }

    private void updateAutoUi(boolean auto) {
        ipInput.setEnabled(!auto);
        ipInput.setAlpha(auto ? 0.65f : 1.0f);
        if (auto) {
            refreshGateway();
        }
    }

    private void refreshGateway() {
        String gw = detectWifiGateway();
        if (gw != null) {
            gatewayText.setText("Gateway: " + gw);
            ipInput.setText(gw);
        } else {
            gatewayText.setText("Gateway: tidak terdeteksi");
        }
    }

    private String detectWifiGateway() {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network net = cm.getActiveNetwork();
                if (net != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(net);
                    LinkProperties lp = cm.getLinkProperties(net);
                    if (caps != null
                            && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            && lp != null) {
                        for (RouteInfo r : lp.getRoutes()) {
                            if (r.isDefaultRoute()
                                    && r.getGateway() instanceof Inet4Address) {
                                return r.getGateway().getHostAddress();
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(WIFI_SERVICE);
            if (wm != null && wm.getDhcpInfo() != null
                    && wm.getDhcpInfo().gateway != 0) {
                int g = wm.getDhcpInfo().gateway;
                byte[] addr = {
                        (byte) (g & 0xff),
                        (byte) ((g >> 8) & 0xff),
                        (byte) ((g >> 16) & 0xff),
                        (byte) ((g >> 24) & 0xff)
                };
                return InetAddress.getByAddress(addr).getHostAddress();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String readIp() {
        String ip = ipInput.getText().toString().trim();
        return ip.matches("^[a-zA-Z0-9.:-]+$") ? ip : null;
    }

    private int readPort() {
        try {
            int p = Integer.parseInt(portInput.getText().toString().trim());
            return (p >= 1 && p <= 65535) ? p : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void saveEndpoint(String ip, int port) {
        prefs.edit()
                .putString(KEY_IP, ip)
                .putString(KEY_PORT, String.valueOf(port))
                .apply();
    }

    private void applyState(int state, String msg) {
        int ringColor;
        int dotColor;
        int textColor;
        String label;

        switch (state) {
            case SocksVpnService.STATE_CONNECTED:
                ringColor = Color.parseColor("#22C55E");
                dotColor = ringColor;
                textColor = Color.parseColor("#4ADE80");
                label = "DISABLE";
                break;
            case SocksVpnService.STATE_CONNECTING:
                ringColor = Color.parseColor("#F59E0B");
                dotColor = ringColor;
                textColor = Color.parseColor("#FBBF24");
                label = "STOP";
                break;
            case SocksVpnService.STATE_ERROR:
                ringColor = Color.parseColor("#38BDF8");
                dotColor = Color.parseColor("#EF4444");
                textColor = Color.parseColor("#F87171");
                label = "ENABLE";
                break;
            default:
                ringColor = Color.parseColor("#38BDF8");
                dotColor = Color.parseColor("#64748B");
                textColor = Color.parseColor("#CBD5E1");
                label = "ENABLE";
                break;
        }

        powerLabel.setText(label);
        GradientDrawable ring =
                (GradientDrawable) powerBtn.getBackground().mutate();
        int strokePx = Math.round(4 * getResources().getDisplayMetrics().density);
        ring.setStroke(strokePx, ringColor);
        setStatus(textColor, dotColor, msg);
    }

    private void setStatus(int textColor, int dotColor, String msg) {
        statusText.setTextColor(textColor);
        statusText.setText(msg);
        GradientDrawable dot =
                (GradientDrawable) statusDot.getBackground().mutate();
        dot.setColor(dotColor);
    }
}

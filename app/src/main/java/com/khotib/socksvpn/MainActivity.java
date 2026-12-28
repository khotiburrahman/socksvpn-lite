package com.khotib.socksvpn;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements SocksVpnService.StateListener {

    private static final int REQ_VPN = 1001;
    private static final int REQ_NOTIF = 1002;

    private View statusDot;
    private TextView tvStatus;
    private View btnPower;
    private TextView tvPowerLabel;
    private Switch swAutoGw;
    private TextView tvGateway;
    private EditText etIp;
    private EditText etPort;
    private View btnPing;
    private TextView tvPingResult;

    private SharedPreferences prefs;
    private final ExecutorService pingExecutor = Executors.newSingleThreadExecutor();

    private boolean pendingStart = false;
    private boolean updatingIpText = false;
    private String manualIp = "192.168.1.1";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
            }
        }

        prefs = getSharedPreferences("vpn_prefs", MODE_PRIVATE);

        statusDot = findViewById(R.id.statusDot);
        tvStatus = findViewById(R.id.tvStatus);
        btnPower = findViewById(R.id.btnPower);
        tvPowerLabel = findViewById(R.id.tvPowerLabel);
        swAutoGw = findViewById(R.id.swAutoGw);
        tvGateway = findViewById(R.id.tvGateway);
        etIp = findViewById(R.id.etIp);
        etPort = findViewById(R.id.etPort);
        btnPing = findViewById(R.id.btnPing);
        tvPingResult = findViewById(R.id.tvPingResult);

        boolean autoGw = prefs.getBoolean("auto_gw", true);
        manualIp = prefs.getString("manual_ip", "192.168.1.1");
        String port = prefs.getString("port", "1080");

        swAutoGw.setChecked(autoGw);
        etPort.setText(port);
        refreshGatewayAndIpField();

        swAutoGw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            prefs.edit().putBoolean("auto_gw", isChecked).apply();
            refreshGatewayAndIpField();
        });

        etIp.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (!updatingIpText && !swAutoGw.isChecked()) {
                    manualIp = s.toString().trim();
                    prefs.edit().putString("manual_ip", manualIp).apply();
                }
            }
        });

        etPort.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                String clean = s.toString().trim();
                prefs.edit().putString("port", clean.isEmpty() ? "1080" : clean).apply();
            }
        });

        btnPower.setOnClickListener(v -> {
            animateTap(btnPower);
            onTogglePower();
        });

        btnPing.setOnClickListener(v -> {
            animateTap(btnPing);
            onPingClick();
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        SocksVpnService.addListener(this);
        refreshGatewayAndIpField();
        renderState(
                SocksVpnService.getCurrentState(),
                SocksVpnService.getActiveTarget(),
                SocksVpnService.getStatusMessage()
        );
    }

    @Override
    protected void onStop() {
        SocksVpnService.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        pingExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onStateChanged(int state, String target, String message) {
        if (!isFinishing() && !isDestroyed()) {
            renderState(state, target, message);
        }
    }

    private void onTogglePower() {
        saveCurrentInputs();
        refreshGatewayAndIpField();

        if (SocksVpnService.isRunning()) {
            Intent stopIntent = new Intent(this, SocksVpnService.class);
            stopIntent.setAction(SocksVpnService.ACTION_STOP);
            startService(stopIntent);
        } else {
            Intent prepare = VpnService.prepare(this);
            if (prepare != null) {
                pendingStart = true;
                startActivityForResult(prepare, REQ_VPN);
            } else {
                startVpnService();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK && pendingStart) {
                startVpnService();
            }
            pendingStart = false;
        }
    }

    private void startVpnService() {
        String cleanPort = getCleanPort();
        Intent startIntent = new Intent(this, SocksVpnService.class);
        startIntent.setAction(SocksVpnService.ACTION_START);
        startIntent.putExtra(SocksVpnService.EXTRA_AUTO_GW, swAutoGw.isChecked());
        startIntent.putExtra(SocksVpnService.EXTRA_IP, manualIp);
        startIntent.putExtra(SocksVpnService.EXTRA_PORT, cleanPort);
        startForegroundService(startIntent);
    }

    private void onPingClick() {
        saveCurrentInputs();
        String gw = NetworkHelper.getWifiGateway(this);
        refreshGatewayAndIpField(gw);

        boolean autoGw = swAutoGw.isChecked();
        String targetIp = autoGw ? gw : manualIp;
        String cleanPort = getCleanPort();

        if (targetIp == null || targetIp.isEmpty()) {
            tvPingResult.setTextColor(getColor(R.color.accent_amber));
            tvPingResult.setText(autoGw ? "Wi-Fi tidak terhubung" : "IP kosong");
            return;
        }

        final int portInt;
        try {
            portInt = Integer.parseInt(cleanPort);
            if (portInt < 1 || portInt > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            tvPingResult.setTextColor(getColor(R.color.accent_amber));
            tvPingResult.setText("Port tidak valid");
            return;
        }

        btnPing.setEnabled(false);
        btnPing.setAlpha(0.6f);
        tvPingResult.setTextColor(getColor(R.color.text_secondary));
        tvPingResult.setText("Menguji " + targetIp + ":" + portInt + "...");

        final String host = targetIp;
        pingExecutor.execute(() -> {
            String res = NetworkHelper.testSocks5(host, portInt);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                btnPing.setEnabled(true);
                btnPing.setAlpha(1f);
                if (res.startsWith("SOCKS5 OK")) {
                    tvPingResult.setTextColor(getColor(R.color.accent_emerald));
                } else if (res.startsWith("Gagal")) {
                    tvPingResult.setTextColor(getColor(R.color.accent_red));
                } else {
                    tvPingResult.setTextColor(getColor(R.color.accent_amber));
                }
                tvPingResult.setText(res);
            });
        });
    }

    private void saveCurrentInputs() {
        String cleanPort = getCleanPort();
        if (!swAutoGw.isChecked()) {
            manualIp = etIp.getText().toString().trim();
        }
        etPort.setText(cleanPort);
        prefs.edit()
                .putBoolean("auto_gw", swAutoGw.isChecked())
                .putString("manual_ip", manualIp)
                .putString("port", cleanPort)
                .apply();
    }

    private String getCleanPort() {
        String raw = etPort.getText().toString().trim();
        return raw.isEmpty() ? "1080" : raw;
    }

    private void refreshGatewayAndIpField() {
        refreshGatewayAndIpField(NetworkHelper.getWifiGateway(this));
    }

    private void refreshGatewayAndIpField(String gw) {
        String displayGw = (gw != null && !gw.isEmpty()) ? gw : "Tidak ada Wi-Fi";
        tvGateway.setText("Gateway: " + displayGw);

        updatingIpText = true;
        if (swAutoGw.isChecked()) {
            etIp.setEnabled(false);
            etIp.setBackgroundResource(R.drawable.bg_input_disabled);
            etIp.setTextColor(getColor(R.color.text_secondary));
            etIp.setText(displayGw);
        } else {
            etIp.setEnabled(true);
            etIp.setBackgroundResource(R.drawable.bg_input);
            etIp.setTextColor(getColor(R.color.text_primary));
            etIp.setText(manualIp);
        }
        updatingIpText = false;
    }

    private void renderState(int state, String target, String message) {
        tvStatus.setText(message);
        if (state == SocksVpnService.STATE_ON) {
            btnPower.setBackgroundResource(R.drawable.bg_power_on);
            tvPowerLabel.setText("DISABLE");
            statusDot.setBackgroundResource(R.drawable.bg_dot_on);
            tvStatus.setTextColor(getColor(R.color.accent_emerald));
            if (tvPingResult.getText().length() == 0 && !target.isEmpty()) {
                tvPingResult.setTextColor(getColor(R.color.accent_emerald));
                tvPingResult.setText(target);
            }
        } else if (state == SocksVpnService.STATE_CONNECTING) {
            btnPower.setBackgroundResource(R.drawable.bg_power_on);
            tvPowerLabel.setText("DISABLE");
            statusDot.setBackgroundResource(R.drawable.bg_dot_busy);
            tvStatus.setTextColor(getColor(R.color.accent_amber));
        } else {
            btnPower.setBackgroundResource(R.drawable.bg_power_off);
            tvPowerLabel.setText("ENABLE");
            statusDot.setBackgroundResource(R.drawable.bg_dot_off);
            if (message != null && (message.startsWith("Error") || message.startsWith("Gagal"))) {
                tvStatus.setTextColor(getColor(R.color.accent_red));
            } else {
                tvStatus.setTextColor(getColor(R.color.text_secondary));
            }
        }
    }

    private void animateTap(View view) {
        view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80)
                .withEndAction(() -> view.animate().scaleX(1f).scaleY(1f).setDuration(100).start())
                .start();
    }
}

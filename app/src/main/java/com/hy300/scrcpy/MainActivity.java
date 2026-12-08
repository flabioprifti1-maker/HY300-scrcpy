package com.hy300.scrcpy;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import com.hy300.scrcpy.adb.AdbLink;
import com.hy300.scrcpy.adb.AdbManager;
import com.hy300.scrcpy.adb.MdnsDiscovery;
import com.hy300.scrcpy.adb.Resolution;
import com.hy300.scrcpy.adb.UsbAdbLink;
import com.hy300.scrcpy.adb.WirelessLink;
import com.hy300.scrcpy.stream.StreamConfig;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String ACTION_USB_PERM = "com.hy300.scrcpy.USB_PERMISSION";
    private static final int[] BITRATES = {2, 4, 6, 8};
    private static final int[] FPS = {60, 45, 30};

    private EditText etIp, etPairPort, etPairCode, etConnPort, etMaxSize, etStartApp;
    private Switch swMatch, swAudio, swScreenOff, swVirtual;
    private Spinner spBitrate, spFps, spCodec;
    private TextView tvStatus, tvUsb, tvLog;
    private SharedPreferences prefs;
    private UsbManager usb;
    private MdnsDiscovery mdns;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private final BroadcastReceiver usbRx = new BroadcastReceiver() {
        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (ACTION_USB_PERM.equals(a)) {
                UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connectUsb(d);
                else log("USB permission denied");
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                AdbLink l = App.link();
                if (l instanceof UsbAdbLink) App.dropLink();
                refreshUsb();
                refreshStatus();
            } else {
                refreshUsb();
            }
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("hy300", MODE_PRIVATE);
        usb = (UsbManager) getSystemService(USB_SERVICE);

        etIp = findViewById(R.id.etIp);
        etPairPort = findViewById(R.id.etPairPort);
        etPairCode = findViewById(R.id.etPairCode);
        etConnPort = findViewById(R.id.etConnPort);
        etMaxSize = findViewById(R.id.etMaxSize);
        swMatch = findViewById(R.id.swMatch);
        swVirtual = findViewById(R.id.swVirtual);
        etStartApp = findViewById(R.id.etStartApp);
        swAudio = findViewById(R.id.swAudio);
        swScreenOff = findViewById(R.id.swScreenOff);
        spBitrate = findViewById(R.id.spBitrate);
        spFps = findViewById(R.id.spFps);
        spCodec = findViewById(R.id.spCodec);
        tvStatus = findViewById(R.id.tvStatus);
        tvUsb = findViewById(R.id.tvUsb);
        tvLog = findViewById(R.id.tvLog);

        setSpinner(spBitrate, new String[]{"2 Mbps (Wi-Fi default)", "4 Mbps", "6 Mbps",
                "8 Mbps (recommended max for USB)"});
        setSpinner(spFps, new String[]{"60 fps (default)", "45 fps", "30 fps"});
        setSpinner(spCodec, new String[]{"H.264 (default, safest)", "H.265 / HEVC (better quality per Mbps)"});

        etIp.setText(prefs.getString("ip", ""));
        etPairPort.setText(prefs.getString("pairPort", ""));
        etConnPort.setText(prefs.getString("connPort", ""));
        etMaxSize.setText(prefs.getString("maxSize", "1280"));
        swMatch.setChecked(prefs.getBoolean("match", true));
        swVirtual.setChecked(prefs.getBoolean("virtual", false));
        etStartApp.setText(prefs.getString("startApp", ""));
        swAudio.setChecked(prefs.getBoolean("audio", false));
        swScreenOff.setChecked(prefs.getBoolean("screenOff", true));
        spBitrate.setSelection(prefs.getInt("bitrateIdx", 0));
        spFps.setSelection(prefs.getInt("fpsIdx", 0));
        spCodec.setSelection(prefs.getInt("codecIdx", 0));

        mdns = new MdnsDiscovery(this, new MdnsDiscovery.Listener() {
            @Override public void onPairing(final String h, final int p) {
                runOnUiThread(() -> { etIp.setText(h); etPairPort.setText(String.valueOf(p));
                    log("mDNS: pairing service " + h + ":" + p); });
            }
            @Override public void onConnect(final String h, final int p) {
                runOnUiThread(() -> { etIp.setText(h); etConnPort.setText(String.valueOf(p));
                    log("mDNS: connect service " + h + ":" + p); });
            }
        });

        click(R.id.btnPair, this::doPair);
        click(R.id.btnConnect, this::doConnect);
        click(R.id.btnUsb, this::doUsb);
        click(R.id.btnStart, this::doStart);
        click(R.id.btnReset, this::doReset);
        click(R.id.btnDisconnect, () -> { App.dropLink(); log("Disconnected"); refreshStatus(); });

        IntentFilter f = new IntentFilter(ACTION_USB_PERM);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbRx, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbRx, f);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mdns.start();
        refreshUsb();
        refreshStatus();
        findViewById(R.id.etIp).requestFocus();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mdns.stop();
        savePrefs();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(usbRx); } catch (Exception ignored) { }
        io.shutdown();
    }

    // ---------- actions ----------

    private void doPair() {
        final String ip = etIp.getText().toString().trim();
        final int port = num(etPairPort);
        final String code = etPairCode.getText().toString().trim();
        if (ip.isEmpty() || port <= 0 || code.length() != 6) {
            log("Enter IP, pairing port and the 6-digit code");
            return;
        }
        log("Pairing with " + ip + ":" + port + " ...");
        io.execute(() -> {
            try {
                AdbManager m = App.wireless(this);
                boolean ok = m.pair(ip, port, code);
                log(ok ? "Paired. Now enter the connection port and press Connect."
                        : "Pairing failed (wrong code/port?)");
            } catch (Throwable e) {
                log("Pair error: " + e);
            }
        });
    }

    private void doConnect() {
        final String ip = etIp.getText().toString().trim();
        final int port = num(etConnPort);
        if (ip.isEmpty() || port <= 0) {
            log("Enter IP and connection port");
            return;
        }
        savePrefs();
        log("Connecting to " + ip + ":" + port + " ...");
        io.execute(() -> {
            try {
                AdbManager m = App.wireless(this);
                if (m.connect(ip, port)) {
                    App.setLink(new WirelessLink(m, ip + ":" + port));
                    log("Connected over Wi-Fi");
                } else {
                    log("Connect failed - pair first, and check the port");
                }
            } catch (Throwable e) {
                log("Connect error: " + e);
            }
            runOnUiThread(this::refreshStatus);
        });
    }

    private UsbDevice findUsbAdb() {
        for (UsbDevice d : usb.getDeviceList().values())
            if (UsbAdbLink.findAdbInterface(d) != null) return d;
        return null;
    }

    private void refreshUsb() {
        UsbDevice d = findUsbAdb();
        tvUsb.setText(d == null ? "USB: no ADB device detected (plug the phone in via OTG)"
                : "USB: detected " + (d.getProductName() != null ? d.getProductName() : d.getDeviceName()));
    }

    private void doUsb() {
        UsbDevice d = findUsbAdb();
        if (d == null) {
            log("No USB ADB device found. Enable USB debugging on the phone.");
            return;
        }
        if (usb.hasPermission(d)) {
            connectUsb(d);
        } else {
            Intent in = new Intent(ACTION_USB_PERM).setPackage(getPackageName());
            int fl = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, in, fl));
        }
    }

    private void connectUsb(final UsbDevice d) {
        log("USB: connecting - ALLOW the debugging prompt on the phone");
        io.execute(() -> {
            try {
                AdbLink l = UsbAdbLink.connect(usb, d, App.keys(this));
                App.setLink(l);
                log("Connected over USB");
            } catch (Throwable e) {
                log("USB error: " + e.getMessage());
            }
            runOnUiThread(this::refreshStatus);
        });
    }

    private void doStart() {
        if (App.link() == null) {
            log("Not connected yet - connect over Wi-Fi or USB first");
            return;
        }
        savePrefs();
        StreamConfig c = new StreamConfig();
        c.virtualDisplay = swVirtual.isChecked();
        c.startApp = c.virtualDisplay ? etStartApp.getText().toString().trim() : "";
        // virtual display mode never touches the phone's main-screen resolution
        c.matchProjector = swMatch.isChecked() && !c.virtualDisplay;
        c.audio = swAudio.isChecked();
        c.screenOff = swScreenOff.isChecked();
        c.maxSize = Math.max(240, num(etMaxSize) > 0 ? num(etMaxSize) : 1280);
        c.bitrateMbps = BITRATES[Math.max(0, spBitrate.getSelectedItemPosition())];
        c.maxFps = FPS[Math.max(0, spFps.getSelectedItemPosition())];
        if (spCodec.getSelectedItemPosition() == 1) {
            if (com.hy300.scrcpy.stream.Codecs.hasHardwareDecoder(com.hy300.scrcpy.stream.Codecs.HEVC)) {
                c.codec = "h265";
            } else {
                log("This projector has no hardware H.265 decoder - using H.264 instead");
            }
        }
        Intent i = new Intent(this, StreamActivity.class);
        c.putInto(i);
        startActivity(i);
    }

    private void doReset() {
        final AdbLink l = App.link();
        if (l == null) {
            log("Not connected - cannot run wm size reset. Reconnect, then press this again.");
            return;
        }
        io.execute(() -> log(Resolution.reset(l, true)));
    }

    // ---------- helpers ----------

    private void click(int id, final Runnable r) {
        Button b = findViewById(id);
        b.setOnClickListener((View v) -> r.run());
    }

    private void setSpinner(Spinner s, String[] items) {
        ArrayAdapter<String> a = new ArrayAdapter<>(this, R.layout.spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
    }

    private static int num(EditText e) {
        try { return Integer.parseInt(e.getText().toString().trim()); } catch (Exception x) { return -1; }
    }

    private void savePrefs() {
        prefs.edit()
                .putString("ip", etIp.getText().toString().trim())
                .putString("pairPort", etPairPort.getText().toString().trim())
                .putString("connPort", etConnPort.getText().toString().trim())
                .putString("maxSize", etMaxSize.getText().toString().trim())
                .putBoolean("match", swMatch.isChecked())
                .putBoolean("virtual", swVirtual.isChecked())
                .putString("startApp", etStartApp.getText().toString().trim())
                .putBoolean("audio", swAudio.isChecked())
                .putBoolean("screenOff", swScreenOff.isChecked())
                .putInt("bitrateIdx", spBitrate.getSelectedItemPosition())
                .putInt("fpsIdx", spFps.getSelectedItemPosition())
                .putInt("codecIdx", spCodec.getSelectedItemPosition())
                .apply();
    }

    private void refreshStatus() {
        AdbLink l = App.link();
        tvStatus.setText(l == null ? "Not connected" : "Connected: " + l.describe());
    }

    private void log(final String s) {
        if (s == null) return;
        runOnUiThread(() -> {
            String t = tvLog.getText() + "\n" + s;
            if (t.length() > 3000) t = t.substring(t.length() - 3000);
            tvLog.setText(t);
        });
    }
}

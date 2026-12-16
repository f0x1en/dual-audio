package io.github.f0x1en.dualaudio;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

// Share this phone's audio (host), or join a phone that shares it.
public final class MainActivity extends Activity {

    static final int REQ_PERMS = 1, REQ_CAPTURE = 2;

    TextView text;
    Button button, join, calibrate, keys;
    final Handler handler = new Handler(Looper.getMainLooper());
    final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            show();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!HostService.running) {
            HostService.restoreVolume(this); // the last run was killed before it could
        }
        text = new TextView(this);
        text.setTextSize(18);
        button = new Button(this);
        button.setOnClickListener(v -> toggle());
        join = new Button(this);
        join.setOnClickListener(v -> {
            if (JoinService.running) {
                stopService(new Intent(this, JoinService.class));
            } else {
                startForegroundService(new Intent(this, JoinService.class));
            }
        });
        calibrate = new Button(this);
        calibrate.setText("Calibrate phones");
        calibrate.setOnClickListener(v -> {
            HostService svc = HostService.instance;
            if (HostService.running && svc != null) {
                svc.startCalibration();
            }
        });
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 96, 48, 48);
        root.addView(button);
        root.addView(join);
        root.addView(calibrate);
        keys = new Button(this);
        keys.setText("Turn on volume keys");
        keys.setOnClickListener(v -> startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(keys);
        root.addView(text);
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    void toggle() {
        if (HostService.running) {
            stopService(new Intent(this, HostService.class));
            return;
        }
        String[] perms = Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                : new String[]{Manifest.permission.RECORD_AUDIO};
        requestPermissions(perms, REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            HostService.status = "Needs the microphone permission to capture audio";
            return;
        }
        startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == REQ_CAPTURE && result == RESULT_OK) {
            startForegroundService(new Intent(this, HostService.class).putExtra(HostService.EXTRA_RESULT, data));
        }
    }

    void show() {
        // no use without the key service; a running session stays stoppable
        boolean gate = !VolumeKeys.enabled() && !HostService.running && !JoinService.running;
        keys.setVisibility(gate ? android.view.View.VISIBLE : android.view.View.GONE);
        if (gate) {
            button.setVisibility(android.view.View.GONE);
            join.setVisibility(android.view.View.GONE);
            calibrate.setVisibility(android.view.View.GONE);
            text.setText("\nTurn on Synced Audio volume keys first, so the volume keys work in every app.\n\n"
                    + "Tap the button, then Installed apps, Synced Audio volume keys, and turn it on.");
            return;
        }
        button.setText(HostService.running ? "Stop syncing" : "Sync audio");
        button.setVisibility(JoinService.running ? android.view.View.GONE : android.view.View.VISIBLE);
        join.setText(JoinService.running ? "Stop listening" : "Join synced audio");
        join.setVisibility(HostService.running ? android.view.View.GONE : android.view.View.VISIBLE);
        // a joined phone plays as media; on the host the keys go to its "Synced Audio" session (see HostService)
        setVolumeControlStream(JoinService.running ? AudioManager.STREAM_MUSIC : AudioManager.USE_DEFAULT_STREAM_TYPE);
        calibrate.setVisibility(HostService.running ? android.view.View.VISIBLE : android.view.View.GONE);
        StringBuilder s = new StringBuilder("\n").append(JoinService.running ? JoinService.status : HostService.status).append('\n');
        HostService svc = HostService.instance;
        if (HostService.running && svc != null && svc.server != null) {
            s.append(svc.server.clientCount()).append(" phone(s) connected\n\n")
                    .append("Other phones: open this app and tap Join synced audio.\n")
                    .append("Or open Snapcast, it finds this phone by itself. Or enter:\n");
            for (String ip : ips()) {
                s.append("  ").append(ip).append('\n');
            }
            // Snapcast keeps the first address it found, and its player keeps it until restarted
            s.append("\nNew network? In Snapcast: Settings, Scan for server, check the IP is one above, OK. Then stop and play.\n");
            s.append("\nVolume keys set the volume on this phone.");
        }
        text.setText(s);
    }

    // Wi-Fi and hotspot addresses only
    static Iterable<String> ips() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.getName().matches("(wlan|swlan|ap|softap).*")) {
                    continue;
                }
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (a instanceof Inet4Address) {
                        out.add(a.getHostAddress() + " (" + nif.getName() + ")");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}

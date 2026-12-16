package io.github.f0x1en.dualaudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

// Join a phone that shares its audio: find it on the network (mDNS), play its
// stream in sync, and find it again after any drop or network change.
public final class JoinService extends Service {

    static final String TAG = "DualAudio";

    static volatile String status = "Stopped";
    static volatile boolean running;

    Thread thread;
    volatile Socket socket;
    WifiManager.WifiLock wifiLock;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) {
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("sync", "Synced audio", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "sync")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Synced audio")
                .setContentText("Playing another phone's audio")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        wifiLock = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG);
        wifiLock.acquire();
        running = true;
        thread = new Thread(this::loop, "join");
        thread.start();
        return START_NOT_STICKY;
    }

    void loop() {
        while (running) {
            SyncPlayer player = null;
            try {
                status = "Looking for a phone that shares audio...";
                InetSocketAddress host = discover();
                if (host == null) {
                    continue; // stopped, or nothing found: discover again
                }
                Socket s = new Socket();
                socket = s;
                if (!running) {
                    break; // stopped before onDestroy() could see this socket
                }
                s.connect(host, 3000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(5000); // time replies come every 0.5 s, so silence means the host is gone
                SyncPlayer p = player = new SyncPlayer(AudioAttributes.USAGE_MEDIA);
                int[] delayMs = {HostService.BUFFER_MS}; // bufferMs - latency, from the host
                status = "Playing in sync with " + host.getAddress().getHostAddress();
                new SnapClient().run(s, hello(), new SnapClient.Listener() {
                    public void settings(String json) {
                        try {
                            JSONObject j = new JSONObject(json);
                            // Snapcast plays a client earlier by its latency
                            delayMs[0] = j.optInt("bufferMs", HostService.BUFFER_MS) - j.optInt("latency", 0);
                            p.muted = j.optBoolean("muted");
                            p.track.setVolume(j.optInt("volume", 100) / 100f);
                        } catch (JSONException e) {
                            Log.w(TAG, "settings " + json, e);
                        }
                    }

                    public void chunk(long localUs, byte[] pcm) {
                        p.offer((localUs + delayMs[0] * 1000L) * 1000, pcm);
                    }
                });
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "join", e);
                    status = "Lost the host, looking again...";
                }
            } finally {
                Socket s = socket;
                if (s != null) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
                if (player != null) {
                    player.release();
                }
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    // Wait until mDNS finds a host and resolve its address; null once stopped or after 15 s.
    // Restarting discovery recovers from a failed start or resolve, which give no second callback.
    // shortcut: takes the first host found, fine while one phone shares per network
    InetSocketAddress discover() throws InterruptedException {
        NsdManager nsd = getSystemService(NsdManager.class);
        BlockingQueue<NsdServiceInfo> found = new LinkedBlockingQueue<>();
        NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
            public void onServiceFound(NsdServiceInfo i) {
                found.offer(i);
            }

            public void onStartDiscoveryFailed(String type, int error) {
                Log.w(TAG, "discovery failed: " + error);
            }

            public void onStopDiscoveryFailed(String type, int error) {
            }

            public void onDiscoveryStarted(String type) {
            }

            public void onDiscoveryStopped(String type) {
            }

            public void onServiceLost(NsdServiceInfo i) {
            }
        };
        nsd.discoverServices("_snapcast._tcp", NsdManager.PROTOCOL_DNS_SD, l);
        long until = System.nanoTime() + 15_000_000_000L;
        try {
            while (running && System.nanoTime() < until) {
                NsdServiceInfo i = found.poll(1, TimeUnit.SECONDS);
                if (i == null) {
                    continue;
                }
                BlockingQueue<NsdServiceInfo> resolved = new ArrayBlockingQueue<>(1);
                nsd.resolveService(i, new NsdManager.ResolveListener() { // newer API needs 34, minSdk is 29
                    public void onServiceResolved(NsdServiceInfo r) {
                        resolved.offer(r);
                    }

                    public void onResolveFailed(NsdServiceInfo r, int error) {
                        Log.w(TAG, "resolve failed: " + error);
                    }
                });
                NsdServiceInfo r = resolved.poll(5, TimeUnit.SECONDS);
                if (r != null && r.getHost() != null) {
                    return new InetSocketAddress(r.getHost(), r.getPort());
                }
            }
            return null;
        } finally {
            try {
                nsd.stopServiceDiscovery(l);
            } catch (IllegalArgumentException ignored) {
                // discovery never started
            }
        }
    }

    // The host shows HostName in calibration results and keeps latency per ID.
    String hello() throws JSONException {
        return new JSONObject()
                .put("Arch", Build.SUPPORTED_ABIS[0])
                .put("ClientName", "Synced Audio")
                .put("HostName", Build.MODEL)
                .put("ID", Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID))
                .put("Instance", 1)
                .put("MAC", "00:00:00:00:00:00")
                .put("OS", "Android " + Build.VERSION.RELEASE)
                .put("SnapStreamProtocolVersion", 2)
                .put("Version", "0.1")
                .toString();
    }

    @Override
    public void onDestroy() {
        running = false;
        status = "Stopped";
        if (thread != null) {
            thread.interrupt();
        }
        Socket s = socket;
        if (s != null) {
            try {
                s.close(); // unblocks the read
            } catch (IOException ignored) {
            }
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

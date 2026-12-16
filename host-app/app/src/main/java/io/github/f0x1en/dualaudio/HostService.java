package io.github.f0x1en.dualaudio;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;

// Synced audio: capture what other apps play (MediaProjection playback capture),
// serve it to Snapcast clients, and play it on this phone in sync with them.
//
// Media volume goes to 0, so apps are silent here: capture does not depend on
// it. This phone plays the stream as alarm audio, which capture ignores, so
// there is no echo loop.
public final class HostService extends Service {

    static final String TAG = "DualAudio";
    static final String EXTRA_RESULT = "result";
    static final int PORT = 1704, CONTROL_PORT = 1705;
    static final int RATE = 48000;
    static final int CHUNK_FRAMES = RATE / 50; // 20 ms, like snapserver
    static final int BUFFER_MS = 1000;         // snapserver default

    static volatile String status = "Stopped";
    static volatile boolean running;
    static volatile boolean calibrating; // stream carries chirps instead of captured audio

    MediaProjection projection;
    SnapServer server;
    ControlServer control;
    AudioRecord record;
    SyncPlayer player; // this phone's own copy of the stream
    Thread captureThread;
    NsdManager.RegistrationListener nsdListener;
    WifiManager.WifiLock wifiLock;
    BroadcastReceiver volumeReceiver;
    long quietUntilNs; // volume events before this come from our own muteMedia()
    MediaSession session;
    VolumeProvider volume; // the session's "Synced Audio" volume

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running || intent == null) {
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("sync", "Synced audio", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "sync")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Audio is synced")
                .setContentText("Sharing this phone's audio")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        // must run before getMediaProjection() on Android 14+
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        try {
            start(intent.getParcelableExtra(EXTRA_RESULT)); // typed overload needs API 33
        } catch (Exception e) {
            Log.e(TAG, "start failed", e);
            status = "Failed: " + e.getMessage();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    void start(Intent result) throws IOException {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        projection = mpm.getMediaProjection(Activity.RESULT_OK, result);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopSelf(); // the user ended sharing from the system UI
            }
        }, new Handler(Looper.getMainLooper()));

        AudioPlaybackCaptureConfiguration capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("no microphone permission");
        }
        record = new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(capture)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(CHUNK_FRAMES * 4 * 10)
                .build();
        server = new SnapServer(PORT, RATE, 2, BUFFER_MS);
        control = new ControlServer(CONTROL_PORT, server);
        for (java.util.Map.Entry<String, ?> e : getSharedPreferences("latency", MODE_PRIVATE).getAll().entrySet()) {
            server.settingsOf(e.getKey())[0] = (Integer) e.getValue();
        }

        // stored first, so a killed run is undone by restoreVolume() at next app start or boot
        AudioManager am = getSystemService(AudioManager.class);
        SharedPreferences vol = getSharedPreferences("volume", MODE_PRIVATE);
        if (!vol.contains("media")) {
            vol.edit().putInt("media", am.getStreamVolume(AudioManager.STREAM_MUSIC)).commit();
        }
        muteMedia(am);
        quietUntilNs = System.nanoTime() + 300_000_000L;
        // Some apps (Instagram) take the volume keys themselves and change media volume.
        // Media sits at 1 but muted, so their step up or down shows as 2 or 0:
        // pass it on to the synced (alarm) volume and put media back.
        volumeReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                // Android reports our own reset late, as a step down: ignore it
                if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC
                        || System.nanoTime() < quietUntilNs) {
                    return;
                }
                int steps; // up if > 0
                if ("android.media.STREAM_MUTE_CHANGED_ACTION".equals(i.getAction())) {
                    steps = am.isStreamMute(AudioManager.STREAM_MUSIC) ? 0 : 1; // a step up first unmutes
                } else {
                    int v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", 1);
                    int prev = i.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", v);
                    steps = v == prev ? 0 : v - 1;
                }
                if (steps == 0) {
                    return;
                }
                muteMedia(am);
                quietUntilNs = System.nanoTime() + 300_000_000L;
                for (int n = Math.abs(steps); n > 0; n--) {
                    am.adjustStreamVolume(AudioManager.STREAM_ALARM, steps > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
                }
                volume.setCurrentVolume(am.getStreamVolume(AudioManager.STREAM_ALARM));
            }
        };
        IntentFilter volumeActions = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
        volumeActions.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");
        registerReceiver(volumeReceiver, volumeActions, RECEIVER_NOT_EXPORTED);
        // A remote-volume session, as casting apps use: volume keys in any app, up and down,
        // then set this phone's synced (alarm) volume instead of media volume.
        session = new MediaSession(this, TAG);
        session.setCallback(new MediaSession.Callback() {}); // without one, volume callbacks are never delivered
        volume = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE,
                am.getStreamMaxVolume(AudioManager.STREAM_ALARM), am.getStreamVolume(AudioManager.STREAM_ALARM)) {
            @Override
            public void onAdjustVolume(int direction) {
                am.adjustStreamVolume(AudioManager.STREAM_ALARM, direction, 0);
                setCurrentVolume(am.getStreamVolume(AudioManager.STREAM_ALARM));
            }

            @Override
            public void onSetVolumeTo(int volume) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0);
                setCurrentVolume(am.getStreamVolume(AudioManager.STREAM_ALARM));
            }
        };
        session.setPlaybackToRemote(volume);
        session.setPlaybackState(new PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1).build());
        session.setActive(true);

        WifiManager wm = getSystemService(WifiManager.class);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG);
        wifiLock.acquire();
        advertise();

        running = true;
        VolumeKeys.updateFiltering();
        status = "Audio is synced";
        player = new SyncPlayer(AudioAttributes.USAGE_ALARM);
        captureThread = new Thread(this::captureLoop, "capture");
        captureThread.start();
    }

    // Announce the server via mDNS. Snapcast apps only accept names starting with "Snapcast".
    void advertise() {
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("Snapcast");
        info.setServiceType("_snapcast._tcp");
        info.setPort(PORT);
        nsdListener = new NsdManager.RegistrationListener() {
            public void onServiceRegistered(NsdServiceInfo i) {
                Log.i(TAG, "advertising " + i.getServiceName());
            }

            public void onRegistrationFailed(NsdServiceInfo i, int error) {
                Log.w(TAG, "advertise failed: " + error);
            }

            public void onServiceUnregistered(NsdServiceInfo i) {
            }

            public void onUnregistrationFailed(NsdServiceInfo i, int error) {
            }
        };
        getSystemService(NsdManager.class).registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
    }

    void captureLoop() {
        byte[] buf = new byte[CHUNK_FRAMES * 4];
        AudioTimestamp ts = new AudioTimestamp();
        long frames = 0; // frames read so far
        record.startRecording();
        try {
            while (running) {
                for (int off = 0; off < buf.length; ) {
                    int n = record.read(buf, off, buf.length - off);
                    if (n < 0) {
                        throw new IOException("AudioRecord.read() returned " + n);
                    }
                    off += n;
                }
                // capture time of this chunk's first frame, on the monotonic (server) clock
                long tsUs;
                if (record.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    tsUs = (ts.nanoTime + (frames - ts.framePosition) * 1_000_000_000L / RATE) / 1000;
                } else {
                    tsUs = SnapServer.nowUs() - CHUNK_FRAMES * 1_000_000L / RATE;
                }
                if (calibrating) {
                    for (int i = 0; i < CHUNK_FRAMES; i++) {
                        int k = (int) ((frames + i) % RATE);
                        short v = k < CHIRP.length ? (short) (CHIRP[k] * 0.8 * 32767) : 0;
                        for (int ch = 0; ch < 2; ch++) {
                            buf[i * 4 + ch * 2] = (byte) v;
                            buf[i * 4 + ch * 2 + 1] = (byte) (v >> 8);
                        }
                    }
                }
                frames += CHUNK_FRAMES;
                server.send(buf, buf.length, tsUs);
                player.offer((tsUs + BUFFER_MS * 1000L) * 1000, buf.clone()); // as Snapcast clients do
            }
        } catch (Exception e) {
            if (running) {
                Log.e(TAG, "capture", e);
                status = "Capture stopped: " + e.getMessage();
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        VolumeKeys.updateFiltering();
        calibrating = false;
        status = "Stopped";
        if (record != null) {
            record.stop(); // unblocks read()
        }
        try {
            if (captureThread != null) {
                captureThread.join(1000);
            }
        } catch (InterruptedException ignored) {
        }
        if (record != null) {
            record.release();
        }
        if (player != null) {
            player.release();
        }
        if (control != null) {
            control.close();
        }
        if (server != null) {
            server.close();
        }
        if (nsdListener != null) {
            getSystemService(NsdManager.class).unregisterService(nsdListener);
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        if (session != null) {
            session.release();
        }
        if (volumeReceiver != null) {
            unregisterReceiver(volumeReceiver); // before restoreVolume(), which it would undo
        }
        restoreVolume(this);
        if (projection != null) {
            projection.stop();
        }
        instance = null;
    }

    static final double[] CHIRP = Chirp.chirp();
    static final int GUARD_MS = 1500;   // after each switch, before measuring
    static final int MEASURE_MS = 4000; // per phone

    // Measure each connected phone against this phone's own player with the
    // microphone, and add the difference to its Snapcast latency.
    // Runs on its own thread; needs the app in the foreground (microphone).
    Thread calibrateThread;

    void startCalibration() {
        if (calibrateThread == null || !calibrateThread.isAlive()) {
            calibrateThread = new Thread(this::calibrate, "calibrate");
            calibrateThread.start();
        }
    }

    // A network gap or a noise can spoil one run; the checks below reject it, so try again.
    void calibrate() {
        for (int i = 1; i <= 3 && !calibrateOnce(); i++) {
            Log.i(TAG, "calibrate: run " + i + " of 3 rejected");
        }
    }

    // False if a measurement was rejected and another run may succeed.
    boolean calibrateOnce() {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (SnapServer.Session s : server.sessions()) {
            if (s.clientId != null && !ids.contains(s.clientId)) {
                ids.add(s.clientId);
            }
        }
        if (ids.isEmpty()) {
            status = "Calibration: no phones connected";
            return true;
        }
        int guard = RATE * GUARD_MS / 1000, phase = guard + RATE * MEASURE_MS / 1000;
        short[] rec = new short[(ids.size() + 2) * phase]; // host, each phone, host again
        int[] savedMute = new int[ids.size()];
        AudioRecord mic = null;
        StringBuilder result = new StringBuilder("Calibration:");
        boolean allHeard = true;
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("no microphone permission");
        }
            mic = new AudioRecord.Builder()
                    .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION) // no AGC or noise suppression
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(RATE * 2)
                    .build();
            status = "Calibrating: keep the phones near this one, about " + (ids.size() + 2) * 6 + " s";
            for (int i = 0; i < ids.size(); i++) {
                int[] c = server.settingsOf(ids.get(i));
                savedMute[i] = c[2];
                c[2] = 1;
                server.pushSettings(ids.get(i));
            }
            calibrating = true;
            Thread.sleep(BUFFER_MS + 1000); // chirps reach the speakers one buffer later
            mic.startRecording();
            readFully(mic, rec, 0, phase); // this phone alone
            player.muted = true;
            for (int i = 0; i < ids.size(); i++) {
                setMuted(ids.get(i), false);
                readFully(mic, rec, (i + 1) * phase, (i + 2) * phase);
                setMuted(ids.get(i), true);
            }
            player.muted = false;
            readFully(mic, rec, (ids.size() + 1) * phase, (ids.size() + 2) * phase); // this phone again
        } catch (Exception e) {
            Log.e(TAG, "calibrate", e);
            status = "Calibration failed: " + e.getMessage();
            return true;
        } finally {
            calibrating = false;
            player.muted = false;
            if (mic != null) {
                mic.release();
            }
            for (int i = 0; i < ids.size(); i++) {
                server.settingsOf(ids.get(i))[2] = savedMute[i];
                server.pushSettings(ids.get(i));
            }
        }
        double ref = measure(rec, guard, phase, "host");
        double ref2 = measure(rec, (ids.size() + 1) * phase + guard, (ids.size() + 2) * phase, "host again");
        if (ref < 0 || ref2 < 0) {
            status = "Calibration: this phone's own chirp was not heard clearly. Turn its volume up.";
            return false;
        }
        // same signal at start and end: the mic lost no samples and this phone's timing held
        int hostDrift = Chirp.deltaMs(ref, ref2);
        if (Math.abs(hostDrift) > 1) {
            status = "Calibration: this phone moved " + hostDrift + " ms during the test, nothing changed. Try again.";
            return false;
        }
        for (int i = 0; i < ids.size(); i++) {
            String name = ids.get(i);
            for (SnapServer.Session s : server.sessions()) {
                if (name.equals(s.clientId) && s.hello != null) {
                    name = SnapServer.jsonString(s.hello, "HostName");
                }
            }
            double p = measure(rec, (i + 1) * phase + guard, (i + 2) * phase, name);
            if (p < 0) {
                result.append("\n  ").append(name).append(": not heard clearly, unchanged");
                allHeard = false;
                continue;
            }
            int deltaMs = Chirp.deltaMs(ref, p);
            int[] c = server.settingsOf(ids.get(i));
            c[0] += deltaMs; // Snapcast plays a client earlier by its latency
            server.pushSettings(ids.get(i));
            saveLatency(ids.get(i), c[0]);
            Log.i(TAG, "calibrate: " + name + " " + deltaMs + " ms behind, latency now " + c[0] + " ms");
            result.append("\n  ").append(name).append(": ").append(deltaMs).append(" ms behind, fixed");
        }
        status = result.toString();
        return allHeard;
    }

    // Chirp phase of rec[from, to), or -1 if too weak or its two halves disagree by more than 1 ms.
    static double measure(short[] rec, int from, int to, String who) {
        int mid = (from + to) / 2;
        double[] all = Chirp.phase(rec, from, to, CHIRP);
        int spread = Chirp.deltaMs(Chirp.phase(rec, from, mid, CHIRP)[0], Chirp.phase(rec, mid, to, CHIRP)[0]);
        Log.i(TAG, "calibrate: " + who + " peak ratio " + all[1] + ", halves differ " + spread + " ms");
        return all[1] >= Chirp.MIN_PEAK_RATIO && Math.abs(spread) <= 1 ? all[0] : -1;
    }

    void saveLatency(String id, int ms) {
        getSharedPreferences("latency", MODE_PRIVATE).edit().putInt(id, ms).apply();
    }

    void setMuted(String id, boolean muted) {
        server.settingsOf(id)[2] = muted ? 1 : 0;
        server.pushSettings(id);
    }

    static void readFully(AudioRecord rec, short[] buf, int from, int to) throws IOException {
        while (from < to) {
            int n = rec.read(buf, from, to - from);
            if (n < 0) {
                throw new IOException("AudioRecord.read() returned " + n);
            }
            from += n;
        }
    }

    static volatile HostService instance;

    // Put back the media volume that start() set to 0, if it is still stored.
    // Media volume 1 and muted: other apps are silent here (capture does not depend on it).
    static void muteMedia(AudioManager am) {
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0);
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
    }

    static void restoreVolume(Context ctx) {
        SharedPreferences vol = ctx.getSharedPreferences("volume", MODE_PRIVATE);
        if (vol.contains("media")) {
            AudioManager am = ctx.getSystemService(AudioManager.class);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, vol.getInt("media", 0), 0);
            vol.edit().remove("media").commit();
        }
    }

    @Override
    public void onCreate() {
        instance = this;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}

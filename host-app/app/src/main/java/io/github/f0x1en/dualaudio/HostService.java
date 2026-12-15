package io.github.f0x1en.dualaudio;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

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
    static final long MAX_ERROR_NS = 2_000_000; // local playback correction threshold

    static volatile String status = "Stopped";
    static volatile boolean running;
    static volatile boolean calibrating; // stream carries chirps instead of captured audio
    volatile boolean localMuted;         // this phone plays silence (keeps timing)

    MediaProjection projection;
    SnapServer server;
    ControlServer control;
    AudioRecord record;
    AudioTrack track;
    Thread captureThread, playThread;
    NsdManager.RegistrationListener nsdListener;
    WifiManager.WifiLock wifiLock;
    final BlockingQueue<Object[]> playQueue = new ArrayBlockingQueue<>(200);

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
        record = new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(capture)
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(CHUNK_FRAMES * 4 * 10)
                .build();
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(RATE * 4 * (BUFFER_MS + 500) / 1000)
                .setTransferMode(AudioTrack.MODE_STREAM)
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
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);

        WifiManager wm = getSystemService(WifiManager.class);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG);
        wifiLock.acquire();
        advertise();

        running = true;
        status = "Audio is synced";
        captureThread = new Thread(this::captureLoop, "capture");
        playThread = new Thread(this::playLoop, "play");
        captureThread.start();
        playThread.start();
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
                if (!playQueue.offer(new Object[]{tsUs, buf.clone()})) {
                    Log.w(TAG, "local player behind, chunk dropped");
                }
            }
        } catch (Exception e) {
            if (running) {
                Log.e(TAG, "capture", e);
                status = "Capture stopped: " + e.getMessage();
            }
        }
    }

    // Play each chunk at its capture time + BUFFER_MS, as Snapcast clients do.
    // The track's timestamp says when a written frame reaches the speaker; when
    // that is off by more than MAX_ERROR_NS, drop frames or insert silence.
    void playLoop() {
        AudioTimestamp ts = new AudioTimestamp();
        long written = 0; // frames written to the track
        int chunks = 0;
        long padded = 0, skipped = 0; // frames, reset every log line
        long avgNs = 0; // error averaged over about 1 s
        int peak = 0; // loudest sample, reset every log line
        byte[] silence = new byte[RATE * 4];
        track.play();
        try {
            while (running) {
                Object[] c = playQueue.take();
                long targetNs = ((long) c[0] + BUFFER_MS * 1000L) * 1000;
                byte[] pcm = (byte[]) c[1];
                long presentNs; // when the next written frame will play
                if (track.getTimestamp(ts)) {
                    presentNs = ts.nanoTime + (written - ts.framePosition) * 1_000_000_000L / RATE;
                } else {
                    presentNs = System.nanoTime() + written * 1_000_000_000L / RATE; // not started yet
                }
                long errNs = presentNs - targetNs;
                // timestamps jitter by about 2 ms: act on the average, except on big jumps
                long e = Math.abs(errNs) > 20_000_000 ? errNs : (avgNs += (errNs - avgNs) / 50);
                if (localMuted) {
                    java.util.Arrays.fill(pcm, (byte) 0);
                }
                int skip = 0;
                if (e < -MAX_ERROR_NS) {
                    avgNs = 0;
                    int pad = (int) Math.min(-e * RATE / 1_000_000_000L, RATE);
                    track.write(silence, 0, pad * 4);
                    written += pad;
                    padded += pad;
                } else if (e > MAX_ERROR_NS && track.getPlaybackHeadPosition() > 0) {
                    // the track starts only once its buffer is full, so skipping before then deadlocks
                    avgNs = 0;
                    skip = (int) Math.min(e * RATE / 1_000_000_000L, CHUNK_FRAMES);
                }
                skipped += skip;
                track.write(pcm, skip * 4, pcm.length - skip * 4);
                written += CHUNK_FRAMES - skip;
                for (int i = 0; i + 1 < pcm.length; i += 2) {
                    peak = Math.max(peak, Math.abs((short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8))));
                }
                if (++chunks % 250 == 0) { // every 5 s
                    Log.d(TAG, "local playback " + errNs / 1000 + " us off, peak " + peak + ", "
                            + server.clientCount() + " clients, padded " + padded * 1000 / RATE
                            + " ms, skipped " + skipped * 1000 / RATE + " ms in 5 s");
                    padded = skipped = peak = 0;
                }
            }
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        calibrating = false;
        status = "Stopped";
        if (playThread != null) {
            playThread.interrupt();
        }
        if (record != null) {
            record.stop(); // unblocks read()
        }
        try {
            if (captureThread != null) {
                captureThread.join(1000);
            }
            if (playThread != null) {
                playThread.join(1000);
            }
        } catch (InterruptedException ignored) {
        }
        if (record != null) {
            record.release();
        }
        if (track != null) {
            track.release();
        }
        if (server != null) {
            server.close();
        }
        if (control != null) {
            control.close();
        }
        if (nsdListener != null) {
            getSystemService(NsdManager.class).unregisterService(nsdListener);
        }
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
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

    void calibrate() {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (SnapServer.Session s : server.sessions()) {
            if (s.clientId != null && !ids.contains(s.clientId)) {
                ids.add(s.clientId);
            }
        }
        if (ids.isEmpty()) {
            status = "Calibration: no phones connected";
            return;
        }
        int guard = RATE * GUARD_MS / 1000, phase = guard + RATE * MEASURE_MS / 1000;
        short[] rec = new short[(ids.size() + 2) * phase]; // host, each phone, host again
        int[] savedMute = new int[ids.size()];
        AudioRecord mic = null;
        StringBuilder result = new StringBuilder("Calibration:");
        try {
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
            localMuted = true;
            for (int i = 0; i < ids.size(); i++) {
                setMuted(ids.get(i), false);
                readFully(mic, rec, (i + 1) * phase, (i + 2) * phase);
                setMuted(ids.get(i), true);
            }
            localMuted = false;
            readFully(mic, rec, (ids.size() + 1) * phase, (ids.size() + 2) * phase); // this phone again
        } catch (Exception e) {
            Log.e(TAG, "calibrate", e);
            status = "Calibration failed: " + e.getMessage();
            return;
        } finally {
            calibrating = false;
            localMuted = false;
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
            return;
        }
        // same signal at start and end: the mic lost no samples and this phone's timing held
        int hostDrift = Chirp.deltaMs(ref, ref2);
        if (Math.abs(hostDrift) > 1) {
            status = "Calibration: this phone moved " + hostDrift + " ms during the test, nothing changed. Try again.";
            return;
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
    static void restoreVolume(Context ctx) {
        SharedPreferences vol = ctx.getSharedPreferences("volume", MODE_PRIVATE);
        if (vol.contains("media")) {
            ctx.getSystemService(AudioManager.class).setStreamVolume(AudioManager.STREAM_MUSIC, vol.getInt("media", 0), 0);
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

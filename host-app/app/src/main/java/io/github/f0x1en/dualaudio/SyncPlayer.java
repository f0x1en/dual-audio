package io.github.f0x1en.dualaudio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

// Plays 16-bit stereo PCM chunks, each at a given time on the monotonic clock.
// The track's timestamp says when a written frame reaches the speaker; when
// that is off by more than MAX_ERROR_NS, drop frames or insert silence.
// Used by the host (its own copy of the stream) and by phones that join.
final class SyncPlayer {

    static final String TAG = "DualAudio";
    static final int RATE = HostService.RATE;
    static final long MAX_ERROR_NS = 2_000_000;

    final AudioTrack track;
    final BlockingQueue<Object[]> queue = new ArrayBlockingQueue<>(200);
    final Thread thread;
    volatile boolean muted; // plays silence (keeps timing)

    SyncPlayer(int usage) {
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(RATE * 4 * (HostService.BUFFER_MS + 500) / 1000)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        thread = new Thread(this::loop, "play");
        thread.start();
    }

    // Play pcm so that its first frame reaches the speaker at targetNs (System.nanoTime clock).
    void offer(long targetNs, byte[] pcm) {
        if (!queue.offer(new Object[]{targetNs, pcm})) {
            Log.w(TAG, "player behind, chunk dropped");
        }
    }

    // The play thread releases the track itself, so a write in progress never meets a released track.
    void release() {
        thread.interrupt();
    }

    void loop() {
        AudioTimestamp ts = new AudioTimestamp();
        long written = 0; // frames written to the track
        int chunks = 0;
        long padded = 0, skipped = 0; // frames, reset every log line
        long avgNs = 0; // error averaged over about 1 s
        int peak = 0; // loudest sample, reset every log line
        byte[] silence = new byte[RATE * 4];
        track.play();
        try {
            while (true) {
                Object[] c = queue.poll(20, TimeUnit.MILLISECONDS);
                if (c == null) {
                    // A network gap must not drain the track: once empty, Android may drop it
                    // and never resume it, even after new writes (seen on an A20).
                    long head = Integer.toUnsignedLong(track.getPlaybackHeadPosition());
                    if (head > 0 && written - head < RATE / 5) {
                        track.write(silence, 0, RATE / 50 * 4);
                        written += RATE / 50;
                    }
                    continue;
                }
                long targetNs = (long) c[0];
                byte[] pcm = (byte[]) c[1];
                int frames = pcm.length / 4;
                long presentNs; // when the next written frame will play
                if (track.getTimestamp(ts)) {
                    presentNs = ts.nanoTime + (written - ts.framePosition) * 1_000_000_000L / RATE;
                } else {
                    long queued = written - Integer.toUnsignedLong(track.getPlaybackHeadPosition());
                    presentNs = System.nanoTime() + queued * 1_000_000_000L / RATE; // not started yet
                }
                long errNs = presentNs - targetNs;
                // timestamps jitter by about 2 ms: act on the average, except on big jumps
                long e = Math.abs(errNs) > 20_000_000 ? errNs : (avgNs += (errNs - avgNs) / 50);
                if (muted) {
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
                    skip = (int) Math.min(e * RATE / 1_000_000_000L, frames);
                }
                skipped += skip;
                track.write(pcm, skip * 4, pcm.length - skip * 4);
                written += frames - skip;
                for (int i = 0; i + 1 < pcm.length; i += 2) {
                    peak = Math.max(peak, Math.abs((short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8))));
                }
                if (++chunks % 250 == 0) { // every 5 s of 20 ms chunks
                    Log.d(TAG, "playback " + errNs / 1000 + " us off, peak " + peak + ", padded "
                            + padded * 1000 / RATE + " ms, skipped " + skipped * 1000 / RATE + " ms in 5 s");
                    padded = skipped = peak = 0;
                }
            }
        } catch (InterruptedException ignored) {
        } finally {
            track.release();
        }
    }
}

package io.github.f0x1en.dualaudio;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

// Minimal Snapcast stream client for SnapServer: Hello, clock sync by Time
// messages, WireChunks. Plain Java like SnapServer, so it runs on a PC for testing.
// Spec: https://github.com/badaix/snapcast/blob/develop/doc/binary_protocol.md
public final class SnapClient {

    public interface Listener {
        void settings(String json);           // ServerSettings: bufferMs, latency, muted, volume
        void chunk(long localUs, byte[] pcm); // first frame captured at localUs, on our clock
    }

    static final int SAMPLES = 20; // clock samples kept, about 10 s
    final long[] rtt = new long[SAMPLES], diff = new long[SAMPLES];
    int samples;
    volatile long diffUs; // server clock minus ours, from the sample with the shortest round trip

    // Runs one connection until it breaks. Chunks are dropped until the clock is synced.
    public void run(Socket s, String helloJson, Listener l) throws IOException {
        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        send(out, SnapServer.HELLO, SnapServer.sizedString(helloJson));
        Thread timer = new Thread(() -> {
            try {
                for (int i = 0; ; i++) {
                    send(out, SnapServer.TIME, new byte[8]);
                    Thread.sleep(i < 20 ? 100 : 500); // fast at first, to sync quickly
                }
            } catch (IOException | InterruptedException ignored) {
                // a broken connection also ends the reading loop below
            }
        }, "snap-time");
        timer.setDaemon(true);
        timer.start();
        try {
            byte[] h = new byte[SnapServer.HEADER_SIZE];
            while (true) {
                in.readFully(h);
                long receivedUs = SnapServer.nowUs();
                ByteBuffer hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
                int type = hb.getShort() & 0xffff;
                hb.getShort(); // id
                hb.getShort(); // refersTo
                long sentUs = hb.getInt() * 1_000_000L + hb.getInt();
                hb.getLong(); // received
                int size = hb.getInt();
                if (size < 0 || size > 1 << 20) {
                    throw new IOException("bad message size " + size);
                }
                byte[] p = new byte[size];
                in.readFully(p);
                ByteBuffer pb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
                if (type == SnapServer.TIME) {
                    long c2s = pb.getInt() * 1_000_000L + pb.getInt(); // server receive - our send
                    long s2c = receivedUs - sentUs;                    // our receive - server send
                    addSample(c2s + s2c, (c2s - s2c) / 2);
                } else if (type == SnapServer.SERVER_SETTINGS) {
                    l.settings(new String(p, 4, size - 4, StandardCharsets.UTF_8));
                } else if (type == SnapServer.CODEC_HEADER) {
                    int n = pb.getInt();
                    String codec = new String(p, 4, n, StandardCharsets.UTF_8);
                    // shortcut: only the format this app's host sends; a real snapserver defaults to flac
                    if (!codec.equals("pcm") || pb.getInt(4 + n + 4 + 24) != 48000 || pb.getShort(4 + n + 4 + 22) != 2) {
                        throw new IOException("unsupported stream: " + codec + ", is the host this app?");
                    }
                } else if (type == SnapServer.WIRE_CHUNK && samples >= 5) {
                    long tsUs = pb.getInt() * 1_000_000L + pb.getInt();
                    int len = pb.getInt();
                    l.chunk(tsUs - diffUs, Arrays.copyOfRange(p, 12, 12 + len));
                }
            }
        } finally {
            timer.interrupt();
        }
    }

    void addSample(long rttUs, long d) {
        rtt[samples % SAMPLES] = rttUs;
        diff[samples % SAMPLES] = d;
        samples++;
        int best = 0;
        for (int i = 1; i < Math.min(samples, SAMPLES); i++) {
            if (rtt[i] < rtt[best]) {
                best = i;
            }
        }
        if (samples % 10 == 0) { // every 5 s; on Android under logcat tag System.out
            System.out.println("clock diff " + diff[best] + " us, best round trip " + rtt[best] + " us");
        }
        diffUs = diff[best];
    }

    static void send(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer b = SnapServer.le(SnapServer.HEADER_SIZE + payload.length);
        b.putShort((short) type).putShort((short) 0).putShort((short) 0);
        SnapServer.putTime(b, SnapServer.nowUs()); // sent
        SnapServer.putTime(b, 0);                  // received
        b.putInt(payload.length).put(payload);
        synchronized (out) {
            out.write(b.array());
        }
    }

    // PC self-check against SnapServer.main on the same machine: same clock, so the
    // sync must find a difference near 0, and chunks must arrive soon after capture.
    public static void main(String[] args) throws Exception {
        SnapClient c = new SnapClient();
        long[] chunks = {0}, maxAgeUs = {0};
        String[] settings = {null};
        Socket s = new Socket();
        s.connect(new InetSocketAddress(args[0], Integer.parseInt(args[1])), 3000);
        s.setSoTimeout(3000);
        Thread t = new Thread(() -> {
            try {
                c.run(s, "{\"ID\":\"pc-test\",\"HostName\":\"pc\"}", new Listener() {
                    public void settings(String json) {
                        settings[0] = json;
                    }

                    public void chunk(long localUs, byte[] pcm) {
                        chunks[0]++;
                        maxAgeUs[0] = Math.max(maxAgeUs[0], SnapServer.nowUs() - localUs);
                    }
                });
            } catch (IOException e) {
                System.err.println("client: " + e);
            }
        });
        t.setDaemon(true);
        t.start();
        Thread.sleep(5000);
        s.close();
        System.out.println("settings " + settings[0] + ", " + chunks[0] + " chunks, diff " + c.diffUs
                + " us, oldest chunk " + maxAgeUs[0] / 1000 + " ms after capture");
        if (settings[0] == null || chunks[0] < 150 || Math.abs(c.diffUs) > 1000 || maxAgeUs[0] > 100_000) {
            System.out.println("FAIL");
            System.exit(1);
        }
        System.out.println("OK");
    }
}

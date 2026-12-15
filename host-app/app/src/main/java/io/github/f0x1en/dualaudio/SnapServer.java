package io.github.f0x1en.dualaudio;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

// Minimal Snapcast stream server (binary protocol, default port 1704):
// Hello -> ServerSettings + CodecHeader (PCM), Time replies, WireChunks.
// Spec: https://github.com/badaix/snapcast/blob/develop/doc/binary_protocol.md
// Plain Java, no Android classes, so it also runs on a PC for testing.
public final class SnapServer {

    static final int CODEC_HEADER = 1, WIRE_CHUNK = 2, SERVER_SETTINGS = 3, TIME = 4, HELLO = 5;
    static final int HEADER_SIZE = 26;

    final int rate, channels;
    final int bufferMs;
    final ServerSocket socket;
    final List<Session> sessions = new CopyOnWriteArrayList<>();
    // per client ID: {latency ms, volume percent, muted 0/1}; set by the control server
    public final Map<String, int[]> settings = new ConcurrentHashMap<>();
    // called with (client ID, connected) after Hello and on disconnect
    public volatile BiConsumer<String, Boolean> onClient = (id, connected) -> {
    };

    public SnapServer(int port, int rate, int channels, int bufferMs) throws IOException {
        this.rate = rate;
        this.channels = channels;
        this.bufferMs = bufferMs;
        socket = new ServerSocket(port);
        Thread t = new Thread(this::acceptLoop, "snap-accept");
        t.setDaemon(true);
        t.start();
    }

    // Server clock: monotonic, in microseconds. Clients sync to it via Time messages.
    public static long nowUs() {
        return System.nanoTime() / 1000;
    }

    public int clientCount() {
        return sessions.size();
    }

    public List<Session> sessions() {
        return sessions;
    }

    int[] settingsOf(String clientId) {
        return settings.computeIfAbsent(clientId, k -> new int[]{0, 100, 0});
    }

    byte[] settingsMessage(String clientId) {
        int[] c = settingsOf(clientId);
        return sizedString("{\"bufferMs\":" + bufferMs + ",\"latency\":" + c[0]
                + ",\"muted\":" + (c[2] != 0) + ",\"volume\":" + c[1] + "}");
    }

    // Send a client its current latency and volume.
    public void pushSettings(String clientId) {
        for (Session s : sessions) {
            if (clientId.equals(s.clientId)) {
                s.queue(SERVER_SETTINGS, 0, settingsMessage(clientId), 0);
            }
        }
    }

    // Send 16-bit PCM whose first frame was captured at server time tsUs.
    public void send(byte[] pcm, int len, long tsUs) {
        ByteBuffer b = le(12 + len);
        putTime(b, tsUs);
        b.putInt(len).put(pcm, 0, len);
        for (Session s : sessions) {
            if (s.ready) {
                s.queue(WIRE_CHUNK, 0, b.array(), 0);
            }
        }
    }

    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        for (Session s : sessions) {
            s.close();
        }
    }

    void acceptLoop() {
        while (!socket.isClosed()) {
            try {
                Socket c = socket.accept();
                c.setTcpNoDelay(true);
                new Session(c);
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    log("accept: " + e);
                }
            }
        }
    }

    static void log(String s) {
        System.err.println("snapserver: " + s);
    }

    static ByteBuffer le(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    static void putTime(ByteBuffer b, long us) {
        b.putInt((int) Math.floorDiv(us, 1_000_000L)).putInt((int) Math.floorMod(us, 1_000_000L));
    }

    static byte[] sizedString(String s) {
        byte[] str = s.getBytes(StandardCharsets.UTF_8);
        return le(4 + str.length).putInt(str.length).put(str).array();
    }

    byte[] codecHeader() {
        ByteBuffer wav = le(44);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) channels).putInt(rate)
                .putInt(rate * channels * 2).putShort((short) (channels * 2)).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(0);
        byte[] codec = sizedString("pcm");
        return le(codec.length + 4 + 44).put(codec).putInt(44).put(wav.array()).array();
    }

    public final class Session {
        public final Socket socket;
        public volatile String clientId; // from Hello
        public volatile String hello;    // Hello JSON
        // shortcut: a client that falls 2 s behind is dropped, it reconnects by itself
        final BlockingQueue<Object[]> out = new ArrayBlockingQueue<>(100);
        volatile boolean ready;

        Session(Socket socket) {
            this.socket = socket;
            sessions.add(this);
            log("client " + socket.getInetAddress().getHostAddress() + " connected");
            Thread r = new Thread(this::readLoop, "snap-read");
            Thread w = new Thread(this::writeLoop, "snap-write");
            r.setDaemon(true);
            w.setDaemon(true);
            r.start();
            w.start();
        }

        // One entry: {type, refersTo, payload, receivedUs}
        void queue(int type, int refersTo, byte[] payload, long receivedUs) {
            if (!out.offer(new Object[]{type, refersTo, payload, receivedUs})) {
                log("client " + socket.getInetAddress().getHostAddress() + " too slow, dropped");
                close();
            }
        }

        void readLoop() {
            try {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                byte[] h = new byte[HEADER_SIZE];
                while (true) {
                    in.readFully(h);
                    long receivedUs = nowUs();
                    ByteBuffer hb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
                    int type = hb.getShort() & 0xffff;
                    int id = hb.getShort() & 0xffff;
                    hb.getShort(); // refersTo
                    long sentUs = hb.getInt() * 1_000_000L + hb.getInt();
                    hb.getLong(); // received, ours to fill
                    int size = hb.getInt();
                    if (size < 0 || size > 1 << 20) {
                        throw new IOException("bad message size " + size);
                    }
                    byte[] payload = new byte[size];
                    in.readFully(payload);
                    if (type == TIME) {
                        ByteBuffer lat = le(8);
                        putTime(lat, receivedUs - sentUs);
                        queue(TIME, id, lat.array(), receivedUs);
                    } else if (type == HELLO) {
                        hello = new String(payload, 4, size - 4, StandardCharsets.UTF_8);
                        clientId = jsonString(hello, "ID");
                        log("hello " + hello);
                        // the reply to Hello: snapclient drops the connection without refersTo
                        queue(SERVER_SETTINGS, id, settingsMessage(clientId), 0);
                        queue(CODEC_HEADER, 0, codecHeader(), 0);
                        ready = true;
                        onClient.accept(clientId, true);
                    }
                }
            } catch (IOException e) {
                close();
            }
        }

        void writeLoop() {
            try {
                OutputStream os = socket.getOutputStream();
                while (true) {
                    Object[] m = out.take();
                    byte[] payload = (byte[]) m[2];
                    ByteBuffer b = le(HEADER_SIZE + payload.length);
                    b.putShort((short) (int) m[0]).putShort((short) 0).putShort((short) (int) m[1]);
                    putTime(b, nowUs()); // sent
                    putTime(b, (long) m[3]); // received
                    b.putInt(payload.length).put(payload);
                    os.write(b.array());
                }
            } catch (IOException | InterruptedException e) {
                close();
            }
        }

        void close() {
            if (sessions.remove(this)) {
                log("client " + socket.getInetAddress().getHostAddress() + " gone");
                if (clientId != null) {
                    onClient.accept(clientId, false);
                }
            }
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    // shortcut: finds "key":"value" without a JSON parser (no org.json on a PC), enough for Hello's ID
    static String jsonString(String json, String key) {
        int i = json.indexOf("\"" + key + "\":\"");
        if (i < 0) {
            return "unknown";
        }
        i += key.length() + 4;
        return json.substring(i, json.indexOf('"', i));
    }

    // PC test: serve a 440 Hz beep (100 ms each second) on the given port.
    public static void main(String[] args) throws Exception {
        int rate = 48000, frames = rate / 50; // 20 ms chunks
        SnapServer server = new SnapServer(Integer.parseInt(args[0]), rate, 2, 1000);
        log("listening on " + args[0]);
        byte[] chunk = new byte[frames * 4];
        long t0 = nowUs(), pos = 0;
        while (true) {
            for (int i = 0; i < frames; i++) {
                long f = pos + i;
                short s = (f % rate) < rate / 10 ? (short) (8000 * Math.sin(2 * Math.PI * 440 * f / rate)) : 0;
                for (int ch = 0; ch < 2; ch++) {
                    chunk[i * 4 + ch * 2] = (byte) s;
                    chunk[i * 4 + ch * 2 + 1] = (byte) (s >> 8);
                }
            }
            long ts = t0 + pos * 1_000_000L / rate;
            long wait = ts + 20_000 - nowUs();
            if (wait > 0) {
                Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
            }
            server.send(chunk, chunk.length, ts);
            pos += frames;
        }
    }
}

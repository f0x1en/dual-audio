package io.github.f0x1en.dualaudio;

import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

// Minimal Snapcast JSON-RPC control server (newline-delimited, default port 1705).
// The Snapcast app needs it to show its play button; it also sets per-phone
// latency and volume. One group per client, one stream ("default").
// Spec: https://github.com/badaix/snapcast/blob/develop/doc/json_rpc_api/control.md
public final class ControlServer {

    static final String TAG = "DualAudio";

    final SnapServer snap;
    final ServerSocket socket;
    final Map<String, String> names = new ConcurrentHashMap<>();
    final List<OutputStream> listeners = new CopyOnWriteArrayList<>();

    public ControlServer(int port, SnapServer snap) throws IOException {
        this.snap = snap;
        socket = new ServerSocket(port);
        snap.onClient = this::notifyClient;
        Thread t = new Thread(this::acceptLoop, "control-accept");
        t.setDaemon(true);
        t.start();
    }

    public void close() {
        // closing SnapServer later fires disconnects; sending those from the main thread crashes
        snap.onClient = (id, connected) -> {
        };
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    void acceptLoop() {
        while (!socket.isClosed()) {
            try {
                Socket c = socket.accept();
                Thread t = new Thread(() -> serve(c), "control");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    Log.w(TAG, "control accept", e);
                }
            }
        }
    }

    // Tell every control connection that a client came or went, so app UIs update.
    void notifyClient(String clientId, boolean connected) {
        try {
            String msg = new JSONObject().put("jsonrpc", "2.0")
                    .put("method", connected ? "Client.OnConnect" : "Client.OnDisconnect")
                    .put("params", new JSONObject().put("id", clientId).put("client", client(clientId))) + "\r\n";
            for (OutputStream out : listeners) {
                send(out, msg);
            }
        } catch (JSONException e) {
            Log.w(TAG, "notify", e);
        }
    }

    static void send(OutputStream out, String msg) {
        synchronized (out) {
            try {
                out.write(msg.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // the reading thread sees the broken connection and cleans up
            }
        }
    }

    void serve(Socket c) {
        OutputStream out = null;
        try (Socket s = c) {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out = s.getOutputStream();
            listeners.add(out);
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                JSONObject resp = new JSONObject().put("jsonrpc", "2.0");
                try {
                    JSONObject req = new JSONObject(line);
                    resp.put("id", req.opt("id"));
                    Object result = handle(req.getString("method"), req.optJSONObject("params"));
                    if (result == null) {
                        resp.put("error", new JSONObject().put("code", -32601).put("message", "Method not found"));
                    } else {
                        resp.put("result", result);
                    }
                } catch (JSONException e) {
                    resp.put("error", new JSONObject().put("code", -32602).put("message", "Invalid params: " + e.getMessage()));
                }
                send(out, resp + "\r\n");
            }
        } catch (IOException | JSONException e) {
            Log.d(TAG, "control client gone: " + e);
        } finally {
            listeners.remove(out);
        }
    }

    // Returns the result object, or null for an unknown method.
    Object handle(String method, JSONObject p) throws JSONException {
        switch (method) {
            case "Server.GetRPCVersion":
                return new JSONObject().put("major", 2).put("minor", 0).put("patch", 0);
            case "Server.GetStatus":
                return new JSONObject().put("server", status());
            case "Client.GetStatus":
                return new JSONObject().put("client", client(p.getString("id")));
            case "Group.GetStatus":
                return new JSONObject().put("group", group(p.getString("id").substring(2)));
            case "Client.SetVolume": {
                String id = p.getString("id");
                int[] c = snap.settingsOf(id);
                JSONObject v = p.getJSONObject("volume");
                c[1] = Math.max(0, Math.min(100, v.optInt("percent", c[1])));
                c[2] = v.optBoolean("muted", c[2] != 0) ? 1 : 0;
                snap.pushSettings(id);
                return new JSONObject().put("volume", volume(c));
            }
            case "Group.SetMute": {
                String id = p.getString("id").substring(2);
                snap.settingsOf(id)[2] = p.getBoolean("mute") ? 1 : 0;
                snap.pushSettings(id);
                return new JSONObject().put("mute", p.getBoolean("mute"));
            }
            case "Client.SetLatency": {
                String id = p.getString("id");
                snap.settingsOf(id)[0] = p.getInt("latency");
                snap.pushSettings(id);
                HostService host = HostService.instance;
                if (host != null) {
                    host.saveLatency(id, p.getInt("latency"));
                }
                return new JSONObject().put("latency", p.getInt("latency"));
            }
            case "Client.SetName":
                names.put(p.getString("id"), p.getString("name"));
                return new JSONObject().put("name", p.getString("name"));
            default:
                return null;
        }
    }

    static JSONObject volume(int[] c) throws JSONException {
        return new JSONObject().put("muted", c[2] != 0).put("percent", c[1]);
    }

    SnapServer.Session session(String clientId) {
        for (SnapServer.Session s : snap.sessions()) {
            if (clientId.equals(s.clientId)) {
                return s;
            }
        }
        return null;
    }

    JSONObject client(String clientId) throws JSONException {
        SnapServer.Session s = session(clientId);
        JSONObject hello = s != null && s.hello != null ? new JSONObject(s.hello) : new JSONObject();
        int[] c = snap.settingsOf(clientId);
        long now = System.currentTimeMillis();
        return new JSONObject()
                .put("id", clientId)
                .put("connected", s != null)
                .put("config", new JSONObject().put("instance", hello.optInt("Instance", 1)).put("latency", c[0])
                        .put("name", names.getOrDefault(clientId, "")).put("volume", volume(c)))
                .put("host", new JSONObject().put("arch", hello.optString("Arch"))
                        .put("ip", s != null ? s.socket.getInetAddress().getHostAddress() : "")
                        .put("mac", hello.optString("MAC")).put("name", hello.optString("HostName"))
                        .put("os", hello.optString("OS")))
                .put("lastSeen", new JSONObject().put("sec", now / 1000).put("usec", now % 1000 * 1000))
                .put("snapclient", new JSONObject().put("name", hello.optString("ClientName"))
                        .put("protocolVersion", hello.optInt("SnapStreamProtocolVersion", 2))
                        .put("version", hello.optString("Version")));
    }

    // group id = "g-" + client id
    JSONObject group(String clientId) throws JSONException {
        return new JSONObject().put("id", "g-" + clientId).put("name", "")
                .put("muted", snap.settingsOf(clientId)[2] != 0).put("stream_id", "default")
                .put("clients", new JSONArray().put(client(clientId)));
    }

    JSONObject status() throws JSONException {
        JSONArray groups = new JSONArray();
        for (String id : snap.settings.keySet()) {
            groups.put(group(id));
        }
        JSONObject query = new JSONObject().put("chunk_ms", "20").put("codec", "pcm").put("name", "default")
                .put("sampleformat", snap.rate + ":16:" + snap.channels);
        JSONObject stream = new JSONObject().put("id", "default").put("status", "playing")
                .put("uri", new JSONObject().put("scheme", "capture").put("host", "").put("path", "")
                        .put("fragment", "").put("query", query).put("raw", "capture:///?name=default"))
                .put("properties", new JSONObject().put("canControl", false).put("canGoNext", false)
                        .put("canGoPrevious", false).put("canPause", false).put("canPlay", false).put("canSeek", false));
        JSONObject server = new JSONObject()
                .put("host", new JSONObject().put("arch", "aarch64").put("ip", "").put("mac", "")
                        .put("name", Build.MODEL).put("os", "Android " + Build.VERSION.RELEASE))
                .put("snapserver", new JSONObject().put("controlProtocolVersion", 1).put("name", "Snapserver")
                        .put("protocolVersion", 1).put("version", "0.34.0"));
        return new JSONObject().put("groups", groups).put("server", server).put("streams", new JSONArray().put(stream));
    }
}

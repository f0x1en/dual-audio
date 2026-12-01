// SnapCap: capture media audio from all apps on Android 13+ and write raw PCM
// (48000 Hz, 16-bit, stereo) to stdout, for a Snapcast pipe source.
//
// Apps whose uid is given as an argument are NOT captured and keep playing on
// the device (e.g. the Snapcast client on the host). Captured apps are muted on
// the device, so the host can play in sync through its own Snapcast client.
//
// Run as the shell user (needs MODIFY_AUDIO_ROUTING):
//   CLASSPATH=/data/local/tmp/snapcap.jar app_process / SnapCap <excludeUid>... > fifo
//
// The AudioPolicy and fake context approach is adapted from scrcpy
// (https://github.com/Genymobile/scrcpy, Apache-2.0).

import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Looper;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Writer;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class SnapCap {

    static final String PACKAGE_NAME = "com.android.shell";
    static final int SAMPLE_RATE = 48000;

    private static Class<?> activityThreadClass;
    private static Object activityThread;

    static final class FakeContext extends ContextWrapper {
        FakeContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return PACKAGE_NAME;
        }

        @Override
        public String getOpPackageName() {
            return PACKAGE_NAME;
        }

        @Override
        public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(Process.SHELL_UID).setPackageName(PACKAGE_NAME).build();
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }

    private static FakeContext setUpContext() throws Exception {
        activityThreadClass = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = activityThreadClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        activityThread = ctor.newInstance();
        setField(activityThreadClass, null, "sCurrentActivityThread", activityThread);
        setField(activityThreadClass, activityThread, "mSystemThread", true);

        // Android 12+: configuration controller
        Class<?> ccClass = Class.forName("android.app.ConfigurationController");
        Class<?> atiClass = Class.forName("android.app.ActivityThreadInternal");
        Constructor<?> ccCtor = ccClass.getDeclaredConstructor(atiClass);
        ccCtor.setAccessible(true);
        setField(activityThreadClass, activityThread, "mConfigurationController", ccCtor.newInstance(activityThread));

        // App info, so the process identifies as com.android.shell
        Class<?> bindDataClass = Class.forName("android.app.ActivityThread$AppBindData");
        Constructor<?> bindCtor = bindDataClass.getDeclaredConstructor();
        bindCtor.setAccessible(true);
        Object bindData = bindCtor.newInstance();
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = PACKAGE_NAME;
        setField(bindDataClass, bindData, "appInfo", info);
        setField(activityThreadClass, activityThread, "mBoundApplication", bindData);

        Method getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext");
        FakeContext context = new FakeContext((Context) getSystemContext.invoke(activityThread));

        Application app = Instrumentation.newApplication(Application.class, context);
        setField(activityThreadClass, activityThread, "mInitialApplication", app);
        return context;
    }

    private static void setField(Class<?> cls, Object obj, String name, Object value) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        f.set(obj, value);
    }

    private static AudioRecord createRecord(Context context, int[] excludeUids) throws Exception {
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();

        int mixRolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null);
        ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, mixRolePlayers);

        int matchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
        Method addMixRule = ruleBuilderClass.getMethod("addMixRule", int.class, Object.class);
        for (int usage : new int[]{AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN}) {
            addMixRule.invoke(ruleBuilder, matchUsage, new AudioAttributes.Builder().setUsage(usage).build());
        }

        int matchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null);
        Method excludeMixRule = ruleBuilderClass.getMethod("excludeMixRule", int.class, Object.class);
        for (int uid : excludeUids) {
            excludeMixRule.invoke(ruleBuilder, matchUid, uid);
        }
        Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        // LOOP_BACK only: captured apps are not rendered on the device
        int loopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, loopBack);
        Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(context);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix);
        Object policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);

        Method register = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
        register.setAccessible(true);
        int result = (int) register.invoke(null, policy);
        if (result != 0) {
            throw new RuntimeException("registerAudioPolicy() returned " + result);
        }
        return (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass).invoke(policy, mix);
    }

    // Announce snapserver on the network (mDNS "_snapcast._tcp"), so Snapcast
    // apps find the host on Wi-Fi or hotspot without typing an IP.
    // Snapdroid only accepts service names starting with "Snapcast".
    private static void advertise(Context context, int port) throws Exception {
        // Not getSystemService(): that passes package "android", which NsdService
        // rejects for uid 2000. Build NsdManager with our com.android.shell context.
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, Context.NSD_SERVICE);
        Class<?> iNsdClass = Class.forName("android.net.nsd.INsdManager");
        Object iNsd = Class.forName("android.net.nsd.INsdManager$Stub")
                .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
        Constructor<NsdManager> nsdCtor = NsdManager.class.getDeclaredConstructor(Context.class, iNsdClass);
        nsdCtor.setAccessible(true);
        NsdManager nsd = nsdCtor.newInstance(context, iNsd);
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("Snapcast");
        info.setServiceType("_snapcast._tcp");
        info.setPort(port);
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo i) {
                System.err.println("snapcap: advertising " + i.getServiceName() + " on port " + port);
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo i, int error) {
                System.err.println("snapcap: advertise failed, error " + error);
                System.exit(1);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo i) {
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo i, int error) {
            }
        });
        Looper.loop();
    }

    // ---- Latency calibration ----
    //
    // Each phone adds its own fixed output delay (audio HAL, DSP, Bluetooth)
    // that Snapcast does not see. We measure it with the host's microphone:
    // a chirp plays once per second on a temporary "calib" stream, first only
    // on the host's own Snapcast client, then only on the target phone. The
    // difference in arrival phase is the target's extra delay, which we add to
    // its Snapcast latency (stored by snapserver per client, so it sticks).

    static final int CONTROL_PORT = 1705;
    static final int CAL_PORT = 4955;
    static final String CAL_STREAM = "calib";
    static final String DONE_FILE = "/data/local/tmp/snapcal.done";
    static final int CHIRP_FRAMES = SAMPLE_RATE / 100; // 10 ms
    static final int GUARD_MS = 1500;   // after each switch, before measuring
    static final int MEASURE_MS = 4000; // per device
    static final double MIN_PEAK_RATIO = 12; // below this the chirp was not heard

    static final class Rpc implements AutoCloseable {
        final Socket socket;
        final BufferedReader in;
        final Writer out;
        int nextId = 1;

        Rpc() throws IOException {
            socket = new Socket("127.0.0.1", CONTROL_PORT);
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new java.io.OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
        }

        JSONObject call(String method, JSONObject params) throws Exception {
            int id = nextId++;
            JSONObject req = new JSONObject().put("id", id).put("jsonrpc", "2.0").put("method", method);
            if (params != null) {
                req.put("params", params);
            }
            out.write(req + "\n");
            out.flush();
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    throw new IOException("snapserver closed the control connection");
                }
                if (!line.startsWith("{")) {
                    continue;
                }
                JSONObject resp = new JSONObject(line);
                if (resp.optInt("id", -1) != id) {
                    continue; // a notification
                }
                if (resp.has("error")) {
                    throw new IOException(method + ": " + resp.get("error"));
                }
                return resp.optJSONObject("result");
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    // Linear chirp 1-6 kHz with a Hann window: sharp correlation peak.
    static double[] chirp() {
        double[] c = new double[CHIRP_FRAMES];
        double dur = CHIRP_FRAMES / (double) SAMPLE_RATE;
        double f0 = 1000, f1 = 6000;
        for (int i = 0; i < CHIRP_FRAMES; i++) {
            double t = i / (double) SAMPLE_RATE;
            double win = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (CHIRP_FRAMES - 1));
            c[i] = win * Math.sin(2 * Math.PI * (f0 * t + (f1 - f0) * t * t / (2 * dur)));
        }
        return c;
    }

    // Feed one chirp per second into the calib stream until interrupted.
    // snapserver reads in real time, so the socket paces this loop.
    static Thread startChirps(double[] chirp) {
        byte[] period = new byte[SAMPLE_RATE * 4];
        for (int i = 0; i < chirp.length; i++) {
            short s = (short) (chirp[i] * 0.8 * 32767);
            for (int ch = 0; ch < 2; ch++) {
                period[i * 4 + ch * 2] = (byte) s;
                period[i * 4 + ch * 2 + 1] = (byte) (s >> 8);
            }
        }
        Thread t = new Thread(() -> {
            for (int attempt = 0; attempt < 20 && !Thread.currentThread().isInterrupted(); attempt++) {
                try (Socket s = new Socket("127.0.0.1", CAL_PORT)) {
                    OutputStream out = s.getOutputStream();
                    while (!Thread.currentThread().isInterrupted()) {
                        out.write(period);
                    }
                    return;
                } catch (IOException e) {
                    try {
                        Thread.sleep(250); // stream not listening yet
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    // Fold correlation energy modulo one second, return the peak frame
    // (absolute index mod SAMPLE_RATE) and its ratio to the mean.
    static double[] chirpPhase(short[] x, int from, int to, double[] chirp) {
        double[] fold = new double[SAMPLE_RATE];
        for (int i = from; i + chirp.length <= to; i++) {
            double c = 0;
            for (int j = 0; j < chirp.length; j++) {
                c += x[i + j] * chirp[j];
            }
            fold[i % SAMPLE_RATE] += c * c;
        }
        int peak = 0;
        double sum = 0;
        for (int i = 0; i < fold.length; i++) {
            sum += fold[i];
            if (fold[i] > fold[peak]) {
                peak = i;
            }
        }
        double mean = sum / fold.length;
        return new double[]{peak, mean > 0 ? fold[peak] / mean : 0};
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

    static void setMuted(Rpc rpc, JSONObject client, boolean muted) throws Exception {
        JSONObject vol = client.getJSONObject("config").getJSONObject("volume");
        rpc.call("Client.SetVolume", new JSONObject().put("id", client.getString("id"))
                .put("volume", new JSONObject().put("muted", muted).put("percent", vol.getInt("percent"))));
    }

    static Set<String> localIps() throws IOException {
        Set<String> ips = new HashSet<>();
        for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                ips.add(a.getHostAddress());
            }
        }
        return ips;
    }

    static String clientIp(JSONObject client) throws Exception {
        String ip = client.getJSONObject("host").getString("ip");
        return ip.startsWith("::ffff:") ? ip.substring(7) : ip;
    }

    static Set<String> doneIds() throws IOException {
        Set<String> ids = new HashSet<>();
        if (Files.exists(Paths.get(DONE_FILE))) {
            ids.addAll(Files.readAllLines(Paths.get(DONE_FILE)));
        }
        return ids;
    }

    // Measure one target against the host's client and correct its latency.
    // Returns true on success.
    static boolean calibrateOne(Context context, Rpc rpc, double[] chirp, JSONObject ref, JSONObject target,
                                JSONObject refGroup, JSONObject targetGroup) throws Exception {
        String name = target.getJSONObject("host").getString("name");
        List<JSONObject> groups = new ArrayList<>();
        groups.add(refGroup);
        if (!targetGroup.getString("id").equals(refGroup.getString("id"))) {
            groups.add(targetGroup);
        }
        // Everyone in these groups hears the calib stream: mute all but one.
        List<JSONObject> involved = new ArrayList<>();
        for (JSONObject g : groups) {
            JSONArray cs = g.getJSONArray("clients");
            for (int i = 0; i < cs.length(); i++) {
                involved.add(cs.getJSONObject(i));
            }
        }

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
        int guard = SAMPLE_RATE * GUARD_MS / 1000;
        int phase = guard + SAMPLE_RATE * MEASURE_MS / 1000;
        short[] rec = new short[2 * phase];
        AudioRecord mic = new AudioRecord.Builder()
                .setContext(context)
                // no AGC or noise suppression
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(format)
                .setBufferSizeInBytes(SAMPLE_RATE * 2)
                .build();
        try {
            for (JSONObject c : involved) {
                setMuted(rpc, c, !c.getString("id").equals(ref.getString("id")));
            }
            for (JSONObject g : groups) {
                rpc.call("Group.SetStream", new JSONObject().put("id", g.getString("id")).put("stream_id", CAL_STREAM));
            }
            Thread.sleep(2500); // clients refill their buffer after the switch
            mic.startRecording();
            readFully(mic, rec, 0, phase);
            setMuted(rpc, ref, true);
            setMuted(rpc, target, false);
            readFully(mic, rec, phase, 2 * phase);
        } finally {
            mic.release();
            for (JSONObject g : groups) {
                rpc.call("Group.SetStream", new JSONObject().put("id", g.getString("id")).put("stream_id", g.getString("stream_id")));
            }
            for (JSONObject c : involved) {
                setMuted(rpc, c, c.getJSONObject("config").getJSONObject("volume").getBoolean("muted"));
            }
        }

        double[] a = chirpPhase(rec, guard, phase, chirp);
        double[] b = chirpPhase(rec, phase + guard, 2 * phase, chirp);
        System.err.printf("snapcap: %s: host peak ratio %.1f, phone peak ratio %.1f%n", name, a[1], b[1]);
        if (a[1] < MIN_PEAK_RATIO || b[1] < MIN_PEAK_RATIO) {
            System.err.println("snapcap: " + name + ": chirp not heard clearly, latency unchanged."
                    + " Put the phone near the host, volume up, and run calibrate again.");
            return false;
        }
        int delta = (int) (b[0] - a[0]);
        delta = ((delta % SAMPLE_RATE) + SAMPLE_RATE + SAMPLE_RATE / 2) % SAMPLE_RATE - SAMPLE_RATE / 2;
        int deltaMs = Math.round(delta * 1000f / SAMPLE_RATE);
        int oldLatency = target.getJSONObject("config").getInt("latency");
        // Snapcast plays a client earlier by its latency
        int newLatency = oldLatency + deltaMs;
        rpc.call("Client.SetLatency", new JSONObject().put("id", target.getString("id")).put("latency", newLatency));
        System.err.printf("snapcap: %s: %+d ms behind host, latency %d -> %d ms%n", name, deltaMs, oldLatency, newLatency);
        return true;
    }

    // Calibrate every connected phone (onlyNew: those not in DONE_FILE).
    static void calibrate(Context context, boolean onlyNew) throws Exception {
        try (Rpc rpc = new Rpc()) {
            JSONObject server = rpc.call("Server.GetStatus", null).getJSONObject("server");
            Set<String> local = localIps();
            Set<String> done = doneIds();
            JSONObject ref = null, refGroup = null;
            List<JSONObject[]> targets = new ArrayList<>();
            JSONArray groups = server.getJSONArray("groups");
            for (int i = 0; i < groups.length(); i++) {
                JSONObject g = groups.getJSONObject(i);
                JSONArray cs = g.getJSONArray("clients");
                for (int j = 0; j < cs.length(); j++) {
                    JSONObject c = cs.getJSONObject(j);
                    if (!c.getBoolean("connected")) {
                        continue;
                    }
                    if (local.contains(clientIp(c))) {
                        ref = c;
                        refGroup = g;
                    } else if (!onlyNew || !done.contains(c.getString("id"))) {
                        targets.add(new JSONObject[]{c, g});
                    }
                }
            }
            if (ref == null) {
                System.err.println("snapcap: Snapcast app on the host is not connected, cannot calibrate");
                return;
            }
            if (targets.isEmpty()) {
                System.err.println("snapcap: no phones to calibrate");
                return;
            }

            boolean added = false;
            JSONArray streams = server.getJSONArray("streams");
            for (int i = 0; i < streams.length(); i++) {
                added |= streams.getJSONObject(i).getString("id").equals(CAL_STREAM);
            }
            if (!added) {
                rpc.call("Stream.AddStream", new JSONObject().put("streamUri",
                        "tcp://127.0.0.1:" + CAL_PORT + "?name=" + CAL_STREAM + "&mode=server"));
            }
            double[] chirp = chirp();
            Thread chirps = startChirps(chirp);
            try {
                for (JSONObject[] t : targets) {
                    if (calibrateOne(context, rpc, chirp, ref, t[0], refGroup, t[1])
                            && !done.contains(t[0].getString("id"))) {
                        try (FileWriter w = new FileWriter(DONE_FILE, true)) {
                            w.write(t[0].getString("id") + "\n");
                        }
                    }
                }
            } finally {
                chirps.interrupt();
                rpc.call("Stream.RemoveStream", new JSONObject().put("id", CAL_STREAM));
            }
        }
    }

    // Watch for phones connecting; calibrate each phone once, ever.
    static void autocal(Context context) throws Exception {
        while (true) {
            try (Rpc rpc = new Rpc()) {
                System.err.println("snapcap: autocal watching for new phones");
                calibrate(context, true);
                String line;
                while ((line = rpc.in.readLine()) != null) {
                    if (line.startsWith("{") && "Client.OnConnect".equals(new JSONObject(line).optString("method"))) {
                        Thread.sleep(3000); // let the phone fill its buffer
                        calibrate(context, true);
                    }
                }
            } catch (Exception e) {
                System.err.println("snapcap: autocal: " + e);
            }
            Thread.sleep(5000); // snapserver not up yet, or restarted
        }
    }

    // Usage: SnapCap <excludeUid>...   capture to stdout
    //        SnapCap advertise <port>  announce snapserver via mDNS
    //        SnapCap calibrate         fix the latency of every connected phone
    //        SnapCap autocal           calibrate each new phone when it connects
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("advertise")) {
            Looper.prepareMainLooper();
            advertise(setUpContext(), Integer.parseInt(args[1]));
            return;
        }
        if (args.length == 1 && (args[0].equals("calibrate") || args[0].equals("autocal"))) {
            Looper.prepareMainLooper();
            FakeContext context = setUpContext();
            if (args[0].equals("calibrate")) {
                calibrate(context, false);
            } else {
                autocal(context);
            }
            System.exit(0); // AudioRecord may leave non-daemon threads
        }
        int[] excludeUids = new int[args.length];
        for (int i = 0; i < args.length; i++) {
            excludeUids[i] = Integer.parseInt(args[i]);
        }

        Looper.prepareMainLooper();
        FakeContext context = setUpContext();
        AudioRecord record = createRecord(context, excludeUids);
        record.startRecording();
        System.err.println("snapcap: capturing, excluded uids: " + args.length);

        FileOutputStream out = new FileOutputStream(FileDescriptor.out);
        byte[] buf = new byte[SAMPLE_RATE / 50 * 4]; // 20 ms
        try {
            while (true) {
                int n = record.read(buf, 0, buf.length);
                if (n < 0) {
                    throw new IOException("AudioRecord.read() returned " + n);
                }
                out.write(buf, 0, n);
            }
        } finally {
            record.release();
        }
    }
}

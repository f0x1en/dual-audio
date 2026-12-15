package io.github.f0x1en.dualaudio;

// Latency measurement signal, ported from snapcap/SnapCap.java.
// One chirp per second plays on one phone at a time; the host's microphone
// hears it, and the difference in arrival phase is that phone's extra delay.
final class Chirp {

    static final int RATE = HostService.RATE;
    static final int FRAMES = RATE / 100; // 10 ms
    static final double MIN_PEAK_RATIO = 12; // below this the chirp was not heard

    // Linear chirp 1-6 kHz with a Hann window: sharp correlation peak.
    static double[] chirp() {
        double[] c = new double[FRAMES];
        double dur = FRAMES / (double) RATE;
        double f0 = 1000, f1 = 6000;
        for (int i = 0; i < FRAMES; i++) {
            double t = i / (double) RATE;
            double win = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (FRAMES - 1));
            c[i] = win * Math.sin(2 * Math.PI * (f0 * t + (f1 - f0) * t * t / (2 * dur)));
        }
        return c;
    }

    // Fold correlation energy modulo one second, return the peak frame
    // (absolute index mod RATE) and its ratio to the mean.
    static double[] phase(short[] x, int from, int to, double[] chirp) {
        double[] fold = new double[RATE];
        for (int i = from; i + chirp.length <= to; i++) {
            double c = 0;
            for (int j = 0; j < chirp.length; j++) {
                c += x[i + j] * chirp[j];
            }
            fold[i % RATE] += c * c;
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

    // Phase difference b - a in ms, wrapped to [-500, 500).
    static int deltaMs(double a, double b) {
        int delta = (int) (b - a);
        delta = ((delta % RATE) + RATE + RATE / 2) % RATE - RATE / 2;
        return Math.round(delta * 1000f / RATE);
    }
}

package com.wajeeh.smartswitcher;

/**
 * 120 very short bells (20 to 30 ms), all made by code. No audio file is stored anywhere.
 * Every bell is mono, 16-bit, OUT_RATE (48000 Hz) PCM, built the first time it is needed and then kept in memory.
 */
final class SoundBank {
    static final int COUNT = 120;

    private static final double[] FREQS = {
            523.25, 587.33, 659.25, 739.99, 880.00, 987.77,
            1174.66, 1318.51, 1567.98, 1760.00, 2093.00, 2637.02};
    private static final int[] DURATIONS_MS = {20, 24, 28, 30, 22, 26};
    private static final String[] TIMBRES = {"pure", "bell", "glass", "wood", "double",
            "soft", "metal", "marimba", "chime", "pluck"};
    private static final String[] PITCH_NAMES = {
            "very low", "low", "low", "mid low", "mid", "mid",
            "mid high", "high", "high", "higher", "very high", "top"};

    private static final byte[][] CACHE = new byte[COUNT][];

    private SoundBank() { }

    static String name(int idx) {
        idx = clampIdx(idx);
        int j = idx < 60 ? idx : idx - 60;
        int t = (idx < 60 ? 0 : 5) + j % 5;
        return "Bell " + (idx + 1) + ", " + TIMBRES[t] + ", " + PITCH_NAMES[j / 5];
    }

    static String[] names() {
        String[] n = new String[COUNT];
        for (int i = 0; i < COUNT; i++) n[i] = name(i);
        return n;
    }

    static int clampIdx(int idx) {
        return Math.max(0, Math.min(COUNT - 1, idx));
    }

    /** PCM of one bell (cached). Never returns null. */
    static synchronized byte[] pcm(int idx) {
        idx = clampIdx(idx);
        byte[] c = CACHE[idx];
        if (c == null) {
            c = build(idx);
            CACHE[idx] = c;
        }
        return c;
    }

    /** Length of one bell in seconds. */
    static double seconds(int idx) {
        return pcm(idx).length / 2.0 / Audio.OUT_RATE;
    }

    private static byte[] build(int idx) {
        // bells 1 to 60 keep their old sound; bells 61 to 120 use five new timbres (5 to 9)
        int j = idx < 60 ? idx : idx - 60;
        int timbre = (idx < 60 ? 0 : 5) + j % 5;
        int step = j / 5;
        double f = FREQS[step % FREQS.length];
        int ms = DURATIONS_MS[(idx * 7 + step) % DURATIONS_MS.length];
        int n = Audio.OUT_RATE * ms / 1000;
        double[] buf = new double[n];

        double[] ratios;
        double[] weights;
        double decay;
        switch (timbre) {
            case 0:  // pure sine "tink"
                ratios = new double[]{1.0};
                weights = new double[]{1.0};
                decay = 3.0;
                break;
            case 1:  // classic bell: inharmonic partials
                ratios = new double[]{1.0, 2.76, 5.40};
                weights = new double[]{1.0, 0.55, 0.28};
                decay = 4.0;
                break;
            case 2:  // glass: harmonic partials
                ratios = new double[]{1.0, 2.0, 3.0, 4.0};
                weights = new double[]{1.0, 0.45, 0.25, 0.12};
                decay = 3.5;
                break;
            case 3:  // wood block: short, with a darker partial
                ratios = new double[]{1.0, 1.5, 2.3};
                weights = new double[]{1.0, 0.6, 0.35};
                decay = 6.0;
                break;
            case 4:  // double ding: handled below
                ratios = new double[]{1.0};
                weights = new double[]{1.0};
                decay = 2.5;
                break;
            case 5:  // soft: gentle sine with a faint octave
                ratios = new double[]{1.0, 2.0};
                weights = new double[]{1.0, 0.18};
                decay = 2.0;
                break;
            case 6:  // metal: bright inharmonic partials
                ratios = new double[]{1.0, 1.47, 2.09, 3.51};
                weights = new double[]{1.0, 0.7, 0.45, 0.25};
                decay = 4.5;
                break;
            case 7:  // marimba: strong fundamental, high short overtones
                ratios = new double[]{1.0, 4.0, 9.9};
                weights = new double[]{1.0, 0.3, 0.1};
                decay = 5.5;
                break;
            case 8:  // chime: odd harmonics
                ratios = new double[]{1.0, 3.0, 5.0, 7.0};
                weights = new double[]{1.0, 0.33, 0.2, 0.14};
                decay = 3.0;
                break;
            default: // pluck: quick fall, many harmonics
                ratios = new double[]{1.0, 2.0, 3.0, 4.0, 5.0};
                weights = new double[]{1.0, 0.7, 0.5, 0.3, 0.15};
                decay = 7.0;
                break;
        }

        double wsum = 0;
        for (double w : weights) wsum += w;

        for (int i = 0; i < n; i++) {
            double t = i / (double) Audio.OUT_RATE;
            double pos = i / (double) n;
            double fr = f;
            double env;
            if (timbre == 4) {
                // two short notes: f, then f * 1.5
                double local = pos < 0.5 ? pos * 2.0 : (pos - 0.5) * 2.0;
                if (pos >= 0.5) fr = f * 1.5;
                env = Math.exp(-decay * local) * Math.min(1.0, local * 40.0);
            } else {
                env = Math.exp(-decay * pos);
            }
            double v = 0;
            for (int k = 0; k < ratios.length; k++) {
                v += weights[k] * Math.sin(2 * Math.PI * fr * ratios[k] * t);
            }
            buf[i] = v / wsum * env;
        }

        // 1.5 ms fade-in and 4 ms fade-out so there is never a click
        int fin = Math.max(1, Audio.OUT_RATE * 15 / 10000);
        int fout = Math.max(1, Audio.OUT_RATE * 4 / 1000);
        byte[] out = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            double g = 1.0;
            if (i < fin) g = i / (double) fin;
            if (i >= n - fout) g = Math.min(g, (n - 1 - i) / (double) fout);
            int s = (int) Math.round(buf[i] * g * 0.55 * 32767.0);
            s = Math.max(-32768, Math.min(32767, s));
            out[2 * i] = (byte) (s & 0xFF);
            out[2 * i + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }
}

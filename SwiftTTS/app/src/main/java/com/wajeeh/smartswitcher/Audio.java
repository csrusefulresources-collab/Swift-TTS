package com.wajeeh.smartswitcher;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * WAV reading + conversion to one fixed output format (mono, 16-bit, 48000 Hz).
 * Every piece is read with the exact sample rate written in its own WAV header (11025 / 22050 / 24000 / 48000 Hz ...),
 * so engines with different rates can be mixed. Sample rate conversion uses a windowed-sinc filter (no linear
 * interpolation), so the sharp sounds (s, sh, f, ث س ش ص) are not distorted when a low-rate engine is raised to 48000 Hz.
 */
final class Audio {
    static final int OUT_RATE = 48000;

    private static byte[] readAll(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(1024, f.length()));
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean tag(byte[] b, int pos, String t) {
        if (pos + 4 > b.length) return false;
        for (int i = 0; i < 4; i++) if (b[pos + i] != (byte) t.charAt(i)) return false;
        return true;
    }

    private static int le16(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8);
    }

    private static int le32(byte[] b, int p) {
        return (b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | ((b[p + 3] & 0xFF) << 24);
    }

    private static int sample(byte[] b, int o, int fmt, int bits) {
        switch (bits) {
            case 16: return (short) le16(b, o);
            case 8: return ((b[o] & 0xFF) - 128) << 8;
            case 24: return (short) (((b[o + 2]) << 8) | (b[o + 1] & 0xFF));
            case 32:
                if (fmt == 3) {
                    float f = Float.intBitsToFloat(le32(b, o));
                    int v = Math.round(f * 32767f);
                    return Math.max(-32768, Math.min(32767, v));
                }
                return le32(b, o) >> 16;
            default: return 0;
        }
    }

    /**
     * Reads a WAV written by an engine and returns mono 16-bit little-endian PCM at OUT_RATE.
     * Returns null if the file is unusable, an empty array if it holds only silence.
     */
    static byte[] wavToPcm(File f, boolean trimSilence) {
        return wavToPcm(f, trimSilence, null);
    }

    /**
     * Same, and fills info (if not null) with what the engine wrote:
     * info[0] = sample rate in Hz, info[1] = channels, info[2] = bits per sample, info[3] = length of the sound in ms.
     */
    static byte[] wavToPcm(File f, boolean trimSilence, int[] info) {
        byte[] b = readAll(f);
        if (b == null || b.length < 44 || !tag(b, 0, "RIFF") || !tag(b, 8, "WAVE")) return null;

        int pos = 12, fmt = 1, ch = 1, rate = 22050, bits = 16, dataOff = -1, dataLen = 0;
        while (pos + 8 <= b.length) {
            int len = le32(b, pos + 4);
            if (tag(b, pos, "fmt ") && pos + 24 <= b.length) {
                fmt = le16(b, pos + 8);
                ch = le16(b, pos + 10);
                rate = le32(b, pos + 12);
                bits = le16(b, pos + 22);
                if (fmt == 0xFFFE && len >= 26 && pos + 34 <= b.length) fmt = le16(b, pos + 32);
            } else if (tag(b, pos, "data")) {
                dataOff = pos + 8;
                dataLen = len;
                if (dataLen <= 0 || dataOff + dataLen > b.length) dataLen = b.length - dataOff;
                break;
            }
            if (len < 0) break;
            pos += 8 + len + (len & 1);
        }
        if (dataOff < 0 || rate <= 0) return null;
        if (ch < 1) ch = 1;
        int bytesPer = bits / 8;
        if (bytesPer < 1) return null;
        int frames = dataLen / (bytesPer * ch);
        if (frames <= 0) return null;
        if (info != null && info.length >= 4) {
            info[0] = rate;
            info[1] = ch;
            info[2] = bits;
            info[3] = (int) ((long) frames * 1000L / rate);
        }

        short[] mono = new short[frames];
        for (int i = 0; i < frames; i++) {
            int acc = 0;
            for (int c = 0; c < ch; c++) acc += sample(b, dataOff + (i * ch + c) * bytesPer, fmt, bits);
            mono[i] = (short) (acc / ch);
        }

        int start = 0, end = frames;
        if (trimSilence) {
            // Only real silence is cut. A low threshold and a longer tail keep the soft start and the fading end of
            // sounds like s / sh / f, so the first and last letters of a piece are not clipped.
            int thr = 48;
            while (start < frames && Math.abs(mono[start]) <= thr) start++;
            if (start >= frames) return new byte[0];
            while (end > start && Math.abs(mono[end - 1]) <= thr) end--;
            int marginLead = rate / 50;       // keep 20 ms before the sound
            int marginTail = rate * 3 / 100;  // keep 30 ms after the sound
            start = Math.max(0, start - marginLead);
            end = Math.min(frames, end + marginTail);
        }
        int n = end - start;
        if (n <= 0) return new byte[0];

        short[] out;
        if (rate == OUT_RATE) {
            out = new short[n];
            System.arraycopy(mono, start, out, 0, n);
        } else {
            out = resample(mono, start, n, rate, OUT_RATE);
        }
        fadeEdges(out);
        byte[] bytes = new byte[out.length * 2];
        for (int i = 0; i < out.length; i++) {
            bytes[2 * i] = (byte) (out[i] & 0xFF);
            bytes[2 * i + 1] = (byte) ((out[i] >> 8) & 0xFF);
        }
        return bytes;
    }

    // ---------------- sample rate conversion (windowed sinc) ----------------

    private static final int SINC_L = 12;          // zero crossings kept on each side of the filter
    private static final int SINC_RES = 512;       // table steps per zero crossing
    private static float[] sincTable;

    private static synchronized float[] table() {
        if (sincTable == null) {
            int size = 2 * SINC_L * SINC_RES + 2;
            float[] t = new float[size];
            for (int i = 0; i < size; i++) {
                double u = (double) i / SINC_RES - SINC_L;               // -L .. +L
                double sinc = Math.abs(u) < 1e-9 ? 1.0 : Math.sin(Math.PI * u) / (Math.PI * u);
                double x = (u + SINC_L) / (2.0 * SINC_L);                // 0 .. 1 across the window
                double w = 0.35875 - 0.48829 * Math.cos(2 * Math.PI * x)
                        + 0.14128 * Math.cos(4 * Math.PI * x) - 0.01168 * Math.cos(6 * Math.PI * x); // Blackman-Harris
                if (x < 0 || x > 1) w = 0;
                t[i] = (float) (sinc * w);
            }
            sincTable = t;
        }
        return sincTable;
    }

    /**
     * Converts n samples of `in` (from index `start`) from inRate to outRate with a low-pass windowed-sinc filter.
     * Going up (every engine rate below 48000 Hz) uses a table of filter weights made once per input rate, so each output
     * sample is just a short multiply-add loop. The weights are exactly those of resampleSlow(), so the sound is the same,
     * only much faster (this work is done before the first word is heard).
     */
    static short[] resample(short[] in, int start, int n, int inRate, int outRate) {
        if (inRate < outRate && n > 0) {
            Poly poly = polyFor(inRate, outRate);
            if (poly != null) return resamplePoly(in, start, n, poly);
        }
        return resampleSlow(in, start, n, inRate, outRate);
    }

    /** Filter weights of every phase for one input rate (upsampling only). */
    private static final class Poly {
        int inStep;          // input rate / gcd
        int phases;          // output rate / gcd
        int inRate, outRate;
        int[] offset;        // first tap position relative to the base input sample, per phase
        float[][] w;         // normalised weights, per phase
    }

    private static final java.util.concurrent.ConcurrentHashMap<Long, Poly> POLY =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static int gcd(int a, int b) {
        while (b != 0) { int t = a % b; a = b; b = t; }
        return a;
    }

    private static Poly polyFor(int inRate, int outRate) {
        long key = ((long) inRate << 32) | (outRate & 0xFFFFFFFFL);
        Poly p = POLY.get(key);
        if (p != null) return p;
        int g = gcd(inRate, outRate);
        int phases = outRate / g;
        if (phases > 4096) return null;                 // unusual rate: use the slow exact path
        final float[] tab = table();
        Poly np = new Poly();
        np.inStep = inRate / g;
        np.phases = phases;
        np.inRate = inRate;
        np.outRate = outRate;
        np.offset = new int[phases];
        np.w = new float[phases][];
        // Upsampling: fc = 1, the filter half width is SINC_L input samples (same as resampleSlow with fc = 1).
        for (int ph = 0; ph < phases; ph++) {
            double f = (double) ph / phases;             // fractional part of the input position
            int j0 = (int) Math.ceil(f - SINC_L);        // relative to the base sample
            int j1 = (int) Math.floor(f + SINC_L);
            int cnt = j1 - j0 + 1;
            double[] wt = new double[cnt];
            double wsum = 0;
            for (int t = 0; t < cnt; t++) {
                double u = (j0 + t) - f;                 // -L .. +L
                double pos = (u + SINC_L) * SINC_RES;
                int k = (int) pos;
                if (k < 0 || k >= tab.length - 1) { wt[t] = 0; continue; }
                double fr = pos - k;
                wt[t] = tab[k] + (tab[k + 1] - tab[k]) * fr;
                wsum += wt[t];
            }
            float[] nw = new float[cnt];
            for (int t = 0; t < cnt; t++) nw[t] = wsum != 0 ? (float) (wt[t] / wsum) : 0f;
            np.offset[ph] = j0;
            np.w[ph] = nw;
        }
        POLY.put(key, np);
        return np;
    }

    private static short[] resamplePoly(short[] in, int start, int n, Poly p) {
        int outN = (int) ((long) n * p.outRate / p.inRate);
        short[] out = new short[Math.max(0, outN)];
        int base = 0, ph = 0;
        final int inStep = p.inStep, phases = p.phases;
        for (int i = 0; i < outN; i++) {
            final float[] w = p.w[ph];
            final int first = base + p.offset[ph];
            float acc = 0f;
            if (first >= 0 && first + w.length <= n) {
                int idx = start + first;
                for (int t = 0; t < w.length; t++) acc += w[t] * in[idx + t];
            } else {
                for (int t = 0; t < w.length; t++) {
                    int j = first + t;
                    if (j >= 0 && j < n) acc += w[t] * in[start + j];
                }
            }
            int r = Math.round(acc);
            out[i] = (short) (r > 32767 ? 32767 : (r < -32768 ? -32768 : r));
            ph += inStep;
            if (ph >= phases) { ph -= phases; base++; }
        }
        return out;
    }

    /** The exact (slower) filter. Used for rates above the output rate and for unusual rates. */
    static short[] resampleSlow(short[] in, int start, int n, int inRate, int outRate) {
        int outN = (int) ((long) n * outRate / inRate);
        short[] out = new short[Math.max(0, outN)];
        if (outN <= 0) return out;
        final float[] tab = table();
        final double step = (double) inRate / outRate;          // input samples per output sample
        // Going up: keep everything below the input's own Nyquist (removes the mirror images that make s / sh harsh).
        // Going down: cut at the new Nyquist first (no aliasing).
        final double fc = Math.min(1.0, (double) outRate / inRate);
        final double halfW = SINC_L / fc;                        // filter half width in input samples
        for (int i = 0; i < outN; i++) {
            double p = i * step;
            int j0 = (int) Math.ceil(p - halfW);
            int j1 = (int) Math.floor(p + halfW);
            double acc = 0, wsum = 0;
            for (int j = j0; j <= j1; j++) {
                double u = (j - p) * fc;                         // -L .. +L
                double pos = (u + SINC_L) * SINC_RES;
                int k = (int) pos;
                if (k < 0 || k >= tab.length - 1) continue;
                double fr = pos - k;
                double w = tab[k] + (tab[k + 1] - tab[k]) * fr;
                wsum += w;
                if (j >= 0 && j < n) acc += w * in[start + j];
            }
            double v = wsum != 0 ? acc / wsum : 0;              // keeps the level exactly the same
            long r = Math.round(v);
            out[i] = (short) Math.max(-32768, Math.min(32767, r));
        }
        return out;
    }

    /** A 1 ms fade at both ends of a piece, so a switch between engines never makes a click. */
    private static void fadeEdges(short[] s) {
        int f = Math.min(OUT_RATE / 1000, s.length / 2);
        for (int i = 0; i < f; i++) {
            float g = (float) i / f;
            s[i] = (short) Math.round(s[i] * g);
            int k = s.length - 1 - i;
            s[k] = (short) Math.round(s[k] * g);
        }
    }

    /**
     * Volume of one language. gain 1.0 = normal (nothing is changed), 2.0 = double (200 percent), 0 = silent.
     * Works in place on mono 16-bit little-endian PCM. Above normal, only the peaks that would pass the digital
     * maximum are rounded off softly (no harsh clipping); everything below 80 percent of the maximum is just multiplied.
     */
    static void applyGain(byte[] pcm, float gain) {
        if (pcm == null || pcm.length < 2 || Math.abs(gain - 1f) < 0.001f) return;
        final float knee = 0.8f;
        final float room = 1f - knee;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            short sv = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            float x = sv / 32768f * gain;
            float ax = Math.abs(x);
            if (ax > knee) {
                float y = knee + room * (float) Math.tanh((ax - knee) / room);
                x = x < 0 ? -y : y;
            }
            int v = Math.round(x * 32768f);
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            pcm[i] = (byte) (v & 0xFF);
            pcm[i + 1] = (byte) ((v >> 8) & 0xFF);
        }
    }
}

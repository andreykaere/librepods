package dev.oai.microuter;

/**
 * Streaming mono PCM16 sample-rate converter (windowed-sinc polyphase FIR).
 *
 * Built for the AirPods microphone, which is 64 kHz and has to reach a 48 kHz Remote Submix
 * (ratio 3/4). The previous linear interpolation had about -37 dB error at 4 kHz and -23 dB at
 * 8 kHz, and folded ultrasonic content straight into the audible band because it had no
 * low-pass filter. This one keeps the passband flat to about 18 kHz and attenuates everything
 * above 24 kHz by more than 60 dB.
 *
 * Output is identical however the input is split into chunks, so it can be fed one 7.5 ms
 * AAC-ELD frame at a time. All state is internal; methods are synchronized.
 */
public final class PolyphaseResampler {
    private final int inRate;
    private final int outRate;
    private final int up;
    private final int down;
    private final int taps;          // taps per phase
    private final float[] coeff;     // coeff[phase * taps + k], gain compensated for the upsampling
    private final float[] history;   // the last taps-1 input samples
    private long inputCount;         // input samples consumed so far
    private long outputIndex;        // index of the next output sample

    public PolyphaseResampler(int inRate, int outRate) {
        if (inRate <= 0 || outRate <= 0) throw new IllegalArgumentException("rates must be positive");
        this.inRate = inRate;
        this.outRate = outRate;
        int g = gcd(inRate, outRate);
        this.up = outRate / g;
        this.down = inRate / g;
        this.taps = up <= 8 ? 48 : 24;
        this.history = new float[taps - 1];
        this.coeff = design(inRate, outRate, up, taps);
    }

    public int inRate() { return inRate; }
    public int outRate() { return outRate; }

    public synchronized void reset() {
        java.util.Arrays.fill(history, 0f);
        inputCount = 0;
        outputIndex = 0;
    }

    /** Convert the first {@code length} samples of {@code in}; returns the new output samples. */
    public synchronized short[] process(short[] in, int length) {
        if (length <= 0) return new short[0];
        if (up == 1 && down == 1) return java.util.Arrays.copyOf(in, length);

        float[] ext = new float[taps - 1 + length];
        System.arraycopy(history, 0, ext, 0, taps - 1);
        for (int i = 0; i < length; i++) ext[taps - 1 + i] = in[i];

        long total = inputCount + length;
        short[] out = new short[(int) (((long) length * up) / down) + 2];
        int n = 0;
        while (true) {
            long pos = outputIndex * down;
            long base = pos / up;                       // newest input sample this output uses
            if (base >= total) break;
            int phase = (int) (pos - base * up);
            int e = (int) (base - inputCount) + taps - 1;
            int c = phase * taps;
            float acc = 0f;
            for (int k = 0; k < taps; k++) acc += coeff[c + k] * ext[e - k];
            int v = Math.round(acc);
            if (n >= out.length) out = java.util.Arrays.copyOf(out, out.length * 2);
            out[n++] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
            outputIndex++;
        }
        System.arraycopy(ext, ext.length - (taps - 1), history, 0, taps - 1);
        inputCount = total;
        return n == out.length ? out : java.util.Arrays.copyOf(out, n);
    }

    private static float[] design(int inRate, int outRate, int up, int taps) {
        int total = up * taps;
        double intermediate = (double) inRate * up;
        double cutoffHz = 0.4375 * Math.min(inRate, outRate);   // 21 kHz for 48 kHz output
        double fc = cutoffHz / intermediate;                    // cycles per intermediate sample
        double beta = 7.0;
        double[] h = new double[total];
        double centre = (total - 1) / 2.0;
        double sum = 0;
        double i0Beta = besselI0(beta);
        for (int n = 0; n < total; n++) {
            double x = n - centre;
            double sinc = x == 0 ? 1.0 : Math.sin(2 * Math.PI * fc * x) / (2 * Math.PI * fc * x);
            double r = 2.0 * n / (total - 1) - 1.0;
            double window = besselI0(beta * Math.sqrt(Math.max(0, 1 - r * r))) / i0Beta;
            h[n] = 2 * fc * sinc * window;
            sum += h[n];
        }
        float[] out = new float[total];
        for (int phase = 0; phase < up; phase++) {
            for (int k = 0; k < taps; k++) {
                out[phase * taps + k] = (float) (h[phase + up * k] / sum * up);
            }
        }
        return out;
    }

    private static double besselI0(double x) {
        double sum = 1, term = 1, q = x * x / 4;
        for (int k = 1; k < 60; k++) {
            term *= q / ((double) k * k);
            sum += term;
            if (term < 1e-14 * sum) break;
        }
        return sum;
    }

    private static int gcd(int a, int b) {
        while (b != 0) { int t = a % b; a = b; b = t; }
        return a;
    }
}

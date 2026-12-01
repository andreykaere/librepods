package dev.oai.microuter;

/**
 * Automatic gain control, after EarPort's HD microphone.
 *
 * The raw AirPods stream is quiet and its level depends on how close the speaker is, so a
 * fixed gain is either too quiet or clips. This measures each frame's peak <em>before</em>
 * amplifying it, drops the gain at once if the frame would otherwise be too hot, and lets it
 * rise again slowly. The gain never goes below 1.0, so loud audio passes through untouched,
 * and output is hard-limited to full scale.
 *
 * Constants follow EarPort (release 1.0105 per 7.5 ms frame, so x16 takes about 2 s); the
 * target and maximum gain are lower than EarPort's 0.5 and 16 because a fixed x5 was too loud.
 */
public final class PcmAgc {
    private static final double RELEASE_PER_7_5_MS = 1.0105;

    private final float targetPeak;
    private final float maxGain;
    private float gain;

    public PcmAgc(float targetPeak, float maxGain) {
        this.targetPeak = targetPeak;
        this.maxGain = maxGain;
        this.gain = maxGain;
    }

    public synchronized void reset() {
        gain = maxGain;
    }

    public synchronized float gain() {
        return gain;
    }

    /** Next gain for a frame whose peak (0..1) is {@code peak}. Package-visible for tests. */
    static float nextGain(float gain, float peak, float targetPeak, float maxGain, float release) {
        float wanted = peak > targetPeak / maxGain ? targetPeak / peak : maxGain;
        if (wanted < 1.0f) wanted = 1.0f;
        return wanted < gain ? wanted : Math.min(wanted, gain * release);
    }

    /** Apply the gain in place to the first {@code length} samples. */
    public synchronized void process(short[] samples, int length, int sampleRate) {
        if (length <= 0) return;
        int peakInt = 0;
        for (int i = 0; i < length; i++) peakInt = Math.max(peakInt, Math.abs((int) samples[i]));
        float peak = peakInt / 32768f;
        double frameMs = 1000.0 * length / sampleRate;
        float release = (float) Math.pow(RELEASE_PER_7_5_MS, frameMs / 7.5);
        gain = nextGain(gain, peak, targetPeak, maxGain, release);
        for (int i = 0; i < length; i++) {
            int v = Math.round(samples[i] * gain);
            samples[i] = (short) Math.max(-32767, Math.min(32767, v));
        }
    }
}

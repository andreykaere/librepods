package dev.oai.microuter;

/**
 * Mono PCM16 jitter buffer between the AirPods (bursts of about four 7.5 ms frames every 30 ms)
 * and a consumer that needs a steady stream. Modelled on EarPort's ring buffer:
 *
 * <ul>
 *   <li>nothing is released until {@code primeFrames} are queued;</li>
 *   <li>if the consumer asks for more than is queued, it gets what exists plus silence, and the
 *       buffer must be primed again before audio resumes, so a single stall cannot leave it
 *       stuck at zero cushion and underrunning on every later burst;</li>
 *   <li>if more than {@code maxLatencyFrames} pile up (the AirPods' clock runs a little ahead),
 *       the oldest audio is dropped down to the prime level instead of growing latency.</li>
 * </ul>
 *
 * {@link #pull} always returns a full block (silence when there is nothing to play), so the
 * caller can keep its output stream running without ever pausing it.
 */
public final class PcmJitterBuffer {
    private final short[] ring;
    private final int basePrimeFrames;
    private final int maxPrimeFrames;
    private final int stepFrames;
    private final int headroomFrames;
    private int primeFrames;
    private int read;
    private int fill;
    private boolean primed;
    private long underruns;
    private long trims;
    private long trimmedFrames;
    private long overflowFrames;

    /** Fixed cushion: prime at {@code primeFrames}, drop audio beyond {@code maxLatencyFrames}. */
    public PcmJitterBuffer(int capacityFrames, int primeFrames, int maxLatencyFrames) {
        this(capacityFrames, primeFrames, primeFrames, 0, maxLatencyFrames - primeFrames);
    }

    /**
     * Adaptive cushion. It starts at {@code basePrimeFrames}; every underrun raises the prime
     * level by {@code stepFrames} (up to {@code maxPrimeFrames}), so a link that stalls gets a
     * deeper buffer while a clean one keeps low latency. The latency cap is always
     * {@code headroomFrames} above the current prime level. The learned level survives
     * {@link #reset()} (new recording) and is cleared by {@link #resetCounters()}.
     */
    public PcmJitterBuffer(int capacityFrames, int basePrimeFrames, int maxPrimeFrames,
                           int stepFrames, int headroomFrames) {
        if (basePrimeFrames <= 0 || maxPrimeFrames < basePrimeFrames || stepFrames < 0 || headroomFrames <= 0
                || capacityFrames < maxPrimeFrames + headroomFrames) {
            throw new IllegalArgumentException("need 0 < base <= maxPrime, step >= 0, capacity >= maxPrime + headroom");
        }
        this.ring = new short[capacityFrames];
        this.basePrimeFrames = basePrimeFrames;
        this.maxPrimeFrames = maxPrimeFrames;
        this.stepFrames = stepFrames;
        this.headroomFrames = headroomFrames;
        this.primeFrames = basePrimeFrames;
    }

    public synchronized void push(short[] samples, int length) {
        for (int i = 0; i < length; i++) {
            if (fill == ring.length) {
                read = (read + 1) % ring.length;
                fill--;
                overflowFrames++;
            }
            ring[(read + fill) % ring.length] = samples[i];
            fill++;
        }
        if (fill > primeFrames + headroomFrames) {
            int drop = fill - primeFrames;
            read = (read + drop) % ring.length;
            fill -= drop;
            trims++;
            trimmedFrames += drop;
        }
    }

    /**
     * Fill {@code out[0..frames)}: queued audio if primed, otherwise silence.
     * @return how many frames of real audio were delivered (the rest is silence)
     */
    public synchronized int pull(short[] out, int frames) {
        if (!primed && fill >= primeFrames) primed = true;
        int got = 0;
        if (primed) {
            got = Math.min(frames, fill);
            for (int i = 0; i < got; i++) out[i] = ring[(read + i) % ring.length];
            read = (read + got) % ring.length;
            fill -= got;
            if (got < frames) {
                primed = false;       // ran dry: silence, then wait for a full cushion again
                underruns++;
                primeFrames = Math.min(maxPrimeFrames, primeFrames + stepFrames);
            }
        }
        for (int i = got; i < frames; i++) out[i] = 0;
        return got;
    }

    /** Drop all queued audio and require priming again (route start/end). Keeps counters. */
    public synchronized void reset() {
        read = 0;
        fill = 0;
        primed = false;
    }

    public synchronized void resetCounters() {
        primeFrames = basePrimeFrames;
        underruns = 0;
        trims = 0;
        trimmedFrames = 0;
        overflowFrames = 0;
    }

    public synchronized int fillFrames() { return fill; }
    public synchronized int primeLevelFrames() { return primeFrames; }
    public synchronized boolean isPrimed() { return primed; }
    public synchronized long underruns() { return underruns; }
    public synchronized long trims() { return trims; }
    public synchronized long trimmedFrames() { return trimmedFrames; }
    public synchronized long overflowFrames() { return overflowFrames; }
}

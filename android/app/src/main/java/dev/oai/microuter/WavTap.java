package dev.oai.microuter;

import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * Debug dump of the PCM the router injects into the Remote Submix, as a PCM16 WAV file.
 * Listening to it separates "the router fed Telegram a clean stream" from "the stream already
 * had gaps". Never throws: after the first I/O error it silently stops writing.
 */
public final class WavTap implements AutoCloseable {
    private final RandomAccessFile out;
    private final int rate;
    private final int channels;
    private final long maxBytes;
    private long dataBytes;
    private boolean failed;

    private WavTap(RandomAccessFile out, int rate, int channels, long maxBytes) {
        this.out = out;
        this.rate = rate;
        this.channels = channels;
        this.maxBytes = maxBytes;
    }

    /** @return the tap, or null if the file cannot be created */
    public static WavTap open(String path, int rate, int channels, int maxSeconds) {
        try {
            RandomAccessFile f = new RandomAccessFile(path, "rw");
            f.setLength(0);
            f.write(new byte[44]);
            return new WavTap(f, rate, channels, (long) maxSeconds * rate * channels * 2L);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Append {@code length} interleaved PCM16 samples. */
    public void write(short[] samples, int length) {
        if (failed || dataBytes + (long) length * 2 > maxBytes) return;
        byte[] bytes = new byte[length * 2];
        for (int i = 0; i < length; i++) {
            bytes[2 * i] = (byte) (samples[i] & 0xFF);
            bytes[2 * i + 1] = (byte) ((samples[i] >> 8) & 0xFF);
        }
        try {
            out.write(bytes);
            dataBytes += bytes.length;
        } catch (IOException e) {
            failed = true;
        }
    }

    public long dataBytes() { return dataBytes; }

    @Override
    public void close() {
        try {
            out.seek(0);
            out.writeBytes("RIFF");
            writeIntLE(36 + dataBytes);
            out.writeBytes("WAVEfmt ");
            writeIntLE(16);
            writeShortLE(1);
            writeShortLE(channels);
            writeIntLE(rate);
            writeIntLE((long) rate * channels * 2);
            writeShortLE(channels * 2);
            writeShortLE(16);
            out.writeBytes("data");
            writeIntLE(dataBytes);
            out.close();
        } catch (IOException e) {
            // nothing useful to do
        }
    }

    private void writeIntLE(long v) throws IOException {
        out.write((int) (v & 0xFF));
        out.write((int) ((v >> 8) & 0xFF));
        out.write((int) ((v >> 16) & 0xFF));
        out.write((int) ((v >> 24) & 0xFF));
    }

    private void writeShortLE(int v) throws IOException {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }
}

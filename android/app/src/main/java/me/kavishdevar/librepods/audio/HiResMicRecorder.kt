package me.kavishdevar.librepods.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import dev.oai.microuter.PolyphaseResampler

/** A capture ended without a single decoded PCM byte: the AirPods sent nothing decodable. */
class NoDecodableAudioException(message: String) : IllegalStateException(message)

/** Decodes AirPods' AACP 0x58 AAC-ELD uplink and stores it as a mono PCM WAV. */
class HiResMicRecorder(
    private val outputFile: File?,
    private val onStopped: (Result<File?>) -> Unit,
    private val onLevel: (Float) -> Unit = {},
    private val onPcm: (ByteArray, Int) -> Unit = { _, _ -> }
) {
    private val running = AtomicBoolean(true)
    private val sdus = ArrayBlockingQueue<ByteArray>(128)
    private val receivedSdus = AtomicLong()
    private val maximumDecodedPeak = AtomicInteger()
    @Volatile private var decodedSampleRate = SAMPLE_RATE
    // The WAV is written at a standard 48 kHz. 64 kHz files can stutter or play at the wrong
    // speed in some players; EarPort/PipeWire likewise hand consumers a rate they support.
    private val wavResampler = PolyphaseResampler(SAMPLE_RATE, WAV_SAMPLE_RATE)
    @Volatile private var firstSduNanos = 0L
    @Volatile private var lastSduNanos = 0L
    @Volatile private var maxSduGapMs = 0L
    @Volatile private var slowSduGaps = 0
    private val emptyAus = AtomicInteger()
    private val truncatedAus = AtomicInteger()
    private var decodedOutputReported = false
    private val worker = Thread(::decodeLoop, "librepods-hires-mic").apply { start() }

    fun offerSdu(sdu: ByteArray) {
        val count = receivedSdus.incrementAndGet()
        val nowNanos = System.nanoTime()
        if (count == 1L) {
            firstSduNanos = nowNanos
            Log.i(TAG, "Received first AirPods AAC-ELD SDU (${sdu.size} bytes)")
        } else {
            val gapMs = (nowNanos - lastSduNanos) / 1_000_000L
            if (gapMs > maxSduGapMs) maxSduGapMs = gapMs
            if (gapMs > 60L) slowSduGaps++
        }
        lastSduNanos = nowNanos
        if (running.get() && !sdus.offer(sdu.copyOf())) {
            Log.w(TAG, "Dropping hi-res microphone SDU because decoder is behind")
        }
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            // The queue is bounded. Make room for the stop marker if capture outpaced decode.
            while (!sdus.offer(STOP, 100, TimeUnit.MILLISECONDS)) sdus.poll()
        }
    }

    private fun decodeLoop() {
        // This thread feeds a real-time stream, so it should not be starved by the foreground app.
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) { }
        var decoder: MediaCodec? = null
        var wav: WavWriter? = null
        var failure: Throwable? = null
        var decodedBytes = 0L
        try {
            outputFile?.parentFile?.mkdirs()
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(AUDIO_SPECIFIC_CONFIG))
            if (Build.VERSION.SDK_INT >= 24) format.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var endOfInput = false
            var inputPtsUs = 0L
            while (!endOfInput || sdus.isNotEmpty()) {
                val sdu = sdus.poll(10, TimeUnit.MILLISECONDS)
                if (sdu === STOP) endOfInput = true
                if (sdu != null && sdu !== STOP) {
                    for (au in demuxType58(sdu)) {
                        var inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                        var retries = 0
                        while (inputIndex < 0 && retries < INPUT_BUFFER_RETRIES) {
                            // Do not silently skip an AAC-ELD access unit when the
                            // codec is temporarily back-pressured. Drain pending PCM,
                            // then retry the same frame before advancing the stream.
                            val pending = drainOutput(decoder, info, wav, outputFile, false)
                            wav = pending.first
                            decodedBytes += pending.second
                            retries++
                            inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                        }
                        if (inputIndex < 0) {
                            error("AAC-ELD decoder did not release an input buffer after $retries retries")
                        }
                        if (retries > 0) Log.w(TAG, "AAC-ELD decoder back-pressured; queued frame after $retries retries")
                        val input = decoder.getInputBuffer(inputIndex)!!
                        input.clear()
                        if (au.size > input.remaining()) error("AAC-ELD frame exceeds decoder input buffer")
                        input.put(au)
                        decoder.queueInputBuffer(inputIndex, 0, au.size, inputPtsUs, 0)
                        inputPtsUs += FRAME_DURATION_US
                        val drained = drainOutput(decoder, info, wav, outputFile, false)
                        wav = drained.first
                        decodedBytes += drained.second
                    }
                }
                if (endOfInput) {
                    val inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        decoder.queueInputBuffer(inputIndex, 0, 0, inputPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                    val drained = drainOutput(decoder, info, wav, outputFile, true)
                    wav = drained.first
                    decodedBytes += drained.second
                } else {
                    val drained = drainOutput(decoder, info, wav, outputFile, false)
                    wav = drained.first
                    decodedBytes += drained.second
                }
            }
        } catch (t: Throwable) {
            failure = t
            Log.e(TAG, "Hi-res microphone recording failed", t)
        } finally {
            try { decoder?.stop() } catch (_: Exception) { }
            decoder?.release()
            try { wav?.close() } catch (t: Throwable) { if (failure == null) failure = t }
            if (failure == null && decodedBytes == 0L) {
                outputFile?.delete()
                failure = NoDecodableAudioException("AirPods did not provide decodable audio")
            }
            val spanSeconds = (lastSduNanos - firstSduNanos) / 1_000_000_000.0
            val measuredRate = if (spanSeconds > 1.0) (decodedBytes / 2.0 / spanSeconds).toInt() else 0
            Log.i(TAG, "Capture ended: SDUs=${receivedSdus.get()}, decodedPcmBytes=$decodedBytes, " +
                "maxPeak=${maximumDecodedPeak.get() / 32768f}, measuredRate=${measuredRate}Hz, " +
                "maxSduGapMs=$maxSduGapMs, sduGapsOver60ms=$slowSduGaps, " +
                "emptyAus=${emptyAus.get()}, truncatedAus=${truncatedAus.get()}")
            onStopped(if (failure == null) Result.success(outputFile) else Result.failure(failure!!))
        }
    }

    /** Decoded 64 kHz PCM16 LE to 48 kHz PCM16 LE bytes for the WAV file. */
    private fun toWavBytes(pcm: ByteArray): ByteArray {
        val samples = ShortArray(pcm.size / 2)
        java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        val resampled = wavResampler.process(samples, samples.size)
        val bytes = ByteArray(resampled.size * 2)
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(resampled)
        return bytes
    }

    private fun drainOutput(
        decoder: MediaCodec,
        info: MediaCodec.BufferInfo,
        currentWriter: WavWriter?,
        file: File?,
        drainAll: Boolean
    ): Pair<WavWriter?, Long> {
        var writer = currentWriter
        var bytesWritten = 0L
        var first = true
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, if (first || drainAll) TIMEOUT_US else 0)
            first = false
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return writer to bytesWritten
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outputFormat = decoder.outputFormat
                    val channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val sampleRate = if (outputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    } else SAMPLE_RATE
                    val encoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                    check(encoding == android.media.AudioFormat.ENCODING_PCM_16BIT) { "Unsupported decoded PCM format: $encoding" }
                    check(channels == CHANNELS) { "Expected mono decoded audio, got $channels channels" }
                    check(sampleRate in 8_000..192_000) { "Invalid decoded sample rate: $sampleRate" }
                    // The AirPods deliver 4 x 480-sample frames per 30 ms = 64,000 samples/s. The
                    // AudioSpecificConfig below names 48 kHz, so the codec reports 48 kHz once real
                    // frames arrive. Labelling the audio with that rate plays it back ~33% too slow
                    // and ~5 semitones too low, so the rate is fixed here instead of trusted.
                    decodedSampleRate = SAMPLE_RATE
                    Log.i(TAG, "AAC-ELD decoder PCM format: reported rate=${sampleRate}Hz channels=$channels " +
                        "encoding=$encoding; labelling output as ${SAMPLE_RATE}Hz")
                    if (file != null) writer = writer ?: WavWriter(file, WAV_SAMPLE_RATE, channels)
                }
                index >= 0 -> {
                    val output = decoder.getOutputBuffer(index)
                    if (output != null && info.size > 0) {
                        output.position(info.offset)
                        output.limit(info.offset + info.size)
                        val level = calculateLevel(output)
                        val peak = (level * 32768f).toInt()
                        maximumDecodedPeak.accumulateAndGet(peak) { current, next -> maxOf(current, next) }
                        onLevel(level)
                        val pcm = ByteArray(output.remaining())
                        output.duplicate().get(pcm)
                        if (!decodedOutputReported) {
                            decodedOutputReported = true
                            Log.i(TAG, "Decoded first AirPods PCM buffer (${pcm.size} bytes, peak=$level)")
                        }
                        onPcm(pcm, decodedSampleRate)
                        writer?.write(toWavBytes(pcm))
                        bytesWritten += info.size
                    }
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    decoder.releaseOutputBuffer(index, false)
                    if (eos) return writer to bytesWritten
                }
            }
        }
    }

    private fun demuxType58(sdu: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var offset = HEADER_LENGTH
        while (offset + 5 <= sdu.size) {
            val size = sdu[offset + 4].toInt() and 0xff
            val start = offset + 5
            if (start + size > sdu.size) {
                truncatedAus.incrementAndGet()
                break
            }
            if (size > 0) result += sdu.copyOfRange(start, start + size) else emptyAus.incrementAndGet()
            offset = start + size
        }
        return result
    }

    private fun calculateLevel(buffer: ByteBuffer): Float {
        val samples = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var peak = 0
        while (samples.remaining() >= 2) {
            peak = maxOf(peak, kotlin.math.abs(samples.short.toInt()))
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }

    private class WavWriter(file: File, private val sampleRate: Int, private val channels: Int) : AutoCloseable {
        private val output = RandomAccessFile(file, "rw")
        var dataBytes: Long = 0
            private set

        init {
            output.setLength(0)
            output.write(ByteArray(44))
        }

        fun write(bytes: ByteArray) {
            output.write(bytes)
            dataBytes += bytes.size
        }

        fun write(buffer: ByteBuffer) {
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            output.write(bytes)
            dataBytes += bytes.size
        }

        override fun close() {
            output.seek(0)
            output.write("RIFF".toByteArray(Charsets.US_ASCII))
            output.writeIntLE((36 + dataBytes).toInt())
            output.write("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            output.writeIntLE(16)
            output.writeShortLE(1)
            output.writeShortLE(channels)
            output.writeIntLE(sampleRate)
            output.writeIntLE(sampleRate * channels * 2)
            output.writeShortLE(channels * 2)
            output.writeShortLE(16)
            output.write("data".toByteArray(Charsets.US_ASCII))
            output.writeIntLE(dataBytes.toInt())
            output.close()
        }
    }

    companion object {
        private const val TAG = "HiResMicRecorder"
        private const val SAMPLE_RATE = 64000
        private const val WAV_SAMPLE_RATE = 48000
        private const val CHANNELS = 1
        private const val HEADER_LENGTH = 22
        private const val FRAME_DURATION_US = 7500L
        private const val INPUT_BUFFER_RETRIES = 50
        private const val TIMEOUT_US = 10000L
        private val STOP = ByteArray(0)
        // AAC AudioSpecificConfig used by the Linux decoder (AAC-ELD, mono, 64 kHz).
        private val AUDIO_SPECIFIC_CONFIG = byteArrayOf(0xF8.toByte(), 0xE6.toByte(), 0x30, 0x00)

        private fun RandomAccessFile.writeIntLE(value: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        private fun RandomAccessFile.writeShortLE(value: Int) = write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort()).array())
    }
}

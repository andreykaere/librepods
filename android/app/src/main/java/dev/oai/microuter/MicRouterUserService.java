package dev.oai.microuter;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.AudioAttributes;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.os.RemoteCallbackList;
import android.util.Log;

import androidx.annotation.Keep;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shizuku UserService audio router. It keeps an AudioPolicy recorder mix registered,
 * prefers its Remote Submix input for supported capture presets, observes recording
 * configurations with the shell identity, and accepts PCM from LibrePods.
 *
 * This intentionally remains an ADB/shell UID implementation: it refuses UID 0 and
 * verifies MODIFY_AUDIO_ROUTING before touching system audio policy.
 */
@Keep
public final class MicRouterUserService extends IMicRouter.Stub {
    private static final String TAG = "MicRouter";
    private static final String MODIFY_AUDIO_ROUTING = "android.permission.MODIFY_AUDIO_ROUTING";

    private static final int SAMPLE_RATE = 48_000;
    private static final int TONE_HZ = 440;
    private static final int FRAMES_PER_BUFFER = 960; // 20 ms at 48 kHz
    private static final long PCM_QUEUE_POLL_MS = 5L;
    // Jitter buffer, after EarPort's ring: the AirPods deliver about four 7.5 ms frames every
    // 30 ms. Nothing plays until JITTER_PRIME_MS is queued; if it runs dry it plays silence and
    // primes again; anything beyond JITTER_MAX_LATENCY_MS is dropped (the AirPods' clock drifts).
    // A voice message does not care about 150 ms of extra delay, but Bluetooth stalls of 60-150 ms
    // (2.4 GHz Wi-Fi nearby) are what make it stutter: in simulation a 60 ms cushion dropped out
    // about three times a minute under such stalls, 180 ms about zero to one.
    private static final int JITTER_PRIME_MS = 180;
    private static final int JITTER_MAX_LATENCY_MS = 500;
    // Debug: dump exactly what is injected so it can be listened to (adb pull). Plays the role of
    // "is the stream already broken before Android and Telegram touch it?".
    private static final boolean DEBUG_TAP_INJECTED = false;
    private static final String DEBUG_TAP_PATH = "/data/local/tmp/microuter-injected.wav";
    private static final int DEBUG_TAP_MAX_SECONDS = 90;
    // Automatic gain, after EarPort (which uses 0.5 / 16). A fixed x5 was too loud and clipped.
    private static final boolean AGC_ENABLED = true;
    private static final float AGC_TARGET_PEAK = 0.30f;  // about -10 dBFS
    private static final float AGC_MAX_GAIN = 10.0f;
    private static final double TWO_PI = Math.PI * 2.0;

    // Diagnostic A/B source. Shaped like the real AirPods path: mono PCM16, 64 kHz, one
    // AAC-ELD frame (480 samples = 7.5 ms) per chunk, ~4 chunks per 30 ms burst.
    private static final int SYNTHETIC_SAMPLE_RATE = 64_000;
    private static final int SYNTHETIC_FRAMES_PER_CHUNK = 480;
    private static final int SYNTHETIC_CHUNKS_PER_BURST = 4;
    private static final long SYNTHETIC_BURST_INTERVAL_MS = 30L;
    private static final long SYNTHETIC_STARTUP_DELAY_MS = 150L; // stands in for AirPods mic-start latency
    private static final double SYNTHETIC_AMPLITUDE = 6000.0;
    private static final long SYNTHETIC_MAX_RUN_MS = 10 * 60_000L;
    // Applies to the real (LibrePods-fed) AUTO path. true = keep the injector AudioTrack
    // running with silence while no app is routed (what the README describes). false = the
    // old behavior of pausing it, which the synthetic A/B showed leaves apps such as Telegram
    // on the built-in mic: only the keep-running variant got the tone routed.
    private static final boolean REAL_AUTO_KEEP_INJECTOR_RUNNING_WHEN_IDLE = true;
    private static final int TYPE_REMOTE_SUBMIX = 25; // AudioDeviceInfo.TYPE_REMOTE_SUBMIX
    private static final int ROLE_INPUT = 1;          // AudioDeviceAttributes.ROLE_INPUT

    // MediaRecorder.AudioSource values. These are framework-stable Android source IDs.
    private static final int SOURCE_DEFAULT = 0;
    private static final int SOURCE_MIC = 1;
    private static final int SOURCE_VOICE_UPLINK = 2;
    private static final int SOURCE_VOICE_DOWNLINK = 3;
    private static final int SOURCE_VOICE_CALL = 4;
    private static final int SOURCE_CAMCORDER = 5;
    private static final int SOURCE_VOICE_RECOGNITION = 6;
    private static final int SOURCE_VOICE_COMMUNICATION = 7;
    private static final int SOURCE_UNPROCESSED = 9;
    private static final int SOURCE_VOICE_PERFORMANCE = 10;

    private static final int[] COMMON_CAPTURE_SOURCES = new int[] {
            SOURCE_DEFAULT, SOURCE_MIC, SOURCE_CAMCORDER, SOURCE_VOICE_RECOGNITION,
            SOURCE_VOICE_COMMUNICATION, SOURCE_UNPROCESSED, SOURCE_VOICE_PERFORMANCE
    };
    private static final int[] TELEPHONY_CAPTURE_SOURCES = new int[] {
            SOURCE_VOICE_UPLINK, SOURCE_VOICE_DOWNLINK, SOURCE_VOICE_CALL
    };

    private final Context context;
    private final RemoteCallbackList<IMicRouterListener> listeners = new RemoteCallbackList<IMicRouterListener>() {
        @Override
        public void onCallbackDied(IMicRouterListener callback) {
            super.onCallbackDied(callback);
            // LibrePods was force-stopped/crashed: never leave the global microphone
            // redirected to a silent virtual input. The normal stop path restores the
            // previously selected capture devices and releases the policy.
            if (getRegisteredCallbackCount() == 0 && autoRoutingEnabled) {
                new Thread(() -> stopAutoRouting(), "MicRouter-LastClientDied").start();
            }
        }
    };
    private final Object pcmLock = new Object();
    private final PcmJitterBuffer jitter = new PcmJitterBuffer(
            SAMPLE_RATE, SAMPLE_RATE * JITTER_PRIME_MS / 1000, SAMPLE_RATE * JITTER_MAX_LATENCY_MS / 1000);
    private final PcmAgc agc = new PcmAgc(AGC_TARGET_PEAK, AGC_MAX_GAIN);
    private PolyphaseResampler resampler;
    private int resamplerInRate;
    private final AtomicLong pcmChunksReceived = new AtomicLong();
    private final AtomicLong pcmBytesReceived = new AtomicLong();
    private final AtomicLong pcmChunksDropped = new AtomicLong();
    private final AtomicLong framesWritten = new AtomicLong();
    private final AtomicBoolean firstPcmAttemptLogged = new AtomicBoolean();
    private final AtomicBoolean firstPcmTrackWriteLogged = new AtomicBoolean();
    private final AtomicBoolean routeStartPending = new AtomicBoolean();

    private AudioManager audioManager;
    private Context audioContext;
    private Object audioPolicy;
    private Object audioMix;
    private AudioTrack injector;
    private Thread writerThread;
    private volatile boolean running;
    private volatile boolean autoRoutingEnabled;
    private volatile String mode = "IDLE";
    private volatile String lastError = "none";
    private volatile String activeSources = "none";
    private volatile String routeResults = "none";
    private volatile String lastCaptureDetails = "no recording sessions";
    private volatile int activeSessionCount;
    private volatile int routedSessionCount;
    private volatile int routeStartUnderruns;
    private volatile int lastWriteResult;
    // Diagnostic A/B state.
    private volatile boolean syntheticSource;
    private volatile boolean idleSilence;
    private volatile Thread syntheticThread;
    private final Set<String> unroutedLogged = Collections.synchronizedSet(new HashSet<>());
    private String mixRegistration;
    private final Set<String> routeRepairAttempted = new HashSet<>();

    private HandlerThread captureMonitorThread;
    private Handler captureMonitorHandler;
    private AudioManager.AudioRecordingCallback recordingCallback;

    // Previous global capture-preset routing is restored when this service is stopped.
    private final Map<Integer, List<Object>> previousCaptureDevices = new LinkedHashMap<>();
    private final List<Integer> changedCaptureSources = new ArrayList<>();

    // Stateful linear resampler: AirPods AAC-ELD is decoded as mono PCM16 at 64 kHz;
    // the PixelOS Remote Submix profile in the user's dump is 48 kHz stereo.

    @Keep
    public MicRouterUserService(Context context) {
        this.context = context;
        Log.i(TAG, "UserService created: pid=" + Process.myPid()
                + " uid=" + Process.myUid()
                + " package=" + (context == null ? "null" : context.getPackageName()));
    }

    @Keep
    public MicRouterUserService() {
        this.context = null;
        Log.w(TAG, "UserService created without Context; Shizuku v13+ is required");
    }

    @Override
    public synchronized String startTestTone(boolean allCommonSources) {
        return withShellIdentity(() -> startTestToneInternal(allCommonSources));
    }

    private String startTestToneInternal(boolean allCommonSources) {
        try {
            stopInternal();
            resetCounters();
            prepareShellAudioContext();

            int[] sources = allCommonSources ? allCaptureSources(true) : new int[] { SOURCE_MIC };
            activeSources = describeSources(sources);
            buildAndRegisterPolicy(sources);
            createAndStartInjector();
            configurePreferredCaptureDevices(sources);
            requireMicRouteConfigured();

            mode = "TEST_TONE";
            running = true;
            AudioTrack trackForThread = injector;
            writerThread = new Thread(() -> writeToneLoop(trackForThread), "MicRouter-440Hz");
            writerThread.setDaemon(true);
            writerThread.start();
            registerCaptureMonitor();

            String result = "STARTED: 440 Hz test tone; UID=" + Process.myUid()
                    + "; MODIFY_AUDIO_ROUTING=granted"
                    + "; sources=" + activeSources
                    + "; preferredRoutes=" + routeResults
                    + "; AudioTrack state=" + injector.getState();
            Log.i(TAG, result);
            return result;
        } catch (Throwable error) {
            lastError = rootCause(error).toString();
            Log.e(TAG, "startTestTone failed", error);
            stopInternal();
            return "FAILED: " + lastError + "\n" + getStatusInternal();
        }
    }

    @Override
    public synchronized String stopTestTone() {
        return withShellIdentity(() -> {
            stopInternal();
            return "STOPPED. " + getStatusInternal();
        });
    }

    @Override
    public synchronized String startAutoRouting(boolean includeTelephonySources) {
        return withShellIdentity(() -> startAutoRoutingInternal(includeTelephonySources, false, false));
    }

    @Override
    public synchronized String startSyntheticAutoRouting(boolean keepInjectorRunningWhenIdle) {
        return withShellIdentity(() -> startAutoRoutingInternal(false, true, keepInjectorRunningWhenIdle));
    }

    private String startAutoRoutingInternal(boolean includeTelephonySources, boolean synthetic,
                                            boolean keepInjectorRunningWhenIdle) {
        if (!synthetic && listeners.getRegisteredCallbackCount() == 0) {
            return "FAILED: no LibrePods PCM bridge client is registered. Enable system-wide mic from LibrePods; refusing to route apps to silence.";
        }
        try {
            stopInternal();
            resetCounters();
            prepareShellAudioContext();

            syntheticSource = synthetic;
            idleSilence = synthetic ? keepInjectorRunningWhenIdle
                    : REAL_AUTO_KEEP_INJECTOR_RUNNING_WHEN_IDLE;
            unroutedLogged.clear();
            int[] sources = allCaptureSources(includeTelephonySources);
            activeSources = describeSources(sources);
            buildAndRegisterPolicy(sources);
            createAndStartInjector();
            configurePreferredCaptureDevices(sources);
            requireMicRouteConfigured();

            mode = "AUTO";
            autoRoutingEnabled = true;
            running = true;
            AudioTrack trackForThread = injector;
            writerThread = new Thread(() -> writeAutoLoop(trackForThread), "MicRouter-AutoPCM");
            writerThread.setDaemon(true);
            writerThread.start();

            registerCaptureMonitor();
            if (synthetic) {
                Thread feeder = new Thread(this::syntheticFeedLoop, "MicRouter-SyntheticPCM");
                feeder.setDaemon(true);
                syntheticThread = feeder;
                feeder.start();
            }
            String result = "AUTO ROUTING STARTED; source presets=" + activeSources
                    + "; preferredRoutes=" + routeResults
                    + "; telephonySources=" + includeTelephonySources
                    + "; synthetic=" + synthetic + "; idleSilence=" + idleSilence
                    + "; monitor=registered; injector=primed-on-capture"
                    + "; injectorState=" + injector.getState();
            Log.i(TAG, result);
            return result + "\n" + getStatusInternal();
        } catch (Throwable error) {
            lastError = rootCause(error).toString();
            Log.e(TAG, "startAutoRouting failed", error);
            stopInternal();
            return "FAILED: " + lastError + "\n" + getStatusInternal();
        }
    }

    @Override
    public synchronized String stopAutoRouting() {
        return withShellIdentity(() -> {
            stopInternal();
            return "AUTO ROUTING STOPPED; original capture-preset preferences restored.\n"
                    + getStatusInternal();
        });
    }

    @Override
    public synchronized void registerListener(IMicRouterListener listener) {
        if (listener == null) return;
        listeners.register(listener);
        try {
            listener.onCaptureStateChanged(
                    autoRoutingEnabled && routedSessionCount > 0,
                    activeSessionCount,
                    routedSessionCount,
                    lastCaptureDetails
            );
        } catch (Throwable error) {
            Log.w(TAG, "Could not send initial listener state", error);
        }
    }

    @Override
    public synchronized void unregisterListener(IMicRouterListener listener) {
        if (listener != null) listeners.unregister(listener);
    }

    @Override
    public void writePcm(byte[] pcm, int sampleRate, int channels) {
        // One-way Binder transaction: do no audio writes or Bluetooth work on this thread.
        if (pcm != null && firstPcmAttemptLogged.compareAndSet(false, true)) {
            Log.i(TAG, "First PCM Binder call: bytes=" + pcm.length + " rate=" + sampleRate
                    + " channels=" + channels + " auto=" + autoRoutingEnabled
                    + " routedSessions=" + routedSessionCount);
        }
        // Synthetic A/B: only the internal generator may feed the buffer.
        if (syntheticSource && Binder.getCallingPid() != Process.myPid()) return;
        if (pcm == null || pcm.length < 2 || !autoRoutingEnabled || routedSessionCount <= 0) return;
        if (sampleRate < 8_000 || sampleRate > 192_000 || channels < 1 || channels > 2) {
            Log.w(TAG, "Rejecting unsupported PCM format: rate=" + sampleRate + " channels=" + channels);
            return;
        }
        long receivedChunk = pcmChunksReceived.incrementAndGet();
        if (receivedChunk == 1) Log.i(TAG, "Received first AirPods PCM chunk: " + pcm.length
                + " bytes at " + sampleRate + " Hz, channels=" + channels);
        pcmBytesReceived.addAndGet(pcm.length);
        try {
            short[] mono = toMono(pcm, channels);
            short[] converted;
            synchronized (pcmLock) {
                if (resampler == null || resamplerInRate != sampleRate) {
                    resampler = new PolyphaseResampler(sampleRate, SAMPLE_RATE);
                    resamplerInRate = sampleRate;
                }
                converted = resampler.process(mono, mono.length);
                if (AGC_ENABLED) agc.process(converted, converted.length, SAMPLE_RATE);
            }
            if (converted.length > 0) jitter.push(converted, converted.length);
        } catch (Throwable error) {
            lastError = "PCM conversion: " + rootCause(error);
            Log.e(TAG, "PCM conversion failed", error);
        }
    }

    @Override
    public synchronized String getStatus() {
        return withShellIdentity(this::getStatusInternal);
    }

    @Override
    public void destroy() {
        withShellIdentity(() -> {
            Log.i(TAG, "Shizuku requested UserService destruction");
            synchronized (this) {
                stopInternal();
            }
            return "destroyed";
        });
        System.exit(0);
    }

    private interface ShellCall<T> { T run() throws Exception; }

    private <T> T withShellIdentity(ShellCall<T> call) {
        long token = Binder.clearCallingIdentity();
        try {
            return call.run();
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException(error);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void prepareShellAudioContext() throws Exception {
        if (context == null) {
            throw new IllegalStateException("Shizuku did not supply a Context. Update Shizuku to v13+.");
        }
        if (Process.myUid() != 2000) {
            throw new SecurityException("Expected Shizuku ADB shell UID 2000; got " + Process.myUid());
        }
        int permissionResult = context.checkPermission(MODIFY_AUDIO_ROUTING, Process.myPid(), Process.myUid());
        if (permissionResult != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("UID 2000 lacks MODIFY_AUDIO_ROUTING on this ROM");
        }
        audioContext = createShellAudioContext();
        audioManager = (AudioManager) audioContext.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) throw new IllegalStateException("AudioManager unavailable");
    }

    private Context createShellAudioContext() throws Exception {
        Context shellPackageContext = context.createPackageContext("com.android.shell", 0);
        ApplicationInfo shellInfo = shellPackageContext.getApplicationInfo();
        if (shellInfo.uid != Process.myUid()) {
            throw new SecurityException("com.android.shell UID=" + shellInfo.uid
                    + " does not match Shizuku process UID=" + Process.myUid());
        }
        final AttributionSource shellAttribution = new AttributionSource.Builder(Process.myUid())
                .setPid(Process.myPid())
                .setPackageName("com.android.shell")
                .build();
        Context shellContext = new ContextWrapper(shellPackageContext) {
            @Override
            public AttributionSource getAttributionSource() { return shellAttribution; }
        };
        AttributionSource actual = shellContext.getAttributionSource();
        if (actual.getUid() != 2000 || !"com.android.shell".equals(actual.getPackageName())) {
            throw new SecurityException("Invalid shell attribution: uid=" + actual.getUid()
                    + " package=" + actual.getPackageName());
        }
        Log.i(TAG, "Shell audio attribution verified: uid=" + actual.getUid()
                + " pid=" + actual.getPid() + " package=" + actual.getPackageName());
        return shellContext;
    }

    private void buildAndRegisterPolicy(int[] captureSources) throws Exception {
        Class<?> attributesClass = Class.forName("android.media.AudioAttributes");
        Class<?> attributesBuilderClass = Class.forName("android.media.AudioAttributes$Builder");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");

        Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
        int injectorRole = ruleClass.getField("MIX_ROLE_INJECTOR").getInt(null);
        ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, injectorRole);

        Method setCapturePreset = attributesBuilderClass.getMethod("setCapturePreset", int.class);
        Method buildAttributes = attributesBuilderClass.getMethod("build");
        Method addRule = ruleBuilderClass.getMethod("addRule", attributesClass, int.class);
        int matchCapturePreset = 2; // AudioMixingRule.RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET
        for (int source : captureSources) {
            Object attributesBuilder = attributesBuilderClass.getConstructor().newInstance();
            setCapturePreset.invoke(attributesBuilder, source);
            Object attributes = buildAttributes.invoke(attributesBuilder);
            addRule.invoke(ruleBuilder, attributes, matchCapturePreset);
        }
        Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        Log.i(TAG, "AudioMix configuration: targetRole=MIX_ROLE_INJECTOR(" + injectorRole
                + "); criteria=" + describeSources(captureSources)
                + "; format=" + format.getSampleRate() + "Hz/channelMask="
                + format.getChannelMask() + "/encoding=" + format.getEncoding()
                + "; routeFlags=MIX_ROUTE_FLAG_LOOP_BACK(2)");
        Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, 2); // LOOP_BACK
        audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

        Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(audioContext);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix);
        audioPolicy = policyBuilderClass.getMethod("build").invoke(policyBuilder);
        int result = ((Number) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
                .invoke(audioManager, audioPolicy)).intValue();
        if (result != 0) throw new IllegalStateException("registerAudioPolicy returned " + result);

        Object policyStatus = policyClass.getMethod("getStatus").invoke(audioPolicy);
        mixRegistration = (String) mixClass.getMethod("getRegistration").invoke(audioMix);
        if (mixRegistration == null || mixRegistration.isEmpty()) {
            throw new IllegalStateException("AudioMix registration address is empty");
        }
        Log.i(TAG, "AudioPolicy registered: result=" + result + " status=" + policyStatus
                + " mix=" + mixRegistration + " sources=" + describeSources(captureSources));
    }

    /**
     * Key difference from the previous prototype: in addition to registering matching
     * recorder rules, explicitly set the system preferred input device for every capture
     * preset. This uses AudioManager's hidden/System API guarded by MODIFY_AUDIO_ROUTING.
     * It addresses the observed case where Recorder still opened BUILTIN_MIC despite a
     * matching MIX_TYPE_RECORDERS policy being registered.
     */
    private void configurePreferredCaptureDevices(int[] sources) throws Exception {
        AudioDeviceInfo remoteSubmix = findRemoteSubmixInput();
        Class<?> attributesClass = Class.forName("android.media.AudioDeviceAttributes");
        Object remoteSubmixAttributes;
        if (remoteSubmix != null) {
            Constructor<?> fromInfo = attributesClass.getConstructor(AudioDeviceInfo.class);
            remoteSubmixAttributes = fromInfo.newInstance(remoteSubmix);
            Log.i(TAG, "Found registered Remote Submix input: id=" + remoteSubmix.getId()
                    + " address=" + remoteSubmix.getAddress()
                    + " name=" + remoteSubmix.getProductName());
        } else {
            Constructor<?> byRoleTypeAddress = attributesClass.getConstructor(
                    int.class, int.class, String.class);
            remoteSubmixAttributes = byRoleTypeAddress.newInstance(
                    ROLE_INPUT, TYPE_REMOTE_SUBMIX, mixRegistration);
            Log.w(TAG, "Remote Submix input is not enumerated yet; using its registered type/address");
        }

        Method getPreferred = AudioManager.class.getMethod("getPreferredDevicesForCapturePreset", int.class);
        Method setPreferred = AudioManager.class.getMethod(
                "setPreferredDeviceForCapturePreset", int.class, attributesClass);
        Method clearPreferred = AudioManager.class.getMethod("clearPreferredDevicesForCapturePreset", int.class);
        previousCaptureDevices.clear();
        changedCaptureSources.clear();
        List<String> results = new ArrayList<>();
        for (int source : sources) {
            try {
                @SuppressWarnings("unchecked")
                List<Object> previous = (List<Object>) getPreferred.invoke(audioManager, source);
                List<Object> safePrevious = new ArrayList<>();
                if (previous != null) {
                    Method getType = attributesClass.getMethod("getType");
                    Method getAddress = attributesClass.getMethod("getAddress");
                    for (Object oldDevice : previous) {
                        int oldType = ((Number) getType.invoke(oldDevice)).intValue();
                        String oldAddress = String.valueOf(getAddress.invoke(oldDevice));
                        // A prior Router process may have died before it restored its random
                        // policy-mix address. Do not restore an orphaned dynamic Remote Submix
                        // preference when this service later shuts down.
                        if (oldType == TYPE_REMOTE_SUBMIX && oldAddress.contains(":ap:")) {
                            Log.w(TAG, "Ignoring stale Remote Submix preference from prior process: " + oldAddress);
                            continue;
                        }
                        safePrevious.add(oldDevice);
                    }
                }
                previousCaptureDevices.put(source, safePrevious);
                boolean ok = Boolean.TRUE.equals(setPreferred.invoke(
                        audioManager, source, remoteSubmixAttributes));
                if (ok) {
                    changedCaptureSources.add(source);
                    results.add(sourceName(source) + "=RemoteSubmix");
                } else {
                    results.add(sourceName(source) + "=FAILED");
                    Log.w(TAG, "setPreferredDeviceForCapturePreset returned false for " + sourceName(source));
                }
            } catch (Throwable error) {
                results.add(sourceName(source) + "=ERROR:" + rootCause(error).getClass().getSimpleName());
                Log.w(TAG, "Could not prefer Remote Submix for " + sourceName(source), error);
            }
        }
        routeResults = String.join(",", results);
        Log.i(TAG, "Capture-preset preferred-device setup: " + routeResults);
    }

    private AudioDeviceInfo findRemoteSubmixInput() {
        AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS);
        for (AudioDeviceInfo device : devices) {
            if (device.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                    && mixRegistration.equals(device.getAddress())) {
                return device;
            }
        }
        // Some framework builds enumerate the dynamic remote-submix port only after the
        // first AudioTrack has been started. Try again after a short route update delay.
        try { Thread.sleep(100); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS);
        for (AudioDeviceInfo device : devices) {
            if (device.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                    && mixRegistration.equals(device.getAddress())) return device;
        }
        return null;
    }

    private void requireMicRouteConfigured() {
        if (!changedCaptureSources.contains(SOURCE_MIC)) {
            throw new IllegalStateException("Android did not accept Remote Submix as preferred MIC input. "
                    + "Preferred routes: " + routeResults);
        }
    }

    private void restorePreferredCaptureDevices() {
        if (audioManager == null || previousCaptureDevices.isEmpty()) return;
        try {
            Class<?> attributesClass = Class.forName("android.media.AudioDeviceAttributes");
            Method setPreferred = AudioManager.class.getMethod(
                    "setPreferredDeviceForCapturePreset", int.class, attributesClass);
            Method clearPreferred = AudioManager.class.getMethod(
                    "clearPreferredDevicesForCapturePreset", int.class);
            for (Integer source : changedCaptureSources) {
                try {
                    List<Object> previous = previousCaptureDevices.get(source);
                    if (previous == null || previous.isEmpty()) {
                        clearPreferred.invoke(audioManager, source);
                    } else {
                        setPreferred.invoke(audioManager, source, previous.get(0));
                    }
                } catch (Throwable error) {
                    Log.w(TAG, "Could not restore previous preferred route for " + sourceName(source), error);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not restore capture-preset routes", error);
        }
        previousCaptureDevices.clear();
        changedCaptureSources.clear();
    }

    private void createAndStartInjector() throws Exception {
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        int virtualSourceUsage = AudioAttributes.class.getField("USAGE_VIRTUAL_SOURCE").getInt(null);
        AudioAttributes.Builder attributesBuilder = new AudioAttributes.Builder().setUsage(virtualSourceUsage);
        Method addTag = AudioAttributes.Builder.class.getMethod("addTag", String.class);
        addTag.invoke(attributesBuilder, "addr=" + mixRegistration);
        // VOICE_COMMUNICATION is a normal VoIP capture preset, not itself a call
        // redirection request. Marking the injector this way for the common route
        // sends ordinary MIC/Telegram recordings through Android's call-redirection
        // path. Reserve the flag for telephony capture presets only.
        boolean callRedirection = activeSources.contains("VOICE_CALL")
                || activeSources.contains("VOICE_UPLINK")
                || activeSources.contains("VOICE_DOWNLINK");
        if (callRedirection) {
            AudioAttributes.Builder.class.getMethod("setForCallRedirection").invoke(attributesBuilder);
        }
        AudioAttributes trackAttributes = attributesBuilder.build();
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        int minBufferBytes = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferBytes <= 0) throw new IllegalStateException("AudioTrack.getMinBufferSize=" + minBufferBytes);
        injector = new AudioTrack.Builder()
                .setContext(audioContext)
                .setAudioAttributes(trackAttributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minBufferBytes, FRAMES_PER_BUFFER * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (injector == null || injector.getState() != AudioTrack.STATE_INITIALIZED) {
            throw new IllegalStateException("Context-attributed injector AudioTrack not initialized; state="
                    + (injector == null ? "null" : injector.getState()));
        }
        injector.play();
        Log.i(TAG, "Injector AudioTrack started: mix=" + mixRegistration
                + " attribution=" + audioContext.getAttributionSource().getPackageName()
                + " usage=USAGE_VIRTUAL_SOURCE tag=addr=" + mixRegistration
                + " format=" + SAMPLE_RATE + "Hz/stereo/PCM16"
                + " callRedirection=" + callRedirection + " bufferBytes=" + minBufferBytes);
    }

    private void registerCaptureMonitor() {
        captureMonitorThread = new HandlerThread("MicRouter-RecordingMonitor");
        captureMonitorThread.start();
        captureMonitorHandler = new Handler(captureMonitorThread.getLooper());
        recordingCallback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                handleRecordingConfigurations(configs);
            }
        };
        audioManager.registerAudioRecordingCallback(recordingCallback, captureMonitorHandler);
        List<AudioRecordingConfiguration> active = audioManager.getActiveRecordingConfigurations();
        handleRecordingConfigurations(active);
        Log.i(TAG, "AudioRecordingCallback registered; initial sessions="
                + (active == null ? 0 : active.size()));
    }

    private void handleRecordingConfigurations(List<AudioRecordingConfiguration> configs) {
        if (!autoRoutingEnabled && !"TEST_TONE".equals(mode)) return;
        List<AudioRecordingConfiguration> safeConfigs = configs == null
                ? Collections.emptyList() : configs;
        int active = safeConfigs.size();
        int routed = 0;
        List<String> descriptions = new ArrayList<>();
        List<AudioRecordingConfiguration> telegramSessionsNeedingRepair = new ArrayList<>();
        for (AudioRecordingConfiguration config : safeConfigs) {
            int source = config.getClientAudioSource();
            AudioDeviceInfo device = config.getAudioDevice();
            String deviceText = device == null ? "unknown-device" : deviceName(device);
            String packageName = getClientPackageName(config);
            boolean matchesOurSubmix = device != null
                    && device.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                    && (mixRegistration == null || mixRegistration.equals(device.getAddress()));
            if (matchesOurSubmix) routed++;
            if (!matchesOurSubmix
                    && unroutedLogged.add(packageName + ":" + config.getClientAudioSessionId())) {
                // Distinguishes "preference was never/no longer set" from "set but the app
                // still got the built-in mic" (e.g. the app pins its own device).
                Log.w(TAG, "Unrouted session " + packageName + ":" + config.getClientAudioSessionId()
                        + " source=" + sourceName(source)
                        + " actualDevice=" + deviceText
                        + " preferredForPreset=" + describePreferredDevices(source)
                        + " ourMix=" + mixRegistration
                        + " submixEnumerated=" + isRemoteSubmixEnumerated()
                        + " silenced=" + config.isClientSilenced());
            }
            if (!matchesOurSubmix && SOURCE_MIC == source
                    && "org.telegram.messenger".equals(packageName)) {
                telegramSessionsNeedingRepair.add(config);
            }
            descriptions.add(packageName + ":" + sourceName(source) + "->" + deviceText
                    + (config.isClientSilenced() ? "(silenced)" : ""));
        }

        int previousRouted = routedSessionCount;
        int previousActive = activeSessionCount;
        String previousDetails = lastCaptureDetails;
        if (previousRouted == 0 && routed > 0) {
            firstPcmTrackWriteLogged.set(false);
            routeStartPending.set(true);
            AudioTrack track = injector;
            routeStartUnderruns = track == null ? 0 : track.getUnderrunCount();
        } else if (previousRouted > 0 && routed == 0) {
            AudioTrack track = injector;
            int underruns = track == null ? routeStartUnderruns : track.getUnderrunCount();
            Log.i(TAG, "Capture ended: AudioTrack underruns during route="
                    + Math.max(0, underruns - routeStartUnderruns));
        }
        activeSessionCount = active;
        routedSessionCount = routed;
        lastCaptureDetails = descriptions.isEmpty() ? "no recording sessions" : String.join(" | ", descriptions);
        if (safeConfigs.isEmpty()) {
            routeRepairAttempted.clear();
            unroutedLogged.clear();
        }
        if (routed == 0) {
            jitter.reset();
            resetResampler();
        }
        Log.i(TAG, "Recording configurations: active=" + active + " routedToOurSubmix=" + routed
                + " details=" + lastCaptureDetails);
        if (previousRouted != routed || previousActive != active || !previousDetails.equals(lastCaptureDetails)) {
            notifyCaptureState();
        }
        for (AudioRecordingConfiguration config : telegramSessionsNeedingRepair) {
            if (!autoRoutingEnabled) continue;
            String repairKey = "org.telegram.messenger:" + config.getClientAudioSessionId();
            if (routeRepairAttempted.add(repairKey)) {
                Log.w(TAG, "Telegram opened MIC on the built-in input; reapplying the Remote Submix "
                        + "capture preference for active session " + repairKey);
                Handler handler = captureMonitorHandler;
                if (handler != null) handler.post(this::reapplyMicRouteForActiveTelegramSession);
            }
        }
    }

    /**
     * Some app AudioRecord implementations pin the built-in mic when they open.
     * Reapplying the system capture-preset role asks AudioPolicy to update routing
     * for that already-active recorder, and the follow-up snapshot confirms the result.
     */
    private void reapplyMicRouteForActiveTelegramSession() {
        Handler handler = captureMonitorHandler;
        if (!autoRoutingEnabled || audioManager == null || handler == null) return;
        try {
            AudioDeviceInfo remoteSubmix = findRemoteSubmixInput();
            Class<?> attributesClass = Class.forName("android.media.AudioDeviceAttributes");
            Object attributes;
            String deviceDescription;
            if (remoteSubmix != null) {
                attributes = attributesClass.getConstructor(AudioDeviceInfo.class).newInstance(remoteSubmix);
                deviceDescription = deviceName(remoteSubmix);
            } else {
                // Android can temporarily omit the dynamic loopback input from
                // getDevices() after another recorder opens. The policy mix and
                // its stable registration address remain valid; use the same
                // address-based AudioDeviceAttributes accepted during setup.
                attributes = attributesClass.getConstructor(int.class, int.class, String.class)
                        .newInstance(ROLE_INPUT, TYPE_REMOTE_SUBMIX, mixRegistration);
                deviceDescription = "type=" + TYPE_REMOTE_SUBMIX + ",addr=" + mixRegistration
                        + ",name=remote-submix (address fallback; input not enumerated)";
            }
            Method setPreferred = AudioManager.class.getMethod(
                    "setPreferredDeviceForCapturePreset", int.class, attributesClass);
            boolean accepted = Boolean.TRUE.equals(setPreferred.invoke(audioManager, SOURCE_MIC, attributes));
            Log.i(TAG, "Reapplied MIC->RemoteSubmix for active Telegram recording: accepted=" + accepted
                    + " device=" + deviceDescription);
            handler.postDelayed(() -> {
                if (autoRoutingEnabled && audioManager != null) {
                    handleRecordingConfigurations(audioManager.getActiveRecordingConfigurations());
                }
            }, 150L);
        } catch (Throwable error) {
            Log.e(TAG, "Could not reapply Remote Submix to Telegram's active MIC recording", error);
        }
    }

    private static String getClientPackageName(AudioRecordingConfiguration config) {
        try {
            Object value = config.getClass().getMethod("getClientPackageName").invoke(config);
            if (value instanceof String && !((String) value).isEmpty()) return (String) value;
        } catch (Throwable ignored) { }
        return "uid-client";
    }

    private static String deviceName(AudioDeviceInfo device) {
        return "type=" + device.getType() + ",addr=" + device.getAddress()
                + ",name=" + device.getProductName();
    }

    private synchronized void notifyCaptureState() {
        boolean routeActive = autoRoutingEnabled && routedSessionCount > 0;
        int count = listeners.beginBroadcast();
        try {
            for (int i = 0; i < count; i++) {
                try {
                    listeners.getBroadcastItem(i).onCaptureStateChanged(
                            routeActive, activeSessionCount, routedSessionCount, lastCaptureDetails);
                } catch (Throwable error) {
                    Log.w(TAG, "Capture-state listener callback failed", error);
                }
            }
        } finally {
            listeners.finishBroadcast();
        }
    }

    private void writeToneLoop(AudioTrack track) {
        short[] buffer = new short[FRAMES_PER_BUFFER * 2];
        double phase = 0.0;
        double step = TWO_PI * TONE_HZ / SAMPLE_RATE;
        try {
            while (running && "TEST_TONE".equals(mode)) {
                for (int frame = 0; frame < FRAMES_PER_BUFFER; frame++) {
                    short sample = (short) (Math.sin(phase) * 9000.0);
                    phase += step;
                    if (phase >= TWO_PI) phase -= TWO_PI;
                    buffer[frame * 2] = sample;
                    buffer[frame * 2 + 1] = sample;
                }
                writeTrack(track, buffer);
            }
        } catch (Throwable error) {
            lastError = rootCause(error).toString();
            Log.e(TAG, "Tone writer stopped", error);
            running = false;
        }
    }

    /**
     * Feeds the Remote Submix for as long as AUTO routing runs, and never pauses the injector.
     * A paused injector made Android move apps off the virtual mic (the routing flapped, and a
     * recorder opened while it was paused was never routed at all), so every 20 ms this writes
     * either AirPods audio or silence, like EarPort's PipeWire source that always fills its
     * buffer. Audio comes through a jitter buffer that primes, plays silence if it runs dry,
     * and primes again, instead of draining whatever arrives and sitting at zero cushion.
     */
    private void writeAutoLoop(AudioTrack track) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            Log.i(TAG, "Writer thread priority raised to URGENT_AUDIO");
        } catch (Throwable error) {
            Log.w(TAG, "Could not raise writer thread priority: " + rootCause(error));
        }
        short[] mono = new short[FRAMES_PER_BUFFER];
        short[] block = new short[FRAMES_PER_BUFFER * 2];
        short[] silence = new short[FRAMES_PER_BUFFER * 2];
        boolean routedBefore = false;
        boolean wasPrimed = false;
        long lastUnderruns = 0L;
        long lastTrims = 0L;
        boolean idleSilenceLogged = false;
        WavTap tap = null;
        // Per-route statistics, logged when the route ends.
        long routeStartNanos = 0L;
        long lastLoopNanos = 0L;
        long maxLoopGapMs = 0L;
        long lateLoops = 0L;
        long routeBlocks = 0L;
        long audioBlocks = 0L;
        long partialBlocks = 0L;
        long silenceAfterAudio = 0L;
        boolean audioStarted = false;
        try {
            while (running && "AUTO".equals(mode)) {
                long nowNanos = System.nanoTime();
                if (routedSessionCount <= 0) {
                    if (routedBefore) {
                        routedBefore = false;
                        wasPrimed = false;
                        jitter.reset();
                        logRouteSummary(track, routeStartNanos, routeBlocks, audioBlocks, partialBlocks,
                                silenceAfterAudio, maxLoopGapMs, lateLoops, tap);
                        if (tap != null) { tap.close(); tap = null; }
                    }
                    if (!idleSilenceLogged) {
                        idleSilenceLogged = true;
                        Log.i(TAG, "Idle: injector kept running with silence");
                    }
                    writeIdleSilence(track, silence);
                    continue;
                }
                boolean startPending = routeStartPending.getAndSet(false);
                if (!routedBefore || startPending) {
                    if (routedBefore) {
                        logRouteSummary(track, routeStartNanos, routeBlocks, audioBlocks, partialBlocks,
                                silenceAfterAudio, maxLoopGapMs, lateLoops, tap);
                        if (tap != null) { tap.close(); tap = null; }
                    }
                    routedBefore = true;
                    wasPrimed = false;
                    jitter.reset();
                    routeStartNanos = nowNanos;
                    lastLoopNanos = 0L;
                    maxLoopGapMs = 0L;
                    lateLoops = 0L;
                    routeBlocks = 0L;
                    audioBlocks = 0L;
                    partialBlocks = 0L;
                    silenceAfterAudio = 0L;
                    audioStarted = false;
                    if (DEBUG_TAP_INJECTED) {
                        tap = WavTap.open(DEBUG_TAP_PATH, SAMPLE_RATE, 2, DEBUG_TAP_MAX_SECONDS);
                        if (tap == null) Log.w(TAG, "Could not open " + DEBUG_TAP_PATH + " for the injected-audio dump");
                    }
                    Log.i(TAG, "Route started; injector keeps running, waiting for "
                            + JITTER_PRIME_MS + " ms of AirPods audio");
                }
                if (lastLoopNanos != 0L) {
                    long gapMs = (nowNanos - lastLoopNanos) / 1_000_000L;
                    if (gapMs > maxLoopGapMs) maxLoopGapMs = gapMs;
                    if (gapMs > 45L) lateLoops++;
                }
                lastLoopNanos = nowNanos;

                int got = jitter.pull(mono, FRAMES_PER_BUFFER);
                boolean primed = jitter.isPrimed();
                if (primed && !wasPrimed) {
                    Log.i(TAG, "Jitter buffer primed; playing AirPods audio (fill="
                            + (jitter.fillFrames() * 1000L / SAMPLE_RATE) + " ms)");
                }
                wasPrimed = primed;
                long underruns = jitter.underruns();
                if (underruns != lastUnderruns) {
                    lastUnderruns = underruns;
                    Log.w(TAG, "Jitter buffer ran dry (" + underruns
                            + " total): silence until it is primed again");
                }
                long trims = jitter.trims();
                if (trims != lastTrims) {
                    lastTrims = trims;
                    Log.i(TAG, "Jitter buffer trimmed to its prime level (" + trims + " total)");
                }
                routeBlocks++;
                if (got > 0) {
                    audioBlocks++;
                    audioStarted = true;
                    if (got < FRAMES_PER_BUFFER) partialBlocks++;
                } else if (audioStarted) {
                    silenceAfterAudio++;
                }
                for (int i = 0; i < FRAMES_PER_BUFFER; i++) {
                    block[2 * i] = mono[i];
                    block[2 * i + 1] = mono[i];
                }
                if (got > 0 && firstPcmTrackWriteLogged.compareAndSet(false, true)) {
                    Log.i(TAG, "First AirPods audio block written to the injector: frames=" + got
                            + " agcGain=" + agc.gain());
                }
                if (tap != null) tap.write(block, block.length);
                if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
                writeTrack(track, block);
            }
        } catch (Throwable error) {
            lastError = rootCause(error).toString();
            Log.e(TAG, "Auto PCM writer stopped", error);
            running = false;
        } finally {
            if (tap != null) tap.close();
        }
    }

    private void logRouteSummary(AudioTrack track, long startNanos, long blocks, long audioBlocks,
                                 long partialBlocks, long silenceAfterAudio, long maxLoopGapMs,
                                 long lateLoops, WavTap tap) {
        long durationMs = (System.nanoTime() - startNanos) / 1_000_000L;
        Log.i(TAG, "Route summary: duration=" + durationMs + "ms blocks=" + blocks
                + " audioBlocks=" + audioBlocks + " partialBlocks=" + partialBlocks
                + " silenceBlocksAfterAudio=" + silenceAfterAudio
                + " jitterUnderruns=" + jitter.underruns() + " jitterTrims=" + jitter.trims()
                + " writerMaxLoopGapMs=" + maxLoopGapMs + " writerLateLoops(>45ms)=" + lateLoops
                + " trackUnderruns=" + track.getUnderrunCount()
                + (tap != null ? " dump=" + DEBUG_TAP_PATH + " (" + tap.dataBytes() / 1024 + " KiB)" : ""));
    }


    /** Blocking silence write that paces the idle loop at real time without touching counters. */
    private void writeIdleSilence(AudioTrack track, short[] silence) {
        if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) track.play();
        int written = track.write(silence, 0, silence.length, AudioTrack.WRITE_BLOCKING);
        if (written < 0) throw new IllegalStateException("AudioTrack.write (idle silence) returned " + written);
        if (written == 0) SystemClock.sleep(PCM_QUEUE_POLL_MS);
    }

    /**
     * Diagnostic A/B source. Calls the same writePcm() entry point LibrePods uses, with the
     * same shape as the AAC-ELD decoder output, but only while Android reports a session
     * routed to our Remote Submix and only after SYNTHETIC_STARTUP_DELAY_MS (a stand-in for
     * the AirPods mic-start latency). Runs on its own thread so it cannot block routing.
     */
    private void syntheticFeedLoop() {
        final Thread self = Thread.currentThread();
        final long startedMs = SystemClock.uptimeMillis();
        final double step = TWO_PI * TONE_HZ / SYNTHETIC_SAMPLE_RATE;
        double phase = 0.0;
        boolean wasRouted = false;
        long nextBurstMs = 0L;
        try {
            while (running && syntheticSource && syntheticThread == self) {
                long now = SystemClock.uptimeMillis();
                if (now - startedMs > SYNTHETIC_MAX_RUN_MS) {
                    Log.w(TAG, "Synthetic A/B timed out; stopping and restoring routes");
                    new Thread(() -> stopAutoRouting(), "MicRouter-SyntheticTimeout").start();
                    return;
                }
                if (routedSessionCount <= 0) {
                    wasRouted = false;
                    SystemClock.sleep(5L);
                    continue;
                }
                if (!wasRouted) {
                    wasRouted = true;
                    nextBurstMs = now + SYNTHETIC_STARTUP_DELAY_MS;
                    Log.i(TAG, "Synthetic source: route detected; first PCM burst in "
                            + SYNTHETIC_STARTUP_DELAY_MS + " ms");
                }
                if (now < nextBurstMs) {
                    SystemClock.sleep(Math.max(1L, Math.min(5L, nextBurstMs - now)));
                    continue;
                }
                for (int chunk = 0; chunk < SYNTHETIC_CHUNKS_PER_BURST; chunk++) {
                    byte[] pcm = new byte[SYNTHETIC_FRAMES_PER_CHUNK * 2];
                    for (int i = 0; i < SYNTHETIC_FRAMES_PER_CHUNK; i++) {
                        short sample = (short) Math.round(Math.sin(phase) * SYNTHETIC_AMPLITUDE);
                        phase += step;
                        if (phase >= TWO_PI) phase -= TWO_PI;
                        pcm[2 * i] = (byte) (sample & 0xFF);
                        pcm[2 * i + 1] = (byte) ((sample >> 8) & 0xFF);
                    }
                    writePcm(pcm, SYNTHETIC_SAMPLE_RATE, 1);
                }
                nextBurstMs += SYNTHETIC_BURST_INTERVAL_MS;
                if (nextBurstMs < now - 100L) nextBurstMs = now + SYNTHETIC_BURST_INTERVAL_MS; // resync after a stall
            }
        } catch (Throwable error) {
            lastError = "synthetic source: " + rootCause(error);
            Log.e(TAG, "Synthetic source stopped", error);
        }
    }

    /** Non-blocking check (findRemoteSubmixInput() sleeps and retries; this must not). */
    private boolean isRemoteSubmixEnumerated() {
        AudioManager manager = audioManager;
        String registration = mixRegistration;
        if (manager == null || registration == null) return false;
        try {
            for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (device.getType() == AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                        && registration.equals(device.getAddress())) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Current preferred input devices for a capture preset, as "[type=25,addr=...;...]". */
    private String describePreferredDevices(int source) {
        AudioManager manager = audioManager;
        if (manager == null) return "unavailable";
        try {
            Class<?> attributesClass = Class.forName("android.media.AudioDeviceAttributes");
            List<?> devices = (List<?>) AudioManager.class
                    .getMethod("getPreferredDevicesForCapturePreset", int.class)
                    .invoke(manager, source);
            if (devices == null || devices.isEmpty()) return "[]";
            Method getType = attributesClass.getMethod("getType");
            Method getAddress = attributesClass.getMethod("getAddress");
            StringBuilder builder = new StringBuilder("[");
            for (Object device : devices) {
                if (builder.length() > 1) builder.append(';');
                builder.append("type=").append(getType.invoke(device))
                        .append(",addr=").append(getAddress.invoke(device));
            }
            return builder.append(']').toString();
        } catch (Throwable error) {
            return "error:" + rootCause(error).getClass().getSimpleName();
        }
    }

    private int writeTrack(AudioTrack track, short[] samples) {
        int offset = 0;
        int zeroWrites = 0;
        while (offset < samples.length && running) {
            int written = track.write(samples, offset, samples.length - offset, AudioTrack.WRITE_BLOCKING);
            lastWriteResult = written;
            if (written < 0) throw new IllegalStateException("AudioTrack.write returned " + written);
            if (written == 0) {
                if (++zeroWrites > 20) throw new IllegalStateException("AudioTrack.write made no progress");
                SystemClock.sleep(1);
                continue;
            }
            zeroWrites = 0;
            offset += written;
            framesWritten.addAndGet(written / 2L);
        }
        return offset;
    }

    /** PCM16 LE (mono or stereo) to mono samples. */
    private static short[] toMono(byte[] pcm, int channels) {
        int frames = pcm.length / (2 * channels);
        ByteBuffer input = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        short[] mono = new short[frames];
        for (int i = 0; i < frames; i++) {
            int sample = input.getShort();
            if (channels == 2) sample = (sample + input.getShort()) / 2;
            mono[i] = (short) sample;
        }
        return mono;
    }


    private void resetResampler() {
        synchronized (pcmLock) {
            if (resampler != null) resampler.reset();
            agc.reset();
        }
    }

    private void stopCaptureMonitor() {
        if (audioManager != null && recordingCallback != null) {
            try { audioManager.unregisterAudioRecordingCallback(recordingCallback); }
            catch (Throwable error) { Log.w(TAG, "unregisterAudioRecordingCallback failed", error); }
        }
        recordingCallback = null;
        if (captureMonitorThread != null) {
            captureMonitorThread.quitSafely();
            try { captureMonitorThread.join(500); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
        captureMonitorThread = null;
        captureMonitorHandler = null;
        activeSessionCount = 0;
        routedSessionCount = 0;
        lastCaptureDetails = "no recording sessions";
        jitter.reset();
        resetResampler();
    }

    private void stopInternal() {
        if ("AUTO".equals(mode)) {
            Log.i(TAG, "AUTO PCM totals: chunks=" + pcmChunksReceived.get()
                    + " bytes=" + pcmBytesReceived.get() + " framesWritten=" + framesWritten.get());
        }
        autoRoutingEnabled = false;
        notifyCaptureState();
        stopCaptureMonitor();
        running = false;
        syntheticSource = false;
        idleSilence = false;
        syntheticThread = null;
        AudioTrack track = injector;
        Thread thread = writerThread;
        if (track != null) {
            try { if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) track.stop(); }
            catch (Throwable error) { Log.w(TAG, "AudioTrack stop failed", error); }
        }
        if (thread != null && thread != Thread.currentThread()) {
            try { thread.join(700); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
        if (track != null) {
            try { track.release(); } catch (Throwable error) { Log.w(TAG, "AudioTrack release failed", error); }
        }
        injector = null;
        writerThread = null;
        restorePreferredCaptureDevices();

        if (audioPolicy != null && audioManager != null) {
            try {
                Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                try {
                    AudioManager.class.getMethod("unregisterAudioPolicy", policyClass)
                            .invoke(audioManager, audioPolicy);
                } catch (NoSuchMethodException oldApi) {
                    AudioManager.class.getMethod("unregisterAudioPolicyAsync", policyClass)
                            .invoke(audioManager, audioPolicy);
                }
            } catch (Throwable error) {
                Log.w(TAG, "AudioPolicy unregister failed", error);
                if (lastError == null || "none".equals(lastError)) lastError = "unregister: " + rootCause(error);
            }
        }
        audioPolicy = null;
        audioMix = null;
        audioManager = null;
        audioContext = null;
        mixRegistration = null;
        mode = "IDLE";
        activeSources = "none";
        routeResults = "none";
    }

    private String getStatusInternal() {
        int uid = Process.myUid();
        String permission = "unknown";
        if (context != null) {
            int granted = context.checkPermission(MODIFY_AUDIO_ROUTING, Process.myPid(), uid);
            permission = granted == PackageManager.PERMISSION_GRANTED ? "granted" : "denied";
        }
        String trackState = injector == null ? "none" : String.valueOf(injector.getState());
        String audioPackage = audioContext == null ? "none" : audioContext.getPackageName();
        return "uid=" + uid
                + "; pid=" + Process.myPid()
                + "; MODIFY_AUDIO_ROUTING=" + permission
                + "; audioAttributionPackage=" + audioPackage
                + "; policyRegistered=" + (audioPolicy != null)
                + "; injectorState=" + trackState
                + "; mode=" + mode
                + "; autoRoutingEnabled=" + autoRoutingEnabled
                + "; synthetic=" + syntheticSource
                + "; idleSilence=" + idleSilence
                + "; sources=" + activeSources
                + "; preferredRoutes=" + routeResults
                + "; activeSessions=" + activeSessionCount
                + "; routedSessions=" + routedSessionCount
                + "; captureDetails=" + lastCaptureDetails
                + "; framesWritten=" + framesWritten.get()
                + "; pcmChunksReceived=" + pcmChunksReceived.get()
                + "; pcmBytesReceived=" + pcmBytesReceived.get()
                + "; jitterFillMs=" + (jitter.fillFrames() * 1000L / SAMPLE_RATE)
                + "; jitterUnderruns=" + jitter.underruns()
                + "; jitterTrims=" + jitter.trims()
                + "; jitterOverflowFrames=" + jitter.overflowFrames()
                + "; agcGain=" + agc.gain()
                + "; lastWriteResult=" + lastWriteResult
                + "; lastError=" + lastError;
    }

    private void resetCounters() {
        framesWritten.set(0);
        pcmChunksReceived.set(0);
        pcmBytesReceived.set(0);
        pcmChunksDropped.set(0);
        jitter.resetCounters();
        lastWriteResult = 0;
        lastError = "none";
    }

    private static int[] allCaptureSources(boolean telephony) {
        if (!telephony) return Arrays.copyOf(COMMON_CAPTURE_SOURCES, COMMON_CAPTURE_SOURCES.length);
        int[] all = Arrays.copyOf(COMMON_CAPTURE_SOURCES,
                COMMON_CAPTURE_SOURCES.length + TELEPHONY_CAPTURE_SOURCES.length);
        System.arraycopy(TELEPHONY_CAPTURE_SOURCES, 0, all,
                COMMON_CAPTURE_SOURCES.length, TELEPHONY_CAPTURE_SOURCES.length);
        return all;
    }

    private static String describeSources(int[] sources) {
        StringBuilder builder = new StringBuilder();
        for (int source : sources) {
            if (builder.length() > 0) builder.append(',');
            builder.append(sourceName(source));
        }
        return builder.toString();
    }

    private static String sourceName(int source) {
        switch (source) {
            case SOURCE_DEFAULT: return "DEFAULT";
            case SOURCE_MIC: return "MIC";
            case SOURCE_VOICE_UPLINK: return "VOICE_UPLINK";
            case SOURCE_VOICE_DOWNLINK: return "VOICE_DOWNLINK";
            case SOURCE_VOICE_CALL: return "VOICE_CALL";
            case SOURCE_CAMCORDER: return "CAMCORDER";
            case SOURCE_VOICE_RECOGNITION: return "VOICE_RECOGNITION";
            case SOURCE_VOICE_COMMUNICATION: return "VOICE_COMMUNICATION";
            case SOURCE_UNPROCESSED: return "UNPROCESSED";
            case SOURCE_VOICE_PERFORMANCE: return "VOICE_PERFORMANCE";
            default: return String.format(Locale.ROOT, "source-%d", source);
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current;
    }
}

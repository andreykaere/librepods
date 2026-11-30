# Shizuku Mic Router v0.6.0

Shizuku Mic Router keeps a Remote Submix recorder policy available and redirects supported Android capture presets to that virtual input. In automatic mode it watches system recording configurations and accepts decoded AirPods PCM from LibrePods only while at least one recording session is actually routed to this mix.

This is an ADB/Shizuku shell implementation. It rejects root mode and requires `MODIFY_AUDIO_ROUTING` to be granted to the shell process. No root or system-app installation is used.

## What's new in v0.6

- Preserves the working v0.4.3 shell `AttributionSource` and `AudioTrack.Builder.setContext()` implementation.
- Creates the AudioPolicy recorder mix and a continuously running 48 kHz stereo injector.
- **New: sets Android's preferred input device for each capture preset** to the registered Remote Submix input using the hidden/System `AudioManager.setPreferredDeviceForCapturePreset()` API by reflection. This specifically targets the failure seen in the uploaded PixelOS dumps: Recorder's `AudioRecord` was still attached to `AUDIO_DEVICE_IN_BUILTIN_MIC` even though the `MIX_TYPE_RECORDERS` mix and injector were registered.
- Registers `AudioManager.AudioRecordingCallback` from shell UID 2000, which on Android 16 should receive full recording configuration details due `MODIFY_AUDIO_ROUTING`.
- Reports each active app, requested capture source, selected input device, active session count, and count of sessions actually routed to this mix.
- Provides an AIDL callback so LibrePods can start/stop its existing AAC-ELD receiver on demand.
- Accepts one-way PCM16 Binder chunks from LibrePods, resamples 64 kHz mono to 48 kHz, duplicates mono into the 48 kHz stereo Remote Submix format, and writes via a bounded queue.
- Keeps the injector writing silence while idle. The AirPods AACP mic is not started until Android reports an active session routed to this Remote Submix.
- Restores prior capture-preset preferred-device settings when stopped. If the last LibrePods Binder callback dies unexpectedly, the UserService stops routing and restores the previous settings.

## Build

Requirements:

- JDK 17+
- Android SDK Platform 35 and Build Tools
- Android Gradle Plugin 8.7.3
- Gradle 8.9
- Shizuku API 13.1.5 dependencies (resolved from Maven on first build)

Linux/macOS:

```bash
chmod +x build.sh
./build.sh assembleDebug
```

Windows PowerShell:

```powershell
.\build.ps1 assembleDebug
```

APK:

```text
app/build/outputs/apk/debug/app-debug.apk
```

You can also open this directory in Android Studio and build the `app` debug variant.

> This environment does not contain an Android SDK, so this source package has not been compiled or run here. Please build it locally and report any compiler errors before installing.

## Install and first test

1. Start Shizuku in **Wireless debugging / ADB mode**, not root/Sui mode.
2. Install the APK:

   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
3. Open Shizuku Mic Router, tap **Connect to Shizuku (ADB UID 2000)**, and grant this app Shizuku permission.
4. Verify the diagnostics show UID `2000` and `MODIFY_AUDIO_ROUTING=granted`.
5. Tap **Test 440 Hz — MIC only**.
6. Start a fresh recording in Google Recorder. The recording should contain a 440 Hz tone rather than the phone's room audio. This test now sets the system preferred `MIC` input device to the dynamic Remote Submix input before you start Recorder.
7. Tap **STOP test tone / restore previous routes**. Confirm that the phone microphone works again.
8. Once `MIC` is confirmed, test the **all common sources** tone with Telegram voice messages and a VoIP app.

If the test tone is still not heard in Recorder, collect:

```bash
adb logcat -c
# press the MIC-only test button, then start Recorder
adb logcat -d -v threadtime | grep -Eai 'MicRouter|AudioService|AudioPolicy|AudioPolicyManager|AudioFlinger|RecordActivityMonitor'
adb shell dumpsys media.audio_policy > mic-policy.txt
adb shell dumpsys audio > mic-audio.txt
```

In `dumpsys audio` / `dumpsys media.audio_policy`, Recorder should no longer show an active input patch from `AUDIO_DEVICE_IN_BUILTIN_MIC`. We want its active `AudioRecordingConfiguration` / `AudioRecord` to show the Remote Submix input whose address matches the registered `mixRegistration`.

## Automatic mode

Automatic routing is started by the **System-wide AirPods microphone** toggle in the patched LibrePods microphone settings. The Router requires a registered LibrePods PCM bridge listener and refuses to redirect apps to a silent virtual microphone if no PCM source is connected. The Router app itself provides the Shizuku connection, diagnostics, 440 Hz routing tests, and an emergency Stop/restore button.

- **apps + VoIP**: `DEFAULT`, `MIC`, `CAMCORDER`, `VOICE_RECOGNITION`, `VOICE_COMMUNICATION`, `UNPROCESSED`, and `VOICE_PERFORMANCE`.
- **include telephony sources (experimental)**: additionally attempts `VOICE_UPLINK`, `VOICE_DOWNLINK`, and `VOICE_CALL`.

`AudioRecordingCallback` sees all active apps; there is no app allowlist. It does not activate the AirPods mic based only on a generic “router connected” state. It starts the PCM path only after the actual input device reported by Android is the Remote Submix registered by this Router. If a client continues using the built-in mic, the status exposes that mismatch rather than claiming success.

When idle, the injector writes silence and the AirPods mic remains off. LibrePods bundles the matching AIDL client and UserService implementation in its own APK. This is required because Shizuku only loads UserService code owned by the requesting app's UID; the standalone Router APK cannot host LibrePods' UserService. The standalone APK remains useful for routing diagnostics and tone tests, but is not required for LibrePods integration.

## A/B diagnostic: AUTO routing without AirPods

Splits "the router's AUTO path" from "the AirPods side". Both buttons run the real AUTO code
(policy mix, preferred capture devices, recording callback, `writeAutoLoop`, prebuffer) but
PCM comes from an internal 440 Hz generator instead of LibrePods. The generator only runs
while Android reports a session routed to the Remote Submix, after a 150 ms delay that stands
in for AirPods mic-start latency, and auto-stops after 10 minutes.

1. In LibrePods, switch OFF *System-wide AirPods microphone*.
2. Press one of the two **A/B** buttons.
3. Record a Telegram voice message and play it back. Tone = routed; room sound = phone mic.
4. `adb logcat -d | grep -E 'MicRouter'` and look for `Unrouted session`, `Reapplied MIC`,
   `Synthetic source`, `Starting RemoteSubmix playback`.

The two buttons differ only in idle behavior: the first pauses the injector AudioTrack while
no app is routed (current code); the second keeps it running with silence (what this README
describes above). `REAL_AUTO_KEEP_INJECTOR_RUNNING_WHEN_IDLE` in `MicRouterUserService` makes
the same choice for the real LibrePods-fed path.

## Routing coverage and limitations

Supported application sources include `MIC`, `CAMCORDER`, `VOICE_RECOGNITION`, `VOICE_COMMUNICATION`, `UNPROCESSED`, and `VOICE_PERFORMANCE`. This covers common recorders, camera apps, Telegram voice messages, Telegram/WhatsApp/Discord/Zoom VoIP audio paths when they request the normal communication capture source, and other apps using those presets.

The extra `VOICE_CALL`, `VOICE_UPLINK`, and `VOICE_DOWNLINK` routes are experimental. Android telephony, carrier policy, modem/audio HAL routing, privileged capture restrictions, or an app's explicit `AudioRecord.setPreferredDevice()` may prevent an override. The project does not claim that every cellular call or protected capture path can be replaced on every ROM. It also does not disable HFP/SCO or force call playback to A2DP; those are separate changes.

AIDL stream details:

- LibrePods sends decoder output as PCM16 little-endian, 64 kHz, mono.
- Router resamples to 48 kHz and duplicates mono to stereo only at the Remote Submix AudioTrack boundary.
- PCM IPC is one-way Binder with a bounded 24-chunk queue. Older queued chunks are dropped if the consumer falls behind so latency does not grow without bound.
- `framesWritten` includes silence frames; `pcmChunksReceived` / `pcmBytesReceived` show incoming AAC-ELD decoded PCM.

## ADB permission check

```bash
adb shell dumpsys package check-permission android.permission.MODIFY_AUDIO_ROUTING com.android.shell
```

Expected: `granted`.

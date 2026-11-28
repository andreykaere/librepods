# AOSP / Shizuku references

The router combines three framework contracts. These references describe Android behavior; they do not prove that every vendor ROM implements every route identically.

1. `AudioPolicy` and `AudioMixingRule` support `MIX_ROLE_INJECTOR`, loopback Remote Submix routing, and capture-preset matching:
   https://android.googlesource.com/platform/frameworks/base/+/master/media/java/android/media/audiopolicy/AudioPolicy.java
   https://android.googlesource.com/platform/frameworks/base/+/master/media/java/android/media/audiopolicy/AudioMixingRule.java

2. Android's system `AudioManager.setPreferredDeviceForCapturePreset()` / `getPreferredDevicesForCapturePreset()` APIs use `AudioDeviceAttributes` to set the preferred input device for a capture preset. The Router accesses these hidden/System APIs reflectively from the Shizuku shell process:
   https://android.googlesource.com/platform/frameworks/base/+/master/media/java/android/media/AudioManager.java
   https://android.googlesource.com/platform/frameworks/base/+/master/media/java/android/media/AudioDeviceAttributes.java

3. `AudioService.registerRecordingCallback()` and `getActiveRecordingConfigurations()` pass full recording configurations to privileged callers with `MODIFY_AUDIO_ROUTING`:
   https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/audio/AudioService.java

4. AOSP audio policy routes matching capture-preset `MIX_TYPE_RECORDERS` mixes through `AUDIO_DEVICE_IN_REMOTE_SUBMIX`:
   https://android.googlesource.com/platform/frameworks/av/+/master/services/audiopolicy/common/managerdefinitions/src/AudioPolicyMix.cpp

5. Shizuku UserService documents the ADB shell identity, Context constructor, and daemon lifecycle:
   https://github.com/RikkaApps/Shizuku-API

The Router additionally relies on the tested PixelOS-specific conditions from the user's previous runs: Shizuku UserService UID 2000, `MODIFY_AUDIO_ROUTING=granted`, a registered loopback policy mix, and successful shell-attributed 48 kHz stereo `AudioTrack` injection.

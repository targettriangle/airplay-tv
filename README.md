# airplay-tv

An AirPlay receiver for Android TV. iPhones, iPads and Macs can mirror their screen to the TV
and play audio to it, as they would to an Apple TV.

The protocol work is done natively by UxPlay's AirPlay core (`native/uxplay`, GPLv3): mDNS
advertising, pairing, FairPlay, and stream decryption. The app decodes the result with Android's
own hardware decoders:

| Stream | Decoded by |
| --- | --- |
| Screen mirroring, H.264 (H.265 supported, off by default) | `MediaCodec` → `SurfaceView` |
| Mirroring audio, AAC-ELD; AAC-LC | `MediaCodec` → `AudioTrack` |
| Music (audio-only AirPlay), ALAC | native ALAC decoder → `AudioTrack` |

The receiver runs while the app is open on the TV. It is advertised under the TV's device
name.

Not supported: DRM-protected video (Apple TV+, Netflix and others), AirPlay "video casting"
of URLs (UxPlay's HLS mode), and AirPlay 2 multi-room audio.

## Build

The build runs in Docker (JDK 17, Android SDK 34, NDK r27). Nothing needs installing on the host.

```sh
scripts/docker-build.sh scripts/build-openssl.sh   # once: static libcrypto for both ARM ABIs (~1 min)
scripts/docker-build.sh ./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

Every build is signed with `keystore/sideload.keystore` (password `android`), so a new APK
installs over an old one. That key only works for sideloading. A Play Store release would need its own private key.

## Install on a TV

On the TV: Settings → Device Preferences → About → press Build seven times. Then Developer options → USB debugging / network debugging on.

```sh
adb connect <tv-ip>:5555        # accept the prompt on the TV
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **AirPlay Receiver** from the TV's app list. On the iPhone: Control Center → Screen
Mirroring → pick the TV.

Logs: `adb logcat -s AirPlayTV AirPlayNative UxPlay VideoDecoder AudioPlayer`

## Layout

- `app/src/main/cpp/jni_bridge.c`: starts and stops the receiver and forwards UxPlay callbacks to Kotlin.
- `app/src/main/java/.../MainActivity.kt`: UI and receiver lifecycle.
- `VideoDecoder.kt`, `AudioPlayer.kt`, `Nal.kt`: decoding.
- `native/uxplay`: UxPlay `lib/` (see `ANDROID_PATCHES.md` for local changes).
- `native/libplist`: libplist 2.7.0. `native/alac`: ALAC decoder from shairport-sync.

## License

GPLv3 (inherited from UxPlay), see `LICENSE`.

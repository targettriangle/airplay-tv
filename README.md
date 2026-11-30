# Mirror Receiver for Android TV

Turns an Android TV into a screen-mirroring receiver for iPhone, iPad and Mac. It uses the
AirPlay protocol, so devices find the TV in **Control Center → Screen Mirroring**, the same
way they find an Apple TV. It does not need an app on the sending device.

*AirPlay, iPhone, iPad and Mac are trademarks of Apple Inc. This project is not affiliated
with or endorsed by Apple.*

## What it does

- **Screen mirroring** from iPhone, iPad and Mac (H.264; H.265 optional), up to 1080p60, with sound.
- **Audio** sent from any app (Music, Podcasts, YouTube sound, …), kept in sync with
  the sender's own picture, with title, artist and cover art.
- **Video casting** from the AirPlay button in YouTube and other video apps. The video plays
  on the TV while the phone works as the remote.
- **Runs in the background.** It starts with the TV and opens by itself when mirroring
  begins, waking the TV from its screensaver. It closes again when mirroring stops, and
  Back on the remote ends a session.
- **Optional pairing code.** New devices must type a code shown on the TV. Each device is
  asked only once.
- **Settings:** receiver name, pairing code, 720p/1080p, H.265, video casting.

Not supported: DRM-protected video (Apple TV+, Netflix, …) and AirPlay 2 multi-room audio.

## Install

**F-Droid:** add our repository to the F-Droid app (or Droid-ify, Neo Store) and install
*Mirror Receiver* from it; updates then arrive automatically:

```
https://targettriangle.github.io/airplay-tv/fdroid/repo?fingerprint=17036622542E4D7F10FB9DBE851D80A42E002BC3EC2BF713BB26D1257E42DBE5
```

**Manually:** download `mirror-receiver-<version>.apk` from [Releases](../../releases) and sideload it,
for example with `adb install mirror-receiver-<version>.apk`. On the TV, enable
*Developer options → USB/network debugging* first, then run `adb connect <tv-ip>:5555`.

So that it can open by itself when mirroring starts, allow **Display over other apps** for
it. The app's Settings screen links there. Some TVs have no screen for that permission;
on those, run this once:

```sh
adb shell appops set com.targettriangle.airplaytv SYSTEM_ALERT_WINDOW allow
```

## How it works

UxPlay's AirPlay core (`native/uxplay`, C) does the protocol work: mDNS advertising, pairing,
FairPlay, and stream decryption. A JNI bridge (`app/src/main/cpp/jni_bridge.c`) hands the
streams to the Kotlin app:

| Stream | Played by |
| --- | --- |
| Mirroring video (H.264/H.265) | `MediaCodec` → `SurfaceView`, one frame per display refresh |
| Mirroring audio (AAC-ELD) | `MediaCodec` → `AudioTrack`, paced with the video |
| Audio-only AirPlay (ALAC) | native ALAC decoder → `AudioTrack`, at the time the sender asks for |
| Video casting (HLS) | Media3 ExoPlayer, served by the receiver itself |

`ReceiverService` is a foreground service that keeps the TV advertised. `MainActivity`
shows mirroring, `PlayerActivity` shows casts, and `SettingsActivity` holds the settings.

## Build

Everything builds in Docker (JDK 17, Android SDK 36, NDK r27), so you don't need to
install anything on the host:

```sh
scripts/docker-build.sh scripts/build-openssl.sh   # once: static libcrypto for both ARM ABIs (~1 min)
scripts/docker-build.sh ./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

Debug builds are signed with `keystore/sideload.keystore`, which is public on purpose so that
any machine's debug build installs over another's. Never use it for anything you distribute.

Logs: `adb logcat -s AirPlayService AirPlayNative UxPlay VideoDecoder AudioPlayer AirPlayCast`

## Releases

Releases use calendar versions: `YYYY.MM.N`, counted per month. The tag is the version
itself, with no `v` prefix. Before tagging, set `versionName` and `versionCode` in
`app/build.gradle.kts` (`2026.11.2` → `20261102`) and add
`fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (plain ASCII, max 500 bytes).

When a release is published on GitHub, `.github/workflows/release.yml` checks the tag against
that version, builds the APK and the Play Store bundle (AAB) on the organisation's self-hosted
runners, signs both with the release key from the repository secrets and attaches them,
together with `SHA256SUMS`, to the release. It then adds the APK to our F-Droid repository
(`scripts/fdroid-repo.sh`, served from the `gh-pages` branch; the newest three versions are
kept), signing the index with the repository key in `FDROID_KEYSTORE_BASE64`.

## F-Droid

`fastlane/` holds the store listing (descriptions, icon, banners, screenshots, changelogs)
that F-Droid and other stores read. `fdroid/fdroiddata.yml` is the build recipe for the
official F-Droid repository: it builds from the release tag with the NDK and
`scripts/build-openssl.sh` and deletes the committed sideload key first. Without the release
key environment variables, `assembleRelease` produces an unsigned APK, as F-Droid expects.

## Google Play

The build meets Play's technical requirements: it targets API 36, has 16 KB page-aligned
native libraries, provides an AAB, and has a TV banner and a leanback launcher entry.
Before submitting:

- Enrol in Play App Signing and upload the AAB. The key in `RELEASE_KEYSTORE_BASE64` then
  works as the upload key.
- Fill in the foreground-service declaration (`connectedDevice`: the service stays
  discoverable to devices on the local network) and the data-safety form (no data collected).
- Use [PRIVACY.md](PRIVACY.md) as the privacy policy.
- Two risks: Apple holds the "AirPlay" trademark, so keep it out of the app name and use
  it only to describe compatibility. And the FairPlay handshake code (`native/uxplay/playfair`)
  comes from reverse engineering. Apps built the same way have been on Play for years, but
  Apple could still send a takedown notice.

## License

GPLv3, inherited from UxPlay; see `LICENSE`. Third-party code: UxPlay `lib/` (GPLv3),
libplist (LGPL-2.1), the ALAC decoder from shairport-sync (MIT-style), and OpenSSL
(Apache-2.0, built from source by `scripts/build-openssl.sh`).

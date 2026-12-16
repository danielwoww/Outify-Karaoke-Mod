# Outify Karaoke Mod: technical details

Outify Karaoke Mod is a fork of [iTomKo/Outify](https://github.com/iTomKo/Outify) (based on **Outify 2.1.0**), by way of
[Outify Nightcore Mod](https://github.com/danielwoww/Outify-Nightcore-Mod): its playback fixes are here, its speed slider
isn't.

## Karaoke

1. librespot decodes up to 12 seconds ahead. `rust/librespot-ffi/src/playback.rs` puts its events in exact order with the
   audio, and `KaraokeStream` keeps both.
2. `VoiceRemover` takes 5.9 seconds at a time. Kim Vocal 2 finds all the voices, and KARA 2 splits those into lead and
   backing vocals. They run on the GPU through LiteRT. If both are too much for a phone, it uses only KARA 2, on the GPU or
   else on the CPU, and the backing vocals can't be removed.
3. The song, the version without lead vocal and the one without any voice are mixed when they're played, so the slider and
   the backing vocals button work at once.
4. The models stay ready for 5 minutes after the music stops, and are then cleared from memory. Music that was already
   worked on is kept, so playing again starts at once while they load.
5. The lyrics, title and progress bar follow what's heard, not librespot. *Next*, *Previous* and seeking take into account
   that librespot can already be in the next track.

The debug app has a speed test with its own icon, and `PlaybackTestActivity` runs playback without Spotify.

## Playback fixes

### Reliable playback on this phone
librespot ignores every command except Activate/Transfer while another Spotify Connect
device (PC, speaker, web player) is the active device:

```
SpircCommand::... will be ignored while Not Active
```

Smart transfer deliberately doesn't take over on startup when another device is active,
so tapping a song used to do nothing until Outify was picked manually under *Playback
devices*. In `core/spirc/SpircWrapper.kt`:
- `makeThisDeviceActive()` sends `Activate` before every user-started playback (`load`,
  `shuffleLoad`, `localLoad`, `setQueue`). It's always sent, because the active-device flag
  can be stale, and librespot ignores it when already active.
- `takeOverIfInactive()` transfers the Connect session (track, queue, position) here before
  play / next / previous / seek. Without it those commands were ignored, and the native
  command watchdog restarted the whole runtime after 30 s, interrupting playback.
- Since upstream 2.1.0 both only run on the local branch: when the Connect state says
  another device owns playback, upstream's `routeRemote()` / `dispatchPlaybackLoad()` send
  the command to that device instead, and never fall back to taking over.

### Fix: ANR kill while waiting for playback
`PlaybackService` used to be started with `startForegroundService()`. Media3 only calls
`startForeground()` once audio actually plays. If playback never started (for example, no
device selected), Android killed the app:

```
ANR in cc.tomko.outify
Reason: Context.startForegroundService() did not then call Service.startForeground()
```

The service is now started with a plain `startService()` while the app is visible. Only if
Android refuses that (background start) is `startForegroundService()` used. In that case
`PlaybackService.onStartCommand` satisfies it immediately with a short-lived placeholder
notification. If Android 12+ refuses the foreground start as well, the error is caught
instead of crashing.

### Fix: random playback stops
`PlaybackService` requested audio focus on its own, next to `Player`'s Media3
`AudioFocusManager`. Android tracks focus per listener, even within one app. When the
service was created while audio was already playing (e.g. playback transferred from another
device, or the service recreated), the player received `AUDIOFOCUS_LOSS` and paused. The
service no longer requests focus, and `Player` handles it alone.

### Fix: one Connect device ID
Every session rebuild used to create a new random Connect device ID, so Spotify's device
list filled up with stale "Outify" entries. `rust/librespot-ffi/src/session.rs` now creates
the ID once, stores it in the app's files dir and reuses it for every session.

### Fix: taking playback over from another device
When another device (e.g. the Spotify app) hands playback to Outify, the native player
activates before the Dealer cluster update reaches the device roster. The app kept treating
the old device as active, muted local output and sent song taps to it. The FFI layer now
tracks native activation per runtime and reports this device as active until the roster
catches up, and `SpircController` waits up to 3 s for that snapshot instead of checking once.

### Fix: "Play next" jumped back
*Play next* ("Inserted to queue") passed the inserted track to `setQueue` as the playing
track. librespot's `handle_set_queue` then set the current track again and seeked to its
wall-clock position estimate, which lags the real position above 1x (the player only
corrects it when playback falls behind), so the song stalled and jumped back a few seconds.
`SpircWrapper.playNext()` now passes no playing track, so only the upcoming tracks are
replaced. Trade-off: librespot clears its previous-tracks history on that path, so
*previous* restarts the current song after an insert. The full fix belongs in librespot and
was reported as [iTomKo/Outify#60](https://github.com/iTomKo/Outify/issues/60).

### Fix: playback stopped after the autoplay songs
After an album or playlist ends, autoplay plays a batch of similar songs and fetches the
next batch when they run low. librespot added that batch to the album's list, which playback
had already left, so once the first batch (about 50 songs) was used up playback stopped and
jumped back to the first autoplay song, paused. librespot now adds it to the autoplay list
(`connect/src/state/context.rs`, `connect/src/context_resolver.rs`). This is a librespot
change, so the `rust/deps/librespot` submodule points at
[danielwoww/librespot](https://github.com/danielwoww/librespot)
(branch `fix/autoplay-append-to-autoplay-context`) until
[iTomKo/librespot#4](https://github.com/iTomKo/librespot/pull/4) is merged.

### What's upstream
The default-device activation and the ANR fix were contributed back and merged as
[iTomKo/Outify#50](https://github.com/iTomKo/Outify/pull/50). The "Play next" bug is
reported as [iTomKo/Outify#60](https://github.com/iTomKo/Outify/issues/60). The other fixes
(audio focus, transport-control takeover, always-activate, background-start crash, Connect
device ID, takeover from another device) are currently fork-only. The autoplay fix is
proposed as [iTomKo/librespot#4](https://github.com/iTomKo/librespot/pull/4).

## Building on Windows

Prerequisites:
- JDK 17 (e.g. Eclipse Adoptium Temurin 17)
- Android SDK with NDK 29.x (Android Studio's SDK manager)
- Visual Studio 2022 with the C++ workload (MSVC linker, needed by Rust build scripts)
- Rust via rustup (`winget install Rustlang.Rustup`). The toolchain version and Android
  targets are pinned in `rust/rust-toolchain.toml` and installed automatically.
- `cargo install cargo-ndk`

### 1. Clone
```bash
git clone --recurse-submodules https://github.com/danielwoww/Outify-Karaoke-Mod
cd Outify-Karaoke-Mod
```

### 2. Spotify credentials
Copy `keystore.properties.example` to `keystore.properties` and fill in your Spotify app's
client ID and secret (see [CONTRIBUTING.md](./CONTRIBUTING.md)). This file is gitignored,
so never commit it. The values are compiled into the APK.

### 3. Build the native librespot library
From Git Bash:
```bash
export ANDROID_NDK_HOME="$LOCALAPPDATA/Android/Sdk/ndk/<29.x version>"
cd rust/librespot-ffi
cargo ndk -t arm64-v8a -t armeabi-v7a --platform 21 -o ../../app/src/main/jniLibs build --release
cd ../..
```
This produces `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a}/liblibrespot_ffi.so`. Rebuild
it whenever the Rust code or the `rust/deps/librespot` submodule changes (e.g. after
merging upstream).

> `build-librespot.ps1` does the same, but under Windows PowerShell 5.1 it aborts on
> cargo's normal progress output (`$ErrorActionPreference = "Stop"` treats stderr as an
> error). Use the command above or PowerShell 7.

**Non-ASCII Windows user name:** if your user folder contains characters like `ë`, linking
fails with `ld.lld: error: cannot open C:/Users/...` for `crtbegin_so.o`, the Rust standard
library and `-lc` / `-llog`. Pointing the environment at ASCII junctions isn't enough,
because `rustc` and the NDK's `clang` resolve junctions back to the real path. Create the
junctions once (from `cmd`), then pass both sysroots explicitly:
```bat
mklink /J C:\asdk "%LOCALAPPDATA%\Android\Sdk"
mklink /J C:\rustup-ascii "%USERPROFILE%\.rustup"
```
```bash
T="C:/rustup-ascii/toolchains/<toolchain, e.g. 1.97.1-x86_64-pc-windows-msvc>"
N="C:/asdk/ndk/<29.x version>/toolchains/llvm/prebuilt/windows-x86_64"
F="--sysroot=$T -Clink-arg=--sysroot=$N/sysroot -Clink-arg=-resource-dir=$N/lib/clang/<clang version, e.g. 20>"
export RUSTUP_HOME="C:/rustup-ascii" ANDROID_SDK_ROOT="C:/asdk" ANDROID_HOME="C:/asdk" \
  ANDROID_NDK_HOME="C:/asdk/ndk/<29.x version>" ANDROID_NDK_ROOT="C:/asdk/ndk/<29.x version>" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="$F" \
  CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="$F"
cd rust/librespot-ffi
cargo ndk -t arm64-v8a -t armeabi-v7a --platform 21 -o ../../app/src/main/jniLibs build --release
```

### 4. Build the APK
```bash
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-17.<version>-hotspot"
./gradlew assembleDebug
```
APKs land in `app/build/outputs/apk/debug/` (`arm64-v8a` for most phones, plus
`armeabi-v7a` and `universal`).

If Gradle fails with `java.io.IOException: Unable to establish loopback connection`, the
JDK can't create its local socket in your temp folder (this happens with non-ASCII
characters in the Windows user name). Point it at an ASCII path:
```bash
mkdir -p .gradle/tmp
export JAVA_TOOL_OPTIONS="-Djdk.net.unixdomain.tmpdir=$(pwd -W)/.gradle/tmp"
```
With such a user name, `./gradlew testDebugUnitTest` may also fail with
`Could not find or load main class worker.org.gradle.process.internal.worker.GradleWorkerMain`.
The test worker fails to start, so no tests run. The tests themselves haven't failed, and
the app build isn't affected.

`gradle.properties` sets `org.gradle.java.installations.auto-download=false`, so Gradle
uses your installed JDK 17 instead of downloading toolchains.

### 5. Install
```bash
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```
Debug builds are signed with your local debug key (`~/.android/debug.keystore`). Keep using
the same PC/key, or Android will refuse to update over an existing install.

### 6. Release build
`./gradlew assembleRelease` builds minified APKs in `app/build/outputs/apk/release/`.
They are signed with a release key when these environment variables are set. Otherwise
they fall back to the debug key:

```bash
ANDROID_KEYSTORE_FILE=C:/path/to/release.jks
ANDROID_KEYSTORE_PASSWORD=...
ANDROID_KEY_ALIAS=...
ANDROID_KEY_PASSWORD=...
```

Keep these values in a file outside the repository and load it before building:
```bash
set -a; . /c/path/to/signing.env; set +a
./gradlew assembleRelease
```

Create a key once with
`keytool -genkeypair -keystore release.jks -storetype PKCS12 -alias outify -keyalg RSA -keysize 4096 -validity 10000`.
Back up the keystore and its password. Without them, later releases can't update existing
installs. APKs signed with a different key than the installed app (e.g. debug vs. release)
can't update it in place, so the app must be uninstalled first.

**Credentials in public releases:** the Spotify client ID and secret from
`keystore.properties` are compiled into the APK and can be extracted from it. If they are
ever misused, rotate the secret in the Spotify developer dashboard and rebuild.

### 7. Publishing a release
Tags follow `v<Outify version>-karaoke.<n>`, e.g. `v2.1.0-karaoke.1`, the same as the version in `app/build.gradle.kts`
(raise `modVersion` for each release). The app looks for updates in the latest release and compares both numbers.
```bash
git tag -a v2.1.0-karaoke.1 -m "..." && git push origin v2.1.0-karaoke.1
gh release create v2.1.0-karaoke.1 --title "..." --notes-file notes.md <apks> SHA256SUMS.txt
```

## Keeping up with upstream
```bash
git remote add upstream https://github.com/iTomKo/Outify   # once
git fetch --no-recurse-submodules upstream
git merge upstream/master
git submodule update --init rust/deps/librespot
```
Then rebuild the native library (step 3) and the APK. The native library must be built from
source: this fork changes `rust/librespot-ffi` (Connect device ID, takeover from another
device), so the library in upstream's official APK lacks those fixes. The
`rust/deps/librespot` submodule points at
[danielwoww/librespot](https://github.com/danielwoww/librespot): upstream's librespot plus the
autoplay fix ([iTomKo/librespot#4](https://github.com/iTomKo/librespot/pull/4)).

When upstream moves its librespot pointer, a merge conflicts on `rust/deps/librespot`. Rebase
the fix branch in `danielwoww/librespot` onto upstream's new librespot commit, push it, and
commit the rebased commit. Once #4 is merged upstream, point `.gitmodules` back at
`https://github.com/iTomKo/librespot` and take upstream's pointer. If the librespot commit
upstream points at isn't public yet (this happened with 2.1.0), the library can't be rebuilt
until it is.

Files to check when upstream changes them: `playback/AudioEngine.kt`, `playback/Player.kt`,
`core/spirc/SpircWrapper.kt`, `core/spirc/SpircController.kt`, `services/PlaybackService.kt`,
`ui/screens/player/PlaybackSpeedControl.kt`, and in `rust/librespot-ffi/src/`: `session.rs`,
`spirc.rs` and `remote_playback.rs`.

## License
Outify is licensed under [GPL-3.0](../LICENSE), and so is this fork. The full source of
every release is in this repository.

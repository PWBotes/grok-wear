# Grok Wear 0.9.1-pw

This personal Wear OS build merges upstream `maplenk/grok-wear` **v0.9.1** (`dab6db3`) and keeps only the PW enhancements that remain relevant and do not alter official defaults. Every setting defaults to official v0.9.1 behavior.

## Adopted or superseded upstream in v0.9.0 (removed from fork diff)

- **Raw microphones & automatic gain**: Upstream v0.9.0 adopted `MicSource` (`Call audio` / `Voice recognition` / `Plain mic`), `MicGain` (4×–12×), and the 400 ms speaker echo gate.
- **Speaker loudness boost**: Upstream added `+10 dB` `LoudnessEnhancer` on watch speaker with live audio output switching (`AudioRoute`).
- **Live in-call captions & Ambient Mode**: Upstream replaced the call screen with scrollable live captions (`CaptionPane`), dimmed Always-On calls (`AmbientCall`), and unlimited call length (10 min silence timeout).
- **App icon selector**: Upstream added **Settings → App icon** (`Face`, `White bubble`, `Orange bubble`), defaulting to the black-and-white Bot face.
- **Chat scroll anchoring & lazy HTTP**: Upstream added `BotPagerView`, `ChatScrollAnchor`, and lazy OkHttp startup.

> **Upgrading from `0.8.2-pw` on OPPO Watch X / OnePlus Watch 3:** Upstream `MicSource` maps `0 = Call audio, 1 = Voice recognition, 2 = Plain mic` (previously `0 = Auto, 1 = Call, 2 = Voice recognition`). After upgrading, open **Settings → Microphone** once to confirm **Voice recognition** is selected.

## Remaining PW additions (all official-compatible defaults)

- **Mic boost** (**Settings → Microphone → Mic boost**): `Auto` *(default, 4×–12× matching upstream)*, `High` (8×–20× for very quiet raw mics), or `Off` (1× pass-through).
- **Interrupt by voice** (**Settings → Microphone → Interrupt by voice**): `Off` *(default, preserves the 400 ms speaker echo gate)*. Turn on to keep raw mics live while the Bot speaks.
- **Voice volume** (**Settings → Voice volume**): `Loud` *(default, +10 dB matching upstream)*, `Max` (+15 dB), or `Normal` (0 dB). Applies to watch speaker only (never headsets) and falls back to software PCM limiting if `LoudnessEnhancer` is unavailable on the watch.
- **Keep screen on** (**Settings → Keep screen on**): `Off` *(default, preserves v0.9.0 dimmed `AmbientCall` Ambient Mode)*. Turn on to keep the call screen bright (`FLAG_KEEP_SCREEN_ON`) during active calls.
- **Mid-call raw-mic silence-collapse watchdog**: Invisible safeguard for raw mics only; if a previously active raw microphone drops to digital silence for 4 s while unmuted and not playing, `NativeAudio` restarts the recorder (up to 3 times) and lets the 1.5 s probe fall back to Call audio if silence persists.
- **Nonce-first chat matching (`ChatSync`)**: Preserves `clientNonce` on normalized user transcript rows so duplicate text messages (`"OK"`, `"Yes"`) match the right send, and preserves non-blank Bot name and avatar fields during partial live roster updates.

## On-watch updates (`grokwear.dev-env.online`)

- **Settings → Check for updates** (and the automatic daily check when **Update check** is on) checks `https://grokwear.dev-env.online/releases/latest.json` anonymously — no account, chat, token, or device identifiers are sent.
- Downloads are verified fail-closed before invoking Android's package installer:
  - HTTPS-only on `grokwear.dev-env.online` under `/releases/*.apk` with redirects disabled.
  - Bounded size (≤ 32 MiB) and exact 64-hex SHA-256 verification into `cacheDir/updates/`.
  - Pre-install archive check confirming `si.zya.grokwear`, non-downgrade `versionCode`, and matching signing certificate SHA-256 against the currently installed APK.
  - Launches via `FileProvider` (`ACTION_VIEW`) with `PackageInstaller.Session` fallback for Wear OS builds without an APK `ACTION_VIEW` handler.
- Upstream GitHub release checks (`UpdateCheck`) remain active as a text-only heads-up (`Official X.Y.Z is out`, with no QR code) whenever an official upstream release is ahead of this build, so you know when to merge and publish a new build to `grokwear.dev-env.online`.

## Building and publishing

- Package: `si.zya.grokwear` (`versionCode = 65`, `versionName = 0.9.1-pw2`).
- Build & verify with JDK 17 and Android SDK 37:
  ```bash
  ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
  ```
- Publish a signed release to `https://grokwear.dev-env.online`:
  ```bash
  ./scripts/publish-release.sh app/build/outputs/apk/release/app-release.apk "Changelog line 1" "Changelog line 2"
  ```
- Keep the same signing key (`keystore.properties` or `GROKWEAR_*` env vars, or consistent local key for personal builds) so on-watch upgrades pass signature verification.

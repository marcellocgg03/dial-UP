<div align="center">
  <img src="docs/screenshots/dialup-icon.svg" width="160" alt="DialUP icon" />

  <h1>DialUP for Android</h1>

  <p><strong>Cast YouTube and YouTube Music to UPnP/DLNA speakers, with only your phone.</strong></p>

  <p>
    <a href="https://github.com/marcellocgg03/dial-UP/actions/workflows/ci.yml"><img src="https://github.com/marcellocgg03/dial-UP/actions/workflows/ci.yml/badge.svg?branch=main" alt="CI status" /></a>
    <a href="https://github.com/marcellocgg03/dial-UP/releases/latest"><img src="https://img.shields.io/github/v/release/marcellocgg03/dial-UP?label=release" alt="Latest release" /></a>
    <a href="#requirements"><img src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&amp;logoColor=white" alt="Android 8.0 or newer" /></a>
    <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0--only-blue" alt="Licence: GPL-3.0-only" /></a>
  </p>

  <p>
    <a href="https://github.com/marcellocgg03/dial-UP/releases/latest"><img src="docs/badges/get-it-on-github.png" alt="Get it on GitHub" height="80" /></a>
  </p>

  <p>
    <a href="#features">Features</a> ·
    <a href="#install">Install</a> ·
    <a href="#playback-modes">Playback modes</a> ·
    <a href="#build-from-source">Build</a> ·
    <a href="CHANGELOG.md">Changelog</a> ·
    <a href="https://github.com/marcellocgg03/dial-UP/releases/tag/nightly">Nightly build</a>
  </p>
</div>

An Android app that acts as a bridge between UPnP/DLNA media renderers and Casting. It finds UPnP/DLNA
renderers on the Wi-Fi network, emulates each one as a modern cast target in the actual YouTube and YouTube Music apps (DIAL), resolves
audio with yt-dlp, remuxes or transcodes with ffmpeg, and serves the stream to the renderer.

**This project currently casts audio-only! Video capabilities are planned as a possible future upgrade**

<p align="center">
  <img src="docs/screenshots/renderers.png" alt="Renderers tab" width="30%" />
  <img src="docs/screenshots/settings.png" alt="Settings tab" width="30%" />
  <img src="docs/screenshots/cast-menu.png" alt="Cast menu" width="30%" />
</p>

## Requirements

- Android 8.0 (API 26) or newer, on a 64-bit ARM phone (arm64-v8a)
- UPnP/DLNA renderer(s)
- YouTube/YouTube Music apps for casting


## Install

Download the APK from the [Releases page](https://github.com/marcellocgg03/dial-UP/releases) and open it on the phone
(Android asks once to allow installs from your browser or file manager). Stable releases are the ones named like `v1.2.1`. There is
also one rolling **nightly** pre-release, a signed build of `main` that is replaced when `main` changes; it installs over the stable
app and the next stable release installs over it.

- **First launch:** the yt-dlp inside the app is old and YouTube refuses its streams, so a new install asks once whether to update it.
  Choose *Update* to get the newest yt-dlp now; *Not now* installs nothing and turns the daily update off; *Update now* in Settings does it later.
- **Updates:** DialUP shows a card and a notification when a newer version is on the Releases page. It never installs anything
  by itself. Choose Stable or Nightly under Settings, App updates. yt-dlp updates itself once a day while the switch is on, never during a cast.

## Features

- **Gapless track changes**: Helps ensure a seamless transition between tracks without a noticeable wait, for renderers that support it. Off for new installs (an install that has already run keeps its setting); turn it on in Settings.
- **Prefetch**: the next track is looked up and prepared while the current one plays (Settings, *Prepare the next track ahead*, on by default). With it off there is a noticeable pause between tracks, and gapless is unavailable.
- **Caching** (Cached mode): renderer-ready audio files are cached locally so they aren't downloaded with yt-dlp again. Newly downloaded sources are temporary and removed when no longer in use; sources retained by older versions can be removed with "Clear cache". Oldest entries are purged automatically to make space, and tracks too big for the cache aren't kept. Android's "Clear cache" also empties it
- **Playback modes**: Streaming, Direct or Cached, chosen in Settings; see [Playback modes](#playback-modes) below.
- **Audio format display**: Optionally show the format currently loaded on each renderer's card. It updates if playback falls back to another format.
- **Sonos groups**: speakers grouped in the Sonos app are listed as one cast target (for example "Lamp + Deck") on the group's lead speaker. Volume from the phone applies to the whole group. During a cast to a group, a speaker that leaves is stopped and cleared and the rest play on; if the lead speaker leaves, or no other room is left with it, the cast ends and every speaker that was playing it is cleared. This happens even when *Clear the renderer when a cast ends* is off. It can take about 15 seconds, and about half a minute when the lead speaker is the one removed.
- **Hidden renderers**: Renderers can be hidden and will be removed as DIAL targets from the cast menu. Useful for TVs or other devices you don't want listed
- **Full casting control**: Native casting control from YouTube and YouTube Music, including seeking, synced buffering, volume controls, next/previous track controls, autoplay, shuffle, repeat, and track metadata
- **Manual code pairing**: if your network blocks YouTube and YouTube Music from discovering renderers, a card's menu has *Pair manually with code*, which shows a code to type under Link with TV code in the app.
- **Clear on disconnect**: with *Clear the renderer when a cast ends* off (the default), the renderer and its card in DialUP keep the last track after a disconnect. With it on, both are emptied. The card's stop button always empties both. Closing the player in YouTube empties the card and stops the renderer.
- **Idle disconnect**: optionally end a cast that stays paused for 15 minutes, 30 minutes, 1 hour or 2 hours (Settings; off by default). The renderer's queue is cleared only if *Clear the renderer when a cast ends* is on.
- **A killed YouTube app doesn't end the cast**: if the phone's YouTube or YouTube Music app is killed or updated, the speaker keeps playing and the queue goes on; open the app again to take control. If the app doesn't come back and the cast is paused or stopped for 5 minutes, DialUP ends it and empties the speaker. With *Clear the renderer when a cast ends* on, a playing cast also ends if the app isn't back in 5 minutes. Pressing disconnect in the app still ends the cast. *Disconnect* in DialUP's notification ends every cast and leaves the bridge on.
- **Wi-Fi recovery**: Brief Wi-Fi drops don't end the cast; the bridge resyncs when Wi-Fi returns

## Playback modes

| | Streaming (default) | Direct | Cached |
|---|---|---|---|
| What the phone does | Fetches the audio and passes it on as a live stream (AAC copied as-is; re-encoded to MP3 only if the speaker rejects AAC) | Passes the original audio on unchanged, with no FFmpeg | Downloads the whole track, remuxes it to an MP4 file, then serves the file |
| Start of playback | Fast | Fast | Slower: the whole track is fetched first |
| Skipping within a track | Reloads the stream at the new position (a short pause) | Left to the speaker, which can be very slow on long tracks | The speaker seeks within the file, normally the smoothest |
| Phone battery and CPU | Low with AAC; higher if it falls back to MP3 | Lowest | Busy while downloading, then low |
| Phone storage | None | None | Uses the cache (256 MB by default, set in Settings) |
| Speaker support | Falls back to MP3 if the speaker rejects AAC | Speaker must support the original audio format | Speaker plays a finished file, not a live stream |

## Privacy

- No account, no server of its own and no analytics. Everything runs locally.
- A Google account is not required and is never connected. DialUP does not sign in to anything: yt-dlp looks up the
  audio anonymously, and the phone sends the speaker only a link to its own address on your network.

## Build from source

Needs JDK 21, the Android SDK (platform 37, build-tools 36.0.0) and Gradle via the wrapper.
`tools/bootstrap-toolchain.sh` installs the toolchain in user space.

```
./gradlew test                 # JVM unit tests
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease # unsigned unless signing material is provided (see keystore.properties.example)
```

| Module | Job |
|--------|-----|
| `upnp` | SSDP, SOAP control, device descriptions |
| `dial` | DIAL server and SSDP responder, one per renderer |
| `lounge` | YouTube lounge receiver and InnerTube client |
| `media` | Local media server (Range, pipe, file cache) |
| `renderer` | Per-renderer playback logic, queue, gapless hand-off |
| `app` | Android service, config, yt-dlp / ffmpeg wiring |

`tools/` holds helper scripts for on-device testing (adb, fake renderer, log reports).

## Credits

DialUP is a Kotlin port of [Tube2U[PnP]](https://github.com/deaksa/tube2upnp) by deaksa and contributors, a fork of
[upnpTube](https://github.com/mas94uk/upnpTube) by [Mark Smith](https://github.com/mas94uk). Its YouTube lounge and DIAL
logic come from [yt-cast-receiver](https://github.com/patrickkfkan/yt-cast-receiver) and
[peer-dial](https://github.com/patrickkfkan/peer-dial) by [Patrick Kan](https://github.com/patrickkfkan)
(peer-dial originally by Louay Bassbouss, Fraunhofer FOKUS). Audio lookup uses [yt-dlp](https://github.com/yt-dlp/yt-dlp).
The "Get it on GitHub" badge is by flocke
([CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/)), from
[Kunzisoft/Github-badge](https://github.com/Kunzisoft/Github-badge). Thanks to everyone involved. Full attributions and licences are in `THIRD_PARTY_NOTICES.md`.

## Licence

GPL-3.0-only, see `LICENSE`. Third-party components are listed in `THIRD_PARTY_NOTICES.md`.

DialUP is based on [Tube2U[PnP]](https://github.com/deaksa/tube2upnp) / [upnpTube](https://github.com/mas94uk/upnpTube) (GPL-3.0-only), so it is released under the same licence.
The APK also bundles GPL-covered binaries (FFmpeg and ffprobe from the Termux build, and the youtubedl-android
modules) together with CPython, QuickJS and yt-dlp.

### Source offer

- The source of DialUP is this repository; every release is tagged, and the tag matches the APK.
- The source of the bundled binaries is linked, pinned to the exact versions, in `THIRD_PARTY_NOTICES.md`
  (youtubedl-android tag `0.18.1`, FFmpeg 7.1.1, the Termux ffmpeg build recipe at commit `c7585599a9`).
- If a link is unavailable, open an issue and the complete corresponding source will be provided.

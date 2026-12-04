# t2c

A video player other apps can hand a video to. It sends that video to a Google Cast device on the
same network, and transcodes it first when the receiver can't play it as it is.

It is an Android app and a desktop app for macOS, Windows and Linux ([Desktop](#desktop)).

- **External player.** It handles `ACTION_VIEW` for `video/*` (`content:`, `file:`, `http:`,
  `https:`) and `ACTION_SEND` of a video stream. So it shows up in "Open with" and "Share" and in
  player apps that let you choose an external player. It can also be launched on its own, with a
  document picker.
- **Discovery and session.** It uses the Cast framework with Google's Default Media Receiver, so
  there is no receiver app to register. Devices are discovered through MediaRouter and listed on
  the screen. Choosing one starts the Cast session.
- **Negotiation** (`core/src/main/kotlin/ee/schimke/t2c/Negotiation.kt`). Senders can't ask a receiver which codecs it decodes, so the
  receiver's capabilities come from its reported model name:

  | Model | Profile |
  | --- | --- |
  | Google TV Streamer | 4K, HEVC/VP9/AV1, HDR |
  | Chromecast Ultra, SHIELD | 4K, HEVC/VP9, HDR |
  | Chromecast with Google TV (HD) | 1080p60, HEVC/VP9/AV1, HDR |
  | Nest Hub Max | 1280×800 panel; H.264/VP9 up to 720p60 and 1280×800 |
  | Nest Hub (and Home Hub) | 1024×600 panel; H.264/VP9 up to 720p60 |
  | Anything else (older Chromecasts, TVs with Chromecast built-in) | 1080p30 H.264 |

  The 4K Chromecast with Google TV reports itself as plain "Chromecast", so it gets the baseline
  profile too. On a smart display, video that has to be re-encoded anyway is scaled to fit the
  panel: a 1080p video goes to a Nest Hub Max as 1280×720 and to a Nest Hub as 1024×576. Video that
  already plays is left as it is. For an HLS stream with renditions the receiver can't decode, or
  bigger than it takes (a 1080p or HEVC rendition for a Hub), the phone offers it only the ones that
  fit, since a receiver picks by bandwidth alone. The screen lets you pick a different profile, or force a transcode.

  The app reads the source's container, codecs, size, frame rate and HDR with `MediaExtractor`,
  then picks one of these plans:
  - **Direct.** The receiver plays the file as it is. For an `http(s)` source the receiver gets
    the URL itself. For a local file the phone serves the bytes.
  - **Remux.** The codecs are fine but the container isn't (for example H.264 + AAC in MKV). The
    samples are copied into an MP4 without re-encoding, which takes seconds.
  - **Transcode.** It runs Media3 Transformer and re-encodes only the tracks that need it (an AC-3
    soundtrack re-encodes the audio and copies the video):
    - video: H.264, or HEVC for a 4K receiver;
    - audio: AAC (for example from AC-3, DTS or Vorbis);
    - other changes when needed: scaling down to fit, dropping frames to the receiver's frame-rate
      limit, and tone-mapping HDR to SDR for receivers without HDR.
- **Serving** (`MediaHttpServer.kt`). A small HTTP/1.1 server serves the result on a random,
  unguessable path. It supports `GET`/`HEAD`, single byte ranges (the receiver seeks with these),
  keep-alive and CORS. The phone's address is taken from the network interface that routes to the
  receiver. A foreground service and a Wi-Fi lock keep the server running while the screen is off.
- **Fast start.** A remux or transcode is written as fragmented MP4: a fragment each 2 seconds,
  starting at a keyframe. While it is written, the phone serves it as a growing HLS playlist, so
  the receiver starts after the first two fragments (a few seconds) instead of at the end. The
  encoder runs on the phone's hardware codec, as fast as it can rather than in real time, at a
  variable bitrate sized to the output (about 0.1 bit per pixel per frame for H.264, 60% of that for
  HEVC: 2.8 Mbit/s for 720p30).
- **Cast straight away.** When another app opens a video with t2c, it casts without asking: to the
  device already connected, else the one cast to last, else the only one on the network. With
  several devices and none used before, it shows the list. A switch on the screen turns this off.
- **Controls.** The screen has play/pause, seek and stop. The Cast framework also shows its own
  media notification and lock-screen controls.

The last transcode is kept in the app's cache, so casting the same video again starts at once.

## IPTV

The app also takes the formats IPTV apps and playlists hand out. It opens them from "Open with"
for the HLS, DASH, MPEG-TS and `mpegurl` MIME types, from links ending in `.m3u8`, `.m3u` or
`.mpd`, from `udp://` and `rtp://` links, from shared text that contains a stream URL, or from a
URL typed on the screen.

- **M3U channel lists** (`Playlists.kt`). An `#EXTM3U` list that isn't HLS is shown as a
  searchable list of channels. It reads the name, `group-title` or `#EXTGRP`, `tvg-logo`, and the
  headers a channel needs:
  - `#EXTVLCOPT:http-user-agent` and `http-referrer`;
  - `#EXTHTTP:{...}`;
  - `#KODIPROP:inputstream.adaptive.stream_headers`;
  - Kodi's `url|User-Agent=...&Referer=...`.
- **HLS and DASH** (`Origin.kt`). When a rendition fits the receiver, the receiver plays the
  stream itself, live or not. If the stream needs headers, or its server doesn't send CORS
  headers, the phone proxies it instead: it adds the headers and CORS, and it rewrites the
  manifest's URLs so they point back through the proxy. Relative URLs are resolved against the
  manifest's final URL, after any redirect.
- **MPEG-TS live streams** over HTTP, `udp://` / `rtp://` multicast or unicast, and HLS with TS
  segments in codecs the receiver can't play (`TsRelay.kt`). The receiver can't play a raw
  transport stream, so the phone re-cuts it into 2-second HLS segments at keyframes, with no video
  re-encode. It keeps the video, one audio track and the PCR, and drops teletext, subtitles and
  other tracks. When the receiver can't play the audio, for example MP2 or AC-3 (common on DVB),
  the phone converts it to AAC live (`LiveAudioConverter.kt`). AES-128 HLS is decrypted.

Not supported:
- DRM-protected streams (Widevine, PlayReady and similar).
- RTSP, RTMP and MMS. The app says so instead of failing silently.
- Live video in a codec the receiver lacks (MPEG-2 video, or HEVC on an older Chromecast), or
  bigger than the receiver takes. A live video transcode on the phone isn't attempted.
- fMP4 HLS or DASH that no rendition fits.
- Live audio conversion needs a decoder on the phone for that codec. Most phones decode MP2 and
  AC-3, but not all. Without one, the audio is passed through, and the screen warns that it may be
  silent.

## Desktop

`desktop/` is the same cast for macOS, Windows and Linux, as a Compose Desktop app. It shares
`core/` with the Android app: the negotiation, the IPTV inputs, the proxy, the live relay, progressive
HLS and the HTTP server. The platform parts are its own:

- **Cast protocol** (`CastChannel.kt`). There is no Cast SDK for desktops, so it speaks Cast v2
  itself: TLS to port 8009, length-prefixed `CastMessage` protobufs, the heartbeat, launching the
  Default Media Receiver, and `LOAD`, `PLAY`, `PAUSE`, `SEEK` and `STOP`.
- **Discovery** (`Discovery.kt`). Receivers are found over mDNS (`_googlecast._tcp`) on every
  network interface. Their TXT record gives the name, the model (which picks the profile, as on
  Android) and whether the receiver has a screen.
- **ffmpeg** (`Ffmpeg.kt`). `ffprobe` reads the source. `ffmpeg` does the remux or transcode,
  writing fragmented MP4 that is served as a growing HLS playlist. It uses the first hardware
  encoder that works on the machine (VideoToolbox, NVENC, Quick Sync, AMF or Media Foundation),
  tried on a few frames first, and libx264 or libx265 otherwise. A live stream whose audio the
  receiver can't decode goes through ffmpeg on its way to the relay, with the video copied and the
  audio converted to AAC.
- **Open with.** The app opens a path, `file:` URI or stream URL given on the command line, or
  handed over by the system (macOS "Open With"; the installers register the video and playlist
  types). It then casts to the receiver used last, or the only one on the network.

**Install.** Each [release](https://github.com/yschimke/t2c/releases/latest) has installers that
bring their own Java runtime: `t2c-<version>-macos-arm64.dmg`, `t2c-<version>-windows-x64.msi` and
`t2c-<version>-linux-x64.deb`. On Arch Linux, `t2c-desktop-bin` comes from a pacman repository
([docs/desktop-linux.md](docs/desktop-linux.md)). ffmpeg must be installed as well
(`brew install ffmpeg`, `winget install ffmpeg`, `apt install ffmpeg`); the Arch package depends on
it. `T2C_FFMPEG` and `T2C_FFPROBE` point at a specific build.

The installers aren't signed. On macOS, the first launch needs right-click → Open; on Windows,
SmartScreen asks once.

```sh
./gradlew :desktop:run --args="/path/to/video.mkv"
./gradlew :desktop:packageDistributionForCurrentOS   # .dmg, .msi or .deb
```

## Releases

[release-please](https://github.com/googleapis/release-please) keeps a release PR from the
Conventional Commit titles of merged PRs, and bumps the version in `desktop/build.gradle.kts` and
the app's `versionName`. Merging it tags the release, and
[`release-build.yml`](.github/workflows/release-build.yml) builds the three installers on their own
runners (`desktop-package.yml`), attaches them to the release, and publishes the Arch package.
Every PR builds the installers too, so a packaging break shows up before a release.

## Limits

- While a transcode runs, the receiver can only seek within what is already encoded. Most phones
  encode 720p and 1080p H.264 several times faster than real time, so playback keeps ahead.
- Only the first audio track is kept, and subtitles are not sent.

## Build and test

```sh
./gradlew ktfmtCheck check assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

The unit tests cover:
- the negotiation table and the HTTP server's range handling;
- M3U, HLS and DASH parsing;
- the MPEG-TS reader and writer, and the relay's segmenting;
- the proxy end to end, against a loopback origin;
- on the desktop, the Cast v2 client against a fake receiver, and ffprobe, the transcode to
  progressive HLS and the AAC relay against the installed ffmpeg (skipped when it isn't installed).
On Android, probing, transcoding and casting need a real phone. Casting needs a Cast device on the
same network on either platform.
CI (`.github/workflows/build.yml`) installs ffmpeg, runs the same checks, uploads the debug APK, and
builds the desktop installers.

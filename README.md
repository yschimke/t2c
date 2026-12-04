# t2c

A video player other apps can hand a video to. It sends that video to a Google Cast device on the
same network, and transcodes it first when the receiver can't play it as it is.

- **External player.** It handles `ACTION_VIEW` for `video/*` (`content:`, `file:`, `http:`,
  `https:`) and `ACTION_SEND` of a video stream. So it shows up in "Open with" and "Share" and in
  player apps that let you choose an external player. It can also be launched on its own, with a
  document picker.
- **Discovery and session.** It uses the Cast framework with Google's Default Media Receiver, so
  there is no receiver app to register. Devices are discovered through MediaRouter and listed on
  the screen. Choosing one starts the Cast session.
- **Negotiation** (`app/src/main/kotlin/ee/schimke/t2c/Negotiation.kt`). Senders can't ask a receiver which codecs it decodes, so the
  receiver's capabilities come from its reported model name:

  | Model | Profile |
  | --- | --- |
  | Google TV Streamer | 4K, HEVC/VP9/AV1, HDR |
  | Chromecast Ultra, SHIELD | 4K, HEVC/VP9, HDR |
  | Chromecast with Google TV (HD) | 1080p60, HEVC/VP9/AV1, HDR |
  | Nest Hub | 720p, H.264/VP9 |
  | Anything else (older Chromecasts, TVs with Chromecast built-in) | 1080p30 H.264 |

  The 4K Chromecast with Google TV reports itself as plain "Chromecast", so it gets the baseline
  profile too. The screen lets you pick a different profile, or force a transcode.

  The app reads the source's container, codecs, size, frame rate and HDR with `MediaExtractor`,
  then picks one of these plans:
  - **Direct.** The receiver plays the file as it is. For an `http(s)` source the receiver gets
    the URL itself. For a local file the phone serves the bytes.
  - **Remux.** The codecs are fine but the container isn't (for example H.264 + AAC in MKV). The
    samples are copied into an MP4 without re-encoding, which takes seconds.
  - **Transcode.** It runs Media3 Transformer and re-encodes only the tracks that need it:
    - video: H.264, or HEVC for a 4K receiver;
    - audio: AAC (for example from AC-3, DTS or Vorbis);
    - other changes when needed: scaling down to fit, dropping frames to the receiver's frame-rate
      limit, and tone-mapping HDR to SDR for receivers without HDR.
- **Serving** (`MediaHttpServer.kt`). A small HTTP/1.1 server serves the result on a random,
  unguessable path. It supports `GET`/`HEAD`, single byte ranges (the receiver seeks with these),
  keep-alive and CORS. The phone's address is taken from the network interface that routes to the
  receiver. A foreground service and a Wi-Fi lock keep the server running while the screen is off.
- **Controls.** The screen has play/pause, seek and stop. The Cast framework also shows its own
  media notification and lock-screen controls.

The last transcode is kept in the app's cache, so casting the same video again starts at once.

## Limits

- Playback starts only after the transcode finishes; the transcoded file isn't streamed while it
  is still being written. A remux takes seconds, but a full transcode takes about as long as the
  video on a mid-range phone.
- Only the first audio track is kept, and subtitles are not sent.
- An `http(s)` source that needs a transcode is downloaded through Transformer. Sources that need
  cookies or headers won't work.

## Build and test

```sh
./gradlew ktfmtCheck check assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

The unit tests cover the negotiation table and the HTTP server's range handling.
Probing, transcoding and casting need a real phone and a Cast device on the same network.
CI (`.github/workflows/build.yml`) runs the same checks and uploads the debug APK.

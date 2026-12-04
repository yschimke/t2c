package ee.schimke.t2c.desktop

import ee.schimke.t2c.BOM
import ee.schimke.t2c.CastPlan
import ee.schimke.t2c.Channel
import ee.schimke.t2c.CountingInputStream
import ee.schimke.t2c.FileMedia
import ee.schimke.t2c.HlsPlaylist
import ee.schimke.t2c.LiveHls
import ee.schimke.t2c.MediaHttpServer
import ee.schimke.t2c.Mime
import ee.schimke.t2c.Negotiator
import ee.schimke.t2c.Origin
import ee.schimke.t2c.ProgressiveHls
import ee.schimke.t2c.ReceiverCapabilities
import ee.schimke.t2c.Reply
import ee.schimke.t2c.Resolved
import ee.schimke.t2c.RouteHandler
import ee.schimke.t2c.SegmentFormat
import ee.schimke.t2c.SourceInfo
import ee.schimke.t2c.SourceKind
import ee.schimke.t2c.StreamProxy
import ee.schimke.t2c.Ts
import ee.schimke.t2c.TsPacketReader
import ee.schimke.t2c.TsProbe
import ee.schimke.t2c.TsSegmenter
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import java.util.prefs.Preferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class Stage {
  IDLE,
  PROBING,
  CONNECTING,
  CONVERTING,
  RELAYING,
  LOADING,
  BUFFERING,
  PLAYING,
  PAUSED,
  ENDED,
  FAILED,
}

data class DesktopState(
  val location: String? = null,
  val source: SourceInfo? = null,
  val devices: List<CastDevice> = emptyList(),
  val device: CastDevice? = null,
  val detected: ReceiverCapabilities? = null,
  val override: ReceiverCapabilities? = null,
  val forceConvert: Boolean = false,
  val plan: CastPlan? = null,
  val stage: Stage = Stage.IDLE,
  val progress: Float? = null,
  val message: String? = null,
  val mediaUrl: String? = null,
  val positionMs: Long = 0,
  val durationMs: Long = 0,
  val channels: List<Channel> = emptyList(),
  val channelsTitle: String? = null,
  val relay: String? = null,
  /** Which encoder the transcode runs on, once it has started. */
  val encoder: String? = null,
) {
  val receiver: ReceiverCapabilities?
    get() = override ?: detected
}

/**
 * The desktop app's cast, like the Android app's CastPipeline: the source, the receiver, the plan
 * between them, the transcode or relay, and the HTTP server the receiver fetches from.
 */
class DesktopPipeline(
  private val cacheDir: File = File(System.getProperty("java.io.tmpdir"), "t2c"),
  private val discovery: Discovery = Discovery(),
  private val prefs: Preferences = Preferences.userNodeForPackage(DesktopPipeline::class.java),
) : Closeable {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val _state = MutableStateFlow(DesktopState())
  val state: StateFlow<DesktopState> = _state

  private val resolver = DesktopResolver(cacheDir.also { it.mkdirs() })
  @Volatile private var channel: CastChannel? = null
  private var connectJob: Job? = null
  private var job: Job? = null
  private var workJob: Job? = null
  private var relayInput: Closeable? = null
  private var server: MediaHttpServer? = null

  fun start() {
    discovery.start()
    scope.launch { discovery.devices.collect { list -> _state.update { it.copy(devices = list) } } }
  }

  /**
   * Opens [location] (a path, `file:` URI or stream URL). With [autoCast], it casts to the receiver
   * used last, or the only one on the network, as soon as it is found.
   */
  fun open(
    location: String,
    headers: Map<String, String> = emptyMap(),
    title: String? = null,
    autoCast: Boolean = false,
  ) {
    cancelCast()
    _state.update {
      it.copy(
        location = location,
        source = null,
        plan = null,
        stage = Stage.PROBING,
        message = null,
      )
    }
    job = scope.launch {
      try {
        when (val resolved = resolver.resolve(location, null, headers, title)) {
          is Resolved.Channels ->
            _state.update {
              it.copy(
                location = null,
                channels = resolved.channels,
                channelsTitle = resolved.title,
                stage = Stage.IDLE,
              )
            }
          is Resolved.Source -> {
            _state.update { it.copy(source = resolved.info, stage = Stage.IDLE) }
            replan()
            when {
              channel != null -> startCast()
              autoCast -> defaultDevice()?.let(::connect)
            }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        fail("Could not open it: ${e.message ?: e.javaClass.simpleName}")
      }
    }
  }

  fun playChannel(channel: Channel) = open(channel.url, channel.headers, channel.name)

  fun clearChannels() = _state.update { it.copy(channels = emptyList(), channelsTitle = null) }

  /** The receiver used last if it is on the network, or the only receiver, waiting up to 8 s. */
  private suspend fun defaultDevice(): CastDevice? {
    val last = prefs.get(PREF_DEVICE, null)
    val found =
      withTimeoutOrNull(8_000) {
        discovery.devices.first { list ->
          if (last != null) list.any { it.id == last } else list.isNotEmpty()
        }
      }
    return found?.firstOrNull { it.id == last } ?: discovery.devices.value.singleOrNull()
  }

  fun connect(device: CastDevice) {
    disconnect()
    prefs.put(PREF_DEVICE, device.id)
    _state.update {
      it.copy(
        device = device,
        detected = ReceiverCapabilities.forModel(device.model, device.videoOut),
        stage = Stage.CONNECTING,
        message = null,
      )
    }
    replan()
    connectJob = scope.launch {
      var cast: CastChannel? = null
      try {
        cast =
          CastChannel(
            device.host,
            device.port,
            onMedia = ::onMedia,
            onClosed = { e ->
              if (channel === cast) {
                channel = null
                cancelCast()
                _state.update { it.copy(device = null, detected = null, plan = null) }
                if (e != null) fail("The receiver disconnected: ${e.message}")
                else _state.update { it.copy(stage = Stage.IDLE) }
              }
            },
          )
        withContext(Dispatchers.IO) { cast.connect() }
        // Disconnected, or another receiver picked, while this one was connecting.
        ensureActive()
        channel = cast
        connectJob = null
        _state.update { it.copy(stage = Stage.IDLE) }
        startCast()
      } catch (e: CancellationException) {
        if (channel !== cast) cast?.close()
        throw e
      } catch (e: Exception) {
        cast?.close()
        _state.update { it.copy(device = null, detected = null) }
        fail("Could not connect to ${device.name}: ${e.message ?: e.javaClass.simpleName}")
      }
    }
  }

  fun disconnect() {
    connectJob?.let {
      it.cancel()
      connectJob = null
      _state.update { s -> s.copy(device = null, detected = null, plan = null, stage = Stage.IDLE) }
    }
    val cast = channel ?: return
    channel = null
    cancelCast()
    runCatching { cast.stop() }
    cast.close()
    _state.update {
      it.copy(device = null, detected = null, plan = null, stage = Stage.IDLE, progress = null)
    }
  }

  fun setOverride(receiver: ReceiverCapabilities?) {
    _state.update { it.copy(override = receiver) }
    replan()
    if (channel != null) startCast()
  }

  fun setForceConvert(force: Boolean) {
    _state.update { it.copy(forceConvert = force) }
    replan()
    if (channel != null) startCast()
  }

  fun togglePlayPause() {
    val cast = channel ?: return
    if (_state.value.stage == Stage.PLAYING) cast.pause() else cast.play()
  }

  fun seekTo(positionMs: Long) {
    channel?.seek(positionMs)
  }

  fun stop() {
    runCatching { channel?.stop() }
    cancelCast()
    _state.update { it.copy(stage = Stage.IDLE, progress = null) }
  }

  /** Runs the plan for the current source on the connected receiver, from the start. */
  fun startCast() {
    val s = _state.value
    val location = s.location ?: return
    val source = s.source ?: return
    val plan = s.plan ?: return
    val cast = channel ?: return
    val device = s.device ?: return
    cancelCast()
    if (plan is CastPlan.Unsupported) {
      fail(plan.reasons.joinToString("; "))
      return
    }
    job = scope.launch {
      try {
        val url = prepare(location, source, plan, device)
        _state.update { it.copy(stage = Stage.LOADING, mediaUrl = url, progress = it.progress) }
        cast.load(
          mediaInfo(url, source, plan),
          startAt = if (plan is CastPlan.Convert) 0.0 else null,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        fail(e.message ?: e.javaClass.simpleName)
      }
    }
  }

  private suspend fun prepare(
    location: String,
    source: SourceInfo,
    plan: CastPlan,
    device: CastDevice,
  ): String =
    when (plan) {
      is CastPlan.Unsupported -> throw IOException(plan.reasons.joinToString("; "))
      is CastPlan.Direct ->
        when {
          source.remote && source.headers.isNotEmpty() -> proxy(device, source, location)
          source.remote -> location
          else -> {
            val file = DesktopResolver.fileOf(location)
            val path =
              ensureServer().publish(FileMedia(file, source.containerMime ?: Mime.MP4), file.name)
            baseUrl(device) + path
          }
        }
      is CastPlan.Stream ->
        when {
          !source.remote -> serveDirectory(device, source, plan.onlyFitting)
          plan.proxied -> proxy(device, source, source.url ?: location, plan.onlyFitting)
          else -> source.url ?: location
        }
      is CastPlan.Relay -> relay(device, source, plan)
      is CastPlan.Convert -> transcode(device, location, source, plan)
    }

  private suspend fun transcode(
    device: CastDevice,
    location: String,
    source: SourceInfo,
    plan: CastPlan.Convert,
  ): String {
    _state.update { it.copy(stage = Stage.CONVERTING, progress = null, encoder = null) }
    val file = convertedFile(location, plan)
    val done = File(file.path + ".done")
    val hls = ProgressiveHls(file)
    if (file.exists() && done.exists()) {
      hls.end()
    } else {
      file.parentFile?.listFiles()?.forEach { it.delete() }
      val input = if (source.remote) location else DesktopResolver.fileOf(location).absolutePath
      workJob = scope.launch {
        try {
          val encoder =
            plan.videoMime?.let { withContext(Dispatchers.IO) { Ffmpeg.encoderFor(it) } }
          _state.update { it.copy(encoder = encoder?.name ?: "copy") }
          Ffmpeg.transcode(input, source, plan, file) { p ->
            _state.update { it.copy(progress = p) }
          }
          withContext(Dispatchers.IO) {
            done.createNewFile()
            hls.end()
          }
          _state.update { it.copy(progress = null) }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          hls.failure = e
          fail("The transcode failed: ${e.message ?: e.javaClass.simpleName}")
        }
      }
      while (!hls.ended && withContext(Dispatchers.IO) { hls.fragmentCount() } < 2) {
        hls.failure?.let { throw IOException(it.message ?: "The transcode failed", it) }
        delay(250)
      }
    }
    return baseUrl(device) + ensureServer().publish(hls.handler) + "v.m3u8"
  }

  private suspend fun proxy(
    device: CastDevice,
    source: SourceInfo,
    url: String,
    onlyFitting: Boolean = false,
  ): String {
    val receiver = _state.value.receiver
    val keep =
      if (onlyFitting && receiver != null) {
        { v: HlsPlaylist.Variant -> Negotiator.variantPlays(v, source, receiver, checkSize = true) }
      } else null
    val prefix = ensureServer().publish(StreamProxy(Origin(source.headers), keep).handler)
    return baseUrl(device) + prefix + StreamProxy.pathFor(url)
  }

  /**
   * A local HLS presentation, served from its directory: playlists, init sections and segments, by
   * their paths relative to the playlist. With [onlyFitting], masters list only what plays.
   */
  private suspend fun serveDirectory(
    device: CastDevice,
    source: SourceInfo,
    onlyFitting: Boolean,
  ): String {
    val playlist =
      DesktopResolver.fileOf(source.url ?: throw IOException("No playlist")).canonicalFile
    val dir = playlist.parentFile
    val receiver = _state.value.receiver
    val handler = RouteHandler { subPath, _ ->
      val relative = runCatching { URI("/" + subPath.substringBefore('?')).path }.getOrNull()
      val file = relative?.let { File(dir, it).canonicalFile }
      if (file == null || !file.path.startsWith(dir.path + File.separator) || !file.isFile) {
        Reply.Status(404)
      } else if (isPlaylist(file)) {
        var text = file.readText()
        if (onlyFitting && receiver != null && HlsPlaylist.isMaster(text)) {
          text =
            HlsPlaylist.filterMaster(text, file.toURI().toString()) {
              Negotiator.variantPlays(it, source, receiver, checkSize = true)
            }
        }
        Reply.Bytes(
          text.toByteArray(),
          "application/vnd.apple.mpegurl",
          mapOf("Cache-Control" to "no-cache"),
        )
      } else {
        val mime =
          when (file.extension.lowercase()) {
            "ts" -> Mime.TS
            "m4s" -> "video/iso.segment"
            "aac" -> "audio/aac"
            else -> Mime.MP4
          }
        Reply.Media(FileMedia(file, mime))
      }
    }
    val prefix = ensureServer().publish(handler)
    val name = URLEncoder.encode(playlist.name, "UTF-8").replace("+", "%20")
    return baseUrl(device) + prefix + name
  }

  /** An M3U playlist, by its name or (for one named otherwise) its first line. */
  private fun isPlaylist(file: File): Boolean =
    file.extension.lowercase() in setOf("m3u8", "m3u") ||
      (file.length() < 16 * 1024 * 1024 &&
        file
          .inputStream()
          .use { String(it.readNBytes(16), Charsets.UTF_8) }
          .trimStart(BOM)
          .startsWith("#EXTM3U"))

  private suspend fun relay(device: CastDevice, source: SourceInfo, plan: CastPlan.Relay): String {
    _state.update { it.copy(stage = Stage.RELAYING, relay = "Connecting…", progress = null) }
    val receiver = _state.value.receiver ?: ReceiverCapabilities.HD_H264
    val received = AtomicLong()
    val converted =
      if (!source.remote) {
        // A presentation on disk: ffmpeg reads it as one stream, converting the audio if needed.
        val path = DesktopResolver.fileOf(source.url ?: throw IOException("No playlist")).path
        CountingInputStream(Ffmpeg.tsFrom(path, plan.convertAudio)) {
          received.addAndGet(it.toLong())
        }
      } else {
        val raw = withContext(Dispatchers.IO) { resolver.openTs(source, receiver) }
        val counted = CountingInputStream(raw) { received.addAndGet(it.toLong()) }
        // ffmpeg converts the audio on the way, so the relay sees a stream it can pass through.
        if (plan.convertAudio) Ffmpeg.aacRelay(counted) else counted
      }
    relayInput = converted
    val input = BufferedInputStream(converted, 256 * 1024)
    input.mark(8 * 1024 * 1024)
    val layout =
      withContext(Dispatchers.IO) { TsProbe.probe(input).also { input.reset() } }
        ?: throw IOException("No MPEG-TS program in the stream")
    val hls = LiveHls(File(cacheDir, "live"), keepAll = !source.live)
    val segmenter = TsSegmenter(layout, hls)
    workJob =
      scope.launch(Dispatchers.IO) {
        try {
          val packet = ByteArray(Ts.PACKET)
          val reader = TsPacketReader(input)
          while (isActive && reader.next(packet)) segmenter.feed(packet)
          if (isActive) segmenter.finish()
        } catch (e: Exception) {
          if (isActive) {
            hls.failure = e
            fail("The stream stopped: ${e.message ?: e.javaClass.simpleName}")
          }
        } finally {
          runCatching { input.close() }
        }
      }
    scope.launch {
      var last = received.get()
      while (workJob?.isActive == true) {
        delay(2000)
        val now = received.get()
        val mbps = (now - last) * 8 / 2.0 / 1_000_000
        last = now
        _state.update {
          it.copy(relay = "%d segments · %.1f Mbit/s in".format(hls.segmentCount, mbps))
        }
      }
    }
    val deadline = System.currentTimeMillis() + 45_000
    while (hls.segmentCount < 3 && !hls.ended) {
      hls.failure?.let { throw IOException(it.message ?: "The stream stopped", it) }
      if (System.currentTimeMillis() > deadline) {
        throw IOException("No video keyframes arrived from the stream within 45 s")
      }
      delay(250)
    }
    return baseUrl(device) + ensureServer().publish(hls.handler) + "live.m3u8"
  }

  private suspend fun ensureServer(): MediaHttpServer =
    server ?: withContext(Dispatchers.IO) { MediaHttpServer() }.also { server = it }

  private suspend fun baseUrl(device: CastDevice): String {
    val host =
      withContext(Dispatchers.IO) { localAddressFacing(device.host) }
        ?: throw IOException("This computer has no address on the receiver's network")
    return "http://${host.hostAddress}:${ensureServer().port}"
  }

  private fun onMedia(media: MediaState) {
    if (_state.value.mediaUrl == null) return
    val stage =
      when (media.playerState) {
        "PLAYING" -> Stage.PLAYING
        "PAUSED" -> Stage.PAUSED
        "BUFFERING",
        "LOADING" -> Stage.BUFFERING
        "IDLE" ->
          when (media.idleReason) {
            "FINISHED" -> Stage.ENDED
            "ERROR" -> Stage.FAILED
            else -> null
          }
        else -> null
      }
    _state.update {
      it.copy(
        stage = stage ?: it.stage,
        message =
          if (stage == Stage.FAILED) "The receiver could not play the video" else it.message,
        positionMs = media.positionMs,
        durationMs = media.durationMs.takeIf { d -> d > 0 } ?: it.durationMs,
      )
    }
  }

  private fun replan() {
    _state.update { s ->
      val receiver = s.receiver
      val source = s.source
      s.copy(
        plan =
          if (receiver != null && source != null) {
            // ffmpeg decodes every audio codec a relay meets.
            Negotiator.plan(source, receiver, s.forceConvert) { Ffmpeg.available }
          } else null,
      )
    }
  }

  private fun cancelCast() {
    job?.cancel()
    job = null
    workJob?.cancel()
    workJob = null
    relayInput?.let { input -> Thread { runCatching { input.close() } }.start() }
    relayInput = null
    server?.close()
    server = null
    _state.update { it.copy(mediaUrl = null, positionMs = 0, durationMs = 0, relay = null) }
  }

  private fun fail(message: String) {
    _state.update { it.copy(stage = Stage.FAILED, message = message, progress = null) }
  }

  private fun convertedFile(location: String, plan: CastPlan.Convert): File {
    val key =
      MessageDigest.getInstance("SHA-256")
        .digest("fmp4|$location|$plan".toByteArray())
        .take(12)
        .joinToString("") { "%02x".format(it) }
    return File(File(cacheDir, "cast"), "$key.mp4")
  }

  override fun close() {
    disconnect()
    cancelCast()
    discovery.close()
  }

  companion object {
    private const val PREF_DEVICE = "last_device"

    /** The Cast `MediaInformation` that loads [url], as the Android app builds it. */
    fun mediaInfo(url: String, source: SourceInfo, plan: CastPlan): JsonObject {
      val contentType =
        when (plan) {
          is CastPlan.Relay,
          is CastPlan.Convert -> Mime.HLS
          is CastPlan.Stream -> if (source.kind == SourceKind.DASH) Mime.DASH else Mime.HLS
          is CastPlan.Direct -> source.containerMime ?: Mime.MP4
          else -> Mime.MP4
        }
      val live = source.live || plan is CastPlan.Relay
      val segments =
        when {
          plan is CastPlan.Relay -> SegmentFormat.TS
          plan is CastPlan.Convert -> SegmentFormat.FMP4
          plan is CastPlan.Stream && source.kind == SourceKind.HLS -> source.segmentFormat
          else -> null
        }
      return buildJsonObject {
        put("contentId", url)
        put("contentUrl", url)
        put("contentType", contentType)
        put("streamType", if (live) "LIVE" else "BUFFERED")
        if (!live) source.durationMs?.let { put("duration", it / 1000.0) }
        when (segments) {
          SegmentFormat.TS -> {
            put("hlsSegmentFormat", "ts")
            put("hlsVideoSegmentFormat", "mpeg2_ts")
          }
          SegmentFormat.FMP4 -> {
            put("hlsSegmentFormat", "fmp4")
            put("hlsVideoSegmentFormat", "fmp4")
          }
          null -> {}
        }
        put(
          "metadata",
          buildJsonObject {
            put("metadataType", 1) // MOVIE
            put("title", source.title)
          },
        )
      }
    }

    /** This computer's address on the interface that routes to [receiver]. */
    fun localAddressFacing(receiver: String): InetAddress? = runCatching {
      DatagramSocket().use { socket ->
        socket.connect(InetAddress.getByName(receiver), 8009)
        socket.localAddress?.takeIf { !it.isAnyLocalAddress }
      }
    }
      .getOrNull()
  }
}

package ee.schimke.t2c

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Stage {
  IDLE,
  PROBING,
  CONVERTING,
  /** Re-cutting a transport stream into HLS: waiting for the first segments. */
  RELAYING,
  LOADING,
  BUFFERING,
  PLAYING,
  PAUSED,
  ENDED,
  FAILED,
}

data class UiState(
  val sourceUri: Uri? = null,
  val source: SourceInfo? = null,
  val deviceName: String? = null,
  /** What the connected receiver's model says it decodes. */
  val detected: ReceiverCapabilities? = null,
  /** A profile the user picked over [detected]. */
  val override: ReceiverCapabilities? = null,
  val forceConvert: Boolean = false,
  val plan: CastPlan? = null,
  val stage: Stage = Stage.IDLE,
  val progress: Float? = null,
  val message: String? = null,
  val mediaUrl: String? = null,
  val positionMs: Long = 0,
  val durationMs: Long = 0,
  /** The channels of the IPTV playlist opened last. */
  val channels: List<Channel> = emptyList(),
  val channelsTitle: String? = null,
  /** The relay's progress, while one runs: segments cut, input rate. */
  val relay: String? = null,
) {
  val receiver: ReceiverCapabilities?
    get() = override ?: detected
}

/**
 * The app's one cast: the source, the connected receiver, the plan between them, the transcode and
 * the HTTP server the receiver fetches from. It lives for the process, so a cast outlives the
 * screen; [CastService] keeps the process in the foreground while it serves.
 */
@SuppressLint("StaticFieldLeak") // Holds the application context only.
object CastPipeline {
  private const val TAG = "CastPipeline"

  private lateinit var context: Context
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state

  private var castContext: CastContext? = null
  private var session: CastSession? = null
  private var job: Job? = null
  private var server: MediaHttpServer? = null
  private var publishedPath: String? = null
  private var relayJob: Job? = null
  private var transcodeJob: Job? = null
  private var relayInput: Closeable? = null
  private val resolver by lazy { SourceResolver(context, ::multicastLock) }

  fun init(context: Context) {
    if (!::context.isInitialized) this.context = context.applicationContext
  }

  fun attach(castContext: CastContext) {
    if (this.castContext != null) return
    this.castContext = castContext
    castContext.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
    castContext.sessionManager.currentCastSession?.let(::onConnected)
  }

  /**
   * Opens what another app handed over, or a channel of a playlist: [headers] are the ones the
   * playlist gave for it, [title] its channel name.
   */
  fun setSource(
    uri: Uri,
    intentType: String?,
    headers: Map<String, String> = emptyMap(),
    title: String? = null,
  ) {
    if (uri == _state.value.sourceUri && _state.value.source != null) return
    Log.i(
      TAG,
      "Source ${LogRedaction.url(uri.toString())} type=$intentType title=$title headers=${headers.keys}",
    )
    cancelCast()
    _state.update {
      it.copy(sourceUri = uri, source = null, plan = null, stage = Stage.PROBING, message = null)
    }
    job = scope.launch {
      try {
        val resolved =
          withContext(Dispatchers.IO) { resolver.resolve(uri, intentType, headers, title) }
        when (resolved) {
          is Resolved.Channels -> {
            Log.i(TAG, "Playlist \"${resolved.title}\": ${resolved.channels.size} channels")
            _state.update {
              it.copy(
                sourceUri = null,
                channels = resolved.channels,
                channelsTitle = resolved.title,
                stage = Stage.IDLE,
              )
            }
          }
          is Resolved.Source -> {
            Log.i(TAG, "Resolved: ${describe(resolved.info)}")
            _state.update { it.copy(source = resolved.info, stage = Stage.IDLE) }
            replan()
            if (session != null) start()
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(
          TAG,
          "Could not open ${LogRedaction.url(uri.toString())}: ${LogRedaction.text(e.toString())}",
        )
        fail("Could not open it: ${e.message ?: e.javaClass.simpleName}")
      }
    }
  }

  fun playChannel(channel: Channel) {
    setSource(Uri.parse(channel.url), null, channel.headers, channel.name)
  }

  fun clearChannels() {
    _state.update { it.copy(channels = emptyList(), channelsTitle = null) }
  }

  fun setOverride(receiver: ReceiverCapabilities?) {
    _state.update { it.copy(override = receiver) }
    replanAndRestart()
  }

  fun setForceConvert(force: Boolean) {
    _state.update { it.copy(forceConvert = force) }
    replanAndRestart()
  }

  fun disconnect() {
    castContext?.sessionManager?.endCurrentSession(true)
  }

  fun togglePlayPause() {
    client()?.togglePlayback()
  }

  fun seekTo(positionMs: Long) {
    client()?.seek(MediaSeekOptions.Builder().setPosition(positionMs).build())
  }

  /** Stops playback on the receiver and serving on the phone; the session stays connected. */
  fun stop() {
    client()?.stop()
    cancelCast()
    _state.update { it.copy(stage = Stage.IDLE, progress = null) }
  }

  /** Re-runs the plan for the current source and receiver, from the start. */
  fun start() {
    val s = _state.value
    val uri = s.sourceUri ?: return
    val source = s.source ?: return
    val plan = s.plan?.takeIf { it !is CastPlan.Unsupported } ?: return
    val castSession = session ?: return
    cancelCast()
    Log.i(TAG, "Casting to ${s.deviceName} as ${s.receiver?.label}: $plan")
    job = scope.launch {
      try {
        val url = prepare(uri, source, plan, castSession)
        Log.i(TAG, "Loading ${LogRedaction.url(url)}")
        _state.update { it.copy(stage = Stage.LOADING, mediaUrl = url, progress = null) }
        load(castSession, url, source, plan)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Cast failed", e)
        fail(e.message ?: e.javaClass.simpleName)
      }
    }
  }

  private suspend fun prepare(
    uri: Uri,
    source: SourceInfo,
    plan: CastPlan,
    castSession: CastSession,
  ): String =
    when (plan) {
      is CastPlan.Unsupported -> throw IOException(plan.reasons.joinToString("; "))
      is CastPlan.Direct ->
        if (source.remote && source.headers.isNotEmpty()) {
          proxy(castSession, source, uri.toString())
        } else if (source.remote) uri.toString()
        else {
          val pfd =
            withContext(Dispatchers.IO) { SourceProbe.openSeekable(context, uri) }
              ?: throw IOException("The video can no longer be opened")
          serve(
            castSession,
            DescriptorMedia(pfd, source.containerMime ?: Mime.MP4),
            source.title,
            source.title,
          )
        }
      is CastPlan.Stream ->
        if (plan.proxied) {
          proxy(castSession, source, source.url ?: uri.toString(), plan.onlyFitting)
        } else source.url ?: uri.toString()
      is CastPlan.Relay -> relay(castSession, source, plan)
      is CastPlan.Convert -> transcode(castSession, uri, source, plan)
    }

  /**
   * How long copied video's fragments can get, from its keyframes: the playlist's target duration
   * must hold for every fragment from the first publish on. 0 when the video is re-encoded (a
   * keyframe every 2 s) or its keyframes can't be read.
   */
  private suspend fun longestFragmentSeconds(
    uri: Uri,
    source: SourceInfo,
    plan: CastPlan.Convert,
  ): Double {
    if (plan.reencodesVideo || source.videoMime == null) return 0.0
    val keyframes =
      withContext(Dispatchers.IO) { SourceProbe.keyframeTimesUs(context, uri, source.headers) }
        ?: return 0.0
    val endUs = (source.durationMs ?: 0) * 1000
    return ProgressiveHls.longestFragmentSeconds(
      keyframes,
      maxOf(endUs, keyframes.lastOrNull() ?: 0),
      Transcoder.MIN_FRAGMENT_MS * 1000,
    )
  }

  /**
   * Starts the transcode and returns, once its first fragments are written, an HLS playlist that
   * grows with it: the receiver plays from the start while the phone encodes ahead of it. A video
   * converted before is served from the cache at once.
   */
  private suspend fun transcode(
    castSession: CastSession,
    uri: Uri,
    source: SourceInfo,
    plan: CastPlan.Convert,
  ): String {
    _state.update { it.copy(stage = Stage.CONVERTING, progress = null) }
    CastService.start(context, source.title, _state.value.deviceName)
    val file = convertedFile(uri, plan)
    val done = File(file.path + ".done")
    val hls = ProgressiveHls(file, longestFragmentSeconds(uri, source, plan))
    if (file.exists() && done.exists()) {
      hls.end()
    } else {
      // Keep only the newest conversion in the cache.
      file.parentFile?.listFiles()?.forEach { it.delete() }
      transcodeJob = scope.launch {
        try {
          Transcoder(context).convert(uri, source, plan, file) { p ->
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
          Log.w(TAG, "Transcode failed", e)
          fail("The transcode failed: ${e.message ?: e.javaClass.simpleName}")
        }
      }
      // Two fragments (about 4 s) buffered before the receiver starts, so it doesn't stall at once.
      while (!hls.ended && withContext(Dispatchers.IO) { hls.fragmentCount() } < 2) {
        hls.failure?.let { throw IOException(it.message ?: "The transcode failed", it) }
        delay(250)
      }
    }
    val prefix = ensureServer().publish(hls.handler)
    publishedPath = prefix
    return baseUrl(castSession) + prefix + "v.m3u8"
  }

  private suspend fun serve(
    castSession: CastSession,
    media: ServedMedia,
    title: String,
    fileName: String,
  ): String {
    val server = ensureServer()
    publishedPath?.let(server::unpublish)
    val path = server.publish(media, fileName)
    publishedPath = path
    CastService.start(context, title, _state.value.deviceName)
    return baseUrl(castSession) + path
  }

  private suspend fun ensureServer(): MediaHttpServer =
    server ?: withContext(Dispatchers.IO) { MediaHttpServer() }.also { server = it }

  private suspend fun baseUrl(castSession: CastSession): String {
    // The Cast SDK reads the session's device on the main thread only; the socket work is IO.
    val receiver = castSession.castDevice?.inetAddress
    val host =
      withContext(Dispatchers.IO) { localAddressFacing(receiver) }
        ?: throw IOException("This phone has no address on the receiver's network")
    return "http://${host.hostAddress}:${ensureServer().port}"
  }

  /**
   * The receiver fetches [url] through the phone, which adds the headers and CORS, and with
   * [onlyFitting] leaves out the renditions the receiver can't play.
   */
  private suspend fun proxy(
    castSession: CastSession,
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
    publishedPath = prefix
    CastService.start(context, source.title, _state.value.deviceName)
    return baseUrl(castSession) + prefix + StreamProxy.pathFor(url)
  }

  /**
   * Re-cuts the source's transport stream into live HLS on the phone and returns its playlist, once
   * the first few segments are ready.
   */
  private suspend fun relay(
    castSession: CastSession,
    source: SourceInfo,
    plan: CastPlan.Relay,
  ): String {
    _state.update { it.copy(stage = Stage.RELAYING, relay = "Connecting…", progress = null) }
    CastService.start(context, source.title, _state.value.deviceName)
    val receiver = _state.value.receiver ?: ReceiverCapabilities.HD_H264
    val raw = withContext(Dispatchers.IO) { resolver.openTs(source, receiver) }
    relayInput = raw
    val received = AtomicLong()
    val input =
      BufferedInputStream(CountingInputStream(raw) { received.addAndGet(it.toLong()) }, 256 * 1024)
    input.mark(8 * 1024 * 1024)
    val layout =
      withContext(Dispatchers.IO) { TsProbe.probe(input).also { input.reset() } }
        ?: throw IOException("No MPEG-TS program in the stream")
    val converter = layout.audioMime?.takeIf { plan.convertAudio }?.let(::LiveAudioConverter)
    val hls = LiveHls(File(context.cacheDir, "live"), keepAll = !source.live)
    val segmenter = TsSegmenter(layout, hls, converter)
    relayJob =
      scope.launch(Dispatchers.IO) {
        try {
          val packet = ByteArray(Ts.PACKET)
          val reader = TsPacketReader(input)
          while (isActive && reader.next(packet)) segmenter.feed(packet)
          if (isActive) segmenter.finish()
        } catch (e: Exception) {
          if (isActive) {
            hls.failure = e
            Log.w(TAG, "Relay stopped", e)
            withContext(Dispatchers.Main) {
              fail("The stream stopped: ${e.message ?: e.javaClass.simpleName}")
            }
          }
        } finally {
          converter?.close()
          runCatching { input.close() }
        }
      }
    // Report the relay's progress for as long as it runs.
    scope.launch {
      var last = received.get()
      while (relayJob?.isActive == true) {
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
    val prefix = ensureServer().publish(hls.handler)
    publishedPath = prefix
    return baseUrl(castSession) + prefix + "live.m3u8"
  }

  private fun multicastLock(): AutoCloseable? =
    try {
      val wifi = context.getSystemService(WifiManager::class.java)
      val lock = wifi.createMulticastLock("t2c:iptv").apply { acquire() }
      AutoCloseable { if (lock.isHeld) lock.release() }
    } catch (e: SecurityException) {
      null
    }

  private fun load(castSession: CastSession, url: String, source: SourceInfo, plan: CastPlan) {
    val client = castSession.remoteMediaClient ?: throw IOException("The receiver is not ready")
    val contentType =
      when (plan) {
        is CastPlan.Relay -> Mime.HLS
        is CastPlan.Stream -> if (source.kind == SourceKind.DASH) Mime.DASH else Mime.HLS
        is CastPlan.Direct -> source.containerMime ?: Mime.MP4
        is CastPlan.Convert -> Mime.HLS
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
    val metadata =
      MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
        putString(MediaMetadata.KEY_TITLE, source.title)
      }
    val info =
      MediaInfo.Builder(url)
        .setContentUrl(url)
        .setContentType(contentType)
        .setStreamType(if (live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(metadata)
        .apply {
          if (!live) source.durationMs?.let(::setStreamDuration)
          when (segments) {
            SegmentFormat.TS -> {
              setHlsSegmentFormat(HlsSegmentFormat.TS)
              setHlsVideoSegmentFormat(HlsVideoSegmentFormat.MPEG2_TS)
            }
            SegmentFormat.FMP4 -> {
              setHlsSegmentFormat(HlsSegmentFormat.FMP4)
              setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
            }
            null -> {}
          }
        }
        .build()
    client
      .load(
        MediaLoadRequestData.Builder()
          .setMediaInfo(info)
          .setAutoplay(true)
          .apply {
            // A transcode is an EVENT playlist while it grows, which a receiver otherwise joins at
            // its newest fragment, like a live stream: start from the beginning.
            if (plan is CastPlan.Convert) setCurrentTime(0)
          }
          .build(),
      )
      .setResultCallback { result ->
        if (!result.status.isSuccess) {
          fail("The receiver did not load the video (${result.status.statusCode})")
        }
      }
  }

  private fun replanAndRestart() {
    replan()
    if (session != null) start()
  }

  private fun replan() {
    _state.update { s ->
      val receiver = s.receiver
      val source = s.source
      s.copy(
        plan =
          if (receiver != null && source != null) {
            Negotiator.plan(source, receiver, s.forceConvert, PhoneCodecs::canDecode)
          } else null,
      )
    }
  }

  private fun onConnected(castSession: CastSession) {
    session = castSession
    val device = castSession.castDevice
    val detected =
      ReceiverCapabilities.forModel(
        device?.modelName,
        videoOut =
          device?.hasCapability(com.google.android.gms.cast.CastDevice.CAPABILITY_VIDEO_OUT)
            ?: true,
      )
    castSession.remoteMediaClient?.let { client ->
      client.registerCallback(mediaCallback)
      client.addProgressListener(progressListener, 1000)
    }
    Log.i(
      TAG,
      "Connected to ${device?.friendlyName} (${device?.modelName}), detected ${detected?.label}",
    )
    _state.update { it.copy(deviceName = device?.friendlyName, detected = detected) }
    replan()
    start()
  }

  private fun onDisconnected() {
    Log.i(TAG, "Disconnected")
    session?.remoteMediaClient?.let { client ->
      client.unregisterCallback(mediaCallback)
      client.removeProgressListener(progressListener)
    }
    session = null
    cancelCast()
    _state.update {
      it.copy(deviceName = null, detected = null, plan = null, stage = Stage.IDLE, progress = null)
    }
  }

  private fun cancelCast() {
    job?.cancel()
    job = null
    relayJob?.cancel()
    relayJob = null
    transcodeJob?.cancel()
    transcodeJob = null
    // Unblocks a relay waiting on the network.
    relayInput?.let { input -> scope.launch(Dispatchers.IO) { runCatching { input.close() } } }
    relayInput = null
    server?.close()
    server = null
    publishedPath = null
    CastService.stop(context)
    _state.update { it.copy(mediaUrl = null, positionMs = 0, durationMs = 0, relay = null) }
  }

  private fun fail(message: String) {
    CastService.setAwake(false)
    _state.update { it.copy(stage = Stage.FAILED, message = message, progress = null) }
  }

  private fun client(): RemoteMediaClient? = session?.remoteMediaClient

  private val mediaCallback =
    object : RemoteMediaClient.Callback() {
      override fun onStatusUpdated() {
        val client = client() ?: return
        if (_state.value.mediaUrl == null) return
        val stage =
          when (client.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> Stage.PLAYING
            MediaStatus.PLAYER_STATE_PAUSED -> Stage.PAUSED
            MediaStatus.PLAYER_STATE_BUFFERING,
            MediaStatus.PLAYER_STATE_LOADING -> Stage.BUFFERING
            MediaStatus.PLAYER_STATE_IDLE ->
              when (client.idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> Stage.ENDED
                MediaStatus.IDLE_REASON_ERROR -> Stage.FAILED
                else -> null
              }
            else -> null
          } ?: return
        // Ended or failed on the receiver: nothing fetches from the phone until it plays again.
        CastService.setAwake(stage != Stage.ENDED && stage != Stage.FAILED)
        if (stage != _state.value.stage) {
          Log.i(
            TAG,
            "Receiver: $stage" + if (stage == Stage.FAILED) " (${client.mediaStatus})" else "",
          )
        }
        _state.update {
          it.copy(
            stage = stage,
            message =
              if (stage == Stage.FAILED) "The receiver could not play the video" else it.message,
          )
        }
      }
    }

  private val progressListener = RemoteMediaClient.ProgressListener { progressMs, durationMs ->
    _state.update { it.copy(positionMs = progressMs, durationMs = durationMs) }
  }

  private val sessionListener =
    object : SessionManagerListener<CastSession> {
      override fun onSessionStarted(session: CastSession, sessionId: String) = onConnected(session)

      override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) =
        onConnected(session)

      override fun onSessionEnded(session: CastSession, error: Int) = onDisconnected()

      override fun onSessionStartFailed(session: CastSession, error: Int) {
        Log.w(TAG, "Session start failed: $error")
        fail("Could not connect to the receiver ($error)")
      }

      override fun onSessionSuspended(session: CastSession, reason: Int) {}

      override fun onSessionStarting(session: CastSession) {}

      override fun onSessionEnding(session: CastSession) {}

      override fun onSessionResuming(session: CastSession, sessionId: String) {}

      override fun onSessionResumeFailed(session: CastSession, error: Int) {}
    }

  /** The cached output of [plan] for [uri]: the same video cast again needs no new transcode. */
  private fun convertedFile(uri: Uri, plan: CastPlan.Convert): File {
    val key =
      MessageDigest.getInstance("SHA-256")
        .digest("fmp4|$uri|$plan".toByteArray())
        .take(12)
        .joinToString(
          "",
        ) {
          "%02x".format(it)
        }
    return File(File(context.cacheDir, "cast"), "$key.mp4")
  }

  /** The source for the log: header names without values, and its URL redacted ([LogRedaction]). */
  private fun describe(source: SourceInfo): String =
    source
      .copy(
        url = LogRedaction.url(source.url),
        headers = source.headers.mapValues { "…" },
        variants = emptyList(),
      )
      .toString() + " variants=${source.variants.size}"

  /**
   * This phone's address on the interface that routes to the receiver: a connected UDP socket picks
   * it without sending anything. Falls back to the active network's IPv4 address.
   */
  private fun localAddressFacing(receiver: InetAddress?): InetAddress? {
    if (receiver != null) {
      try {
        DatagramSocket().use { socket ->
          socket.connect(receiver, 8009)
          socket.localAddress
            ?.takeIf { !it.isAnyLocalAddress }
            ?.let {
              return it
            }
        }
      } catch (_: Exception) {}
    }
    val cm = context.getSystemService(ConnectivityManager::class.java)
    return cm
      .getLinkProperties(cm.activeNetwork)
      ?.linkAddresses
      ?.map { it.address }
      ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
  }
}

/** A source served as it is, read at random through the descriptor opened while it was granted. */
class DescriptorMedia(private val pfd: ParcelFileDescriptor, override val mimeType: String) :
  ServedMedia, Closeable {
  private val channel = FileInputStream(pfd.fileDescriptor).channel
  override val length: Long = pfd.statSize

  override fun open(offset: Long) = PositionalInputStream(channel, offset)

  override fun close() {
    channel.close()
    pfd.close()
  }
}

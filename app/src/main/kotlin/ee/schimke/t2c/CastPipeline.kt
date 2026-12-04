package ee.schimke.t2c

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Stage {
  IDLE,
  PROBING,
  CONVERTING,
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

  fun init(context: Context) {
    if (!::context.isInitialized) this.context = context.applicationContext
  }

  fun attach(castContext: CastContext) {
    if (this.castContext != null) return
    this.castContext = castContext
    castContext.sessionManager.addSessionManagerListener(sessionListener, CastSession::class.java)
    castContext.sessionManager.currentCastSession?.let(::onConnected)
  }

  fun setSource(uri: Uri, intentType: String?) {
    if (uri == _state.value.sourceUri && _state.value.source != null) return
    cancelCast()
    _state.update {
      it.copy(sourceUri = uri, source = null, plan = null, stage = Stage.PROBING, message = null)
    }
    job = scope.launch {
      try {
        val info = withContext(Dispatchers.IO) { SourceProbe.probe(context, uri, intentType) }
        _state.update { it.copy(source = info, stage = Stage.IDLE) }
        replan()
        if (session != null) start()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.w(TAG, "Probe failed for $uri", e)
        fail("Could not read the video: ${e.message ?: e.javaClass.simpleName}")
      }
    }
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
    job = scope.launch {
      try {
        val url = prepare(uri, source, plan, castSession)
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
        if (source.remote) uri.toString()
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
      is CastPlan.Convert -> {
        _state.update { it.copy(stage = Stage.CONVERTING, progress = null) }
        CastService.start(context, source.title, _state.value.deviceName)
        val file = convertedFile(uri, plan)
        if (!file.exists()) {
          // Keep only the newest conversion in the cache.
          file.parentFile?.listFiles()?.forEach { it.delete() }
          val partial = File(file.parentFile, file.name + ".part")
          Transcoder(context).convert(uri, source, plan, partial) { p ->
            _state.update { it.copy(progress = p) }
          }
          partial.renameTo(file)
        }
        serve(
          castSession,
          FileMedia(file, Mime.MP4),
          source.title,
          source.title.substringBeforeLast('.') + ".mp4",
        )
      }
    }

  private suspend fun serve(
    castSession: CastSession,
    media: ServedMedia,
    title: String,
    fileName: String,
  ): String {
    val server = server ?: withContext(Dispatchers.IO) { MediaHttpServer() }.also { server = it }
    publishedPath?.let(server::unpublish)
    val path = server.publish(media, fileName)
    publishedPath = path
    val host =
      withContext(Dispatchers.IO) { localAddressFacing(castSession) }
        ?: throw IOException("This phone has no address on the receiver's network")
    CastService.start(context, title, _state.value.deviceName)
    return "http://${host.hostAddress}:${server.port}$path"
  }

  private fun load(castSession: CastSession, url: String, source: SourceInfo, plan: CastPlan) {
    val client = castSession.remoteMediaClient ?: throw IOException("The receiver is not ready")
    val contentType = if (plan is CastPlan.Direct) source.containerMime ?: Mime.MP4 else Mime.MP4
    val metadata =
      MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
        putString(MediaMetadata.KEY_TITLE, source.title)
      }
    val info =
      MediaInfo.Builder(url)
        .setContentUrl(url)
        .setContentType(contentType)
        .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
        .setMetadata(metadata)
        .apply { source.durationMs?.let(::setStreamDuration) }
        .build()
    client
      .load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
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
          if (receiver != null && source != null) Negotiator.plan(source, receiver, s.forceConvert)
          else null,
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
    _state.update { it.copy(deviceName = device?.friendlyName, detected = detected) }
    replan()
    start()
  }

  private fun onDisconnected() {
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
    server?.close()
    server = null
    publishedPath = null
    CastService.stop(context)
    _state.update { it.copy(mediaUrl = null, positionMs = 0, durationMs = 0) }
  }

  private fun fail(message: String) {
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

      override fun onSessionStartFailed(session: CastSession, error: Int) =
        fail("Could not connect to the receiver ($error)")

      override fun onSessionSuspended(session: CastSession, reason: Int) {}

      override fun onSessionStarting(session: CastSession) {}

      override fun onSessionEnding(session: CastSession) {}

      override fun onSessionResuming(session: CastSession, sessionId: String) {}

      override fun onSessionResumeFailed(session: CastSession, error: Int) {}
    }

  /** The cached output of [plan] for [uri]: the same video cast again needs no new transcode. */
  private fun convertedFile(uri: Uri, plan: CastPlan.Convert): File {
    val key =
      MessageDigest.getInstance("SHA-256").digest("$uri|$plan".toByteArray()).take(12).joinToString(
        "",
      ) {
        "%02x".format(it)
      }
    return File(File(context.cacheDir, "cast"), "$key.mp4")
  }

  /**
   * This phone's address on the interface that routes to the receiver: a connected UDP socket picks
   * it without sending anything. Falls back to the active network's IPv4 address.
   */
  private fun localAddressFacing(castSession: CastSession): InetAddress? {
    val receiver = castSession.castDevice?.inetAddress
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

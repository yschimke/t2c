package ee.schimke.t2c.desktop

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * One Cast v2 message: the protobuf `CastMessage` the receiver speaks, with a UTF-8 (JSON) payload.
 */
data class CastMessage(
  val source: String,
  val destination: String,
  val namespace: String,
  val payload: String,
) {
  /** The protobuf encoding, without the length prefix. */
  fun encode(): ByteArray {
    val out = ByteArrayOutputStream()
    out.varintField(1, 0) // protocol_version: CASTV2_1_0
    out.stringField(2, source)
    out.stringField(3, destination)
    out.stringField(4, namespace)
    out.varintField(5, 0) // payload_type: STRING
    out.stringField(6, payload)
    return out.toByteArray()
  }

  companion object {
    /**
     * Reads a `CastMessage`; a binary payload (field 7) is skipped, as no namespace here uses it.
     */
    fun decode(bytes: ByteArray): CastMessage {
      var at = 0
      fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
          if (at >= bytes.size) throw IOException("Truncated Cast message")
          val b = bytes[at++].toInt()
          result = result or ((b and 0x7f).toLong() shl shift)
          if (b and 0x80 == 0) return result
          shift += 7
        }
      }
      var source = ""
      var destination = ""
      var namespace = ""
      var payload = ""
      while (at < bytes.size) {
        val key = varint().toInt()
        val field = key ushr 3
        when (key and 7) {
          0 -> varint()
          2 -> {
            val length = varint().toInt()
            if (at + length > bytes.size) throw IOException("Truncated Cast message")
            val text = String(bytes, at, length, Charsets.UTF_8)
            at += length
            when (field) {
              2 -> source = text
              3 -> destination = text
              4 -> namespace = text
              6 -> payload = text
            }
          }
          5 -> at += 4
          1 -> at += 8
          else -> throw IOException("Bad Cast message wire type ${key and 7}")
        }
      }
      return CastMessage(source, destination, namespace, payload)
    }

    private fun ByteArrayOutputStream.varint(value: Long) {
      var v = value
      while (v and 0x7fL.inv() != 0L) {
        write(((v and 0x7f) or 0x80).toInt())
        v = v ushr 7
      }
      write(v.toInt())
    }

    private fun ByteArrayOutputStream.varintField(field: Int, value: Long) {
      varint((field shl 3).toLong())
      varint(value)
    }

    private fun ByteArrayOutputStream.stringField(field: Int, value: String) {
      val bytes = value.toByteArray(Charsets.UTF_8)
      varint(((field shl 3) or 2).toLong())
      varint(bytes.size.toLong())
      write(bytes)
    }
  }
}

/** What the receiver's media session reports. */
data class MediaState(
  val playerState: String,
  val idleReason: String? = null,
  val positionMs: Long = 0,
  val durationMs: Long = 0,
)

/**
 * A Cast v2 connection to one receiver, over TLS on port 8009 (receivers present a self-signed
 * certificate, so it is not checked: the receiver is the one the user picked on their own network).
 * It answers the receiver's heartbeat, launches the Default Media Receiver, and loads and controls
 * media in it.
 */
class CastChannel(
  private val host: String,
  private val port: Int = 8009,
  private val socketFactory: (String, Int) -> Socket = ::tlsSocket,
  private val onMedia: (MediaState) -> Unit = {},
  private val onClosed: (Throwable?) -> Unit = {},
) : Closeable {
  private val senderId = "sender-t2c"
  private lateinit var socket: Socket
  private lateinit var output: OutputStream
  private val requestIds = AtomicInteger(1)
  private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
  private val heartbeat = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "cast-heartbeat").apply { isDaemon = true }
  }
  @Volatile private var closed = false

  /** The launched receiver application's transport, once [launch] has run. */
  @Volatile
  var transportId: String? = null
    private set

  @Volatile
  var mediaSessionId: Int? = null
    private set

  fun connect() {
    socket = socketFactory(host, port)
    output = socket.getOutputStream()
    Thread(::readLoop, "cast-reader-$host").apply { isDaemon = true }.start()
    send(RECEIVER_ID, NS_CONNECTION, buildJsonObject { put("type", "CONNECT") })
    heartbeat.scheduleAtFixedRate(
      { runCatching { send(RECEIVER_ID, NS_HEARTBEAT, buildJsonObject { put("type", "PING") }) } },
      5,
      5,
      TimeUnit.SECONDS,
    )
  }

  /** Launches [appId] (the Default Media Receiver by default), or joins it if it is running. */
  suspend fun launch(appId: String = DEFAULT_MEDIA_RECEIVER): String {
    val status =
      request(
        RECEIVER_ID,
        NS_RECEIVER,
        buildJsonObject {
          put("type", "LAUNCH")
          put("appId", appId)
        },
      )
    val apps = status["status"]?.asObject()?.get("applications")?.asArray().orEmpty()
    val app =
      apps.map { it.asObject() }.firstOrNull { it?.get("appId")?.str() == appId }
        ?: throw IOException("The receiver did not start the media player")
    val transport = app["transportId"]?.str() ?: throw IOException("The receiver sent no transport")
    send(transport, NS_CONNECTION, buildJsonObject { put("type", "CONNECT") })
    transportId = transport
    return transport
  }

  /** Loads [media] (a Cast `MediaInformation`) and returns the media session's id. */
  suspend fun load(media: JsonObject, autoplay: Boolean = true, startAt: Double? = null): Int {
    val transport = transportId ?: launch()
    val status =
      request(
        transport,
        NS_MEDIA,
        buildJsonObject {
          put("type", "LOAD")
          put("media", media)
          put("autoplay", autoplay)
          startAt?.let { put("currentTime", it) }
        },
      )
    when (status["type"]?.str()) {
      "LOAD_FAILED",
      "LOAD_CANCELLED",
      "INVALID_REQUEST",
      "ERROR" ->
        throw IOException(
          "The receiver did not load the video (${status["reason"]?.str() ?: status["type"]?.str()})",
        )
    }
    val id =
      firstMediaStatus(status)?.get("mediaSessionId")?.jsonPrimitive?.intOrNull
        ?: throw IOException("The receiver sent no media session")
    mediaSessionId = id
    return id
  }

  fun play() = mediaCommand("PLAY")

  fun pause() = mediaCommand("PAUSE")

  fun stop() = mediaCommand("STOP")

  fun seek(positionMs: Long) = mediaCommand("SEEK") { put("currentTime", positionMs / 1000.0) }

  private fun mediaCommand(
    type: String,
    extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
  ) {
    val transport = transportId ?: return
    val session = mediaSessionId ?: return
    send(
      transport,
      NS_MEDIA,
      buildJsonObject {
        put("type", type)
        put("mediaSessionId", session)
        put("requestId", requestIds.getAndIncrement())
        extra()
      },
    )
  }

  /** Sends [message] with a fresh request id and waits for the reply that carries it. */
  suspend fun request(destination: String, namespace: String, message: JsonObject): JsonObject {
    val id = requestIds.getAndIncrement()
    val reply = CompletableDeferred<JsonObject>()
    pending[id] = reply
    try {
      send(destination, namespace, JsonObject(message + ("requestId" to JsonPrimitive(id))))
      return withTimeout(20_000) { reply.await() }
    } finally {
      pending.remove(id)
    }
  }

  @Synchronized
  private fun send(destination: String, namespace: String, payload: JsonObject) {
    if (closed) throw IOException("The receiver connection is closed")
    writeFrame(CastMessage(senderId, destination, namespace, payload.toString()))
  }

  /** A message on the wire: its length, big-endian, then the protobuf. */
  private fun writeFrame(message: CastMessage) {
    val bytes = message.encode()
    val frame = java.nio.ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes)
    output.write(frame.array())
    output.flush()
  }

  private fun readLoop() {
    var failure: Throwable? = null
    try {
      val input = DataInputStream(socket.getInputStream())
      while (!closed) {
        val length = input.readInt()
        if (length < 0 || length > MAX_MESSAGE) throw IOException("Bad Cast message length $length")
        val message = CastMessage.decode(ByteArray(length).also(input::readFully))
        handle(message)
      }
    } catch (e: EOFException) {
      // The receiver hung up.
    } catch (e: Exception) {
      if (!closed) failure = e
    }
    val wasOpen = !closed
    close()
    pending.values.forEach { it.completeExceptionally(IOException("The receiver disconnected")) }
    if (wasOpen) onClosed(failure)
  }

  private fun handle(message: CastMessage) {
    val payload = runCatching { Json.parseToJsonElement(message.payload).asObject() }.getOrNull()
    payload ?: return
    val type = payload["type"]?.str()
    when {
      message.namespace == NS_HEARTBEAT && type == "PING" ->
        runCatching { send(message.source, NS_HEARTBEAT, buildJsonObject { put("type", "PONG") }) }
      message.namespace == NS_CONNECTION && type == "CLOSE" -> {
        if (message.source == transportId || message.source == RECEIVER_ID) {
          val wasOpen = !closed
          close()
          if (wasOpen) onClosed(null)
        }
        return
      }
    }
    if (message.namespace == NS_MEDIA && type == "MEDIA_STATUS") {
      firstMediaStatus(payload)?.let { status ->
        status["mediaSessionId"]?.jsonPrimitive?.intOrNull?.let { mediaSessionId = it }
        val duration =
          status["media"]?.asObject()?.get("duration")?.jsonPrimitive?.content?.toDoubleOrNull()
        onMedia(
          MediaState(
            playerState = status["playerState"]?.str() ?: "IDLE",
            idleReason = status["idleReason"]?.str(),
            positionMs =
              ((status["currentTime"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0) * 1000)
                .toLong(),
            durationMs = ((duration ?: 0.0) * 1000).toLong(),
          ),
        )
      }
    }
    val id = payload["requestId"]?.jsonPrimitive?.intOrNull ?: return
    pending[id]?.complete(payload)
  }

  override fun close() {
    if (closed) return
    closed = true
    heartbeat.shutdownNow()
    if (::socket.isInitialized) {
      runCatching {
        transportId?.let { t ->
          synchronized(this) {
            writeFrame(CastMessage(senderId, t, NS_CONNECTION, """{"type":"CLOSE"}"""))
          }
        }
      }
      runCatching { socket.close() }
    }
  }

  companion object {
    const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
    const val RECEIVER_ID = "receiver-0"
    const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
    private const val MAX_MESSAGE = 64 * 1024

    private fun firstMediaStatus(payload: JsonObject): JsonObject? =
      payload["status"]?.asArray()?.firstOrNull()?.asObject()

    /** A TLS socket that accepts the receiver's self-signed certificate. */
    fun tlsSocket(host: String, port: Int): Socket {
      val trustAll =
        object : X509TrustManager {
          override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

          override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}

          override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
      val context = SSLContext.getInstance("TLS")
      context.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
      val raw = Socket()
      raw.connect(InetSocketAddress(host, port), 5000)
      return context.socketFactory.createSocket(raw, host, port, true).apply { soTimeout = 0 }
    }
  }
}

private fun kotlinx.serialization.json.JsonElement.asObject(): JsonObject? = this as? JsonObject

private fun kotlinx.serialization.json.JsonElement.asArray():
  kotlinx.serialization.json.JsonArray? = this as? kotlinx.serialization.json.JsonArray

private fun kotlinx.serialization.json.JsonElement.str(): String? =
  (this as? JsonPrimitive)?.takeIf { it.isString }?.content

package ee.schimke.t2c

import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.URI
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** An HTTP response from the stream's origin. */
class OriginResponse(
  val code: Int,
  /** Header names in lower case. */
  val headers: Map<String, String>,
  val url: String,
  val body: InputStream,
) {
  val contentType: String?
    get() = headers["content-type"]

  val contentLength: Long?
    get() = headers["content-length"]?.toLongOrNull()?.takeIf { it >= 0 }

  fun text(limit: Int = 8 * 1024 * 1024): String = body.use {
    String(it.readNBytesCompat(limit), Charsets.UTF_8)
  }
}

/**
 * Fetches from an IPTV origin with the playlist's headers (User-Agent, Referer, cookies), following
 * redirects between http and https too, which HttpURLConnection alone won't.
 */
class Origin(val headers: Map<String, String> = emptyMap()) {
  fun get(url: String, range: String? = null, readTimeoutMs: Int = 20_000): OriginResponse {
    var current = url
    repeat(10) {
      val connection = URL(current).openConnection() as HttpURLConnection
      connection.instanceFollowRedirects = false
      connection.connectTimeout = 15_000
      connection.readTimeout = readTimeoutMs
      connection.setRequestProperty("User-Agent", DEFAULT_USER_AGENT)
      headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
      range?.let { connection.setRequestProperty("Range", it) }
      val code = connection.responseCode
      if (code in 300..399 && code != 304) {
        val location =
          connection.getHeaderField("Location") ?: throw IOException("Redirect without a location")
        connection.disconnect()
        current = URI(current).resolve(location).toString()
        return@repeat
      }
      val responseHeaders =
        connection.headerFields
          .filterKeys { it != null }
          .mapKeys { it.key.lowercase() }
          .mapValues { it.value.joinToString(", ") }
      val body =
        if (code >= 400) connection.errorStream ?: ByteArrayInputStream(ByteArray(0))
        else connection.inputStream
      return OriginResponse(code, responseHeaders, current, body)
    }
    throw IOException("Too many redirects from $url")
  }

  fun text(url: String): Pair<String, String> {
    val response = get(url)
    if (response.code >= 400) {
      response.body.close()
      throw IOException("HTTP ${response.code} from ${hostOf(url)}")
    }
    return response.url to response.text()
  }

  companion object {
    const val DEFAULT_USER_AGENT = "t2c/0.1 (Android; Cast)"

    fun hostOf(url: String) = runCatching { URI(url).host }.getOrNull() ?: url
  }
}

/** What the first bytes of a URL say it is. */
enum class Sniffed {
  HLS,
  DASH,
  M3U_PLAYLIST,
  TS,
  OTHER,
}

object Sniffer {
  /** Classifies by content, then by type and extension. */
  fun classify(head: ByteArray, contentType: String?, url: String): Sniffed {
    val text =
      String(head, 0, minOf(head.size, 4096), Charsets.UTF_8).trimStart(BOM, ' ', '\r', '\n', '\t')
    if (text.startsWith("#EXTM3U") || text.startsWith("#EXTINF")) {
      return if (HlsPlaylist.isHls(text)) Sniffed.HLS else Sniffed.M3U_PLAYLIST
    }
    if (text.startsWith("<?xml") && "<MPD" in text || text.startsWith("<MPD")) return Sniffed.DASH
    if (
      head.size >= 2 * Ts.PACKET + 1 &&
        head[0].toInt() == Ts.SYNC &&
        head[Ts.PACKET].toInt() == Ts.SYNC &&
        head[2 * Ts.PACKET].toInt() == Ts.SYNC
    ) {
      return Sniffed.TS
    }
    val type = contentType?.lowercase().orEmpty()
    val path = url.substringBefore('?').lowercase()
    return when {
      "mpegurl" in type || path.endsWith(".m3u8") -> Sniffed.HLS
      "dash+xml" in type || path.endsWith(".mpd") -> Sniffed.DASH
      "mp2t" in type || path.endsWith(".ts") -> Sniffed.TS
      path.endsWith(".m3u") -> Sniffed.M3U_PLAYLIST
      else -> Sniffed.OTHER
    }
  }
}

/**
 * Relays an HLS or DASH stream for the receiver: adds the origin's headers, which the receiver
 * can't send, and CORS, which the origin may not, and points the manifest's absolute URLs back
 * through the phone. Relative URLs need nothing: the proxy path keeps the origin's path, so they
 * resolve under it. A URL `https://cdn.example/a/b.m3u8?t=1` is served as
 * `<prefix>https/cdn.example/a/b.m3u8?t=1`.
 */
class StreamProxy(
  private val origin: Origin,
  /** Drops the HLS renditions this turns down from master playlists. */
  private val keepVariant: ((HlsPlaylist.Variant) -> Boolean)? = null,
) {
  val handler = RouteHandler { subPath, request ->
    val url = originUrl(subPath) ?: return@RouteHandler Reply.Status(404)
    val response = origin.get(url, range = request.headers["range"])
    val prefix =
      "http://${request.headers["host"]}" + request.path.removeSuffix(subPath.substringBefore('?'))
    val type = response.contentType
    if (isManifest(type, url) && response.code < 300) {
      var text = response.text()
      if (keepVariant != null && HlsPlaylist.isMaster(text)) {
        text = HlsPlaylist.filterMaster(text, response.url, keepVariant)
      }
      text = rewrite(text, prefix, response.url)
      Reply.Bytes(
        text.toByteArray(),
        type ?: if (url.contains(".mpd")) Mime.DASH else "application/vnd.apple.mpegurl",
      )
    } else {
      val headers = buildMap {
        type?.let { put("Content-Type", it) }
        response.headers["content-range"]?.let { put("Content-Range", it) }
        response.headers["accept-ranges"]?.let { put("Accept-Ranges", it) }
      }
      Reply.Stream(response.code, headers, response.contentLength, response.body)
    }
  }

  companion object {
    /** The path under a proxy prefix for [url]. */
    fun pathFor(url: String): String {
      val scheme = url.substringBefore("://")
      return "$scheme/" + url.substringAfter("://")
    }

    fun originUrl(subPath: String): String? {
      val scheme = subPath.substringBefore('/')
      if (scheme != "http" && scheme != "https") return null
      val rest = subPath.substringAfter('/', "")
      return if (rest.isEmpty()) null else "$scheme://$rest"
    }

    fun isManifest(contentType: String?, url: String): Boolean {
      val type = contentType?.lowercase().orEmpty()
      val path = url.substringBefore('?').lowercase()
      return "mpegurl" in type ||
        "dash+xml" in type ||
        path.endsWith(".m3u8") ||
        path.endsWith(".mpd")
    }

    private val ABSOLUTE = Regex("""(xmlns(?::[\w.-]+)?\s*=\s*["'])?\b(https?)://""")

    private val URI_ATTRIBUTE = Regex("""URI="([^"]*)"""")
    private val BASE_URL = Regex("""<BaseURL>""", RegexOption.IGNORE_CASE)
    private val ROOTED_BASE_URL =
      Regex("""(<BaseURL\b[^>]*>\s*)(/[^<]*?)(\s*</BaseURL>)""", RegexOption.IGNORE_CASE)
    private val ROOTED_SEGMENT =
      Regex("""(\b(?:media|initialization|sourceURL|index)\s*=\s*")(/[^"]*)"""")
    private val MPD_OPEN = Regex("""<MPD\b[^>]*>""")

    /**
     * Points every URL in a manifest through [prefix]. [manifestUrl] is where the manifest was
     * finally fetched from, after redirects: HLS URIs are first made absolute against it (a panel
     * often redirects to a CDN, so relative URIs must not resolve under the first URL), and a DASH
     * manifest with no BaseURL gets one. XML namespaces are left alone.
     */
    fun rewrite(manifest: String, prefix: String, manifestUrl: String): String {
      val absolute =
        if (manifest.trimStart(BOM).startsWith("#EXTM3U")) {
          manifest.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
              trimmed.isEmpty() -> line
              trimmed.startsWith("#") ->
                URI_ATTRIBUTE.replace(line) {
                  "URI=\"${resolveUrl(manifestUrl, it.groupValues[1])}\""
                }
              else -> resolveUrl(manifestUrl, trimmed)
            }
          }
        } else if (BASE_URL.containsMatchIn(manifest)) {
          // A root- or protocol-relative BaseURL would resolve against the phone, outside the
          // proxy's path: make it absolute against where the manifest came from.
          ROOTED_BASE_URL.replace(manifest) {
            it.groupValues[1] + resolveUrl(manifestUrl, it.groupValues[2]) + it.groupValues[3]
          }
        } else {
          val base = manifestUrl.substringBefore('?').substringBeforeLast('/') + "/"
          MPD_OPEN.find(manifest)?.let {
            manifest.replaceRange(it.range.last + 1, it.range.last + 1, "<BaseURL>$base</BaseURL>")
          } ?: manifest
        }
      // Rooted segment references (SegmentTemplate media and initialization, SegmentURL) would
      // escape the proxy's path too.
      val rooted =
        if (manifest.trimStart(BOM).startsWith("#EXTM3U")) absolute
        else
          ROOTED_SEGMENT.replace(absolute) {
            it.groupValues[1] + resolveUrl(manifestUrl, it.groupValues[2]) + "\""
          }
      return ABSOLUTE.replace(rooted) { m ->
        if (m.groupValues[1].isNotEmpty()) m.value else "$prefix${m.groupValues[2]}/"
      }
    }

    private fun resolveUrl(base: String, ref: String): String =
      if (ref.startsWith("data:") || ref.startsWith("skd:")) ref
      else
        try {
          URI(base).resolve(ref.replace(" ", "%20")).toString()
        } catch (_: Exception) {
          ref
        }
  }
}

/** A transport stream from UDP or RTP, unicast or multicast: `udp://@239.0.0.1:1234`. */
class UdpTsInputStream(uri: URI, private val multicastLock: () -> AutoCloseable? = { null }) :
  InputStream() {
  private val rtp = uri.scheme == "rtp"
  private val group: InetAddress? =
    uri.host?.takeIf { it.isNotEmpty() }?.let(InetAddress::getByName)
  private val socket = MulticastSocket(uri.port.takeIf { it > 0 } ?: 1234)
  private val lock = multicastLock()
  private val datagram = DatagramPacket(ByteArray(65536), 65536)
  private var buffer = ByteArray(0)
  private var at = 0

  init {
    socket.soTimeout = 15_000
    if (group != null && group.isMulticastAddress) {
      socket.joinGroup(InetSocketAddress(group, socket.localPort), null)
    }
  }

  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
  }

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    while (at >= buffer.size) {
      socket.receive(datagram)
      val data = datagram.data
      val skip = if (rtp) rtpHeaderLength(data, datagram.length) else 0
      buffer = data.copyOfRange(datagram.offset + skip, datagram.offset + datagram.length)
      at = 0
    }
    val n = minOf(len, buffer.size - at)
    buffer.copyInto(b, off, at, at + n)
    at += n
    return n
  }

  override fun close() {
    try {
      if (group != null && group.isMulticastAddress) {
        socket.leaveGroup(InetSocketAddress(group, socket.localPort), null)
      }
    } catch (_: IOException) {}
    socket.close()
    lock?.close()
  }

  companion object {
    /** The RTP header's length (version 2): fixed part, CSRCs, and the extension if flagged. */
    fun rtpHeaderLength(p: ByteArray, length: Int): Int {
      if (length < 12 || (p[0].toInt() and 0xc0) != 0x80) return 0
      var header = 12 + 4 * (p[0].toInt() and 0x0f)
      if (p[0].toInt() and 0x10 != 0 && length >= header + 4) {
        val words = ((p[header + 2].toInt() and 0xff) shl 8) or (p[header + 3].toInt() and 0xff)
        header += 4 + 4 * words
      }
      return header.coerceAtMost(length)
    }

    /** Parses `udp://@239.0.0.1:1234` and `udp://239.0.0.1:1234` alike. */
    fun uriOf(url: String): URI = URI(url.replace("://@", "://"))
  }
}

/**
 * The transport stream of an HLS playlist, as one continuous stream: it follows a live playlist as
 * it grows and decrypts AES-128 segments. A master playlist's variant is chosen by [pickVariant].
 */
class HlsTsInputStream(
  private val origin: Origin,
  url: String,
  pickVariant: (List<HlsPlaylist.Variant>) -> HlsPlaylist.Variant?,
) : InputStream() {
  private val mediaUrl: String
  private var nextSequence: Long? = null
  private var current: InputStream? = null
  private var ended = false
  private var lastRefresh = 0L
  private var targetDuration = 6.0
  private val pending = ArrayDeque<HlsPlaylist.Segment>()
  @Volatile private var closed = false

  init {
    val (finalUrl, text) = origin.text(url)
    mediaUrl =
      if (HlsPlaylist.isMaster(text)) {
        val variants = HlsPlaylist.parseMaster(text, finalUrl)
        (pickVariant(variants) ?: variants.firstOrNull())?.url
          ?: throw IOException("No variant in the HLS playlist")
      } else finalUrl
  }

  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
  }

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    while (!closed) {
      val stream = current ?: nextSegment() ?: return -1
      val n = stream.read(b, off, len)
      if (n >= 0) return n
      stream.close()
      current = null
    }
    return -1
  }

  private fun nextSegment(): InputStream? {
    while (pending.isEmpty()) {
      if (ended) return null
      val wait = (targetDuration * 500).toLong() - (System.currentTimeMillis() - lastRefresh)
      if (nextSequence != null && wait > 0) Thread.sleep(wait)
      refresh()
    }
    val segment = pending.removeFirst()
    val response = origin.get(segment.url)
    if (response.code >= 400) {
      response.body.close()
      throw IOException("HTTP ${response.code} for a segment from ${Origin.hostOf(segment.url)}")
    }
    current = decrypt(segment, response.body)
    return current
  }

  private fun refresh() {
    lastRefresh = System.currentTimeMillis()
    val (finalUrl, text) = origin.text(mediaUrl)
    val playlist = HlsPlaylist.parseMedia(text, finalUrl)
    if (playlist.initUrl != null)
      throw IOException("fMP4 HLS segments can't be re-cut on the phone")
    targetDuration = playlist.targetDuration
    ended = playlist.ended
    val from = nextSequence
    val fresh =
      if (from == null) {
        // Live: start near the live edge; a finished playlist plays from its start.
        if (playlist.ended) playlist.segments else playlist.segments.takeLast(3)
      } else playlist.segments.filter { it.sequence >= from }
    pending.addAll(fresh)
    fresh.lastOrNull()?.let { nextSequence = it.sequence + 1 }
  }

  private val keys = mutableMapOf<String, ByteArray>()

  private fun decrypt(segment: HlsPlaylist.Segment, body: InputStream): InputStream {
    val key = segment.key ?: return body
    if (key.method == "NONE") return body
    if (key.method != "AES-128") throw IOException("HLS ${key.method} encryption isn't supported")
    val bytes = keys.getOrPut(key.url) { origin.get(key.url).body.use { it.readNBytesCompat(64) } }
    val iv =
      key.iv
        ?: ByteArray(16).also { iv ->
          var s = segment.sequence
          for (i in 15 downTo 8) {
            iv[i] = s.toByte()
            s = s shr 8
          }
        }
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(bytes, "AES"), IvParameterSpec(iv))
    return CipherInputStream(body, cipher)
  }

  override fun close() {
    closed = true
    current?.close()
  }
}

/** Counts the bytes read, for the screen's rate. */
class CountingInputStream(input: InputStream, private val onRead: (Int) -> Unit) :
  FilterInputStream(input) {
  override fun read(b: ByteArray, off: Int, len: Int): Int =
    super.read(b, off, len).also { if (it > 0) onRead(it) }
}

/** InputStream.readNBytes is Android 13+. */
fun InputStream.readNBytesCompat(limit: Int): ByteArray {
  val out = java.io.ByteArrayOutputStream()
  val buffer = ByteArray(16 * 1024)
  while (out.size() < limit) {
    val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
    if (n < 0) break
    out.write(buffer, 0, n)
  }
  return out.toByteArray()
}

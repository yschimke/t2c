package ee.schimke.t2c

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Bytes the server can hand out, from any offset. */
interface ServedMedia {
  val mimeType: String
  val length: Long

  fun open(offset: Long): InputStream
}

/**
 * An InputStream over a FileChannel that reads at its own position (pread), so any number of range
 * requests can read one descriptor at once. Closing it leaves the channel open.
 */
class PositionalInputStream(private val channel: FileChannel, private var position: Long) :
  InputStream() {
  override fun read(): Int {
    val one = ByteArray(1)
    return if (read(one, 0, 1) == 1) one[0].toInt() and 0xff else -1
  }

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    if (len == 0) return 0
    val n = channel.read(ByteBuffer.wrap(b, off, len), position)
    if (n > 0) position += n
    return n
  }

  override fun skip(n: Long): Long {
    val skipped = n.coerceIn(0, (channel.size() - position).coerceAtLeast(0))
    position += skipped
    return skipped
  }
}

/** A finished file in the app's cache: what a transcode writes. */
class FileMedia(file: File, override val mimeType: String) : ServedMedia, Closeable {
  private val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)
  override val length: Long = file.length()

  override fun open(offset: Long): InputStream = PositionalInputStream(channel, offset)

  override fun close() = channel.close()
}

class ByteArrayMedia(private val bytes: ByteArray, override val mimeType: String) : ServedMedia {
  override val length: Long
    get() = bytes.size.toLong()

  override fun open(offset: Long): InputStream =
    bytes.inputStream(offset.toInt(), bytes.size - offset.toInt())
}

/**
 * A small HTTP/1.1 server for the cast receiver to fetch media from: GET and HEAD with single byte
 * ranges (the receiver seeks with them), keep-alive, and the CORS headers a receiver's player
 * wants. Each published media gets a random path, so another host on the network cannot guess it.
 */
class MediaHttpServer(bindAddress: InetAddress? = null, port: Int = 0) : Closeable {
  private val serverSocket = ServerSocket(port, 50, bindAddress)
  private val media = ConcurrentHashMap<String, ServedMedia>()
  private val random = SecureRandom()
  private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
    Thread(r, "cast-http").apply { isDaemon = true }
  }

  @Volatile private var closed = false

  val port: Int
    get() = serverSocket.localPort

  init {
    pool.execute(::acceptLoop)
  }

  /** Serve [served] and return its path, such as `/m/3f…/movie.mp4`. */
  fun publish(served: ServedMedia, fileName: String): String {
    val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
    val path = "/m/$token/" + URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
    media[path] = served
    return path
  }

  fun unpublish(path: String) {
    (media.remove(path) as? Closeable)?.close()
  }

  override fun close() {
    closed = true
    serverSocket.close()
    pool.shutdownNow()
    media.keys.toList().forEach(::unpublish)
  }

  private fun acceptLoop() {
    while (!closed) {
      val socket =
        try {
          serverSocket.accept()
        } catch (e: IOException) {
          if (closed) return else continue
        }
      pool.execute { serve(socket) }
    }
  }

  private fun serve(socket: Socket) {
    socket.use {
      it.soTimeout = 30_000
      it.tcpNoDelay = true
      val input = BufferedInputStream(it.getInputStream())
      val output = BufferedOutputStream(it.getOutputStream(), 64 * 1024)
      try {
        while (!closed) {
          val request = readRequest(input) ?: return
          val keepAlive = respond(request, output)
          output.flush()
          if (!keepAlive) return
        }
      } catch (_: SocketException) {
        // The receiver closed the connection mid-response: usual when it seeks.
      } catch (_: IOException) {}
    }
  }

  internal data class Request(
    val method: String,
    val path: String,
    val version: String,
    val headers: Map<String, String>,
  )

  private fun readRequest(input: InputStream): Request? {
    val requestLine = readLine(input) ?: return null
    val parts = requestLine.split(' ')
    if (parts.size != 3) return null
    val headers = mutableMapOf<String, String>()
    var total = requestLine.length
    while (true) {
      val line = readLine(input) ?: return null
      if (line.isEmpty()) break
      total += line.length
      if (total > 16 * 1024) return null
      val colon = line.indexOf(':')
      if (colon > 0)
        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
    }
    return Request(parts[0], parts[1].substringBefore('?'), parts[2], headers)
  }

  private fun readLine(input: InputStream): String? {
    val sb = StringBuilder()
    while (true) {
      val c = input.read()
      if (c == -1) return if (sb.isEmpty()) null else sb.toString()
      if (c == '\n'.code) return sb.toString().trimEnd('\r')
      if (sb.length > 8 * 1024) return null
      sb.append(c.toChar())
    }
  }

  /** Writes the response; true when the connection can take another request. */
  private fun respond(request: Request, out: OutputStream): Boolean {
    val keepAlive =
      request.version == "HTTP/1.1" && !request.headers["connection"].equals("close", true)
    val base = buildMap {
      put("Access-Control-Allow-Origin", "*")
      put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
      put("Access-Control-Allow-Headers", "Range, Content-Type")
      put("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
      put("Connection", if (keepAlive) "keep-alive" else "close")
    }

    if (request.method == "OPTIONS") {
      writeHead(out, 204, "No Content", base + ("Content-Length" to "0"))
      return keepAlive
    }
    if (request.method != "GET" && request.method != "HEAD") {
      writeHead(
        out,
        405,
        "Method Not Allowed",
        base + mapOf("Allow" to "GET, HEAD, OPTIONS", "Content-Length" to "0"),
      )
      return keepAlive
    }
    val served = media[request.path]
    if (served == null) {
      writeHead(out, 404, "Not Found", base + ("Content-Length" to "0"))
      return keepAlive
    }

    val length = served.length
    val headers = base + mapOf("Content-Type" to served.mimeType, "Accept-Ranges" to "bytes")
    val range = request.headers["range"]?.let { parseRange(it, length) }
    if (range == UNSATISFIABLE) {
      writeHead(
        out,
        416,
        "Range Not Satisfiable",
        headers + mapOf("Content-Range" to "bytes */$length", "Content-Length" to "0"),
      )
      return keepAlive
    }

    val (start, end) = range ?: (0L to length - 1)
    val count = (end - start + 1).coerceAtLeast(0)
    if (range != null) {
      writeHead(
        out,
        206,
        "Partial Content",
        headers +
          mapOf("Content-Range" to "bytes $start-$end/$length", "Content-Length" to "$count"),
      )
    } else {
      writeHead(out, 200, "OK", headers + ("Content-Length" to "$count"))
    }
    if (request.method == "GET" && count > 0) {
      served.open(start).use { copy(it, out, count) }
    }
    return keepAlive
  }

  private fun writeHead(
    out: OutputStream,
    code: Int,
    reason: String,
    headers: Map<String, String>,
  ) {
    val head = buildString {
      append("HTTP/1.1 $code $reason\r\n")
      headers.forEach { (k, v) -> append("$k: $v\r\n") }
      append("\r\n")
    }
    out.write(head.toByteArray(Charsets.ISO_8859_1))
  }

  private fun copy(input: InputStream, out: OutputStream, count: Long) {
    val buffer = ByteArray(64 * 1024)
    var left = count
    while (left > 0) {
      val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
      if (n < 0) throw IOException("Media ended $left bytes early")
      out.write(buffer, 0, n)
      left -= n
    }
  }

  companion object {
    private val UNSATISFIABLE = -1L to -1L

    /**
     * The one range `bytes=a-b`, `bytes=a-` or `bytes=-n` asks for, as inclusive offsets; null to
     * send the whole body (no range, a malformed one, or several, which a 200 answers too).
     */
    internal fun parseRange(header: String, length: Long): Pair<Long, Long>? {
      val spec = header.trim()
      if (!spec.startsWith("bytes=", ignoreCase = true)) return null
      val value = spec.substring(6).trim()
      if (',' in value) return null
      val dash = value.indexOf('-')
      if (dash < 0) return null
      val first = value.substring(0, dash).trim()
      val last = value.substring(dash + 1).trim()
      return when {
        first.isEmpty() -> {
          val suffix = last.toLongOrNull() ?: return null
          if (suffix <= 0 || length == 0L) UNSATISFIABLE
          else (length - suffix).coerceAtLeast(0) to length - 1
        }
        else -> {
          val start = first.toLongOrNull() ?: return null
          val end = if (last.isEmpty()) length - 1 else last.toLongOrNull() ?: return null
          if (start >= length || end < start) UNSATISFIABLE else start to minOf(end, length - 1)
        }
      }
    }
  }
}

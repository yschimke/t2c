package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import org.junit.After
import org.junit.Test

class MediaHttpServerTest {
  private val bytes = ByteArray(200_000) { (it * 31 % 251).toByte() }
  private val server = MediaHttpServer(InetAddress.getLoopbackAddress())

  @After fun close() = server.close()

  private fun connect(path: String, method: String = "GET", range: String? = null) =
    (URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection).apply {
      requestMethod = method
      range?.let { setRequestProperty("Range", it) }
    }

  @Test
  fun `serves the whole body with its length and type`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "my film.mp4")
    assertThat(path).endsWith("/my%20film.mp4")
    val c = connect(path)
    assertThat(c.responseCode).isEqualTo(200)
    assertThat(c.contentType).isEqualTo("video/mp4")
    assertThat(c.getHeaderField("Accept-Ranges")).isEqualTo("bytes")
    assertThat(c.getHeaderField("Access-Control-Allow-Origin")).isEqualTo("*")
    assertThat(c.inputStream.readBytes()).isEqualTo(bytes)
  }

  @Test
  fun `answers a range with 206 and just those bytes`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "a.mp4")
    val c = connect(path, range = "bytes=1000-1999")
    assertThat(c.responseCode).isEqualTo(206)
    assertThat(c.getHeaderField("Content-Range")).isEqualTo("bytes 1000-1999/200000")
    assertThat(c.inputStream.readBytes()).isEqualTo(bytes.copyOfRange(1000, 2000))
  }

  @Test
  fun `open-ended and suffix ranges`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "a.mp4")
    assertThat(connect(path, range = "bytes=199990-").inputStream.readBytes())
      .isEqualTo(bytes.copyOfRange(199_990, 200_000))
    assertThat(connect(path, range = "bytes=-5").inputStream.readBytes())
      .isEqualTo(bytes.copyOfRange(199_995, 200_000))
  }

  @Test
  fun `a range past the end is 416`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "a.mp4")
    val c = connect(path, range = "bytes=300000-")
    assertThat(c.responseCode).isEqualTo(416)
    assertThat(c.getHeaderField("Content-Range")).isEqualTo("bytes */200000")
  }

  @Test
  fun `HEAD has the headers and no body`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "a.mp4")
    val c = connect(path, method = "HEAD")
    assertThat(c.responseCode).isEqualTo(200)
    assertThat(c.getHeaderField("Content-Length")).isEqualTo("200000")
  }

  @Test
  fun `unknown and unpublished paths are 404`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "a.mp4")
    assertThat(connect("/m/nope/a.mp4").responseCode).isEqualTo(404)
    server.unpublish(path)
    assertThat(connect(path).responseCode).isEqualTo(404)
  }

  @Test
  fun `keeps the connection for a second request`() {
    val path = server.publish(ByteArrayMedia(bytes, "video/mp4"), "a.mp4")
    Socket("127.0.0.1", server.port).use { s ->
      val out = s.getOutputStream()
      val input = s.getInputStream().buffered()
      repeat(2) { i ->
        out.write("GET $path HTTP/1.1\r\nHost: x\r\nRange: bytes=$i-${i + 9}\r\n\r\n".toByteArray())
        out.flush()
        val head = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
        assertThat(head.first()).isEqualTo("HTTP/1.1 206 Partial Content")
        assertThat(
            ByteArray(10).also { b ->
              var n = 0
              while (n < 10) n += input.read(b, n, 10 - n)
            },
          )
          .isEqualTo(bytes.copyOfRange(i, i + 10))
      }
    }
  }

  @Test
  fun `file media reads at random from concurrent streams`() {
    val file =
      File.createTempFile("media", ".mp4").apply {
        writeBytes(bytes)
        deleteOnExit()
      }
    FileMedia(file, "video/mp4").use { media ->
      val a = media.open(10)
      val b = media.open(100_000)
      assertThat(a.readNBytes(5)).isEqualTo(bytes.copyOfRange(10, 15))
      assertThat(b.readNBytes(5)).isEqualTo(bytes.copyOfRange(100_000, 100_005))
      assertThat(a.readNBytes(5)).isEqualTo(bytes.copyOfRange(15, 20))
    }
  }

  @Test
  fun `parses ranges`() {
    assertThat(MediaHttpServer.parseRange("bytes=0-", 10)).isEqualTo(0L to 9L)
    assertThat(MediaHttpServer.parseRange("bytes=5-100", 10)).isEqualTo(5L to 9L)
    assertThat(MediaHttpServer.parseRange("bytes=-100", 10)).isEqualTo(0L to 9L)
    assertThat(MediaHttpServer.parseRange("bytes=0-1,4-5", 10)).isNull()
    assertThat(MediaHttpServer.parseRange("items=0-1", 10)).isNull()
    assertThat(MediaHttpServer.parseRange("bytes=9-3", 10)).isEqualTo(-1L to -1L)
  }

  private fun readLine(input: java.io.InputStream): String {
    val sb = StringBuilder()
    while (true) {
      val c = input.read()
      if (c == -1 || c == '\n'.code) return sb.toString().trimEnd('\r')
      sb.append(c.toChar())
    }
  }
}

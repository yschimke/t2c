package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.file.Files
import org.junit.After
import org.junit.Test

/** The proxy and the relay end to end, over loopback HTTP: an "origin" server, and the phone's. */
class StreamingTest {
  private val origin = MediaHttpServer(InetAddress.getLoopbackAddress())
  private val phone = MediaHttpServer(InetAddress.getLoopbackAddress())

  @After
  fun close() {
    origin.close()
    phone.close()
  }

  private fun get(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, ByteArray> {
    val c = URL(url).openConnection() as HttpURLConnection
    headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
    val code = c.responseCode
    return code to
      (if (code < 400) c.inputStream else c.errorStream).use { it?.readBytes() ?: ByteArray(0) }
  }

  @Test
  fun `the proxy adds the playlist's headers and rewrites the manifest`() {
    val seen = mutableListOf<String?>()
    lateinit var base: String
    val prefix =
      origin.publish(
        RouteHandler { sub, request ->
          seen += request.headers["user-agent"]
          when (sub) {
            "master.m3u8" ->
              Reply.Bytes(
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n${base}low.m3u8\n".toByteArray(),
                "application/vnd.apple.mpegurl",
              )
            "seg.ts" -> Reply.Bytes(ByteArray(1000) { 1 }, Mime.TS)
            else -> null
          }
        },
      )
    base = "http://127.0.0.1:${origin.port}$prefix"

    val proxy = phone.publish(StreamProxy(Origin(mapOf("User-Agent" to "VLC/3.0"))).handler)
    val phoneBase = "http://127.0.0.1:${phone.port}$proxy"
    val (code, body) = get(phoneBase + StreamProxy.pathFor(base + "master.m3u8"))
    assertThat(code).isEqualTo(200)
    assertThat(String(body)).contains("${phoneBase}http/127.0.0.1:${origin.port}${prefix}low.m3u8")
    assertThat(String(body)).doesNotContain("\nlow.m3u8")
    assertThat(seen).containsExactly("VLC/3.0")

    // Segments stream through, ranges and all.
    val (partial, bytes) =
      get(phoneBase + StreamProxy.pathFor(base + "seg.ts"), mapOf("Range" to "bytes=10-19"))
    assertThat(partial).isEqualTo(206)
    assertThat(bytes).hasLength(10)
  }

  @Test
  fun `the origin client follows redirects and reports the final URL`() {
    val prefix =
      origin.publish(
        RouteHandler { sub, _ ->
          if (sub == "a")
            Reply.Stream(302, mapOf("Location" to "b"), 0, ByteArrayInputStream(ByteArray(0)))
          else Reply.Bytes("#EXTM3U\n".toByteArray(), "audio/x-mpegurl")
        },
      )
    val (finalUrl, text) = Origin().text("http://127.0.0.1:${origin.port}${prefix}a")
    assertThat(finalUrl).endsWith("${prefix}b")
    assertThat(text).isEqualTo("#EXTM3U\n")
  }

  @Test
  fun `a live TS over HTTP is relayed as HLS the receiver can fetch`() {
    val ts = SyntheticTs.stream(8)
    // An Xtream-style live channel: no length, the body just runs.
    val prefix =
      origin.publish(
        RouteHandler { _, _ ->
          Reply.Stream(200, mapOf("Content-Type" to Mime.TS), null, ByteArrayInputStream(ts))
        },
      )
    val response = Origin().get("http://127.0.0.1:${origin.port}${prefix}live/u/p/1.ts")
    assertThat(response.contentLength).isNull()

    val input = java.io.BufferedInputStream(response.body)
    input.mark(8 * 1024 * 1024)
    val layout = TsProbe.probe(input)!!
    input.reset()
    val dir = Files.createTempDirectory("live").toFile()
    val hls = LiveHls(dir, keepAll = false)
    val segmenter = TsSegmenter(layout, hls)
    val reader = TsPacketReader(input)
    val packet = ByteArray(Ts.PACKET)
    while (reader.next(packet)) segmenter.feed(packet)
    segmenter.finish()

    val live = phone.publish(hls.handler)
    val (code, playlist) = get("http://127.0.0.1:${phone.port}${live}live.m3u8")
    assertThat(code).isEqualTo(200)
    val text = String(playlist)
    assertThat(text).contains("#EXT-X-ENDLIST")
    val first = text.lines().first { it.endsWith(".ts") }
    val (segmentCode, segment) = get("http://127.0.0.1:${phone.port}$live$first")
    assertThat(segmentCode).isEqualTo(200)
    assertThat(segment.size % Ts.PACKET).isEqualTo(0)
    assertThat(Ts.pid(segment)).isEqualTo(Ts.PAT_PID)
    dir.deleteRecursively()
  }
}

package ee.schimke.t2c.desktop

import com.google.common.truth.Truth.assertThat
import ee.schimke.t2c.CastPlan
import ee.schimke.t2c.Mime
import ee.schimke.t2c.SegmentFormat
import ee.schimke.t2c.SourceInfo
import ee.schimke.t2c.SourceKind
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class CastChannelTest {
  /** A hung process or socket fails the test with the stuck thread's stack, not the build. */
  @get:Rule
  val timeout: Timeout =
    Timeout.builder().withTimeout(2, TimeUnit.MINUTES).withLookingForStuckThread(true).build()
  private val server = ServerSocket(0)
  private val received = CopyOnWriteArrayList<CastMessage>()
  private val pong = CountDownLatch(1)

  /** A receiver that launches the Default Media Receiver and loads anything. */
  private val receiver = Thread {
    server.accept().use { socket ->
      val input = DataInputStream(socket.getInputStream())
      val output = DataOutputStream(socket.getOutputStream())
      fun send(from: String, namespace: String, payload: String) {
        val bytes = CastMessage(from, "sender-t2c", namespace, payload).encode()
        synchronized(output) {
          output.writeInt(bytes.size)
          output.write(bytes)
          output.flush()
        }
      }
      send(CastChannel.RECEIVER_ID, CastChannel.NS_HEARTBEAT, """{"type":"PING"}""")
      try {
        while (true) {
          val message = CastMessage.decode(ByteArray(input.readInt()).also(input::readFully))
          received += message
          val json = Json.parseToJsonElement(message.payload).jsonObject
          val id = json["requestId"]?.jsonPrimitive?.content
          when (json["type"]?.jsonPrimitive?.content) {
            "PONG" -> pong.countDown()
            "LAUNCH" ->
              send(
                CastChannel.RECEIVER_ID,
                CastChannel.NS_RECEIVER,
                """{"type":"RECEIVER_STATUS","requestId":$id,"status":{"applications":[""" +
                  """{"appId":"CC1AD845","transportId":"web-5","sessionId":"s"}]}}""",
              )
            "LOAD" ->
              send(
                "web-5",
                CastChannel.NS_MEDIA,
                """{"type":"MEDIA_STATUS","requestId":$id,"status":[{"mediaSessionId":7,""" +
                  """"playerState":"BUFFERING","currentTime":1.5,"media":{"duration":60}}]}""",
              )
          }
        }
      } catch (_: IOException) {}
    }
  }
    .apply {
      isDaemon = true
      start()
    }

  private val media = CopyOnWriteArrayList<MediaState>()
  private val channel =
    CastChannel(
      "127.0.0.1",
      server.localPort,
      socketFactory = { host, port -> Socket(host, port) },
      onMedia = { media += it },
    )

  @After
  fun close() {
    channel.close()
    server.close()
  }

  @Test
  fun messageRoundTrip() {
    val message = CastMessage("a", "b", CastChannel.NS_MEDIA, """{"type":"PLAY","é":1}""")
    assertThat(CastMessage.decode(message.encode())).isEqualTo(message)
  }

  @Test
  fun launchesLoadsAndControls() = runBlocking {
    channel.connect()
    assertThat(pong.await(5, TimeUnit.SECONDS)).isTrue()
    assertThat(channel.launch()).isEqualTo("web-5")
    val session =
      channel.load(buildJsonObject { put("contentId", "http://x/v.m3u8") }, startAt = 0.0)
    assertThat(session).isEqualTo(7)
    channel.pause()
    channel.seek(30_000)

    val deadline = System.currentTimeMillis() + 5000
    while (received.none { it.payload.contains("SEEK") } && System.currentTimeMillis() < deadline) {
      Thread.sleep(20)
    }
    val types = received.map { it.destination to type(it) }
    assertThat(types)
      .containsAtLeast(
        CastChannel.RECEIVER_ID to "CONNECT",
        CastChannel.RECEIVER_ID to "LAUNCH",
        "web-5" to "CONNECT",
        "web-5" to "LOAD",
        "web-5" to "PAUSE",
        "web-5" to "SEEK",
      )
      .inOrder()
    val load =
      received.first { type(it) == "LOAD" }.payload.let(Json::parseToJsonElement).jsonObject
    assertThat(load["currentTime"]?.jsonPrimitive?.content).isEqualTo("0.0")
    val seek =
      received.first { type(it) == "SEEK" }.payload.let(Json::parseToJsonElement).jsonObject
    assertThat(seek["mediaSessionId"]?.jsonPrimitive?.content).isEqualTo("7")
    assertThat(seek["currentTime"]?.jsonPrimitive?.content).isEqualTo("30.0")
    assertThat(media.first()).isEqualTo(MediaState("BUFFERING", null, 1500, 60_000))
  }

  @Test
  fun mediaInfoForATranscode() {
    val source =
      SourceInfo("Film", Mime.MATROSKA, Mime.HEVC, Mime.AC3, 3840, 2160, durationMs = 90_000)
    val plan = CastPlan.Convert(Mime.AVC, Mime.AAC, 1080, null, false, emptyList())
    val info: JsonObject = DesktopPipeline.mediaInfo("http://h/v.m3u8", source, plan)
    assertThat(info["contentType"]?.jsonPrimitive?.content).isEqualTo(Mime.HLS)
    assertThat(info["streamType"]?.jsonPrimitive?.content).isEqualTo("BUFFERED")
    assertThat(info["duration"]?.jsonPrimitive?.content).isEqualTo("90.0")
    assertThat(info["hlsSegmentFormat"]?.jsonPrimitive?.content).isEqualTo("fmp4")
    assertThat(info["metadata"]?.jsonObject?.get("title")?.jsonPrimitive?.content).isEqualTo("Film")
  }

  @Test
  fun mediaInfoForALiveHlsStream() {
    val source =
      SourceInfo(
        "News",
        Mime.HLS,
        Mime.AVC,
        Mime.AAC,
        1280,
        720,
        kind = SourceKind.HLS,
        live = true,
        segmentFormat = SegmentFormat.TS,
      )
    val info =
      DesktopPipeline.mediaInfo("http://o/live.m3u8", source, CastPlan.Stream(false, emptyList()))
    assertThat(info["streamType"]?.jsonPrimitive?.content).isEqualTo("LIVE")
    assertThat(info["duration"]).isNull()
    assertThat(info["hlsVideoSegmentFormat"]?.jsonPrimitive?.content).isEqualTo("mpeg2_ts")
  }

  private fun type(message: CastMessage) =
    Json.parseToJsonElement(message.payload).jsonObject["type"]?.jsonPrimitive?.content
}

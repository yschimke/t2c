package ee.schimke.t2c.desktop

import com.google.common.truth.Truth.assertThat
import ee.schimke.t2c.CastPlan
import ee.schimke.t2c.Mime
import ee.schimke.t2c.Negotiator
import ee.schimke.t2c.ProgressiveHls
import ee.schimke.t2c.ReceiverCapabilities
import ee.schimke.t2c.Resolved
import ee.schimke.t2c.SegmentFormat
import ee.schimke.t2c.SourceKind
import ee.schimke.t2c.TsProbe
import java.io.BufferedInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout

/** Runs the real ffmpeg and ffprobe (CI installs them); skipped where they aren't installed. */
class FfmpegTest {
  @get:Rule val temp = TemporaryFolder()
  /** A hung process or socket fails the test with the stuck thread's stack, not the build. */
  @get:Rule
  val timeout: Timeout =
    Timeout.builder().withTimeout(2, TimeUnit.MINUTES).withLookingForStuckThread(true).build()

  @Before fun needsFfmpeg() = assumeTrue("ffmpeg isn't installed", Ffmpeg.available)

  /** A clip from ffmpeg's test sources: [video] and [audio] are ffmpeg encoder names. */
  private fun sample(name: String, video: String, audio: String, seconds: Int = 7): File {
    val file = temp.newFile(name)
    val (code, _) =
      Ffmpeg.run(
        listOf(
          Ffmpeg.ffmpeg,
          "-hide_banner",
          "-v",
          "error",
          "-y",
          "-f",
          "lavfi",
          "-i",
          "testsrc2=size=1280x720:rate=25",
          "-f",
          "lavfi",
          "-i",
          "sine=frequency=440:sample_rate=48000",
          "-t",
          "$seconds",
          "-c:v",
          video,
          "-g",
          "50",
          "-c:a",
          audio,
          "-ac",
          "2",
          file.absolutePath,
        ),
        120,
      )
    assertThat(code).isEqualTo(0)
    return file
  }

  @Test
  fun probesAMatroskaFile() {
    val info = Ffmpeg.probe(sample("film.mkv", "libx264", "ac3").absolutePath, title = "film")
    assertThat(info.containerMime).isEqualTo(Mime.MATROSKA)
    assertThat(info.videoMime).isEqualTo(Mime.AVC)
    assertThat(info.audioMime).isEqualTo(Mime.AC3)
    assertThat(info.width to info.height).isEqualTo(1280 to 720)
    assertThat(info.frameRate).isEqualTo(25f)
    assertThat(info.durationMs).isIn(6900L..7100L)
  }

  @Test
  fun resolvesLocalFilesAndPlainPlaylists() {
    val resolver = DesktopResolver(temp.newFolder())
    val file = sample("clip.mp4", "libx264", "aac", seconds = 2)
    val source = resolver.resolve(file.toURI().toString(), null, emptyMap(), null)
    assertThat((source as Resolved.Source).info.containerMime).isEqualTo(Mime.MP4)
    assertThat(source.info.remote).isFalse()

    val list =
      temp.newFile("tv.m3u").apply {
        writeText("http://example.com/a.ts\nhttp://example.com/b.ts\n")
      }
    val channels = resolver.resolve(list.absolutePath, null, emptyMap(), null) as Resolved.Channels
    assertThat(channels.channels.map { it.url })
      .containsExactly("http://example.com/a.ts", "http://example.com/b.ts")
  }

  @Test
  fun transcodesToProgressiveHls() = runBlocking {
    val input = sample("film.mkv", "libx264", "ac3")
    val info = Ffmpeg.probe(input.absolutePath, title = "film")
    // A Nest Hub: 720p at most, so this scales to the 600-line panel; AC-3 becomes AAC.
    val plan = Negotiator.plan(info, ReceiverCapabilities.SMART_DISPLAY, forceConvert = true)
    assertThat(plan).isInstanceOf(CastPlan.Convert::class.java)
    plan as CastPlan.Convert
    val output = File(temp.root, "out/v.mp4")
    val progress = mutableListOf<Float?>()
    Ffmpeg.transcode(input.absolutePath, info, plan, output) { progress += it }

    val hls = ProgressiveHls(output)
    hls.end()
    assertThat(hls.fragmentCount()).isAtLeast(3)
    val playlist = hls.playlist()
    assertThat(playlist).contains("#EXT-X-MAP:URI=\"init.mp4\"")
    assertThat(playlist).contains("#EXT-X-ENDLIST")
    assertThat(playlist).contains("#EXTINF:2.000,")
    assertThat(progress.filterNotNull().last()).isGreaterThan(0.9f)

    val out = Ffmpeg.probe(output.absolutePath, title = "out")
    assertThat(out.videoMime).isEqualTo(Mime.AVC)
    assertThat(out.audioMime).isEqualTo(Mime.AAC)
    assertThat(minOf(out.width, out.height)).isEqualTo(plan.shortSide ?: 720)
  }

  @Test
  fun remuxKeepsTheVideo() = runBlocking {
    val input = sample("film.mkv", "libx264", "ac3")
    val info = Ffmpeg.probe(input.absolutePath, title = "film")
    val plan = CastPlan.Convert(null, Mime.AAC, null, null, false, emptyList())
    val command = Ffmpeg.transcodeCommand(input.absolutePath, info, plan, File("o.mp4"), null)
    assertThat(command).containsAtLeast("-c:v", "copy").inOrder()
    val output = File(temp.root, "remux.mp4")
    Ffmpeg.transcode(input.absolutePath, info, plan, output) {}
    val hls = ProgressiveHls(output).apply { end() }
    assertThat(hls.fragmentCount()).isAtLeast(3)
  }

  @Test
  fun relayConvertsTheAudioToAac() {
    // More than the pipes hold: closing after the probe has to stop ffmpeg mid-stream.
    val ts = sample("live.ts", "libx264", "mp2", seconds = 60)
    val converted = Ffmpeg.aacRelay(ts.inputStream())
    BufferedInputStream(converted).use { input ->
      val layout = TsProbe.probe(input)!!
      assertThat(layout.videoMime).isEqualTo(Mime.AVC)
      assertThat(layout.audioMime).isEqualTo(Mime.AAC)
    }
  }

  @Test
  fun choosesAWorkingEncoder() {
    val encoder = Ffmpeg.encoderFor(Mime.AVC)
    assertThat(encoder.name)
      .endsWith(if (encoder.hardware) encoder.name.substringAfter('_') else "x264")
  }

  /** An HLS presentation on disk: a master with one 720p rendition, 2 s TS segments. */
  private fun localHls(): File {
    val dir = temp.newFolder("show")
    val source = sample("src.mp4", "libx264", "mp2")
    val (code, _) =
      Ffmpeg.run(
        listOf(
          Ffmpeg.ffmpeg,
          "-hide_banner",
          "-v",
          "error",
          "-y",
          "-i",
          source.absolutePath,
          "-c:v",
          "copy",
          "-c:a",
          "copy",
          "-f",
          "hls",
          "-hls_time",
          "2",
          "-hls_playlist_type",
          "vod",
          "-master_pl_name",
          "master.m3u8",
          File(dir, "v.m3u8").absolutePath,
        ),
        120,
      )
    assertThat(code).isEqualTo(0)
    return File(dir, "master.m3u8")
  }

  @Test
  fun localHlsIsOnePresentationNotChannels() {
    val master = localHls()
    val resolver = DesktopResolver(temp.newFolder())
    val resolved = resolver.resolve(master.absolutePath, null, emptyMap(), null)
    val info = (resolved as Resolved.Source).info
    assertThat(info.kind).isEqualTo(SourceKind.HLS)
    assertThat(info.segmentFormat).isEqualTo(SegmentFormat.TS)
    assertThat(info.live).isFalse()
    assertThat(info.durationMs).isIn(6000L..8000L)
    assertThat(info.videoMime).isEqualTo(Mime.AVC)
    assertThat(info.audioMime).isEqualTo(Mime.MP2)
    // The receiver lacks MP2: the relay reads the presentation through ffmpeg, audio to AAC.
    val plan = Negotiator.plan(info, ReceiverCapabilities.HD_H264) { true }
    assertThat(plan).isInstanceOf(CastPlan.Relay::class.java)
    BufferedInputStream(Ffmpeg.tsFrom(master.absolutePath, convertAudio = true)).use {
      val layout = TsProbe.probe(it)!!
      assertThat(layout.videoMime).isEqualTo(Mime.AVC)
      assertThat(layout.audioMime).isEqualTo(Mime.AAC)
    }

    val media = resolver.resolve(File(master.parentFile, "v.m3u8").path, null, emptyMap(), null)
    assertThat((media as Resolved.Source).info.kind).isEqualTo(SourceKind.HLS)
  }

  @Test
  fun aStalledProcessTimesOut() {
    val started = System.currentTimeMillis()
    // Reads an endless test source and never closes its output.
    val error = runCatching {
      Ffmpeg.run(
        listOf(
          Ffmpeg.ffmpeg,
          "-v",
          "error",
          "-re",
          "-f",
          "lavfi",
          "-i",
          "testsrc2",
          "-f",
          "null",
          "-",
        ),
        timeoutSeconds = 2,
      )
    }
      .exceptionOrNull()
    assertThat(error).hasMessageThat().contains("did not finish")
    assertThat(System.currentTimeMillis() - started).isLessThan(10_000L)
  }

  @Test
  fun aLocalMasterWithNetworkRenditionsListsThem() {
    val master =
      temp.newFile("remote.m3u8").apply {
        writeText(
          "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\n" +
            "https://example.com/low.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720\n" +
            "https://example.com/high.m3u8\n",
        )
      }
    val resolved = DesktopResolver(temp.newFolder()).resolve(master.path, null, emptyMap(), null)
    assertThat((resolved as Resolved.Channels).channels.map { it.url })
      .containsExactly("https://example.com/low.m3u8", "https://example.com/high.m3u8")
  }
}

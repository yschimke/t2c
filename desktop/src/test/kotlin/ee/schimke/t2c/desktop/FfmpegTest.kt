package ee.schimke.t2c.desktop

import com.google.common.truth.Truth.assertThat
import ee.schimke.t2c.CastPlan
import ee.schimke.t2c.Mime
import ee.schimke.t2c.Negotiator
import ee.schimke.t2c.ProgressiveHls
import ee.schimke.t2c.ReceiverCapabilities
import ee.schimke.t2c.Resolved
import ee.schimke.t2c.TsProbe
import java.io.BufferedInputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Runs the real ffmpeg and ffprobe (CI installs them); skipped where they aren't installed. */
class FfmpegTest {
  @get:Rule val temp = TemporaryFolder()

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
    val ts = sample("live.ts", "libx264", "mp2")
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
}

package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.nio.file.Files
import org.junit.Test

class TsRelayTest {
  private class Collect : SegmentSink {
    val segments = mutableListOf<Pair<ByteArray, Double>>()
    var ended = false

    override fun segment(bytes: ByteArray, durationSeconds: Double) {
      segments += bytes to durationSeconds
    }

    override fun end() {
      ended = true
    }
  }

  @Test
  fun `the probe reads the program and tells MP2 from MP3`() {
    val layout = TsProbe.probe(ByteArrayInputStream(SyntheticTs.stream(2)))!!
    assertThat(layout.videoMime).isEqualTo(Mime.AVC)
    assertThat(layout.audioMime).isEqualTo(Mime.MP2)
    assertThat(layout.video!!.pid).isEqualTo(SyntheticTs.VIDEO_PID)
    assertThat(layout.program.pcrPid).isEqualTo(SyntheticTs.VIDEO_PID)
    assertThat(layout.width to layout.height).isEqualTo(1920 to 1080)
  }

  @Test
  fun `the probe reads AC-3 from a DVB private stream's descriptor`() {
    val layout =
      TsProbe.probe(ByteArrayInputStream(SyntheticTs.stream(1, audioType = Ts.ST_PRIVATE)))!!
    assertThat(layout.audioMime).isEqualTo(Mime.AC3)
  }

  private fun segment(
    seconds: Int,
    gop: Int = 25,
    converter: AudioConverter? = null,
    startPts: Long = 900_000,
  ): Collect {
    val stream = SyntheticTs.stream(seconds, gop, startPts)
    val layout = TsProbe.probe(ByteArrayInputStream(stream))!!
    val sink = Collect()
    val segmenter = TsSegmenter(layout, sink, converter, targetSeconds = 2.0)
    SyntheticTs.packets(stream).forEach(segmenter::feed)
    segmenter.finish()
    return sink
  }

  @Test
  fun `segments start at keyframes, with PAT and PMT first, about the target long`() {
    val sink = segment(10)
    assertThat(sink.ended).isTrue()
    assertThat(sink.segments).hasSize(5)
    for ((bytes, duration) in sink.segments) {
      val packets = SyntheticTs.packets(bytes)
      assertThat(Ts.pid(packets[0])).isEqualTo(Ts.PAT_PID)
      assertThat(Ts.pid(packets[1])).isEqualTo(SyntheticTs.PMT_PID)
      val firstVideo = packets.first { Ts.pid(it) == SyntheticTs.VIDEO_PID }
      assertThat(Ts.isKeyframe(firstVideo, 0, hevc = false)).isTrue()
      assertThat(duration).isWithin(0.05).of(2.0)
    }
  }

  @Test
  fun `teletext and the source's own PSI are dropped, and the PMT lists what's kept`() {
    val sink = segment(4)
    for ((bytes, _) in sink.segments) {
      val pids = SyntheticTs.packets(bytes).map { Ts.pid(it) }
      assertThat(pids).doesNotContain(SyntheticTs.TELETEXT_PID)
      assertThat(pids.count { it == Ts.PAT_PID }).isEqualTo(1)
      val pmt =
        Ts.parsePmt(SyntheticTs.PMT_PID, Ts.PsiReader().section(SyntheticTs.packets(bytes)[1])!!)!!
      assertThat(pmt.streams.map { it.pid })
        .containsExactly(SyntheticTs.VIDEO_PID, SyntheticTs.AUDIO_PID)
    }
  }

  @Test
  fun `long GOPs make long segments, cut only at keyframes`() {
    val sink = segment(12, gop = 100) // A keyframe every 4 s.
    // The last one ends at the last frame's PTS: one frame short.
    assertThat(sink.segments.map { Math.round(it.second * 10) / 10.0 })
      .containsExactly(4.0, 4.0, 4.0)
      .inOrder()
  }

  @Test
  fun `a PTS wrap mid-stream keeps durations right`() {
    val sink = segment(6, startPts = (1L shl 33) - 90_000 * 3)
    assertThat(sink.segments.map { Math.round(it.second * 10) / 10.0 })
      .containsExactly(2.0, 2.0, 2.0)
      .inOrder()
  }

  @Test
  fun `converted audio replaces the source's, as ADTS AAC on the same PID`() {
    val calls = mutableListOf<Long?>()
    val converter =
      object : AudioConverter {
        override fun convert(pts: Long?, payload: ByteArray): List<Pair<Long, ByteArray>> {
          calls += pts
          assertThat(Ts.mpegAudioMime(payload, 0)).isEqualTo(Mime.MP2)
          return listOf((pts ?: 0) to (Ts.adtsHeader(10, 48000, 2) + ByteArray(10)))
        }

        override fun close() {}
      }
    val sink = segment(4, converter = converter)
    assertThat(calls).isNotEmpty()
    val bytes = sink.segments.first().first
    val packets = SyntheticTs.packets(bytes)
    val pmt = Ts.parsePmt(SyntheticTs.PMT_PID, Ts.PsiReader().section(packets[1])!!)!!
    assertThat(pmt.streams.first { it.pid == SyntheticTs.AUDIO_PID }.streamType)
      .isEqualTo(Ts.ST_AAC_ADTS)
    val audio = packets.first { Ts.pid(it) == SyntheticTs.AUDIO_PID && Ts.unitStart(it) }
    val at = Ts.payloadOffset(audio)
    val start = Ts.pesPayloadOffset(audio, at)
    assertThat(audio[start].toInt() and 0xff).isEqualTo(0xff) // ADTS sync
    assertThat(audio[start + 1].toInt() and 0xf6).isEqualTo(0xf0)
  }

  @Test
  fun `the live playlist slides, and a finished one ends`() {
    val dir = Files.createTempDirectory("live").toFile()
    val hls = LiveHls(dir, keepAll = false, window = 6)
    repeat(12) { hls.segment(ByteArray(188), 2.0) }
    val playlist = hls.playlist()
    assertThat(playlist).contains("#EXT-X-MEDIA-SEQUENCE:6\n")
    assertThat(playlist.lines().count { it.startsWith("#EXTINF") }).isEqualTo(6)
    assertThat(playlist).contains("s11.ts")
    assertThat(playlist).doesNotContain("ENDLIST")
    // Three past the window stay on disk for a receiver still fetching them.
    assertThat(hls.segmentFile("s3.ts")).isNotNull()
    assertThat(hls.segmentFile("s2.ts")).isNull()
    assertThat(hls.segmentFile("s11.ts")!!.length()).isEqualTo(188)
    hls.end()
    assertThat(hls.playlist()).endsWith("#EXT-X-ENDLIST\n")
    dir.deleteRecursively()
  }

  @Test
  fun `a finite source keeps every segment in an EVENT playlist`() {
    val dir = Files.createTempDirectory("live").toFile()
    val hls = LiveHls(dir, keepAll = true)
    repeat(12) { hls.segment(ByteArray(188), 2.5) }
    val playlist = hls.playlist()
    assertThat(playlist).contains("#EXT-X-PLAYLIST-TYPE:EVENT")
    assertThat(playlist).contains("#EXT-X-MEDIA-SEQUENCE:0\n")
    assertThat(playlist).contains("#EXT-X-TARGETDURATION:3\n")
    assertThat(playlist.lines().count { it.startsWith("#EXTINF:2.500,") }).isEqualTo(12)
    dir.deleteRecursively()
  }

  @Test
  fun `a PCR on the audio PID survives the audio being converted`() {
    val stream = SyntheticTs.stream(4)
    val probed = TsProbe.probe(ByteArrayInputStream(stream))!!
    val layout = probed.copy(program = probed.program.copy(pcrPid = SyntheticTs.AUDIO_PID))
    val converter =
      object : AudioConverter {
        override fun convert(pts: Long?, payload: ByteArray) =
          listOf((pts ?: 0) to (Ts.adtsHeader(10, 48000, 2) + ByteArray(10)))

        override fun close() {}
      }
    val sink = Collect()
    val segmenter = TsSegmenter(layout, sink, converter)
    var pcr = 0L
    for (p in SyntheticTs.packets(stream)) {
      if (Ts.pid(p) == SyntheticTs.AUDIO_PID && Ts.unitStart(p)) {
        // A PCR-only packet ahead of each audio PES, as a radio or audio-clocked head-end sends.
        val clock = ByteArray(Ts.PACKET) { 0xff.toByte() }
        clock[0] = Ts.SYNC.toByte()
        clock[1] = (SyntheticTs.AUDIO_PID shr 8).toByte()
        clock[2] = SyntheticTs.AUDIO_PID.toByte()
        clock[3] = 0x20
        clock[4] = 183.toByte()
        clock[5] = 0x10
        val base = pcr++ * 2160
        clock[6] = (base shr 25).toByte()
        clock[7] = (base shr 17).toByte()
        clock[8] = (base shr 9).toByte()
        clock[9] = (base shr 1).toByte()
        clock[10] = ((base shl 7).toInt() or 0x7e).toByte()
        clock[11] = 0
        segmenter.feed(clock)
      }
      segmenter.feed(p)
    }
    segmenter.finish()
    val out = sink.segments.flatMap { SyntheticTs.packets(it.first) }
    val clocks = out.filter { Ts.pid(it) == SyntheticTs.AUDIO_PID && Ts.hasPcr(it) }
    assertThat(clocks).isNotEmpty()
    // No payload in them, so they don't move the continuity counter.
    assertThat(clocks.all { (it[3].toInt() shr 4) and 3 == 2 }).isTrue()
  }
}

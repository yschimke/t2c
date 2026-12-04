package ee.schimke.t2c

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Test

/**
 * Builds fragmented MP4s laid out as Media3's FragmentedMp4Muxer writes them (which needs Android
 * classes, so can't run here): `ftyp`, `moov` with `mvex`, then per fragment one `moof` holding a
 * `traf` per track, and its `mdat`. Video gives each sample's duration; audio uses the `tfhd`
 * default.
 */
object SyntheticFmp4 {
  private fun box(type: String, vararg payload: ByteArray): ByteArray {
    val body = payload.fold(ByteArray(0)) { a, b -> a + b }
    return ByteBuffer.allocate(8 + body.size)
      .putInt(8 + body.size)
      .put(type.toByteArray(Charsets.ISO_8859_1))
      .put(body)
      .array()
  }

  private fun ints(vararg v: Int) =
    ByteBuffer.allocate(4 * v.size).apply { v.forEach { putInt(it) } }.array()

  private fun trak(id: Int, handler: String, timescale: Int) =
    box(
      "trak",
      box("tkhd", ints(0x3, 0, 0, id, 0, 0, 0, 0, 0, 0, 0)),
      box(
        "mdia",
        box("mdhd", ints(0, 0, 0, timescale, 0, 0)),
        box("hdlr", ints(0, 0) + handler.toByteArray() + ints(0, 0, 0) + byteArrayOf(0)),
      ),
    )

  /**
   * [seconds] of 30 fps video (90 kHz) in fragments of [gopFrames] frames, with 48 kHz audio in
   * 1024-sample frames alongside.
   */
  fun write(file: File, seconds: Int, gopFrames: Int = 60) {
    FileOutputStream(file).use { out ->
      out.write(box("ftyp", "isom".toByteArray(), ints(0x200), "isomiso6".toByteArray()))
      out.write(
        box(
          "moov",
          box("mvhd", ints(0, 0, 0, 1000, 0)),
          trak(1, "vide", 90_000),
          trak(2, "soun", 48_000),
          box("mvex", box("trex", ints(0, 1, 1, 0, 0, 0)), box("trex", ints(0, 2, 1, 1024, 0, 0))),
        ),
      )
      val frames = seconds * 30
      var audioTicks = 0L
      var sequence = 1
      for (first in 0 until frames step gopFrames) {
        val count = minOf(gopFrames, frames - first)
        val videoEnd = (first + count) * 3000L
        val audioCount = ((videoEnd * 48_000 / 90_000 - audioTicks + 1023) / 1024).toInt()
        val video =
          box(
            "traf",
            box("tfhd", ints(0x020000, 1)),
            box("tfdt", ints(0x01000000, 0, first * 3000)),
            // Duration, size and flags for each sample.
            box(
              "trun",
              ints(0x000701, count, 0) +
                ints(*IntArray(count * 3) { if (it % 3 == 1) 500 else 3000 }),
            ),
          )
        val audio =
          box(
            "traf",
            box("tfhd", ints(0x020000, 2)),
            box("tfdt", ints(0x01000000, 0, audioTicks.toInt())),
            box("trun", ints(0x000201, audioCount, 0) + ints(*IntArray(audioCount) { 300 })),
          )
        audioTicks += audioCount * 1024L
        out.write(box("moof", box("mfhd", ints(0, sequence++)), video, audio))
        out.write(box("mdat", ByteArray(count * 500 + audioCount * 300)))
      }
    }
  }
}

@UnstableApi
class Fmp4Test {
  private fun write(file: File, seconds: Int) = SyntheticFmp4.write(file, seconds)

  private fun index(file: File, available: Long = file.length()) =
    FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
      Fmp4Index().also { it.update(channel, available) }
    }

  @Test
  fun `fragments start at keyframes about 2 s apart, timed by the video track`() {
    val file = Files.createTempFile("t2c", ".mp4").toFile()
    write(file, 10)
    val index = index(file)
    assertThat(index.initLength).isNotNull()
    assertThat(index.fragments.size).isAtLeast(4)
    assertThat(index.fragments.sumOf { it.durationSeconds }).isWithin(0.1).of(10.0)
    for (f in index.fragments.dropLast(1)) assertThat(f.durationSeconds).isWithin(0.05).of(2.0)
    // Fragments tile the file after the init section.
    assertThat(index.fragments.first().offset).isEqualTo(index.initLength)
    index.fragments.zipWithNext { a, b -> assertThat(b.offset).isEqualTo(a.offset + a.length) }
    assertThat(index.fragments.last().let { it.offset + it.length }).isEqualTo(file.length())
    file.delete()
  }

  @Test
  fun `a file still being written gives only its finished fragments, then the rest`() {
    val file = Files.createTempFile("t2c", ".mp4").toFile()
    write(file, 10)
    val whole = index(file).fragments
    val cut = whole[2].offset + whole[2].length / 2
    FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
      val index = Fmp4Index()
      index.update(channel, cut)
      assertThat(index.fragments).isEqualTo(whole.take(2))
      index.update(channel)
      assertThat(index.fragments).isEqualTo(whole)
    }
    file.delete()
  }

  @Test
  fun `the playlist grows as an EVENT and ends as VOD, and serves each fragment's bytes`() {
    val full = Files.createTempFile("t2c", ".mp4").toFile()
    write(full, 8)
    val growing = Files.createTempFile("t2c", ".mp4").toFile()
    val whole = index(full).fragments
    // Half written: up to the middle of the third fragment.
    val cut = whole[2].offset + 10
    RandomAccessFile(growing, "rw").use { out -> out.write(full.readBytes().copyOf(cut.toInt())) }
    val hls = ProgressiveHls(growing)
    var playlist = hls.playlist()
    assertThat(playlist).contains("#EXT-X-PLAYLIST-TYPE:EVENT")
    assertThat(playlist).contains("#EXT-X-MAP:URI=\"init.mp4\"")
    assertThat(playlist.lines().count { it.startsWith("#EXTINF") }).isEqualTo(2)
    assertThat(playlist).doesNotContain("ENDLIST")

    full.copyTo(growing, overwrite = true)
    hls.end()
    playlist = hls.playlist()
    assertThat(playlist).contains("#EXT-X-PLAYLIST-TYPE:VOD")
    assertThat(playlist).endsWith("#EXT-X-ENDLIST\n")
    assertThat(playlist.lines().count { it.startsWith("#EXTINF") }).isEqualTo(whole.size)

    val request =
      MediaHttpServer.Request("GET", "/h/x/f1.m4s", "/h/x/f1.m4s", "HTTP/1.1", emptyMap())
    val reply = hls.handler.handle("f1.m4s", request) as Reply.Media
    val bytes = reply.media.open(0).readBytes()
    assertThat(bytes.size.toLong()).isEqualTo(whole[1].length)
    assertThat(String(bytes, 4, 4, Charsets.ISO_8859_1)).isEqualTo("moof")
    (reply.media as AutoCloseable).close()
    full.delete()
    growing.delete()
  }

  /** A Baseline 1280×720 SPS and its PPS. */
  private val sps =
    byteArrayOf(
      0,
      0,
      0,
      1,
      0x67,
      0x42,
      0xc0.toByte(),
      0x1f,
      0xda.toByte(),
      0x01,
      0x40,
      0x16,
      0xe8.toByte(),
      0x40,
      0x00,
      0x00,
      0x03,
      0x00,
      0x40,
      0x00,
      0x00,
      0x0f,
      0x23,
      0xc6.toByte(),
      0x0c,
      0x92.toByte(),
    )
  private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte(), 0x3c, 0x80.toByte())

  @Test
  fun `Media3's own fragmented muxer, set up as the Transcoder sets it, cuts at every 2 s keyframe`() {
    val file = Files.createTempFile("t2c", ".mp4").toFile()
    FileOutputStream(file).use { out ->
      val muxer =
        FragmentedMp4Muxer.Builder(out)
          .setFragmentDurationMs(Transcoder.FRAGMENT_MS * 3 / 4)
          .build()
      val video =
        muxer.addTrack(
          Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H264)
            .setWidth(1280)
            .setHeight(720)
            .setInitializationData(listOf(sps, pps))
            .build(),
        )
      val audio =
        muxer.addTrack(
          Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(48000)
            .setChannelCount(2)
            .setInitializationData(listOf(byteArrayOf(0x11, 0x90.toByte())))
            .build(),
        )
      var audioUs = 0L
      for (frame in 0 until 300) { // 10 s at 30 fps, a keyframe each 2 s.
        val us = frame * 1_000_000L / 30
        val key = frame % 60 == 0
        val nal = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41) + ByteArray(500)
        muxer.writeSampleData(
          video,
          ByteBuffer.wrap(nal),
          BufferInfo(us, nal.size, if (key) 1 else 0),
        )
        while (audioUs <= us) {
          muxer.writeSampleData(audio, ByteBuffer.wrap(ByteArray(300)), BufferInfo(audioUs, 300, 1))
          audioUs += 1024 * 1_000_000L / 48000
        }
      }
      muxer.close()
    }
    val index = index(file)
    assertThat(index.fragments.map { Math.round(it.durationSeconds * 100) / 100.0 })
      .containsExactly(2.0, 2.0, 2.0, 2.0, 2.0)
      .inOrder()
    assertThat(index.fragments.last().let { it.offset + it.length }).isEqualTo(file.length())
    file.delete()
  }
}

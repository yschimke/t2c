package ee.schimke.t2c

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

class Fmp4Test {
  private fun write(file: File, seconds: Int) = SyntheticFmp4.write(file, seconds)

  internal fun index(file: File, available: Long = file.length()) =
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

  @Test
  fun `fragments over copied video end at the first keyframe past the minimum`() {
    // Keyframes every second, then a 9 s GOP: fragments of 2, 2, 9 and the 1 s tail.
    val keyframes = listOf(0L, 1, 2, 3, 4, 13).map { it * 1_000_000 }
    assertThat(ProgressiveHls.longestFragmentSeconds(keyframes, 14_000_000, 1_500_000))
      .isEqualTo(9.0)
    // A long tail after the last keyframe is a fragment of its own.
    assertThat(ProgressiveHls.longestFragmentSeconds(listOf(0L), 10_000_000, 1_500_000))
      .isEqualTo(10.0)
    assertThat(ProgressiveHls.longestFragmentSeconds(emptyList(), 10_000_000, 1_500_000))
      .isEqualTo(0.0)
  }

  @Test
  fun `the target duration holds the longest fragment from the first playlist on`() {
    val full = Files.createTempFile("t2c", ".mp4").toFile()
    write(full, 2)
    val hls = ProgressiveHls(full, longestFragmentSeconds = 8.4)
    assertThat(hls.playlist()).contains("#EXT-X-TARGETDURATION:9\n")
    // A fragment a little over the keyframes' spacing (8.033 s against 8) still fits: EXTINF is
    // held to the target once rounded, so the target doesn't move.
    val long = Files.createTempFile("t2c", ".mp4").toFile()
    SyntheticFmp4.write(long, 16, gopFrames = 241)
    val exact = ProgressiveHls(long, longestFragmentSeconds = 8.0)
    assertThat(exact.playlist()).contains("#EXTINF:8.033,")
    assertThat(exact.playlist()).contains("#EXT-X-TARGETDURATION:8\n")
    long.delete()
    assertThat(ProgressiveHls(full).playlist()).contains("#EXT-X-TARGETDURATION:6\n")
    full.delete()
  }
}

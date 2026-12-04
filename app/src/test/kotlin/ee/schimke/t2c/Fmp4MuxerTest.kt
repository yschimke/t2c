package ee.schimke.t2c

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import com.google.common.truth.Truth.assertThat
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Test

/** The fMP4 index against what Media3's own muxer writes, set up as the Transcoder sets it. */
@UnstableApi
class Fmp4MuxerTest {
  private fun index(file: File) =
    FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
      Fmp4Index().also { it.update(channel) }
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

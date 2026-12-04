package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Test

class TsTest {
  @Test
  fun `crc32 is MPEG-2's`() {
    assertThat(Ts.crc32("123456789".toByteArray())).isEqualTo(0x0376e6e7)
  }

  @Test
  fun `PAT and PMT round trip, with an AC-3 descriptor on a private stream`() {
    val cc = Ts.Continuity()
    val psi = Ts.PsiReader()
    assertThat(Ts.parsePat(psi.section(Ts.patPacket(0x1000, cc))!!)).isEqualTo(0x1000)
    val program =
      Ts.Program(
        0x1000,
        0x100,
        listOf(
          Ts.Stream(0x100, Ts.ST_HEVC),
          Ts.Stream(0x101, Ts.ST_PRIVATE, byteArrayOf(0x6a, 1, 0)),
        ),
      )
    val parsed = Ts.parsePmt(0x1000, psi.section(Ts.pmtPacket(program, cc))!!)!!
    assertThat(parsed).isEqualTo(program)
    assertThat(parsed.streams.map { it.mime }).containsExactly(Mime.HEVC, Mime.AC3).inOrder()
  }

  @Test
  fun `the PSI section carries a valid CRC`() {
    val packet = Ts.patPacket(0x1000, Ts.Continuity())
    val section = Ts.PsiReader().section(packet)!!
    assertThat(Ts.crc32(section)).isEqualTo(0) // A section with its CRC appended checks to zero.
  }

  @Test
  fun `PES packets split, stuff and reassemble, with a PTS past 32 bits`() {
    val payload = ByteArray(1000) { it.toByte() }
    val pts = (1L shl 32) + 12345
    val bytes = Ts.pesPackets(0x101, 0xc0, pts, payload, Ts.Continuity())
    assertThat(bytes.size % Ts.PACKET).isEqualTo(0)
    val packets = SyntheticTs.packets(bytes)
    assertThat(Ts.unitStart(packets[0])).isTrue()
    assertThat(packets.drop(1).none { Ts.unitStart(it) }).isTrue()
    val pes = ByteArrayOutputStream()
    for (p in packets) {
      val at = Ts.payloadOffset(p)
      pes.write(p, at, Ts.PACKET - at)
    }
    val whole = pes.toByteArray()
    assertThat(Ts.pesPts(whole)).isEqualTo(pts)
    val start = Ts.pesPayloadOffset(whole)
    assertThat(whole.copyOfRange(start, whole.size)).isEqualTo(payload)
    // Continuity counters run 0, 1, 2, …
    assertThat(packets.map { it[3].toInt() and 0x0f })
      .isEqualTo(packets.indices.map { it and 0x0f })
  }

  @Test
  fun `a PES that exactly fills its last packet needs no stuffing`() {
    // 14 bytes of PES header with a PTS: 184 + 183 bytes of PES in two packets.
    val bytes = Ts.pesPackets(0x101, 0xc0, 0, ByteArray(184 + 183 - 14), Ts.Continuity())
    assertThat(bytes.size).isEqualTo(2 * Ts.PACKET)
  }

  @Test
  fun `MPEG audio frames tell MP2 from MP3`() {
    val mp2 = SyntheticTs.mp2Frame()
    val frame = Ts.mpegAudioFrame(mp2, 0)!!
    assertThat(frame.length).isEqualTo(768)
    assertThat(frame.samples).isEqualTo(1152)
    assertThat(frame.sampleRate).isEqualTo(48000)
    assertThat(Ts.mpegAudioMime(mp2, 0)).isEqualTo(Mime.MP2)

    val mp3 =
      ByteArray(417).also {
        it[0] = 0xff.toByte()
        it[1] = 0xfb.toByte() // MPEG-1 Layer III
        it[2] = 0x90.toByte() // 128 kbit/s, 44.1 kHz
      }
    assertThat(Ts.mpegAudioFrame(mp3, 0)!!.length).isEqualTo(417)
    assertThat(Ts.mpegAudioMime(mp3, 0)).isEqualTo(Mime.MP3)
  }

  @Test
  fun `AC-3 and E-AC-3 frame sizes`() {
    val ac3 = Ts.ac3Frame(SyntheticTs.ac3Frame(), 0)!!
    assertThat(ac3.length).isEqualTo(1536)
    assertThat(ac3.samples).isEqualTo(1536)

    // 44.1 kHz, 32 kbit/s: 69 words, and 70 for the odd code.
    val b = byteArrayOf(0x0b, 0x77, 0, 0, (1 shl 6).toByte(), (8 shl 3).toByte())
    assertThat(Ts.ac3Frame(b, 0)!!.length).isEqualTo(138)
    b[4] = ((1 shl 6) or 1).toByte()
    assertThat(Ts.ac3Frame(b, 0)!!.length).isEqualTo(140)

    // E-AC-3: frmsiz 767 → 1536 bytes, 6 blocks of 256 samples at 48 kHz.
    val eac3 = byteArrayOf(0x0b, 0x77, 0x02, 0xff.toByte(), 0x30, (16 shl 3).toByte())
    val frame = Ts.ac3Frame(eac3, 0)!!
    assertThat(frame.length).isEqualTo(1536)
    assertThat(frame.samples).isEqualTo(1536)
  }

  @Test
  fun `audio frames are split out of a PES payload`() {
    val payload = SyntheticTs.mp2Frame() + SyntheticTs.mp2Frame() + SyntheticTs.mp2Frame()
    assertThat(Ts.audioFrames(Mime.MP2, payload).map { it.offset }).containsExactly(0, 768, 1536)
  }

  @Test
  fun `the packet reader finds sync again after garbage`() {
    val stream = SyntheticTs.stream(1)
    val reader = TsPacketReader(ByteArrayInputStream(ByteArray(77) { 0x47 } + stream))
    val p = ByteArray(Ts.PACKET)
    var n = 0
    while (reader.next(p)) n++
    assertThat(n).isEqualTo(stream.size / Ts.PACKET)
  }

  @Test
  fun `keyframes are found by SPS and IDR without a random access flag`() {
    val cc = Ts.Continuity()
    val key = Ts.pesPackets(0x100, 0xe0, 0, SyntheticTs.h264AccessUnit(true), cc)
    val delta = Ts.pesPackets(0x100, 0xe0, 0, SyntheticTs.h264AccessUnit(false), cc)
    assertThat(Ts.isKeyframe(key, 0, hevc = false)).isTrue()
    assertThat(Ts.isKeyframe(delta, 0, hevc = false)).isFalse()
  }

  @Test
  fun `ADTS header encodes AAC-LC, the rate and the length`() {
    val h = Ts.adtsHeader(100, 48000, 2)
    assertThat(h.size).isEqualTo(7)
    assertThat(h[0].toInt() and 0xff).isEqualTo(0xff)
    assertThat((h[2].toInt() shr 6) and 3).isEqualTo(1) // AAC-LC
    assertThat((h[2].toInt() shr 2) and 0x0f).isEqualTo(3) // 48 kHz
    val length =
      ((h[3].toInt() and 3) shl 11) or
        ((h[4].toInt() and 0xff) shl 3) or
        ((h[5].toInt() and 0xff) shr 5)
    assertThat(length).isEqualTo(107)
  }

  @Test
  fun `the picture size comes from the SPS, cropped`() {
    for ((w, h) in listOf(1920 to 1080, 1280 to 720, 720 to 576, 3840 to 2160)) {
      val nal = byteArrayOf(0, 0, 0, 1, 0x67) + SyntheticTs.sps(w, h)
      assertThat(VideoSize.find(Mime.AVC, nal)).isEqualTo(w to h)
    }
    // An MPEG-2 sequence header: 720×576.
    val mpeg2 = byteArrayOf(0, 0, 1, 0xb3.toByte(), 0x2d, 0x02, 0x40, 0x33)
    assertThat(VideoSize.find(Mime.MPEG2_VIDEO, mpeg2)).isEqualTo(720 to 576)
  }

  @Test
  fun `an audio frame cut across two PES is kept whole, with its time`() {
    val framer = Ts.AudioFramer(Mime.MP2)
    val two = SyntheticTs.mp2Frame() + SyntheticTs.mp2Frame()
    // 1.5 frames, then the other half and one more.
    val first = framer.feed(1_000_000, two.copyOf(1152))
    assertThat(first.map { it.third }).containsExactly(1_000_000L)
    val second = framer.feed(1_048_000, two.copyOfRange(1152, 1536) + SyntheticTs.mp2Frame())
    assertThat(second).hasSize(2)
    assertThat(second.map { it.second.size }).containsExactly(768, 768)
    // The cut frame starts 24 ms after the first, not at the second PES's PTS.
    assertThat(second.map { it.third }).containsExactly(1_024_000L, 1_048_000L).inOrder()
  }
}

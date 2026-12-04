package ee.schimke.t2c

import java.io.ByteArrayOutputStream

/**
 * Builds transport streams with known structure: what a DVB or IPTV head-end sends, in miniature.
 */
object SyntheticTs {
  const val PMT_PID = 0x1000
  const val VIDEO_PID = 0x100
  const val AUDIO_PID = 0x101
  const val TELETEXT_PID = 0x102

  /** An MPEG-1 Layer II frame header: 256 kbit/s, 48 kHz, stereo; 768 bytes in all. */
  fun mp2Frame(): ByteArray =
    ByteArray(768).also {
      it[0] = 0xff.toByte()
      it[1] = 0xfd.toByte()
      it[2] = 0xc4.toByte()
      it[3] = 0x04
    }

  /** An AC-3 sync frame: 48 kHz, 384 kbit/s; 1536 bytes. */
  fun ac3Frame(): ByteArray =
    ByteArray(1536).also {
      it[0] = 0x0b
      it[1] = 0x77
      it[4] = 28 // fscod 0 (48 kHz), frmsizecod 28 (384 kbit/s)
      it[5] = (8 shl 3).toByte() // bsid 8
    }

  /** An H.264 access unit: AUD, then SPS + IDR for a keyframe, or a non-IDR slice. */
  fun h264AccessUnit(keyframe: Boolean): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0, 0, 0, 1, 0x09, 0xf0.toByte()))
    if (keyframe) {
      out.write(byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0, 0x28))
      out.write(byteArrayOf(0, 0, 0, 1, 0x65))
    } else {
      out.write(byteArrayOf(0, 0, 0, 1, 0x41))
    }
    out.write(ByteArray(if (keyframe) 6000 else 1500) { 0x55 })
    return out.toByteArray()
  }

  /**
   * [seconds] of 25 fps H.264 with a keyframe every [gop] frames, MP2 audio every 24 ms, and a
   * teletext stream, with PAT and PMT every 10 frames, starting at [startPts].
   */
  fun stream(
    seconds: Int,
    gop: Int = 25,
    startPts: Long = 900_000,
    audioType: Int = Ts.ST_MPEG2_AUDIO,
  ): ByteArray {
    val cc = Ts.Continuity()
    val audioStream =
      if (audioType == Ts.ST_PRIVATE) Ts.Stream(AUDIO_PID, Ts.ST_PRIVATE, byteArrayOf(0x6a, 1, 0))
      else Ts.Stream(AUDIO_PID, audioType)
    val program =
      Ts.Program(
        PMT_PID,
        VIDEO_PID,
        listOf(
          Ts.Stream(VIDEO_PID, Ts.ST_H264),
          audioStream,
          Ts.Stream(TELETEXT_PID, Ts.ST_PRIVATE, byteArrayOf(0x56, 0)),
        ),
      )
    val audioFrame = if (audioType == Ts.ST_PRIVATE) ac3Frame() else mp2Frame()
    val audioTicks = if (audioType == Ts.ST_PRIVATE) 2880L else 2160L // 32 ms / 24 ms
    val out = ByteArrayOutputStream()
    var audioPts = startPts
    for (frame in 0 until seconds * 25) {
      val pts = startPts + frame * 3600L
      if (frame % 10 == 0) {
        out.write(Ts.patPacket(PMT_PID, cc))
        out.write(Ts.pmtPacket(program, cc))
      }
      out.write(Ts.pesPackets(VIDEO_PID, 0xe0, pts, h264AccessUnit(frame % gop == 0), cc))
      while (audioPts < pts + 3600) {
        out.write(Ts.pesPackets(AUDIO_PID, 0xc0, audioPts, audioFrame, cc))
        audioPts += audioTicks
      }
      if (frame % 25 == 0) out.write(Ts.pesPackets(TELETEXT_PID, 0xbd, pts, ByteArray(100), cc))
    }
    return out.toByteArray()
  }

  fun packets(bytes: ByteArray): List<ByteArray> =
    (0 until bytes.size / Ts.PACKET).map { bytes.copyOfRange(it * Ts.PACKET, (it + 1) * Ts.PACKET) }
}

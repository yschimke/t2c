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
      out.write(byteArrayOf(0, 0, 0, 1, 0x67) + sps(1920, 1080))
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

  /**
   * An H.264 High profile SPS payload (after the NAL header) for [width]×[height], cropped from
   * whole macroblocks as encoders write it, with emulation prevention applied.
   */
  fun sps(width: Int, height: Int): ByteArray {
    val bits = StringBuilder()
    fun u(n: Int, v: Int) = repeat(n) { bits.append((v shr (n - 1 - it)) and 1) }
    fun ue(v: Int) {
      val x = v + 1
      val len = 32 - Integer.numberOfLeadingZeros(x)
      repeat(len - 1) { bits.append(0) }
      u(len, x)
    }
    val mbW = (width + 15) / 16
    val mbH = (height + 15) / 16
    u(8, 100) // High
    u(8, 0)
    u(8, 40)
    ue(0) // sps id
    ue(1) // 4:2:0
    ue(0)
    ue(0)
    u(1, 0)
    u(1, 0) // no scaling matrices
    ue(0) // log2_max_frame_num_minus4
    ue(0) // poc type 0
    ue(2)
    ue(4) // ref frames
    u(1, 0)
    ue(mbW - 1)
    ue(mbH - 1)
    u(1, 1) // frame_mbs_only
    u(1, 1)
    val cropRight = (mbW * 16 - width) / 2
    val cropBottom = (mbH * 16 - height) / 2
    if (cropRight > 0 || cropBottom > 0) {
      u(1, 1)
      ue(0)
      ue(cropRight)
      ue(0)
      ue(cropBottom)
    } else u(1, 0)
    u(1, 0) // no VUI
    bits.append(1) // rbsp stop bit
    while (bits.length % 8 != 0) bits.append(0)
    val raw = bits.chunked(8).map { it.toInt(2).toByte() }
    val out = ByteArrayOutputStream()
    var zeros = 0
    for (b in raw) {
      if (zeros >= 2 && (b.toInt() and 0xff) <= 3) {
        out.write(3)
        zeros = 0
      }
      out.write(b.toInt())
      zeros = if (b.toInt() == 0) zeros + 1 else 0
    }
    return out.toByteArray()
  }

  fun packets(bytes: ByteArray): List<ByteArray> =
    (0 until bytes.size / Ts.PACKET).map { bytes.copyOfRange(it * Ts.PACKET, (it + 1) * Ts.PACKET) }
}

package ee.schimke.t2c

/**
 * The picture size of an elementary video stream, from its parameter sets: an H.264 SPS (with its
 * cropping, so 1088 coded lines show as 1080) or an MPEG-2 sequence header. HEVC is left unknown.
 */
object VideoSize {
  /** The size from the parameter sets in [b], scanning start codes from [from]. */
  fun find(mime: String?, b: ByteArray, from: Int = 0, end: Int = b.size): Pair<Int, Int>? {
    var i = maxOf(from, 0)
    while (i + 4 < end) {
      if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
        val code = b[i + 3].toInt() and 0xff
        when {
          mime == Mime.AVC && code and 0x1f == 7 ->
            h264Sps(b, i + 4, end)?.let {
              return it
            }
          mime == Mime.MPEG2_VIDEO && code == 0xb3 && i + 7 <= end -> {
            val w = ((b[i + 4].toInt() and 0xff) shl 4) or ((b[i + 5].toInt() and 0xff) shr 4)
            val h = ((b[i + 5].toInt() and 0x0f) shl 8) or (b[i + 6].toInt() and 0xff)
            if (w > 0 && h > 0) return w to h
          }
        }
        i += 3
      } else i++
    }
    return null
  }

  /** Parses the SPS payload (after its NAL header byte) at [from], or null if it is cut short. */
  fun h264Sps(b: ByteArray, from: Int, end: Int = b.size): Pair<Int, Int>? {
    // Unescape up to the next start code: 00 00 03 → 00 00.
    val rbsp = java.io.ByteArrayOutputStream()
    var zeros = 0
    var i = from
    while (i < end && i - from < 512) {
      val v = b[i].toInt() and 0xff
      if (zeros >= 2 && v == 1) break
      if (zeros >= 2 && v == 3) {
        zeros = 0
        i++
        continue
      }
      rbsp.write(v)
      zeros = if (v == 0) zeros + 1 else 0
      i++
    }
    return try {
      parseSps(Bits(rbsp.toByteArray()))
    } catch (_: IndexOutOfBoundsException) {
      null
    }
  }

  private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

  private fun parseSps(r: Bits): Pair<Int, Int>? {
    val profile = r.bits(8)
    r.bits(16) // Constraint flags, level.
    r.ue() // seq_parameter_set_id
    var chroma = 1
    var separatePlanes = false
    if (profile in HIGH_PROFILES) {
      chroma = r.ue()
      if (chroma == 3) separatePlanes = r.bit()
      r.ue() // bit_depth_luma_minus8
      r.ue() // bit_depth_chroma_minus8
      r.bit() // qpprime_y_zero_transform_bypass_flag
      if (r.bit()) {
        repeat(if (chroma == 3) 12 else 8) { list ->
          if (r.bit()) {
            var last = 8
            var next = 8
            repeat(if (list < 6) 16 else 64) {
              if (next != 0) next = (last + r.se() + 256) % 256
              if (next != 0) last = next
            }
          }
        }
      }
    }
    r.ue() // log2_max_frame_num_minus4
    when (r.ue()) {
      0 -> r.ue()
      1 -> {
        r.bit()
        r.se()
        r.se()
        repeat(r.ue()) { r.se() }
      }
    }
    r.ue() // max_num_ref_frames
    r.bit() // gaps_in_frame_num_value_allowed_flag
    val widthMbs = r.ue() + 1
    val heightUnits = r.ue() + 1
    val frameMbsOnly = r.bit()
    if (!frameMbsOnly) r.bit()
    r.bit() // direct_8x8_inference_flag
    var width = widthMbs * 16
    var height = (if (frameMbsOnly) 1 else 2) * heightUnits * 16
    if (r.bit()) {
      val left = r.ue()
      val right = r.ue()
      val top = r.ue()
      val bottom = r.ue()
      val arrayType = if (separatePlanes) 0 else chroma
      val unitX = if (arrayType == 0 || arrayType == 3) 1 else 2
      val unitY = (if (arrayType == 1) 2 else 1) * (if (frameMbsOnly) 1 else 2)
      width -= (left + right) * unitX
      height -= (top + bottom) * unitY
    }
    return if (width in 16..8192 && height in 16..8192) width to height else null
  }

  private class Bits(private val b: ByteArray) {
    private var at = 0

    fun bit(): Boolean {
      val v = (b[at shr 3].toInt() shr (7 - (at and 7))) and 1
      at++
      return v == 1
    }

    fun bits(n: Int): Int {
      var v = 0
      repeat(n) { v = (v shl 1) or (if (bit()) 1 else 0) }
      return v
    }

    fun ue(): Int {
      var zeros = 0
      while (!bit()) if (++zeros > 31) throw IndexOutOfBoundsException()
      return ((1L shl zeros) - 1 + bits(zeros)).toInt()
    }

    fun se(): Int {
      val v = ue()
      return if (v and 1 == 1) (v + 1) / 2 else -(v / 2)
    }
  }
}

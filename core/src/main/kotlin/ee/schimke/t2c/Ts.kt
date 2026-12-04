package ee.schimke.t2c

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** MPEG transport stream: packets, PSI tables, PES headers, and the audio frame layouts in them. */
object Ts {
  const val PACKET = 188
  const val SYNC = 0x47
  const val PAT_PID = 0
  const val NULL_PID = 0x1fff

  const val ST_MPEG1_VIDEO = 0x01
  const val ST_MPEG2_VIDEO = 0x02
  const val ST_MPEG1_AUDIO = 0x03
  const val ST_MPEG2_AUDIO = 0x04
  const val ST_PRIVATE = 0x06
  const val ST_AAC_ADTS = 0x0f
  const val ST_MPEG4_VIDEO = 0x10
  const val ST_AAC_LATM = 0x11
  const val ST_H264 = 0x1b
  const val ST_HEVC = 0x24
  const val ST_AC3 = 0x81
  const val ST_EAC3 = 0x87

  /** 90 kHz ticks per second: the clock of PTS. */
  const val CLOCK = 90_000L
  private const val PTS_WRAP = 1L shl 33

  fun pid(p: ByteArray, off: Int = 0) =
    ((p[off + 1].toInt() and 0x1f) shl 8) or (p[off + 2].toInt() and 0xff)

  fun unitStart(p: ByteArray, off: Int = 0) = p[off + 1].toInt() and 0x40 != 0

  fun hasAdaptation(p: ByteArray, off: Int = 0) = p[off + 3].toInt() and 0x20 != 0

  fun hasPayload(p: ByteArray, off: Int = 0) = p[off + 3].toInt() and 0x10 != 0

  /** Where the payload starts in the packet, or -1 when it has none. */
  fun payloadOffset(p: ByteArray, off: Int = 0): Int {
    if (!hasPayload(p, off)) return -1
    val start = if (hasAdaptation(p, off)) 5 + (p[off + 4].toInt() and 0xff) else 4
    return if (start >= PACKET) -1 else start
  }

  fun randomAccess(p: ByteArray, off: Int = 0) =
    hasAdaptation(p, off) && (p[off + 4].toInt() and 0xff) > 0 && p[off + 5].toInt() and 0x40 != 0

  /** b's later PTS minus a's, across the 33-bit wrap. */
  fun ptsDelta(a: Long, b: Long): Long {
    val d = (b - a) and (PTS_WRAP - 1)
    return if (d > PTS_WRAP / 2) d - PTS_WRAP else d
  }

  /** CRC-32/MPEG-2, the checksum of PSI sections. */
  fun crc32(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
    var crc = -1
    for (i in off until off + len) {
      crc = crc xor ((data[i].toInt() and 0xff) shl 24)
      repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04c11db7 else crc shl 1 }
    }
    return crc
  }

  /** An elementary stream a PMT lists. */
  data class Stream(val pid: Int, val streamType: Int, val descriptors: ByteArray = ByteArray(0)) {
    /**
     * The codec, as far as the PMT tells; MPEG audio's layer needs a frame (see [mpegAudioMime]).
     */
    val mime: String?
      get() =
        when (streamType) {
          ST_H264 -> Mime.AVC
          ST_HEVC -> Mime.HEVC
          ST_MPEG1_VIDEO,
          ST_MPEG2_VIDEO -> Mime.MPEG2_VIDEO
          ST_MPEG4_VIDEO -> Mime.MPEG4_VIDEO
          ST_AAC_ADTS,
          ST_AAC_LATM -> Mime.AAC
          ST_MPEG1_AUDIO,
          ST_MPEG2_AUDIO -> Mime.MP3
          ST_AC3 -> Mime.AC3
          ST_EAC3 -> Mime.EAC3
          ST_PRIVATE -> privateMime()
          else -> null
        }

    val isVideo
      get() = mime?.startsWith("video/") == true

    val isAudio
      get() = mime?.startsWith("audio/") == true

    private fun privateMime(): String? {
      var i = 0
      while (i + 2 <= descriptors.size) {
        val tag = descriptors[i].toInt() and 0xff
        val len = descriptors[i + 1].toInt() and 0xff
        when (tag) {
          0x6a -> return Mime.AC3
          0x7a -> return Mime.EAC3
          0x7b -> return Mime.DTS
          0x05 ->
            if (len >= 4) {
              when (String(descriptors, i + 2, 4, Charsets.ISO_8859_1)) {
                "AC-3" -> return Mime.AC3
                "EAC3" -> return Mime.EAC3
                "HEVC" -> return Mime.HEVC
                "Opus" -> return Mime.OPUS
              }
            }
        }
        i += 2 + len
      }
      return null
    }

    override fun equals(other: Any?) =
      other is Stream &&
        pid == other.pid &&
        streamType == other.streamType &&
        descriptors.contentEquals(other.descriptors)

    override fun hashCode() = pid * 31 + streamType
  }

  data class Program(val pmtPid: Int, val pcrPid: Int, val streams: List<Stream>)

  /** Collects PSI sections (PAT, PMT), which may span packets, and parses them. */
  class PsiReader {
    private val buffers = mutableMapOf<Int, ByteArrayOutputStream>()

    /** The complete section this packet ends, if any. */
    fun section(p: ByteArray, off: Int = 0): ByteArray? {
      val pid = pid(p, off)
      var at = payloadOffset(p, off)
      if (at < 0) return null
      if (unitStart(p, off)) {
        at += 1 + (p[off + at].toInt() and 0xff)
        if (at >= PACKET) return null
        buffers[pid] = ByteArrayOutputStream()
      }
      val buffer = buffers[pid] ?: return null
      buffer.write(p, off + at, PACKET - at)
      val bytes = buffer.toByteArray()
      if (bytes.size < 3) return null
      val length = 3 + (((bytes[1].toInt() and 0x0f) shl 8) or (bytes[2].toInt() and 0xff))
      if (bytes.size < length) return null
      buffers.remove(pid)
      return bytes.copyOf(length)
    }
  }

  /** The PMT PID of the first program in a PAT section. */
  fun parsePat(section: ByteArray): Int? {
    if (section.isEmpty() || section[0].toInt() != 0x00) return null
    val end = section.size - 4
    var i = 8
    while (i + 4 <= end) {
      val program = ((section[i].toInt() and 0xff) shl 8) or (section[i + 1].toInt() and 0xff)
      val pid = ((section[i + 2].toInt() and 0x1f) shl 8) or (section[i + 3].toInt() and 0xff)
      if (program != 0) return pid
      i += 4
    }
    return null
  }

  fun parsePmt(pmtPid: Int, section: ByteArray): Program? {
    if (section.size < 16 || section[0].toInt() != 0x02) return null
    val pcrPid = ((section[8].toInt() and 0x1f) shl 8) or (section[9].toInt() and 0xff)
    val infoLength = ((section[10].toInt() and 0x0f) shl 8) or (section[11].toInt() and 0xff)
    val end = section.size - 4
    var i = 12 + infoLength
    val streams = mutableListOf<Stream>()
    while (i + 5 <= end) {
      val type = section[i].toInt() and 0xff
      val pid = ((section[i + 1].toInt() and 0x1f) shl 8) or (section[i + 2].toInt() and 0xff)
      val esLength = ((section[i + 3].toInt() and 0x0f) shl 8) or (section[i + 4].toInt() and 0xff)
      val descriptors = section.copyOfRange(i + 5, minOf(end, i + 5 + esLength))
      streams += Stream(pid, type, descriptors)
      i += 5 + esLength
    }
    return Program(pmtPid, pcrPid, streams)
  }

  /** The PTS of a PES packet's header, or null when it carries none. */
  fun pesPts(pes: ByteArray, off: Int = 0, len: Int = pes.size - off): Long? {
    if (len < 14) return null
    if (pes[off].toInt() != 0 || pes[off + 1].toInt() != 0 || pes[off + 2].toInt() != 1) return null
    if (pes[off + 7].toInt() and 0x80 == 0) return null
    val b = { i: Int -> (pes[off + 9 + i].toLong() and 0xff) }
    return (((b(0) shr 1) and 0x07) shl 30) or
      (b(1) shl 22) or
      ((b(2) shr 1) shl 15) or
      (b(3) shl 7) or
      (b(4) shr 1)
  }

  /** Where a PES packet's payload starts. */
  fun pesPayloadOffset(pes: ByteArray, off: Int = 0): Int =
    if (pes.size - off < 9) -1 else off + 9 + (pes[off + 8].toInt() and 0xff)

  /** Whether this video PES start begins a picture a decoder can start from. */
  fun isKeyframe(p: ByteArray, off: Int, hevc: Boolean): Boolean {
    if (randomAccess(p, off)) return true
    val at = payloadOffset(p, off)
    if (at < 0) return false
    val start = pesPayloadOffset(p, off + at).takeIf { it in 0 until off + PACKET } ?: return false
    var i = start
    while (i + 3 < off + PACKET) {
      if (p[i].toInt() == 0 && p[i + 1].toInt() == 0 && p[i + 2].toInt() == 1) {
        val header = p[i + 3].toInt() and 0xff
        if (hevc) {
          val type = (header shr 1) and 0x3f
          if (type in 16..21 || type == 32 || type == 33) return true
        } else {
          val type = header and 0x1f
          if (type == 5 || type == 7) return true
        }
        i += 3
      } else i++
    }
    return false
  }

  // -- Writing --

  /** Per-PID continuity counters for the packets this side writes. */
  class Continuity {
    private val counters = mutableMapOf<Int, Int>()

    fun next(pid: Int): Int {
      val c = counters[pid] ?: 0
      counters[pid] = (c + 1) and 0x0f
      return c
    }

    /** The counter of the last packet sent on [pid], which a packet with no payload repeats. */
    fun current(pid: Int): Int = ((counters[pid] ?: 0) + 15) and 0x0f
  }

  /** Whether [p] carries a PCR in its adaptation field. */
  fun hasPcr(p: ByteArray): Boolean =
    (p[3].toInt() shr 4) and 2 != 0 && (p[4].toInt() and 0xff) >= 7 && p[5].toInt() and 0x10 != 0

  /**
   * An adaptation-only packet on [p]'s PID with just its PCR: what keeps the clock when the
   * packet's payload is replaced. Null when [p] has no PCR.
   */
  fun pcrOnlyPacket(p: ByteArray, cc: Continuity): ByteArray? {
    if (!hasPcr(p)) return null
    val pid = pid(p)
    val out = ByteArray(PACKET) { 0xff.toByte() }
    out[0] = SYNC.toByte()
    out[1] = (pid shr 8).toByte()
    out[2] = pid.toByte()
    out[3] = (0x20 or cc.current(pid)).toByte()
    out[4] = 183.toByte()
    out[5] = ((p[5].toInt() and 0x80) or 0x10).toByte() // Keeps a discontinuity flag.
    p.copyInto(out, 6, 6, 12)
    return out
  }

  fun patPacket(pmtPid: Int, cc: Continuity): ByteArray {
    val section = ByteArray(12)
    section[0] = 0x00
    section[1] = 0xb0.toByte()
    section[2] = 13
    section[3] = 0x00
    section[4] = 0x01 // transport stream id 1
    section[5] = 0xc1.toByte()
    section[6] = 0
    section[7] = 0
    section[8] = 0x00
    section[9] = 0x01 // program 1
    section[10] = (0xe0 or (pmtPid shr 8)).toByte()
    section[11] = pmtPid.toByte()
    return psiPacket(PAT_PID, withCrc(section), cc)
  }

  fun pmtPacket(program: Program, cc: Continuity): ByteArray {
    val body = ByteArrayOutputStream()
    for (s in program.streams) {
      body.write(s.streamType)
      body.write(0xe0 or (s.pid shr 8))
      body.write(s.pid and 0xff)
      body.write(0xf0 or (s.descriptors.size shr 8))
      body.write(s.descriptors.size and 0xff)
      body.write(s.descriptors)
    }
    val streams = body.toByteArray()
    val length = 9 + streams.size + 4
    val section = ByteArray(12 + streams.size)
    section[0] = 0x02
    section[1] = (0xb0 or (length shr 8)).toByte()
    section[2] = length.toByte()
    section[3] = 0x00
    section[4] = 0x01 // program 1
    section[5] = 0xc1.toByte()
    section[6] = 0
    section[7] = 0
    section[8] = (0xe0 or (program.pcrPid shr 8)).toByte()
    section[9] = program.pcrPid.toByte()
    section[10] = 0xf0.toByte()
    section[11] = 0
    streams.copyInto(section, 12)
    return psiPacket(program.pmtPid, withCrc(section), cc)
  }

  private fun withCrc(section: ByteArray): ByteArray {
    val crc = crc32(section)
    return section +
      byteArrayOf(
        (crc ushr 24).toByte(),
        (crc ushr 16).toByte(),
        (crc ushr 8).toByte(),
        crc.toByte(),
      )
  }

  private fun psiPacket(pid: Int, section: ByteArray, cc: Continuity): ByteArray {
    require(section.size <= PACKET - 5) { "PSI section too long for one packet" }
    val p = ByteArray(PACKET) { 0xff.toByte() }
    p[0] = SYNC.toByte()
    p[1] = (0x40 or (pid shr 8)).toByte()
    p[2] = pid.toByte()
    p[3] = (0x10 or cc.next(pid)).toByte()
    p[4] = 0 // pointer field
    section.copyInto(p, 5)
    return p
  }

  /** A PES packet carrying [payload], split into TS packets, the last padded with stuffing. */
  fun pesPackets(
    pid: Int,
    streamId: Int,
    pts: Long?,
    payload: ByteArray,
    cc: Continuity,
  ): ByteArray {
    val headerData = if (pts != null) 5 else 0
    val pesLength = 3 + headerData + payload.size
    val pes = ByteArray(9 + headerData + payload.size)
    pes[2] = 1
    pes[3] = streamId.toByte()
    if (pesLength <= 0xffff) {
      pes[4] = (pesLength shr 8).toByte()
      pes[5] = pesLength.toByte()
    }
    pes[6] = 0x80.toByte()
    pes[7] = if (pts != null) 0x80.toByte() else 0
    pes[8] = headerData.toByte()
    if (pts != null) {
      val t = pts and (PTS_WRAP - 1)
      pes[9] = (0x21 or ((t shr 29).toInt() and 0x0e)).toByte()
      pes[10] = (t shr 22).toByte()
      pes[11] = (((t shr 14).toInt() and 0xfe) or 1).toByte()
      pes[12] = (t shr 7).toByte()
      pes[13] = (((t shl 1).toInt() and 0xfe) or 1).toByte()
    }
    payload.copyInto(pes, 9 + headerData)

    val out = ByteArrayOutputStream(pes.size + pes.size / 184 * 4 + PACKET)
    var at = 0
    var first = true
    while (at < pes.size) {
      val remaining = pes.size - at
      val p = ByteArray(PACKET)
      p[0] = SYNC.toByte()
      p[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
      p[2] = pid.toByte()
      val c = cc.next(pid)
      if (remaining >= 184) {
        p[3] = (0x10 or c).toByte()
        pes.copyInto(p, 4, at, at + 184)
        at += 184
      } else {
        val stuffing = 183 - remaining
        p[3] = (0x30 or c).toByte()
        p[4] = stuffing.toByte()
        if (stuffing > 0) {
          p[5] = 0
          for (i in 6 until 5 + stuffing) p[i] = 0xff.toByte()
        }
        pes.copyInto(p, 5 + stuffing, at, pes.size)
        at = pes.size
      }
      out.write(p)
      first = false
    }
    return out.toByteArray()
  }

  /** An ADTS header for one AAC-LC frame of [frameLength] bytes. */
  fun adtsHeader(frameLength: Int, sampleRate: Int, channels: Int): ByteArray {
    val index = AAC_RATES.indexOf(sampleRate).takeIf { it >= 0 } ?: 3
    val length = frameLength + 7
    return byteArrayOf(
      0xff.toByte(),
      0xf1.toByte(),
      ((1 shl 6) or (index shl 2) or (channels shr 2)).toByte(),
      (((channels and 3) shl 6) or (length shr 11)).toByte(),
      (length shr 3).toByte(),
      (((length and 7) shl 5) or 0x1f).toByte(),
      0xfc.toByte(),
    )
  }

  private val AAC_RATES =
    listOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

  // -- Audio frames --

  /** One compressed audio frame in a PES payload. */
  data class AudioFrame(
    val offset: Int,
    val length: Int,
    val samples: Int,
    val sampleRate: Int,
    val channels: Int,
  )

  /** The MPEG audio frame at [at], or null when there is no sync word there. */
  fun mpegAudioFrame(b: ByteArray, at: Int, end: Int = b.size): AudioFrame? {
    if (at + 4 > end) return null
    val h =
      ((b[at].toInt() and 0xff) shl 24) or
        ((b[at + 1].toInt() and 0xff) shl 16) or
        ((b[at + 2].toInt() and 0xff) shl 8) or
        (b[at + 3].toInt() and 0xff)
    if (h ushr 21 != 0x7ff) return null
    val version = (h ushr 19) and 3 // 3: MPEG-1, 2: MPEG-2, 0: MPEG-2.5
    val layer = (h ushr 17) and 3 // 3: I, 2: II, 1: III
    val bitrateIndex = (h ushr 12) and 0x0f
    val rateIndex = (h ushr 10) and 3
    if (version == 1 || layer == 0 || bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3)
      return null
    val padding = (h ushr 9) and 1
    val mono = (h ushr 6) and 3 == 3
    val mpeg1 = version == 3
    val sampleRate =
      intArrayOf(44100, 48000, 32000)[rateIndex] shr (if (mpeg1) 0 else if (version == 2) 1 else 2)
    val kbps =
      when {
        mpeg1 && layer == 3 -> MPEG1_L1
        mpeg1 && layer == 2 -> MPEG1_L2
        mpeg1 -> MPEG1_L3
        layer == 3 -> MPEG2_L1
        else -> MPEG2_L23
      }[bitrateIndex]
    val bitrate = kbps * 1000
    val (length, samples) =
      when (layer) {
        3 -> (12 * bitrate / sampleRate + padding) * 4 to 384
        2 -> 144 * bitrate / sampleRate + padding to 1152
        else ->
          (if (mpeg1) 144 else 72) * bitrate / sampleRate + padding to (if (mpeg1) 1152 else 576)
      }
    return AudioFrame(at, length, samples, sampleRate, if (mono) 1 else 2)
  }

  /** Layer II is MP2 (DVB broadcasts); layer III is MP3; layer I is MP1. */
  fun mpegAudioMime(b: ByteArray, at: Int, end: Int = b.size): String? {
    var i = at
    while (i + 4 <= end) {
      if (mpegAudioFrame(b, i, end) != null) {
        return when ((b[i + 1].toInt() shr 1) and 3) {
          3 -> Mime.MP1
          2 -> Mime.MP2
          else -> Mime.MP3
        }
      }
      i++
    }
    return null
  }

  /** The AC-3 or E-AC-3 sync frame at [at]. */
  fun ac3Frame(b: ByteArray, at: Int, end: Int = b.size): AudioFrame? {
    if (at + 6 > end) return null
    if (b[at].toInt() and 0xff != 0x0b || b[at + 1].toInt() and 0xff != 0x77) return null
    val bsid = (b[at + 5].toInt() and 0xff) shr 3
    if (bsid > 10) {
      // E-AC-3: frmsiz in the header, in 16-bit words minus one.
      val frmsiz = ((b[at + 2].toInt() and 0x07) shl 8) or (b[at + 3].toInt() and 0xff)
      val fscod = (b[at + 4].toInt() and 0xff) shr 6
      val numblkscod = ((b[at + 4].toInt() and 0xff) shr 4) and 3
      val sampleRate =
        if (fscod == 3) intArrayOf(24000, 22050, 16000, 0)[numblkscod]
        else intArrayOf(48000, 44100, 32000)[fscod]
      val blocks = if (fscod == 3) 6 else intArrayOf(1, 2, 3, 6)[numblkscod]
      return AudioFrame(at, (frmsiz + 1) * 2, 256 * blocks, sampleRate, 2)
    }
    val fscod = (b[at + 4].toInt() and 0xff) shr 6
    val frmsizecod = b[at + 4].toInt() and 0x3f
    if (fscod == 3 || frmsizecod >= 38) return null
    val kbps = AC3_KBPS[frmsizecod / 2]
    // Frame size in 16-bit words: 48 kHz and 32 kHz are exact; 44.1 kHz rounds down, and the odd
    // code of each pair is one word longer.
    val words =
      when (fscod) {
        0 -> kbps * 2
        1 -> kbps * 2 * 48000 / 44100 + (frmsizecod and 1)
        else -> kbps * 3
      }
    return AudioFrame(at, words * 2, 1536, intArrayOf(48000, 44100, 32000)[fscod], 2)
  }

  /** Splits a PES payload into the audio frames it holds. */
  fun audioFrames(mime: String, b: ByteArray, from: Int = 0, end: Int = b.size): List<AudioFrame> {
    val frames = mutableListOf<AudioFrame>()
    var i = from
    while (i < end) {
      val frame =
        when (mime) {
          Mime.AC3,
          Mime.EAC3 -> ac3Frame(b, i, end)
          else -> mpegAudioFrame(b, i, end)
        }
      if (frame == null || frame.length <= 0) {
        i++
        continue
      }
      if (i + frame.length > end) break
      frames += frame
      i += frame.length
    }
    return frames
  }

  /**
   * Splits PES payloads into whole audio frames, keeping a frame cut across two PES for the next
   * one, with the time it starts at (microseconds).
   */
  class AudioFramer(private val mime: String) {
    private var pending = ByteArray(0)
    private var pendingUs: Long? = null

    /** The frames complete so far, each with its bytes and start time. */
    fun feed(ptsUs: Long?, payload: ByteArray): List<Triple<AudioFrame, ByteArray, Long>> {
      val carried = pending.isNotEmpty()
      val bytes = if (carried) pending + payload else payload
      var us = (if (carried) pendingUs else null) ?: ptsUs ?: pendingUs ?: 0L
      val frames = audioFrames(mime, bytes)
      val out = ArrayList<Triple<AudioFrame, ByteArray, Long>>(frames.size)
      var consumed = 0
      for (f in frames) {
        out += Triple(f, bytes.copyOfRange(f.offset, f.offset + f.length), us)
        us += f.samples * 1_000_000L / f.sampleRate
        consumed = f.offset + f.length
      }
      // What follows the last whole frame is the start of the next one; past 16 KiB it is noise.
      pending =
        bytes.copyOfRange(consumed, bytes.size).takeIf { it.size <= 16 * 1024 } ?: ByteArray(0)
      pendingUs = us
      return out
    }
  }

  private val MPEG1_L1 =
    intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448)
  private val MPEG1_L2 =
    intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
  private val MPEG1_L3 =
    intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
  private val MPEG2_L1 =
    intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
  private val MPEG2_L23 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
  private val AC3_KBPS =
    intArrayOf(
      32,
      40,
      48,
      56,
      64,
      80,
      96,
      112,
      128,
      160,
      192,
      224,
      256,
      320,
      384,
      448,
      512,
      576,
      640,
    )
}

/** Reads whole 188-byte packets from a stream, finding the sync byte again after garbage. */
class TsPacketReader(private val input: InputStream) {
  private val buffer = ByteArray(Ts.PACKET * 64)
  private var start = 0
  private var end = 0

  /** Fills [into] with the next packet; false at the end of the stream. */
  fun next(into: ByteArray): Boolean {
    while (true) {
      if (end - start >= Ts.PACKET) {
        if (
          buffer[start].toInt() == Ts.SYNC &&
            (end - start < 2 * Ts.PACKET || buffer[start + Ts.PACKET].toInt() == Ts.SYNC)
        ) {
          buffer.copyInto(into, 0, start, start + Ts.PACKET)
          start += Ts.PACKET
          return true
        }
        start++
        continue
      }
      if (start > 0) {
        buffer.copyInto(buffer, 0, start, end)
        end -= start
        start = 0
      }
      val n = input.read(buffer, end, buffer.size - end)
      if (n < 0) return false
      end += n
    }
  }
}

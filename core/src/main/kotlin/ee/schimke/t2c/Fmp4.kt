package ee.schimke.t2c

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Indexes a fragmented MP4 while it is being written: the init section (everything up to the end of
 * `moov`) and each `moof` + `mdat` fragment, with its duration from the fragment's `trun` samples.
 * Media3's fragmented muxer starts every fragment at a video keyframe, so each one is an HLS
 * segment as it is.
 */
class Fmp4Index {
  data class Fragment(val offset: Long, val length: Long, val durationSeconds: Double)

  /** The length of the init section, once `moov` is written. */
  var initLength: Long? = null
    private set

  val fragments = mutableListOf<Fragment>()

  private var offset = 0L
  private val timescales = mutableMapOf<Int, Long>()
  private val defaultDurations = mutableMapOf<Int, Long>()
  private var timingTrack: Int? = null

  /** Reads the boxes completed in [channel] since the last call: those that end by [available]. */
  fun update(channel: FileChannel, available: Long = channel.size()) {
    while (true) {
      val box = header(channel, offset, available) ?: return
      if (offset + box.size > available) return
      when (box.type) {
        "moov" -> {
          parseMoov(read(channel, offset + box.headerSize, box.size - box.headerSize))
          initLength = offset + box.size
          offset += box.size
        }
        "moof" -> {
          val mdatAt = offset + box.size
          val mdat = header(channel, mdatAt, available) ?: return
          if (mdat.type != "mdat" || mdatAt + mdat.size > available) {
            if (mdat.type != "mdat") offset = mdatAt // A moof without data: skip it.
            return
          }
          val ticks = parseMoof(read(channel, offset + box.headerSize, box.size - box.headerSize))
          val timescale = timingTrack?.let { timescales[it] } ?: 90_000
          fragments += Fragment(offset, box.size + mdat.size, ticks.toDouble() / timescale)
          offset = mdatAt + mdat.size
        }
        else -> offset += box.size
      }
    }
  }

  private class Box(val type: String, val size: Long, val headerSize: Int)

  private fun header(channel: FileChannel, at: Long, available: Long): Box? {
    if (at + 8 > available) return null
    val b = read(channel, at, 8)
    var size = b.int.toLong() and 0xffffffffL
    val type = String(ByteArray(4).also { b.get(it) }, Charsets.ISO_8859_1)
    var headerSize = 8
    if (size == 1L) {
      if (at + 16 > available) return null
      size = read(channel, at + 8, 8).long
      headerSize = 16
    }
    // Size 0 runs to the end of the file: not done until the writer closes it.
    if (size < headerSize) return null
    return Box(type, size, headerSize)
  }

  private fun read(channel: FileChannel, at: Long, length: Long): ByteBuffer {
    val buffer = ByteBuffer.allocate(length.toInt())
    while (buffer.hasRemaining()) {
      if (channel.read(buffer, at + buffer.position()) < 0) break
    }
    buffer.flip()
    return buffer
  }

  /** The child boxes of [b], each as a buffer over its payload. */
  private fun children(b: ByteBuffer): List<Pair<String, ByteBuffer>> {
    val out = mutableListOf<Pair<String, ByteBuffer>>()
    var at = b.position()
    while (at + 8 <= b.limit()) {
      var size = b.getInt(at).toLong() and 0xffffffffL
      val type = String(ByteArray(4) { b.get(at + 4 + it) }, Charsets.ISO_8859_1)
      var header = 8
      if (size == 1L) {
        size = b.getLong(at + 8)
        header = 16
      } else if (size == 0L) size = (b.limit() - at).toLong()
      if (size < header || at + size > b.limit()) break
      val payload = b.duplicate()
      payload.position(at + header)
      payload.limit((at + size).toInt())
      out += type to payload.slice()
      at += size.toInt()
      continue
    }
    return out
  }

  private fun parseMoov(moov: ByteBuffer) {
    var video: Int? = null
    var first: Int? = null
    for ((type, box) in children(moov)) {
      when (type) {
        "trak" -> {
          var id = 0
          var handler = ""
          var timescale = 0L
          for ((t, child) in children(box)) {
            if (t == "tkhd") id = child.getInt(if (child.get(0).toInt() == 1) 20 else 12)
            if (t == "mdia") {
              for ((m, mc) in children(child)) {
                if (m == "mdhd") {
                  timescale =
                    mc.getInt(if (mc.get(0).toInt() == 1) 20 else 12).toLong() and 0xffffffffL
                }
                if (m == "hdlr") {
                  handler = String(ByteArray(4) { mc.get(8 + it) }, Charsets.ISO_8859_1)
                }
              }
            }
          }
          timescales[id] = timescale
          if (first == null) first = id
          if (handler == "vide" && video == null) video = id
        }
        "mvex" ->
          for ((t, child) in children(box)) {
            if (t == "trex") {
              defaultDurations[child.getInt(4)] = child.getInt(12).toLong() and 0xffffffffL
            }
          }
      }
    }
    timingTrack = video ?: first
  }

  /** The duration in ticks of the timing track's samples in this fragment. */
  private fun parseMoof(moof: ByteBuffer): Long {
    var total = 0L
    for ((type, traf) in children(moof)) {
      if (type != "traf") continue
      var track = -1
      var defaultDuration = 0L
      var ticks = 0L
      for ((t, child) in children(traf)) {
        when (t) {
          "tfhd" -> {
            val flags = child.getInt(0) and 0xffffff
            track = child.getInt(4)
            defaultDuration = defaultDurations[track] ?: 0
            var at = 8
            if (flags and 0x1 != 0) at += 8
            if (flags and 0x2 != 0) at += 4
            if (flags and 0x8 != 0) defaultDuration = child.getInt(at).toLong() and 0xffffffffL
          }
          "trun" -> {
            val flags = child.getInt(0) and 0xffffff
            val count = child.getInt(4)
            var at = 8
            if (flags and 0x1 != 0) at += 4
            if (flags and 0x4 != 0) at += 4
            val stride = listOf(0x100, 0x200, 0x400, 0x800).count { flags and it != 0 } * 4
            if (flags and 0x100 == 0) {
              ticks += defaultDuration * count
            } else {
              repeat(count) { i -> ticks += child.getInt(at + i * stride).toLong() and 0xffffffffL }
            }
          }
        }
      }
      if (track == timingTrack) total += ticks
    }
    return total
  }
}

/**
 * An HLS presentation over a fragmented MP4 that may still be being written: `v.m3u8`, an EVENT
 * playlist that grows while the transcode runs and ends with it, `init.mp4` and a segment per
 * fragment. The receiver starts on the first fragments while the rest are encoded.
 */
class ProgressiveHls(private val file: File, longestFragmentSeconds: Double = 0.0) {
  private val index = Fmp4Index()
  private var targetDuration = ceil(maxOf(longestFragmentSeconds, 6.0)).toInt()

  @Volatile
  var ended = false
    private set

  @Volatile var failure: Throwable? = null

  /** The writer finished: the playlist ends, and the receiver can see the whole duration. */
  @Synchronized
  fun end() {
    refresh()
    ended = true
  }

  @Synchronized
  fun fragmentCount(): Int {
    refresh()
    return index.fragments.size
  }

  private fun refresh() {
    if (ended || !file.exists()) return
    FileChannel.open(file.toPath(), StandardOpenOption.READ).use { index.update(it) }
  }

  @Synchronized
  fun playlist(): String {
    refresh()
    val fragments = index.fragments.toList()
    // RFC 8216: each EXTINF, rounded to the nearest second, is at most the target.
    for (f in fragments) targetDuration = maxOf(targetDuration, f.durationSeconds.roundToInt())
    return buildString {
      append("#EXTM3U\n#EXT-X-VERSION:7\n")
      // Fixed while it grows: RFC 8216 forbids changing it. Re-encoded video has a keyframe every
      // 2 s, so 6 s holds; copied video's longest fragment is worked out from its keyframes before
      // the first fragment is published (longestFragmentSeconds).
      append("#EXT-X-TARGETDURATION:$targetDuration\n")
      append("#EXT-X-PLAYLIST-TYPE:${if (ended) "VOD" else "EVENT"}\n")
      append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-INDEPENDENT-SEGMENTS\n")
      append("#EXT-X-MAP:URI=\"init.mp4\"\n")
      fragments.forEachIndexed { i, f ->
        append("#EXTINF:%.3f,\nf%d.m4s\n".format(java.util.Locale.ROOT, f.durationSeconds, i))
      }
      if (ended) append("#EXT-X-ENDLIST\n")
    }
  }

  @Synchronized
  private fun slice(name: String): ServedMedia? {
    refresh()
    if (name == "init.mp4") {
      val length = index.initLength ?: return null
      return FileSliceMedia(file, 0, length, "video/mp4")
    }
    val n = name.removePrefix("f").removeSuffix(".m4s").toIntOrNull() ?: return null
    val f = index.fragments.getOrNull(n) ?: return null
    return FileSliceMedia(file, f.offset, f.length, "video/iso.segment")
  }

  companion object {
    /**
     * The longest fragment a fragmented MP4 muxer writes over video whose keyframes are at
     * [keyframesUs], ending at [endUs]: like Media3's, it closes a fragment at the first keyframe
     * at least [minFragmentUs] after the fragment's start.
     */
    fun longestFragmentSeconds(keyframesUs: List<Long>, endUs: Long, minFragmentUs: Long): Double {
      if (keyframesUs.isEmpty()) return 0.0
      var start = keyframesUs.first()
      var longest = 0L
      for (keyframe in keyframesUs) {
        if (keyframe - start >= minFragmentUs) {
          longest = maxOf(longest, keyframe - start)
          start = keyframe
        }
      }
      longest = maxOf(longest, endUs - start)
      return longest / 1_000_000.0
    }
  }

  val handler = RouteHandler { subPath, _ ->
    when (subPath) {
      "v.m3u8" ->
        Reply.Bytes(
          playlist().toByteArray(),
          "application/vnd.apple.mpegurl",
          mapOf("Cache-Control" to "no-cache"),
        )
      else -> slice(subPath)?.let { Reply.Media(it) }
    }
  }
}

/** [length] bytes of [file] from [start], served as a file of their own. */
class FileSliceMedia(
  file: File,
  private val start: Long,
  override val length: Long,
  override val mimeType: String,
) : ServedMedia, java.io.Closeable {
  private val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ)

  override fun open(offset: Long): InputStream =
    object : InputStream() {
      private val inner = PositionalInputStream(channel, start + offset)
      private var left = length - offset

      override fun read(): Int {
        if (left <= 0) return -1
        return inner.read().also { if (it >= 0) left-- }
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = inner.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
      }
    }

  override fun close() = channel.close()
}

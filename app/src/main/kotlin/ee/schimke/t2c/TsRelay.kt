package ee.schimke.t2c

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import kotlin.math.ceil

/** What a probe of a transport stream found: its program, and the codec of each stream. */
data class TsLayout(
  val program: Ts.Program,
  val video: Ts.Stream?,
  val audio: Ts.Stream?,
  val videoMime: String?,
  val audioMime: String?,
  val width: Int = 0,
  val height: Int = 0,
)

/**
 * Reads the start of a transport stream for its PAT, PMT, the video's parameter sets (its picture
 * size) and a first PES of its audio, which is where MP2 and MP3 tell themselves apart. Gives up
 * after [maxBytes], with what it has.
 */
object TsProbe {
  private val SIZED = setOf(Mime.AVC, Mime.MPEG2_VIDEO)

  fun probe(input: InputStream, maxBytes: Int = 4 * 1024 * 1024): TsLayout? {
    val reader = TsPacketReader(input)
    val psi = Ts.PsiReader()
    val packet = ByteArray(Ts.PACKET)
    var pmtPid: Int? = null
    var program: Ts.Program? = null
    var audioMime: String? = null
    var audioKnown = false
    var size: Pair<Int, Int>? = null
    val video = java.io.ByteArrayOutputStream()
    var scanned = 0
    var read = 0
    while (read < maxBytes && reader.next(packet)) {
      read += Ts.PACKET
      val pid = Ts.pid(packet)
      when {
        pid == Ts.PAT_PID -> psi.section(packet)?.let { pmtPid = Ts.parsePat(it) ?: pmtPid }
        pid == pmtPid && program == null ->
          psi.section(packet)?.let { program = Ts.parsePmt(pid, it) }
        program != null -> {
          val videoStream = program.streams.firstOrNull { it.isVideo }
          val audio = pickAudio(program)
          if (!audioKnown) {
            when {
              audio == null || audio.mime != Mime.MP3 -> {
                audioMime = audio?.mime
                audioKnown = true
              }
              pid == audio.pid && Ts.unitStart(packet) -> {
                val at = Ts.payloadOffset(packet)
                if (at >= 0) {
                  val start = Ts.pesPayloadOffset(packet, at)
                  if (start in at until Ts.PACKET) {
                    audioMime = Ts.mpegAudioMime(packet, start, Ts.PACKET)
                    audioKnown = audioMime != null
                  }
                }
              }
            }
          }
          val wantsSize = size == null && videoStream?.mime in SIZED
          if (wantsSize && pid == videoStream!!.pid) {
            // The video's bytes from its first PES on, scanned for an SPS or sequence header as
            // they come (a keyframe can be a few seconds in).
            if (video.size() > 0 || Ts.unitStart(packet)) {
              val at = Ts.payloadOffset(packet)
              if (at >= 0) video.write(packet, at, Ts.PACKET - at)
              val bytes = video.toByteArray()
              size = VideoSize.find(videoStream.mime, bytes, scanned - 64)
              scanned = bytes.size
              if (video.size() > 512 * 1024) {
                video.reset()
                scanned = 0
              }
            }
          }
          if (audioKnown && size == null && !wantsSize) return layout(program, audioMime, null)
          if (audioKnown && size != null) return layout(program, audioMime, size)
        }
      }
    }
    return program?.let { layout(it, if (audioKnown) audioMime else pickAudio(it)?.mime, size) }
  }

  private fun layout(program: Ts.Program, audioMime: String?, size: Pair<Int, Int>?): TsLayout {
    val video = program.streams.firstOrNull { it.isVideo }
    val audio = pickAudio(program)
    return TsLayout(
      program,
      video,
      audio,
      video?.mime,
      audioMime,
      size?.first ?: 0,
      size?.second ?: 0,
    )
  }

  /** The first audio stream, preferring one the receiver takes as it is. */
  fun pickAudio(program: Ts.Program): Ts.Stream? {
    val audio = program.streams.filter { it.isAudio }
    return audio.firstOrNull { it.mime == Mime.AAC } ?: audio.firstOrNull()
  }
}

/** Takes the audio PES of a codec the receiver lacks and gives back AAC, as ADTS frames. */
interface AudioConverter : Closeable {
  /** AAC for this PES payload (90 kHz [pts]): zero or more PES payloads, each with its PTS. */
  fun convert(pts: Long?, payload: ByteArray): List<Pair<Long, ByteArray>>
}

/** Where the relay's segments go. */
interface SegmentSink {
  fun segment(bytes: ByteArray, durationSeconds: Double)

  fun end()
}

/**
 * Re-cuts a live transport stream into HLS segments without re-encoding the video: each segment
 * starts at a keyframe with a fresh PAT and PMT, keeps the video, one audio stream and the PCR, and
 * drops the rest (subtitles, teletext, data, other audio). The audio goes through [converter] when
 * the receiver can't decode it.
 */
class TsSegmenter(
  private val layout: TsLayout,
  private val sink: SegmentSink,
  private val converter: AudioConverter? = null,
  private val targetSeconds: Double = 2.0,
) {
  private val video = layout.video
  private val audio = layout.audio
  private val hevc = layout.videoMime == Mime.HEVC
  private val pcrPid = layout.program.pcrPid
  private val program =
    Ts.Program(
      layout.program.pmtPid,
      pcrPid,
      listOfNotNull(
        video,
        audio?.let { if (converter != null) Ts.Stream(it.pid, Ts.ST_AAC_ADTS) else it },
      ),
    )
  private val cc = Ts.Continuity()
  private var current: ByteArrayOutputStream? = null
  private var segmentStart: Long? = null
  private var lastPts: Long? = null
  private val audioPes = ByteArrayOutputStream()

  /** Takes one 188-byte packet. */
  fun feed(p: ByteArray) {
    val pid = Ts.pid(p)
    when {
      video != null && pid == video.pid -> {
        if (Ts.unitStart(p)) onVideoStart(p)
        append(p)
      }
      audio != null && pid == audio.pid -> {
        if (video == null && Ts.unitStart(p)) onTimedStart(p, keyframe = true)
        if (converter != null) {
          // The source's audio packets are replaced, but the clock they may carry must stay.
          if (pid == pcrPid) Ts.pcrOnlyPacket(p, cc)?.let(::append)
          collectAudio(p)
        } else append(p)
      }
      pid == pcrPid -> append(p)
    }
  }

  /** The source ended: closes the last segment. */
  fun finish() {
    if (audioPes.size() > 0) convertAudio()
    close(lastPts)
    sink.end()
  }

  private fun onVideoStart(p: ByteArray) = onTimedStart(p, Ts.isKeyframe(p, 0, hevc))

  private fun onTimedStart(p: ByteArray, keyframe: Boolean) {
    val at = Ts.payloadOffset(p)
    val pts = if (at >= 0) Ts.pesPts(p, at, Ts.PACKET - at) else null
    if (pts != null) lastPts = pts
    val start = segmentStart
    if (start == null) {
      if (keyframe && pts != null) open(pts)
      return
    }
    if (pts == null) return
    val elapsed = Ts.ptsDelta(start, pts) / Ts.CLOCK.toDouble()
    // Cut at a keyframe once the target is reached, or anywhere once a broken stream has run for
    // far longer without one; a jump back in time (a new program, a wrap gone wrong) cuts too.
    if ((keyframe && elapsed >= targetSeconds) || elapsed >= targetSeconds * 5 || elapsed < 0) {
      close(pts)
      open(pts)
    }
  }

  private fun open(pts: Long) {
    current =
      ByteArrayOutputStream(512 * 1024).apply {
        write(Ts.patPacket(program.pmtPid, cc))
        write(Ts.pmtPacket(program, cc))
      }
    segmentStart = pts
  }

  private fun close(endPts: Long?) {
    val segment = current ?: return
    val start = segmentStart ?: return
    val duration =
      endPts?.let { Ts.ptsDelta(start, it) / Ts.CLOCK.toDouble() }?.takeIf { it > 0 }
        ?: targetSeconds
    current = null
    segmentStart = null
    sink.segment(segment.toByteArray(), duration)
  }

  private fun append(p: ByteArray) {
    current?.write(p)
  }

  private fun collectAudio(p: ByteArray) {
    if (Ts.unitStart(p) && audioPes.size() > 0) convertAudio()
    val at = Ts.payloadOffset(p)
    if (at >= 0) audioPes.write(p, at, Ts.PACKET - at)
  }

  private fun convertAudio() {
    val pes = audioPes.toByteArray()
    audioPes.reset()
    val start = Ts.pesPayloadOffset(pes)
    if (start < 0 || start > pes.size) return
    val pts = Ts.pesPts(pes)
    for ((outPts, aac) in converter!!.convert(pts, pes.copyOfRange(start, pes.size))) {
      append(Ts.pesPackets(audio!!.pid, 0xc0, outPts, aac, cc))
    }
  }
}

/**
 * A live HLS playlist over the segments a [TsSegmenter] cuts, kept on disk: a sliding window for a
 * live source, or every segment (an EVENT playlist, seekable) for one that ends.
 */
class LiveHls(private val dir: File, private val keepAll: Boolean, private val window: Int = 6) :
  SegmentSink {
  private data class Segment(val sequence: Long, val duration: Double, val file: File)

  private val segments = ArrayDeque<Segment>()
  private var nextSequence = 0L
  private var maxDuration = 0.0

  @Volatile
  var ended = false
    private set

  @Volatile var failure: Throwable? = null

  init {
    dir.mkdirs()
    dir.listFiles()?.forEach { it.delete() }
  }

  val segmentCount: Int
    @Synchronized get() = segments.size

  @Synchronized
  override fun segment(bytes: ByteArray, durationSeconds: Double) {
    val file = File(dir, "s$nextSequence.ts")
    file.writeBytes(bytes)
    segments.addLast(Segment(nextSequence++, durationSeconds, file))
    maxDuration = maxOf(maxDuration, durationSeconds)
    // Keep a few past the window: a receiver may still be fetching one that just left it.
    while (!keepAll && segments.size > window + 3) segments.removeFirst().file.delete()
  }

  @Synchronized
  override fun end() {
    ended = true
  }

  @Synchronized
  fun playlist(): String {
    val shown = if (keepAll) segments.toList() else segments.toList().takeLast(window)
    return buildString {
      append("#EXTM3U\n#EXT-X-VERSION:3\n")
      append("#EXT-X-TARGETDURATION:${ceil(maxOf(maxDuration, 1.0)).toInt()}\n")
      if (keepAll) append("#EXT-X-PLAYLIST-TYPE:EVENT\n")
      append("#EXT-X-MEDIA-SEQUENCE:${shown.firstOrNull()?.sequence ?: 0}\n")
      for (s in shown) append(
        "#EXTINF:%.3f,\ns%d.ts\n".format(java.util.Locale.ROOT, s.duration, s.sequence),
      )
      if (ended) append("#EXT-X-ENDLIST\n")
    }
  }

  @Synchronized
  fun segmentFile(name: String): File? {
    val sequence = name.removePrefix("s").removeSuffix(".ts").toLongOrNull() ?: return null
    return segments.firstOrNull { it.sequence == sequence }?.file
  }

  /** Serves `live.m3u8` and its segments. */
  val handler = RouteHandler { subPath, _ ->
    when {
      subPath == "live.m3u8" ->
        Reply.Bytes(
          playlist().toByteArray(),
          "application/vnd.apple.mpegurl",
          mapOf("Cache-Control" to "no-cache"),
        )
      subPath.endsWith(".ts") -> segmentFile(subPath)?.let { Reply.Media(FileMedia(it, Mime.TS)) }
      else -> null
    }
  }

  fun clear() {
    dir.listFiles()?.forEach { it.delete() }
  }
}

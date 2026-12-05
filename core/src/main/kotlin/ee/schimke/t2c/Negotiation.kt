package ee.schimke.t2c

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The MIME types MediaExtractor and MediaMetadataRetriever report, and the receiver plays. */
object Mime {
  const val MP4 = "video/mp4"
  const val WEBM = "video/webm"
  const val MATROSKA = "video/x-matroska"

  const val AVC = "video/avc"
  const val HEVC = "video/hevc"
  const val VP8 = "video/x-vnd.on2.vp8"
  const val VP9 = "video/x-vnd.on2.vp9"
  const val AV1 = "video/av01"

  const val AAC = "audio/mp4a-latm"
  const val MP3 = "audio/mpeg"
  const val OPUS = "audio/opus"
  const val VORBIS = "audio/vorbis"
  const val FLAC = "audio/flac"
  const val MP1 = "audio/mpeg-L1"
  const val MP2 = "audio/mpeg-L2"
  const val AC3 = "audio/ac3"
  const val EAC3 = "audio/eac3"
  const val DTS = "audio/vnd.dts"
  const val MPEG2_VIDEO = "video/mpeg2"
  const val MPEG4_VIDEO = "video/mp4v-es"

  const val HLS = "application/x-mpegurl"
  const val DASH = "application/dash+xml"
  const val TS = "video/mp2t"

  /** What may go in each container the receiver takes, as Chrome's media stack accepts it. */
  val containerCodecs: Map<String, Set<String>> =
    mapOf(
      MP4 to setOf(AVC, HEVC, VP9, AV1, AAC, MP3, OPUS, FLAC),
      WEBM to setOf(VP8, VP9, AV1, OPUS, VORBIS),
    )

  /** Video kept as it is through a remux: what Media3's MP4 muxer writes. */
  val mp4MuxableVideo = setOf(AVC, HEVC, AV1)

  /** Audio kept as it is through a remux. Everything else is re-encoded to AAC. */
  val mp4MuxableAudio = setOf(AAC)
}

/** What one cast receiver decodes, as far as the sender can tell from the model it reports. */
data class ReceiverCapabilities(
  val label: String,
  val containers: Set<String>,
  val videoCodecs: Set<String>,
  val audioCodecs: Set<String>,
  /** The largest frame, as landscape: a portrait video fits if its sides fit either way round. */
  val maxWidth: Int,
  val maxHeight: Int,
  val maxFrameRate: Int,
  val hdr: Boolean,
  val videoOut: Boolean = true,
  /**
   * The panel, for a receiver with its own screen: a transcode aims at it rather than at the decode
   * limit, since pixels past the panel are only scaled away again.
   */
  val screenWidth: Int? = null,
  val screenHeight: Int? = null,
  /**
   * Codecs decoded only up to 1080p, though the receiver takes more in others: on 4K Chromecasts,
   * H.264 and VP8 stop at 1080p60, and only HEVC, VP9 and AV1 go to 4K.
   */
  val hdOnlyCodecs: Set<String> = emptySet(),
) {
  /** The largest long and short sides the receiver decodes in [codec]. */
  fun maxSides(codec: String?): Pair<Int, Int> {
    val long = max(maxWidth, maxHeight)
    val short = min(maxWidth, maxHeight)
    return if (codec in hdOnlyCodecs) min(long, 1920) to min(short, 1080) else long to short
  }

  val screenLong: Int?
    get() =
      if (screenWidth != null && screenHeight != null) max(screenWidth, screenHeight) else null

  val screenShort: Int?
    get() =
      if (screenWidth != null && screenHeight != null) min(screenWidth, screenHeight) else null

  companion object {
    private val commonAudio = setOf(Mime.AAC, Mime.MP3, Mime.OPUS, Mime.VORBIS, Mime.FLAC)
    private val containers = setOf(Mime.MP4, Mime.WEBM)

    /** Every Chromecast decodes 1080p H.264 (the first two generations at 30 fps). */
    val HD_H264 =
      ReceiverCapabilities(
        label = "1080p H.264",
        containers = containers,
        videoCodecs = setOf(Mime.AVC, Mime.VP8),
        audioCodecs = commonAudio,
        maxWidth = 1920,
        maxHeight = 1080,
        maxFrameRate = 30,
        hdr = false,
      )

    val HD_GOOGLE_TV =
      HD_H264.copy(
        label = "1080p HEVC/VP9/AV1",
        videoCodecs = setOf(Mime.AVC, Mime.HEVC, Mime.VP8, Mime.VP9, Mime.AV1),
        maxFrameRate = 60,
        hdr = true,
      )

    val UHD =
      HD_GOOGLE_TV.copy(
        label = "4K HEVC/VP9",
        videoCodecs = setOf(Mime.AVC, Mime.HEVC, Mime.VP8, Mime.VP9),
        maxWidth = 3840,
        maxHeight = 2160,
        hdOnlyCodecs = setOf(Mime.AVC, Mime.VP8),
      )

    val UHD_AV1 = UHD.copy(label = "4K HEVC/VP9/AV1", videoCodecs = UHD.videoCodecs + Mime.AV1)

    /**
     * A Nest Hub (or the Home Hub it was first sold as): H.264 and VP9 up to 720p60, on a 1024×600
     * panel.
     */
    val SMART_DISPLAY =
      HD_H264.copy(
        label = "720p H.264/VP9",
        videoCodecs = setOf(Mime.AVC, Mime.VP8, Mime.VP9),
        maxWidth = 1280,
        maxHeight = 720,
        maxFrameRate = 60,
        screenWidth = 1024,
        screenHeight = 600,
      )

    /**
     * The Nest Hub Max: the same decoders as the Nest Hub, and a 1280×800 panel, so a 16:9 video
     * fills its width at 1280×720 and a 16:10 one fills the panel.
     */
    val NEST_HUB_MAX =
      SMART_DISPLAY.copy(
        label = "Nest Hub Max",
        maxWidth = 1280,
        maxHeight = 800,
        screenWidth = 1280,
        screenHeight = 800,
      )

    /** The profiles the user can pick when the model guess is wrong. */
    val choices = listOf(HD_H264, HD_GOOGLE_TV, UHD, UHD_AV1, SMART_DISPLAY, NEST_HUB_MAX)

    /**
     * The capabilities a receiver has, from the model name it reports in its CastDevice. The Cast
     * SDK does not expose a receiver's codecs to the sender, so this is a table of the models, and
     * anything unknown (TVs with Chromecast built-in, first-generation sticks, the 4K Chromecast
     * with Google TV, which reports itself as plain "Chromecast") gets the profile every receiver
     * plays: 1080p30 H.264.
     */
    fun forModel(modelName: String?, videoOut: Boolean): ReceiverCapabilities {
      val model = modelName.orEmpty().lowercase()
      val caps =
        when {
          "google tv streamer" in model -> UHD_AV1.copy(label = "Google TV Streamer")
          "chromecast ultra" in model -> UHD.copy(label = "Chromecast Ultra")
          "chromecast hd" in model -> HD_GOOGLE_TV.copy(label = "Chromecast with Google TV (HD)")
          "shield" in model -> UHD.copy(label = "NVIDIA SHIELD")
          "hub max" in model -> NEST_HUB_MAX
          "nest hub" in model || "home hub" in model -> SMART_DISPLAY.copy(label = "Nest Hub")
          else ->
            HD_H264.copy(
              label =
                (modelName?.takeIf { it.isNotBlank() } ?: "Unknown receiver") + " (1080p H.264)",
            )
        }
      return caps.copy(videoOut = videoOut)
    }
  }
}

/** What the probe found in the source. Null fields mean the probe could not tell. */
data class SourceInfo(
  val title: String,
  val containerMime: String?,
  val videoMime: String?,
  val audioMime: String?,
  /** The coded frame size, before rotation. */
  val width: Int,
  val height: Int,
  val rotationDegrees: Int = 0,
  val frameRate: Float? = null,
  val hdr: Boolean = false,
  val durationMs: Long? = null,
  /** The receiver can be handed this source's URL itself (it is http or https). */
  val remote: Boolean = false,
  /** The bytes can be served with Range support (a known length and random access). */
  val seekable: Boolean = true,
  val kind: SourceKind = SourceKind.FILE,
  /** A live stream: no end, no seeking back past what the window keeps. */
  val live: Boolean = false,
  /** The URL the receiver or the phone fetches, after redirects (streams only). */
  val url: String? = null,
  /** Headers the origin wants, from the IPTV playlist; the receiver can't send them. */
  val headers: Map<String, String> = emptyMap(),
  /** The origin answers with `Access-Control-Allow-Origin`, so a receiver may fetch it itself. */
  val corsOpen: Boolean = false,
  /** HLS segments: TS (the relay can re-cut them) or fMP4. */
  val segmentFormat: SegmentFormat? = null,
  /** An adaptive stream's renditions: the receiver picks among those it plays. */
  val variants: List<HlsPlaylist.Variant> = emptyList(),
  /** DRM: neither the default receiver nor the phone can open it. */
  val drm: Boolean = false,
)

enum class SourceKind {
  /** A finite file or progressive download. */
  FILE,
  HLS,
  DASH,
  /** A transport stream with no end: HTTP (Xtream `…/live/…ts`), UDP or RTP multicast. */
  TS_STREAM,
}

enum class SegmentFormat {
  TS,
  FMP4,
}

/** How the source gets to the receiver. */
sealed interface CastPlan {
  /** Why the plan is what it is, one line each, for the screen. */
  val reasons: List<String>

  /** The receiver plays the source as it is: its own URL, or its bytes served from the phone. */
  data class Direct(override val reasons: List<String>) : CastPlan

  /**
   * Write an MP4 the receiver plays. A null [videoMime] or [audioMime] keeps that track's samples
   * as they are; with both null and no other change, it is a remux and takes seconds.
   */
  data class Convert(
    val videoMime: String?,
    val audioMime: String?,
    /** The short side to scale to, or null to keep the size. */
    val shortSide: Int?,
    val frameRate: Int?,
    val toneMapHdr: Boolean,
    override val reasons: List<String>,
  ) : CastPlan {
    val isRemux
      get() = videoMime == null && audioMime == null && shortSide == null && frameRate == null

    /** Whether the video is decoded and encoded again, rather than its samples copied. */
    val reencodesVideo
      get() = videoMime != null || shortSide != null || frameRate != null || toneMapHdr
  }

  /**
   * An HLS or DASH stream the receiver fetches itself: from its origin, or through the phone when
   * [proxied] (the origin wants headers, or doesn't allow cross-origin requests).
   */
  data class Stream(
    val proxied: Boolean,
    override val reasons: List<String>,
    /** Offer the receiver only the HLS renditions it plays (it would otherwise try any). */
    val onlyFitting: Boolean = false,
  ) : CastPlan

  /**
   * A transport stream the phone re-cuts into live HLS, keeping the video as it is, and converting
   * the audio to AAC when [convertAudio].
   */
  data class Relay(val convertAudio: Boolean, override val reasons: List<String>) : CastPlan

  /** The receiver cannot show this at all. */
  data class Unsupported(override val reasons: List<String>) : CastPlan
}

object Negotiator {
  fun plan(
    source: SourceInfo,
    receiver: ReceiverCapabilities,
    forceConvert: Boolean = false,
    phoneDecodes: (String) -> Boolean = { false },
  ): CastPlan {
    if (source.kind != SourceKind.FILE)
      return planStream(source, receiver, forceConvert, phoneDecodes)
    if (source.videoMime != null && !receiver.videoOut) {
      return CastPlan.Unsupported(listOf("${receiver.label} is a speaker: it has no video output"))
    }
    if (source.videoMime == null && source.audioMime == null) {
      return CastPlan.Unsupported(listOf("No audio or video track could be read from the source"))
    }

    val reasons = mutableListOf<String>()
    val (long, short) = displaySides(source)
    val video = source.videoMime
    val (maxLong, maxShort) = receiver.maxSides(video)

    val videoCodecOk = video == null || video in receiver.videoCodecs
    if (!videoCodecOk) reasons += "${receiver.label} does not decode ${codecName(video)}"
    val sizeOk = video == null || (long <= maxLong && short <= maxShort)
    if (!sizeOk) {
      reasons +=
        "${long}×$short is larger than ${maxLong}×$maxShort" +
          if (video in receiver.hdOnlyCodecs) " in ${codecName(video)}" else ""
    }
    val fpsOk = source.frameRate == null || source.frameRate <= receiver.maxFrameRate + 0.5f
    if (!fpsOk) reasons += "${source.frameRate.roundToInt()} fps is over ${receiver.maxFrameRate}"
    val hdrOk = !source.hdr || receiver.hdr
    if (!hdrOk) reasons += "${receiver.label} does not show HDR: tone map to SDR"

    val audio = source.audioMime
    val audioOk = audio == null || audio in receiver.audioCodecs
    if (!audioOk) reasons += "${receiver.label} does not decode ${codecName(audio)}"

    val container = source.containerMime
    val containerCodecs = Mime.containerCodecs[container]
    val containerOk =
      container in receiver.containers &&
        containerCodecs != null &&
        listOfNotNull(video, audio).all { it in containerCodecs }
    if (!containerOk) reasons += "${containerName(container)} is not a container the receiver plays"

    val trackOk = videoCodecOk && sizeOk && fpsOk && hdrOk && audioOk
    if (trackOk && containerOk && !forceConvert) {
      if (!source.remote && !source.seekable) {
        reasons += "The source cannot be read at random, so it is copied first"
      } else {
        return CastPlan.Direct(
          listOf(
            if (source.remote) "${receiver.label} plays it as it is, from its own URL"
            else "${receiver.label} plays it as it is, served from this phone",
          ),
        )
      }
    }
    if (forceConvert) reasons += "Transcode was asked for"

    val reencodeVideo =
      video != null &&
        (forceConvert ||
          !videoCodecOk ||
          !sizeOk ||
          !fpsOk ||
          !hdrOk ||
          video !in Mime.mp4MuxableVideo)
    val targetVideo =
      when {
        !reencodeVideo -> null
        // HEVC halves the bitrate for the same picture, and every receiver that takes 4K takes it.
        (!sizeOk || long > 1920) && Mime.HEVC in receiver.videoCodecs -> Mime.HEVC
        else -> Mime.AVC
      }
    // When the video is re-encoded anyway, aim at the receiver's panel if it has one: encoding
    // pixels the screen can't show only costs time and bandwidth.
    val (outLong, outShort) = receiver.maxSides(targetVideo ?: video)
    val fitLong = receiver.screenLong?.takeIf { reencodeVideo }?.let { min(it, outLong) } ?: outLong
    val fitShort =
      receiver.screenShort?.takeIf { reencodeVideo }?.let { min(it, outShort) } ?: outShort
    val targetShort =
      if (video != null && (long > fitLong || short > fitShort)) {
        val scale = min(fitLong.toDouble() / long, fitShort.toDouble() / short)
        (short * scale).toInt() and 1.inv()
      } else null
    if (targetShort != null && sizeOk) {
      reasons += "Scaled to ${receiver.label}'s ${fitLong}×$fitShort screen while re-encoding"
    }
    val reencodeAudio =
      audio != null && (forceConvert || !audioOk || audio !in Mime.mp4MuxableAudio)
    if (reencodeVideo && videoCodecOk && sizeOk && fpsOk && hdrOk && !forceConvert) {
      reasons += "${codecName(video)} cannot be remuxed into MP4 as it is"
    }

    return CastPlan.Convert(
      videoMime = targetVideo,
      audioMime = if (reencodeAudio) Mime.AAC else null,
      shortSide = targetShort,
      frameRate = if (fpsOk) null else receiver.maxFrameRate,
      toneMapHdr = source.hdr && reencodeVideo && !receiver.hdr,
      reasons = reasons,
    )
  }

  private fun planStream(
    source: SourceInfo,
    receiver: ReceiverCapabilities,
    forceProxy: Boolean,
    phoneDecodes: (String) -> Boolean,
  ): CastPlan {
    val kind =
      when (source.kind) {
        SourceKind.HLS -> "HLS"
        SourceKind.DASH -> "DASH"
        else -> "The stream"
      }
    if (source.drm) return CastPlan.Unsupported(listOf("$kind is DRM-protected"))
    if (source.videoMime != null && !receiver.videoOut) {
      return CastPlan.Unsupported(listOf("${receiver.label} is a speaker: it has no video output"))
    }
    val videoOk = { v: String? -> v == null || v in receiver.videoCodecs }
    val audioOk = { a: String? -> a == null || a in receiver.audioCodecs }

    if (source.kind == SourceKind.HLS || source.kind == SourceKind.DASH) {
      val variants =
        source.variants.ifEmpty {
          listOf(HlsPlaylist.Variant("", 0, source.width, source.height, emptyList()))
        }
      val plays = { v: HlsPlaylist.Variant, size: Boolean ->
        variantPlays(v, source, receiver, size)
      }
      val playable: List<HlsPlaylist.Variant>
      val fitting: List<HlsPlaylist.Variant>
      if (source.kind == SourceKind.DASH) {
        // A DASH representation is one track: it plays if some video representation and some
        // audio one do, each in its own adaptation set.
        val video = variants.filter {
          it.videoMime != null || (it.codecs.isEmpty() && source.videoMime != null)
        }
        val audio = variants.filter {
          it.audioMime != null || (it.codecs.isEmpty() && source.audioMime != null)
        }
        val decodes =
          (video.isEmpty() || video.any { plays(it, false) }) &&
            (audio.isEmpty() || audio.any { plays(it, false) })
        val fits = video.isEmpty() || video.any { plays(it, true) }
        playable = if (decodes) variants else emptyList()
        fitting = if (decodes && fits) variants else emptyList()
      } else {
        playable = variants.filter { plays(it, false) }
        fitting = playable.filter { plays(it, true) }
      }
      if (playable.isNotEmpty() && fitting.isEmpty()) {
        val (maxLong, maxShort) = receiver.maxSides(source.videoMime)
        return CastPlan.Unsupported(
          listOf(
            "Every rendition is larger than the ${maxLong}×$maxShort ${receiver.label} takes, " +
              "and t2c doesn't scale streams",
            "If the receiver plays more, pick a bigger profile under Decodes",
          ),
        )
      }
      if (playable.isNotEmpty()) {
        // Renditions it can't decode, or bigger than it shows: the receiver picks by bandwidth
        // alone, so the phone hands it a master playlist without them.
        val onlyFitting =
          source.kind == SourceKind.HLS &&
            fitting.isNotEmpty() &&
            fitting.size < source.variants.size
        val proxied = forceProxy || source.headers.isNotEmpty() || !source.corsOpen || onlyFitting
        val why =
          when {
            forceProxy -> "routed through this phone, as asked"
            source.headers.isNotEmpty() -> "through this phone, which adds the playlist's headers"
            !source.corsOpen -> "through this phone: the origin doesn't allow cross-origin requests"
            onlyFitting -> "through this phone"
            else -> "from its origin"
          }
        val reasons =
          mutableListOf(
            "${receiver.label} plays this $kind ${if (source.live) "live stream" else "stream"} $why",
          )
        if (onlyFitting) {
          val best = fitting.maxBy { it.bandwidth }
          reasons +=
            "Offered only the ${fitting.size} of ${source.variants.size} renditions it plays" +
              (if (best.height > 0) ", up to ${best.width}×${best.height}" else "")
        }
        return CastPlan.Stream(proxied, reasons, onlyFitting)
      }
      val reasons = mutableListOf<String>()
      if (!videoOk(source.videoMime))
        reasons += "${receiver.label} does not decode ${codecName(source.videoMime)} video"
      if (!audioOk(source.audioMime))
        reasons += "${receiver.label} does not decode ${codecName(source.audioMime)} audio"
      if (
        source.kind == SourceKind.HLS &&
          source.segmentFormat == SegmentFormat.TS &&
          videoOk(source.videoMime)
      ) {
        return relay(source, receiver, phoneDecodes, reasons)
      }
      if (source.kind == SourceKind.DASH || source.segmentFormat == SegmentFormat.FMP4) {
        reasons += "t2c converts only the audio of TS streams, not fMP4 or DASH"
      }
      return CastPlan.Unsupported(reasons)
    }

    // A raw transport stream: the receiver only takes TS inside HLS, so the phone always re-cuts
    // it.
    val reasons = mutableListOf<String>()
    if (!videoOk(source.videoMime)) {
      reasons += "${receiver.label} does not decode ${codecName(source.videoMime)} video"
      reasons += "t2c doesn't transcode live video; only audio"
      return CastPlan.Unsupported(reasons)
    }
    val (long, short) = displaySides(source)
    if (source.videoMime != null && long > 0) {
      val (maxLong, maxShort) = receiver.maxSides(source.videoMime)
      if (long > maxLong || short > maxShort) {
        return CastPlan.Unsupported(
          listOf(
            "${long}×$short is larger than ${maxLong}×$maxShort, and t2c doesn't scale live video",
          ),
        )
      }
    }
    return relay(source, receiver, phoneDecodes, reasons)
  }

  private fun relay(
    source: SourceInfo,
    receiver: ReceiverCapabilities,
    phoneDecodes: (String) -> Boolean,
    reasons: MutableList<String>,
  ): CastPlan.Relay {
    val audio = source.audioMime
    val convert = audio != null && audio !in receiver.audioCodecs
    reasons +=
      "This phone re-cuts the ${if (source.live) "live " else ""}stream into HLS for the receiver"
    if (convert && phoneDecodes(audio)) {
      reasons += "${codecName(audio)} audio is converted to AAC on the phone"
    } else if (convert) {
      reasons +=
        "This phone has no ${codecName(audio)} decoder: the audio goes as it is, and may be silent"
    }
    return CastPlan.Relay(convert && phoneDecodes(audio), reasons)
  }

  /**
   * Whether [receiver] plays [variant]: its codecs, or the probe's when the playlist gives none
   * (common in IPTV), and with [checkSize] its resolution when the playlist gives one.
   */
  fun variantPlays(
    variant: HlsPlaylist.Variant,
    source: SourceInfo,
    receiver: ReceiverCapabilities,
    checkSize: Boolean,
  ): Boolean {
    val video = if (variant.codecs.isEmpty()) source.videoMime else variant.videoMime
    val audio = if (variant.codecs.isEmpty()) source.audioMime else variant.audioMime
    if (video != null && video !in receiver.videoCodecs) return false
    if (audio != null && audio !in receiver.audioCodecs) return false
    if (!checkSize || variant.width <= 0 || variant.height <= 0) return true
    val (maxLong, maxShort) = receiver.maxSides(video)
    return max(variant.width, variant.height) <= maxLong &&
      min(variant.width, variant.height) <= maxShort
  }

  /**
   * The video bitrate for a transcode: about 0.1 bit per pixel per frame for H.264, which looks
   * clean on a TV at a normal distance, and 60% of that for HEVC. Variable bitrate, so still scenes
   * cost less.
   */
  fun videoBitrate(source: SourceInfo, plan: CastPlan.Convert): Int {
    val (long, short) = displaySides(source)
    val outShort = plan.shortSide ?: short
    val outLong = if (short > 0) long.toLong() * outShort / short else 1920L
    val fps = (plan.frameRate?.toFloat() ?: source.frameRate ?: 30f).coerceIn(24f, 60f)
    val bitsPerPixel = if (plan.videoMime == Mime.HEVC) 0.06 else 0.1
    val bitrate = outLong * outShort.coerceAtLeast(1) * fps * bitsPerPixel
    return bitrate.toLong().coerceIn(1_500_000L, 25_000_000L).toInt()
  }

  /** The long and short sides of the picture as it is shown. */
  fun displaySides(source: SourceInfo): Pair<Int, Int> =
    max(source.width, source.height) to min(source.width, source.height)

  fun codecName(mime: String?): String =
    when (mime) {
      Mime.AVC -> "H.264"
      Mime.HEVC -> "HEVC"
      Mime.VP8 -> "VP8"
      Mime.VP9 -> "VP9"
      Mime.AV1 -> "AV1"
      Mime.AAC -> "AAC"
      Mime.MP3 -> "MP3"
      Mime.OPUS -> "Opus"
      Mime.VORBIS -> "Vorbis"
      Mime.FLAC -> "FLAC"
      Mime.AC3 -> "Dolby Digital"
      Mime.EAC3 -> "Dolby Digital Plus"
      Mime.MP2 -> "MP2"
      Mime.MP1 -> "MP1"
      "audio/vnd.dts" -> "DTS"
      "video/mp4v-es" -> "MPEG-4 Part 2"
      "video/mpeg2" -> "MPEG-2"
      null -> "none"
      else -> mime.substringAfter('/')
    }

  fun containerName(mime: String?): String =
    when (mime) {
      Mime.MP4 -> "MP4"
      Mime.WEBM -> "WebM"
      Mime.MATROSKA -> "Matroska (MKV)"
      "video/avi",
      "video/x-msvideo" -> "AVI"
      "video/mp2ts" -> "MPEG-TS"
      "video/quicktime" -> "QuickTime"
      Mime.TS -> "MPEG-TS"
      "video/3gpp" -> "3GP"
      null -> "An unknown container"
      else -> mime.substringAfter('/')
    }
}

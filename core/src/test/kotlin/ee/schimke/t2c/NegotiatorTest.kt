package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class NegotiatorTest {
  private val hd = ReceiverCapabilities.HD_H264
  private val uhd = ReceiverCapabilities.UHD

  private fun source(
    container: String? = Mime.MP4,
    video: String? = Mime.AVC,
    audio: String? = Mime.AAC,
    width: Int = 1920,
    height: Int = 1080,
    fps: Float? = 30f,
    hdr: Boolean = false,
    remote: Boolean = false,
    seekable: Boolean = true,
  ) =
    SourceInfo(
      "clip",
      container,
      video,
      audio,
      width,
      height,
      0,
      fps,
      hdr,
      60_000,
      remote,
      seekable,
    )

  @Test
  fun `a 1080p H264 AAC MP4 plays as it is`() {
    assertThat(Negotiator.plan(source(), hd)).isInstanceOf(CastPlan.Direct::class.java)
  }

  @Test
  fun `portrait video fits the same receiver`() {
    assertThat(Negotiator.plan(source(width = 1080, height = 1920), hd))
      .isInstanceOf(CastPlan.Direct::class.java)
  }

  @Test
  fun `an MKV of H264 and AAC is remuxed, not transcoded`() {
    val plan = Negotiator.plan(source(container = Mime.MATROSKA), hd) as CastPlan.Convert
    assertThat(plan.isRemux).isTrue()
    assertThat(plan.reencodesVideo).isFalse()
  }

  @Test
  fun `AC3 audio is re-encoded to AAC and the video kept`() {
    val plan =
      Negotiator.plan(source(container = Mime.MATROSKA, audio = "audio/ac3"), hd)
        as CastPlan.Convert
    assertThat(plan.videoMime).isNull()
    assertThat(plan.reencodesVideo).isFalse()
    assertThat(plan.audioMime).isEqualTo(Mime.AAC)
    assertThat(plan.reasons.joinToString()).contains("Dolby Digital")
  }

  @Test
  fun `4K HEVC HDR to a 1080p Chromecast is scaled, H264 and tone mapped`() {
    val plan =
      Negotiator.plan(source(video = Mime.HEVC, width = 3840, height = 2160, hdr = true), hd)
        as CastPlan.Convert
    assertThat(plan.videoMime).isEqualTo(Mime.AVC)
    assertThat(plan.shortSide).isEqualTo(1080)
    assertThat(plan.toneMapHdr).isTrue()
    assertThat(plan.reencodesVideo).isTrue()
    assertThat(plan.audioMime).isNull()
  }

  @Test
  fun `4K HEVC HDR plays as it is on a 4K receiver`() {
    assertThat(
        Negotiator.plan(source(video = Mime.HEVC, width = 3840, height = 2160, hdr = true), uhd),
      )
      .isInstanceOf(CastPlan.Direct::class.java)
  }

  @Test
  fun `8K to a 4K receiver stays HEVC at 2160p`() {
    val plan =
      Negotiator.plan(source(video = Mime.HEVC, width = 7680, height = 4320), uhd)
        as CastPlan.Convert
    assertThat(plan.videoMime).isEqualTo(Mime.HEVC)
    assertThat(plan.shortSide).isEqualTo(2160)
  }

  @Test
  fun `odd aspect ratios scale to even sizes that fit`() {
    val plan = Negotiator.plan(source(width = 2560, height = 1097), hd) as CastPlan.Convert
    val short = plan.shortSide ?: error("not scaled")
    assertThat(short % 2).isEqualTo(0)
    assertThat(short * 2560 / 1097).isAtMost(1920)
  }

  @Test
  fun `60 fps to a 30 fps receiver drops frames`() {
    val plan = Negotiator.plan(source(fps = 59.94f), hd) as CastPlan.Convert
    assertThat(plan.frameRate).isEqualTo(30)
    assertThat(plan.videoMime).isEqualTo(Mime.AVC)
  }

  @Test
  fun `VP9 WebM transcodes for a first-generation Chromecast and plays on Google TV`() {
    val webm = source(container = Mime.WEBM, video = Mime.VP9, audio = Mime.OPUS)
    val plan = Negotiator.plan(webm, hd) as CastPlan.Convert
    assertThat(plan.videoMime).isEqualTo(Mime.AVC)
    assertThat(plan.audioMime).isEqualTo(Mime.AAC)
    assertThat(Negotiator.plan(webm, ReceiverCapabilities.HD_GOOGLE_TV))
      .isInstanceOf(CastPlan.Direct::class.java)
  }

  @Test
  fun `a pipe that cannot seek is copied through a remux`() {
    val plan = Negotiator.plan(source(seekable = false), hd)
    assertThat((plan as CastPlan.Convert).isRemux).isTrue()
  }

  @Test
  fun `a compatible http URL is handed to the receiver`() {
    val plan = Negotiator.plan(source(remote = true, seekable = false), hd)
    assertThat(plan).isInstanceOf(CastPlan.Direct::class.java)
    assertThat(plan.reasons.single()).contains("own URL")
  }

  @Test
  fun `force transcode re-encodes even a compatible file`() {
    val plan = Negotiator.plan(source(), hd, forceConvert = true) as CastPlan.Convert
    assertThat(plan.videoMime).isEqualTo(Mime.AVC)
    assertThat(plan.audioMime).isEqualTo(Mime.AAC)
  }

  @Test
  fun `a speaker cannot show video`() {
    val speaker = ReceiverCapabilities.forModel("Google Nest Mini", videoOut = false)
    assertThat(Negotiator.plan(source(), speaker)).isInstanceOf(CastPlan.Unsupported::class.java)
  }

  @Test
  fun `known models map to their profiles and unknown ones to the baseline`() {
    assertThat(ReceiverCapabilities.forModel("Chromecast Ultra", true).maxHeight).isEqualTo(2160)
    assertThat(ReceiverCapabilities.forModel("Google TV Streamer", true).videoCodecs)
      .contains(Mime.AV1)
    assertThat(ReceiverCapabilities.forModel("Chromecast HD", true).videoCodecs).contains(Mime.HEVC)
    val unknown = ReceiverCapabilities.forModel("BRAVIA 4K", true)
    assertThat(unknown.videoCodecs).isEqualTo(hd.videoCodecs)
    assertThat(unknown.label).isEqualTo("BRAVIA 4K (1080p H.264)")
  }

  // -- IPTV streams --

  private fun stream(
    kind: SourceKind,
    video: String? = Mime.AVC,
    audio: String? = Mime.AAC,
    segments: SegmentFormat? = SegmentFormat.TS,
    headers: Map<String, String> = emptyMap(),
    cors: Boolean = true,
    live: Boolean = true,
    variants: List<HlsPlaylist.Variant> = emptyList(),
    drm: Boolean = false,
  ) =
    SourceInfo(
      "ch",
      null,
      video,
      audio,
      1920,
      1080,
      remote = true,
      kind = kind,
      live = live,
      url = "https://cdn.example/ch.m3u8",
      headers = headers,
      corsOpen = cors,
      segmentFormat = segments,
      variants = variants,
      drm = drm,
    )

  @Test
  fun `compatible HLS with CORS goes straight to the receiver`() {
    val plan = Negotiator.plan(stream(SourceKind.HLS), hd) as CastPlan.Stream
    assertThat(plan.proxied).isFalse()
  }

  @Test
  fun `HLS that needs headers or lacks CORS goes through the phone`() {
    val withHeaders = stream(SourceKind.HLS, headers = mapOf("User-Agent" to "VLC/3.0"))
    assertThat((Negotiator.plan(withHeaders, hd) as CastPlan.Stream).proxied).isTrue()
    assertThat(
        (Negotiator.plan(stream(SourceKind.HLS, cors = false), hd) as CastPlan.Stream).proxied,
      )
      .isTrue()
    assertThat(
        (Negotiator.plan(stream(SourceKind.HLS), hd, forceConvert = true) as CastPlan.Stream)
          .proxied,
      )
      .isTrue()
  }

  @Test
  fun `a master playlist plays if any variant does`() {
    val variants =
      listOf(
        HlsPlaylist.Variant("a", 8_000_000, 3840, 2160, listOf("hvc1.2.4.L153", "mp4a.40.2")),
        HlsPlaylist.Variant("b", 3_000_000, 1280, 720, listOf("avc1.64001f", "mp4a.40.2")),
      )
    assertThat(Negotiator.plan(stream(SourceKind.HLS, video = Mime.HEVC, variants = variants), hd))
      .isInstanceOf(CastPlan.Stream::class.java)
  }

  @Test
  fun `TS-segment HLS with AC-3 is relayed with the audio converted, when the phone decodes it`() {
    val source = stream(SourceKind.HLS, audio = Mime.AC3)
    val plan = Negotiator.plan(source, hd, phoneDecodes = { it == Mime.AC3 }) as CastPlan.Relay
    assertThat(plan.convertAudio).isTrue()
    val noDecoder = Negotiator.plan(source, hd) as CastPlan.Relay
    assertThat(noDecoder.convertAudio).isFalse()
    assertThat(noDecoder.reasons.joinToString()).contains("may be silent")
  }

  @Test
  fun `fMP4 HLS and DASH with unplayable audio can't be cast`() {
    assertThat(
        Negotiator.plan(
          stream(SourceKind.HLS, audio = Mime.AC3, segments = SegmentFormat.FMP4),
          hd,
        ),
      )
      .isInstanceOf(CastPlan.Unsupported::class.java)
    assertThat(Negotiator.plan(stream(SourceKind.DASH, audio = Mime.AC3, segments = null), hd))
      .isInstanceOf(CastPlan.Unsupported::class.java)
  }

  @Test
  fun `DRM streams can't be cast`() {
    val plan = Negotiator.plan(stream(SourceKind.DASH, drm = true), hd)
    assertThat(plan.reasons.single()).contains("DRM")
  }

  @Test
  fun `a raw TS stream is always relayed, converting MP2 audio`() {
    val source = stream(SourceKind.TS_STREAM, audio = Mime.MP2, segments = null)
    val plan = Negotiator.plan(source, hd, phoneDecodes = { true }) as CastPlan.Relay
    assertThat(plan.convertAudio).isTrue()
    val aac = stream(SourceKind.TS_STREAM, segments = null)
    assertThat((Negotiator.plan(aac, hd) as CastPlan.Relay).convertAudio).isFalse()
  }

  @Test
  fun `MPEG-2 video in a TS stream can't be cast live`() {
    val plan =
      Negotiator.plan(stream(SourceKind.TS_STREAM, video = Mime.MPEG2_VIDEO, segments = null), hd)
    assertThat(plan).isInstanceOf(CastPlan.Unsupported::class.java)
    assertThat(plan.reasons.joinToString()).contains("MPEG-2")
  }

  private val hubMax = ReceiverCapabilities.forModel("Google Nest Hub Max", videoOut = true)

  @Test
  fun `the Nest Hub Max is told apart from the Nest Hub`() {
    assertThat(hubMax).isEqualTo(ReceiverCapabilities.NEST_HUB_MAX)
    assertThat(ReceiverCapabilities.forModel("Google Nest Hub", true).screenWidth).isEqualTo(1024)
    assertThat(ReceiverCapabilities.forModel("Google Home Hub", true).label).isEqualTo("Nest Hub")
  }

  @Test
  fun `the Hub Max plays 720p VP9 and 1280x800 H264 as they are, at 60 fps`() {
    assertThat(Negotiator.plan(source(Mime.WEBM, Mime.VP9, Mime.OPUS, 1280, 720, 60f), hubMax))
      .isInstanceOf(CastPlan.Direct::class.java)
    assertThat(Negotiator.plan(source(width = 1280, height = 800, fps = 50f), hubMax))
      .isInstanceOf(CastPlan.Direct::class.java)
  }

  @Test
  fun `1080p goes to the Hub Max at 720p, filling its panel's width`() {
    val plan = Negotiator.plan(source(), hubMax) as CastPlan.Convert
    assertThat(plan.videoMime).isEqualTo(Mime.AVC)
    assertThat(plan.shortSide).isEqualTo(720)
    assertThat(plan.audioMime).isNull()
  }

  @Test
  fun `a transcode for a Nest Hub aims at its 1024x600 screen`() {
    val hub = ReceiverCapabilities.forModel("Google Nest Hub", true)
    // HEVC must be re-encoded anyway: 720p would fit the decoder, but the panel shows 1024×576.
    val plan = Negotiator.plan(source(video = Mime.HEVC, width = 1280, height = 720), hub)
    assertThat((plan as CastPlan.Convert).shortSide).isEqualTo(576)
    // Video that plays as it is isn't touched for the screen's sake: only the audio changes.
    val audioOnly =
      Negotiator.plan(source(audio = Mime.AC3, width = 1280, height = 720), hub) as CastPlan.Convert
    assertThat(audioOnly.videoMime).isNull()
    assertThat(audioOnly.shortSide).isNull()
  }

  @Test
  fun `HLS renditions the Hub Max can't show are left out, through the phone`() {
    val variants =
      listOf(
        HlsPlaylist.Variant(
          "https://o/1080.m3u8",
          6_000_000,
          1920,
          1080,
          listOf("avc1.640028", "mp4a.40.2"),
        ),
        HlsPlaylist.Variant(
          "https://o/720.m3u8",
          3_000_000,
          1280,
          720,
          listOf("avc1.64001f", "mp4a.40.2"),
        ),
        HlsPlaylist.Variant(
          "https://o/hevc.m3u8",
          2_000_000,
          1280,
          720,
          listOf("hvc1.1.6.L93.B0", "mp4a.40.2"),
        ),
      )
    val hls =
      SourceInfo(
        "tv",
        null,
        Mime.AVC,
        Mime.AAC,
        1920,
        1080,
        kind = SourceKind.HLS,
        variants = variants,
        corsOpen = true,
        remote = true,
      )
    val plan = Negotiator.plan(hls, hubMax) as CastPlan.Stream
    assertThat(plan.proxied).isTrue()
    assertThat(plan.onlyFitting).isTrue()
    assertThat(variants.filter { Negotiator.variantPlays(it, hls, hubMax, checkSize = true) })
      .containsExactly(variants[1])
    // A 4K TV takes them all straight from the origin.
    val direct = Negotiator.plan(hls, uhd) as CastPlan.Stream
    assertThat(direct.proxied).isFalse()
    assertThat(direct.onlyFitting).isFalse()
  }

  @Test
  fun `the bitrate follows the output size, frame rate and codec`() {
    val p720 = Negotiator.plan(source(), hubMax) as CastPlan.Convert
    assertThat(Negotiator.videoBitrate(source(), p720)).isEqualTo(2_764_800)
    val hevc4k = CastPlan.Convert(Mime.HEVC, null, null, null, false, emptyList())
    assertThat(Negotiator.videoBitrate(source(width = 3840, height = 2160), hevc4k))
      .isEqualTo(14_929_920)
    val tiny = CastPlan.Convert(Mime.AVC, null, null, null, false, emptyList())
    assertThat(Negotiator.videoBitrate(source(width = 320, height = 240), tiny))
      .isEqualTo(1_500_000)
  }

  @Test
  fun `4K H264 is re-encoded to HEVC for a Chromecast Ultra, whose H264 stops at 1080p`() {
    val ultra = ReceiverCapabilities.forModel("Chromecast Ultra", true)
    val plan = Negotiator.plan(source(width = 3840, height = 2160), ultra) as CastPlan.Convert
    assertThat(plan.videoMime).isEqualTo(Mime.HEVC)
    assertThat(plan.shortSide).isNull() // HEVC takes the full 4K.
    assertThat(Negotiator.plan(source(video = Mime.HEVC, width = 3840, height = 2160), ultra))
      .isInstanceOf(CastPlan.Direct::class.java)
  }

  private fun stream(kind: SourceKind, vararg variants: HlsPlaylist.Variant) =
    SourceInfo(
      "tv",
      null,
      null,
      null,
      0,
      0,
      kind = kind,
      variants = variants.toList(),
      corsOpen = true,
      remote = true,
    )

  @Test
  fun `HLS with only renditions too big for the receiver is refused, not sent`() {
    val plan =
      Negotiator.plan(
        stream(
          SourceKind.HLS,
          HlsPlaylist.Variant("u", 20_000_000, 3840, 2160, listOf("avc1.640033", "mp4a.40.2")),
        ),
        hd,
      )
    assertThat(plan).isInstanceOf(CastPlan.Unsupported::class.java)
  }

  @Test
  fun `DASH plays only when some video and some audio representation both decode`() {
    val aac = HlsPlaylist.Variant("", 128_000, 0, 0, listOf("mp4a.40.2"))
    val hevc = HlsPlaylist.Variant("", 4_000_000, 1920, 1080, listOf("hvc1.1.6.L120.90"))
    val avc = HlsPlaylist.Variant("", 4_000_000, 1920, 1080, listOf("avc1.640028"))
    val ac3 = HlsPlaylist.Variant("", 384_000, 0, 0, listOf("ac-3"))
    assertThat(Negotiator.plan(stream(SourceKind.DASH, hevc, aac), hd))
      .isInstanceOf(CastPlan.Unsupported::class.java)
    assertThat(Negotiator.plan(stream(SourceKind.DASH, avc, ac3), hd))
      .isInstanceOf(CastPlan.Unsupported::class.java)
    assertThat(Negotiator.plan(stream(SourceKind.DASH, hevc, avc, aac, ac3), hd))
      .isInstanceOf(CastPlan.Stream::class.java)
  }
}

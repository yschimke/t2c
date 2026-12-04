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
  }

  @Test
  fun `AC3 audio is re-encoded to AAC and the video kept`() {
    val plan =
      Negotiator.plan(source(container = Mime.MATROSKA, audio = "audio/ac3"), hd)
        as CastPlan.Convert
    assertThat(plan.videoMime).isNull()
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
}

package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PlaylistsTest {
  @Test
  fun `an IPTV M3U with tvg attributes, groups and headers`() {
    val text =
      """
      #EXTM3U x-tvg-url="http://epg.example/guide.xml"
      #EXTINF:-1 tvg-id="news.uk" tvg-name="News HD" tvg-logo="http://logo/news.png" group-title="News",News, Live HD
      http://iptv.example:8080/live/user/pass/101.ts
      #EXTINF:-1 group-title="Sport",Sport 1
      #EXTVLCOPT:http-user-agent=VLC/3.0
      #EXTVLCOPT:http-referrer=https://portal.example/
      https://cdn.example/sport1/index.m3u8
      #EXTINF:-1,Movies
      #EXTGRP:Films
      https://cdn.example/movies.m3u8|User-Agent=Kodi%2F21&Referer=https://k.example/
      #EXTINF:-1 group-title="Music",Radio
      #KODIPROP:inputstream.adaptive.stream_headers=Cookie=a%3Db
      #EXTHTTP:{"Origin":"https://o.example"}
      radio/stream.m3u8
      """
        .trimIndent()
    val channels = M3uParser.parse(text, "https://lists.example/my/list.m3u")
    assertThat(channels).hasSize(4)
    with(channels[0]) {
      assertThat(name).isEqualTo("News, Live HD")
      assertThat(group).isEqualTo("News")
      assertThat(logo).isEqualTo("http://logo/news.png")
      assertThat(url).isEqualTo("http://iptv.example:8080/live/user/pass/101.ts")
      assertThat(headers).isEmpty()
    }
    assertThat(channels[1].headers)
      .containsExactly("User-Agent", "VLC/3.0", "Referer", "https://portal.example/")
    with(channels[2]) {
      assertThat(url).isEqualTo("https://cdn.example/movies.m3u8")
      assertThat(group).isEqualTo("Films")
      assertThat(headers).containsExactly("User-Agent", "Kodi/21", "Referer", "https://k.example/")
    }
    with(channels[3]) {
      assertThat(url).isEqualTo("https://lists.example/my/radio/stream.m3u8")
      assertThat(headers).containsExactly("Cookie", "a=b", "Origin", "https://o.example")
    }
  }

  @Test
  fun `a bare list of URLs is a playlist too`() {
    val channels = M3uParser.parse("http://a.example/1.ts\nhttp://a.example/2.ts\n")
    assertThat(channels.map { it.name }).containsExactly("1.ts", "2.ts")
  }

  @Test
  fun `HLS master variants with relative URIs and codecs`() {
    val text =
      """
      #EXTM3U
      #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2"
      low/index.m3u8
      #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,CODECS="hvc1.2.4.L123.B0,ec-3"
      https://other.example/high.m3u8?token=1
      """
        .trimIndent()
    assertThat(HlsPlaylist.isHls(text)).isTrue()
    assertThat(HlsPlaylist.isMaster(text)).isTrue()
    val variants = HlsPlaylist.parseMaster(text, "https://cdn.example/ch/master.m3u8")
    assertThat(variants.map { it.url })
      .containsExactly(
        "https://cdn.example/ch/low/index.m3u8",
        "https://other.example/high.m3u8?token=1",
      )
    assertThat(variants[0].videoMime).isEqualTo(Mime.AVC)
    assertThat(variants[0].audioMime).isEqualTo(Mime.AAC)
    assertThat(variants[1].videoMime).isEqualTo(Mime.HEVC)
    assertThat(variants[1].audioMime).isEqualTo(Mime.EAC3)
    assertThat(variants[1].height).isEqualTo(1080)
  }

  @Test
  fun `HLS media playlist sequence, keys, init segment and end`() {
    val text =
      """
      #EXTM3U
      #EXT-X-TARGETDURATION:4
      #EXT-X-MEDIA-SEQUENCE:120
      #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x000102030405060708090a0b0c0d0e0f
      #EXTINF:4.0,
      seg120.ts
      #EXTINF:3.5,
      seg121.ts
      """
        .trimIndent()
    val media = HlsPlaylist.parseMedia(text, "https://cdn.example/ch/index.m3u8")
    assertThat(media.ended).isFalse()
    assertThat(media.initUrl).isNull()
    assertThat(media.segments.map { it.sequence }).containsExactly(120L, 121L)
    assertThat(media.segments[1].duration).isEqualTo(3.5)
    val key = media.segments[0].key!!
    assertThat(key.url).isEqualTo("https://cdn.example/ch/key.bin")
    assertThat(key.iv!!.toList()).isEqualTo((0..15).map { it.toByte() })

    val fmp4 =
      HlsPlaylist.parseMedia(
        "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-ENDLIST\n",
        "https://x/y.m3u8",
      )
    assertThat(fmp4.initUrl).isEqualTo("https://x/init.mp4")
    assertThat(fmp4.ended).isTrue()
  }

  @Test
  fun `codec strings map to MIME types`() {
    assertThat(HlsPlaylist.codecMime("avc3.640028")).isEqualTo(Mime.AVC)
    assertThat(HlsPlaylist.codecMime("dvh1.05.06")).isEqualTo(Mime.HEVC)
    assertThat(HlsPlaylist.codecMime("mp4a.40.5")).isEqualTo(Mime.AAC)
    assertThat(HlsPlaylist.codecMime("mp4a.40.34")).isEqualTo(Mime.MP3)
    assertThat(HlsPlaylist.codecMime("ac-3")).isEqualTo(Mime.AC3)
    assertThat(HlsPlaylist.codecMime("av01.0.08M.08")).isEqualTo(Mime.AV1)
    assertThat(HlsPlaylist.codecMime("wvtt")).isNull()
  }

  @Test
  fun `DASH live, DRM and representation codecs`() {
    val text =
      """
      <?xml version="1.0"?>
      <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic">
        <Period>
          <AdaptationSet mimeType="video/mp4" codecs="avc1.640028">
            <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011"/>
            <Representation id="1" bandwidth="5000000" width="1920" height="1080"/>
          </AdaptationSet>
          <AdaptationSet mimeType="audio/mp4">
            <Representation id="a" bandwidth="128000" codecs="mp4a.40.2"/>
          </AdaptationSet>
        </Period>
      </MPD>
      """
        .trimIndent()
    val info = DashManifest.parse(text)
    assertThat(info.live).isTrue()
    assertThat(info.drm).isTrue()
    assertThat(info.variants.map { it.videoMime ?: it.audioMime })
      .containsExactly(Mime.AVC, Mime.AAC)
    assertThat(info.variants[0].width).isEqualTo(1920)
  }

  @Test
  fun `sniffing by content first, then type and extension`() {
    val ts = SyntheticTs.stream(1).copyOf(4096)
    assertThat(Sniffer.classify(ts, "application/octet-stream", "http://x/live/u/p/1"))
      .isEqualTo(Sniffed.TS)
    assertThat(
        Sniffer.classify("#EXTM3U\n#EXT-X-TARGETDURATION:6\n".toByteArray(), null, "http://x/a"),
      )
      .isEqualTo(Sniffed.HLS)
    assertThat(
        Sniffer.classify(
          "$BOM#EXTM3U\n#EXTINF:-1,A\nhttp://a\n".toByteArray(),
          "text/plain",
          "http://x/get.php",
        ),
      )
      .isEqualTo(Sniffed.M3U_PLAYLIST)
    assertThat(Sniffer.classify("<?xml version=\"1.0\"?><MPD>".toByteArray(), null, "http://x/a"))
      .isEqualTo(Sniffed.DASH)
    assertThat(Sniffer.classify(ByteArray(10), "video/mp4", "http://x/a.mp4"))
      .isEqualTo(Sniffed.OTHER)
  }

  @Test
  fun `the proxy points every URL through itself, resolved against where the manifest came from`() {
    val prefix = "http://192.168.1.5:4000/h/abc/"
    // The panel redirected to a CDN: relative and root-relative URIs belong to the CDN.
    val final = "https://cdn.example/hls/xyz/index.m3u8?token=1"
    val hls =
      "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k\"\nhttp://other.example/a.ts\nrel.ts\n/root/b.ts\n"
    assertThat(StreamProxy.rewrite(hls, prefix, final))
      .isEqualTo(
        "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"${prefix}https/cdn.example/keys/k\"\n" +
          "${prefix}http/other.example/a.ts\n${prefix}https/cdn.example/hls/xyz/rel.ts\n" +
          "${prefix}https/cdn.example/root/b.ts\n",
      )
    val mpd =
      """<MPD xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><BaseURL>https://cdn.example/d/</BaseURL></MPD>"""
    assertThat(StreamProxy.rewrite(mpd, prefix, "https://cdn.example/m.mpd"))
      .isEqualTo(
        """<MPD xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><BaseURL>${prefix}https/cdn.example/d/</BaseURL></MPD>""",
      )
    val noBase = """<MPD type="static"><Period/></MPD>"""
    assertThat(StreamProxy.rewrite(noBase, prefix, "https://cdn.example/x/m.mpd?t=2"))
      .isEqualTo(
        """<MPD type="static"><BaseURL>${prefix}https/cdn.example/x/</BaseURL><Period/></MPD>""",
      )
    val url = "https://cdn.example:8443/a/b.m3u8?t=1&x=%20"
    assertThat(StreamProxy.originUrl(StreamProxy.pathFor(url))).isEqualTo(url)
  }

  @Test
  fun `RTP headers are stripped, with CSRCs and extensions`() {
    val plain =
      ByteArray(200).also {
        it[0] = 0x80.toByte()
        it[1] = 33
      }
    assertThat(UdpTsInputStream.rtpHeaderLength(plain, plain.size)).isEqualTo(12)
    val csrc = ByteArray(200).also { it[0] = 0x82.toByte() }
    assertThat(UdpTsInputStream.rtpHeaderLength(csrc, csrc.size)).isEqualTo(20)
    val ext =
      ByteArray(200).also {
        it[0] = 0x90.toByte()
        it[15] = 2
      }
    assertThat(UdpTsInputStream.rtpHeaderLength(ext, ext.size)).isEqualTo(24)
    val ts = ByteArray(188).also { it[0] = 0x47 }
    assertThat(UdpTsInputStream.rtpHeaderLength(ts, ts.size)).isEqualTo(0)
    assertThat(UdpTsInputStream.uriOf("udp://@239.1.2.3:5000").host).isEqualTo("239.1.2.3")
  }

  @Test
  fun `a master playlist keeps only the renditions asked for`() {
    val master =
      """
      #EXTM3U
      #EXT-X-INDEPENDENT-SEGMENTS
      #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
      1080/index.m3u8
      #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720
      720/index.m3u8
      #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=300000,URI="iframes.m3u8"
      """
        .trimIndent() + "\n"
    val out = HlsPlaylist.filterMaster(master, "https://o/tv/master.m3u8") { it.height <= 800 }
    assertThat(out)
      .isEqualTo(
        """
        #EXTM3U
        #EXT-X-INDEPENDENT-SEGMENTS
        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720
        720/index.m3u8
        #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=300000,URI="iframes.m3u8"
        """
          .trimIndent() + "\n",
      )
    // Turning every one down would leave nothing to play: it stays as it was.
    assertThat(HlsPlaylist.filterMaster(master, "https://o/m.m3u8") { false }).isEqualTo(master)
  }

  @Test
  fun `root-relative DASH BaseURLs stay under the proxy`() {
    val prefix = "http://192.168.1.5:4000/h/abc/"
    val mpd = """<MPD><Period><BaseURL>/media/</BaseURL><BaseURL>video/</BaseURL></Period></MPD>"""
    assertThat(StreamProxy.rewrite(mpd, prefix, "https://cdn.example/x/m.mpd"))
      .isEqualTo(
        """<MPD><Period><BaseURL>${prefix}https/cdn.example/media/</BaseURL><BaseURL>video/</BaseURL></Period></MPD>""",
      )
  }

  @Test
  fun `rooted DASH segment templates stay under the proxy`() {
    val prefix = "http://192.168.1.5:4000/h/abc/"
    val mpd =
      """<MPD><BaseURL>https://cdn.example/x/</BaseURL><SegmentTemplate media="/m/${'$'}Number${'$'}.m4s" initialization="init.mp4"/></MPD>"""
    assertThat(StreamProxy.rewrite(mpd, prefix, "https://cdn.example/x/m.mpd"))
      .isEqualTo(
        """<MPD><BaseURL>${prefix}https/cdn.example/x/</BaseURL><SegmentTemplate media="${prefix}https/cdn.example/m/${'$'}Number${'$'}.m4s" initialization="init.mp4"/></MPD>""",
      )
  }
}

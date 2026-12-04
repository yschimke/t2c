package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

class StreamResolverNameTest {
  @Test
  fun decodesPathOnce() {
    assertThat(StreamResolver.nameOf("https://example.com/100%25.mp4")).isEqualTo("100%.mp4")
    assertThat(StreamResolver.nameOf("https://example.com/a%20b+c.ts")).isEqualTo("a b+c.ts")
  }

  @Test
  fun fallsBackToHost() {
    assertThat(StreamResolver.nameOf("https://example.com/")).isEqualTo("example.com")
  }

  @Test
  fun headerlessListOnlyWhenKnownToBeAPlaylist() {
    val resolver = LocalOnly()
    val text = "http://example.com/one.ts\nhttp://example.com/two.ts\n"
    assertThat(resolver.channels(text, headerRequired = true)).isNull()
    val channels = resolver.channels(text, headerRequired = false) as Resolved.Channels
    assertThat(channels.channels).hasSize(2)
  }

  private class LocalOnly : StreamResolver({ null }, File(System.getProperty("java.io.tmpdir"))) {
    fun channels(text: String, headerRequired: Boolean) =
      channelsIn(text, "list.m3u", headerRequired = headerRequired)

    override fun probeProgressive(url: String, intentType: String?, headers: Map<String, String>) =
      throw UnsupportedOperationException()

    override fun probeFmp4File(file: File) = throw UnsupportedOperationException()

    override fun resolveLocal(location: String, intentType: String?, title: String?) =
      throw UnsupportedOperationException()
  }
}

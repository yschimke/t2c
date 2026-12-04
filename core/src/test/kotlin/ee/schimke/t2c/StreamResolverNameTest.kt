package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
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
}

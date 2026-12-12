package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PlayerExtrasTest {
  @Test
  fun pairsBecomeHeaders() {
    assertThat(
        PlayerExtras.fromPairs(arrayOf("User-Agent", "UA/1", "Referer", "http://r.example/")),
      )
      .containsExactly("User-Agent", "UA/1", "Referer", "http://r.example/")
  }

  @Test
  fun oddTrailingNameIsDropped() {
    assertThat(PlayerExtras.fromPairs(arrayOf("User-Agent", "UA/1", "Referer")))
      .containsExactly("User-Agent", "UA/1")
  }

  @Test
  fun missingPairsAreEmpty() {
    assertThat(PlayerExtras.fromPairs(null)).isEmpty()
  }
}

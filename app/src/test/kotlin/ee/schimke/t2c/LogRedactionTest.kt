package ee.schimke.t2c

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LogRedactionTest {
  @Test
  fun xtreamPlaylistKeepsOnlyQueryNames() {
    assertThat(
        LogRedaction.url(
          "http://iptv.example:8080/get.php?username=me&password=secret&type=m3u_plus",
        ),
      )
      .isEqualTo("http://iptv.example:8080/get.php?username=…&password=…&type=…")
  }

  @Test
  fun xtreamChannelDropsAccountPathSegments() {
    assertThat(LogRedaction.url("http://iptv.example:8080/live/me/secret/1234.ts"))
      .isEqualTo("http://iptv.example:8080/…/1234.ts")
  }

  @Test
  fun userInfoIsDropped() {
    assertThat(LogRedaction.url("https://me:secret@cdn.example/a.m3u8"))
      .isEqualTo("https://cdn.example/a.m3u8")
  }

  @Test
  fun urlsInsideTextAreRedacted() {
    assertThat(LogRedaction.text("Watch http://h.example/live/me/secret/1.ts now"))
      .isEqualTo("Watch http://h.example/…/1.ts now")
  }

  @Test
  fun nonUrlIsUnchanged() {
    assertThat(LogRedaction.url("content")).isEqualTo("content")
  }
}

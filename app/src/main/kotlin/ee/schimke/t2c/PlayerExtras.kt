package ee.schimke.t2c

import android.content.Intent
import android.os.Bundle

/**
 * The title and HTTP headers an IPTV app hands its external player with the stream URL. There is no
 * standard, so both common conventions are read: `http-headers`, a Bundle (VLC), and `headers`, an
 * array of name, value, name, value… (MX Player, Just Player). A provider that checks the user
 * agent or referrer refuses the stream without them.
 */
object PlayerExtras {
  fun title(intent: Intent): String? =
    (intent.getStringExtra("title") ?: intent.getStringExtra(Intent.EXTRA_TITLE))?.takeIf {
      it.isNotBlank()
    }

  fun headers(intent: Intent): Map<String, String> {
    val bundle = intent.getBundleExtra("http-headers")
    return fromBundle(bundle) + fromPairs(intent.getStringArrayExtra("headers"))
  }

  private fun fromBundle(bundle: Bundle?): Map<String, String> =
    bundle
      ?.keySet()
      ?.mapNotNull { key -> bundle.getString(key)?.let { key to it } }
      ?.toMap()
      .orEmpty()

  /** `[name, value, name, value…]`; an odd trailing name, or a blank one, is dropped. */
  fun fromPairs(pairs: Array<String>?): Map<String, String> =
    pairs
      ?.toList()
      ?.chunked(2)
      ?.filter { it.size == 2 && it[0].isNotBlank() }
      ?.associate { it[0] to it[1] }
      .orEmpty()
}

package ee.schimke.t2c

/**
 * URLs as the logs show them. IPTV links carry the account in them (Xtream's
 * `get.php?username=…&password=…` and `/live/user/pass/1234.ts`, tokens in queries, user info), so
 * a log keeps the scheme, host, the last path segment and the query's names, and drops the rest.
 */
object LogRedaction {
  private val urlInText = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")

  fun url(url: String?): String? {
    url ?: return null
    val scheme = url.substringBefore("://", missingDelimiterValue = "")
    if (scheme.isEmpty()) return url
    val rest = url.substringAfter("://")
    val authority = rest.substringBefore('/').substringBefore('?').substringAfterLast('@')
    val afterAuthority = rest.removePrefix(rest.substringBefore('/').substringBefore('?'))
    val path = afterAuthority.substringBefore('?').substringBefore('#')
    val query = afterAuthority.substringAfter('?', "").substringBefore('#')
    val segments = path.split('/').filter { it.isNotEmpty() }
    val shownPath =
      when (segments.size) {
        0 -> path
        1 -> "/" + segments[0]
        else -> "/…/" + segments.last()
      }
    val shownQuery =
      if (query.isEmpty()) ""
      else "?" + query.split('&').joinToString("&") { it.substringBefore('=') + "=…" }
    return "$scheme://$authority$shownPath$shownQuery"
  }

  /** Every URL inside [text] (a shared message, an exception message) redacted. */
  fun text(text: String?): String? = text?.let { urlInText.replace(it) { m -> url(m.value)!! } }
}

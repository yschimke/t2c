package ee.schimke.t2c

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.NotificationOptions

/**
 * The Cast framework's configuration: Google's Default Media Receiver (no receiver app to register
 * or host), and the framework's own media notification and lock-screen controls, which open this
 * app.
 */
class CastOptionsProvider : OptionsProvider {
  override fun getCastOptions(context: Context): CastOptions =
    CastOptions.Builder()
      .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
      .setStopReceiverApplicationWhenEndingSession(true)
      .setCastMediaOptions(
        CastMediaOptions.Builder()
          .setNotificationOptions(
            NotificationOptions.Builder()
              .setTargetActivityClassName(CastActivity::class.java.name)
              .build(),
          )
          .build(),
      )
      .build()

  override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

package ee.schimke.t2c

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the process in the foreground, and Wi-Fi awake, while the phone transcodes or the receiver
 * streams from it: with the screen off, the HTTP server would otherwise stall mid-film. The Wi-Fi
 * lock keeps the radio up; the partial wake lock keeps the CPU running the transcode and the server
 * once the screen is off, which a foreground service alone doesn't.
 */
class CastService : Service() {
  private var wifiLock: WifiManager.WifiLock? = null
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      CastPipeline.stop()
      stopSelf()
      return START_NOT_STICKY
    }
    val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Video"
    val device = intent?.getStringExtra(EXTRA_DEVICE)
    val notification = notification(title, device)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    } else {
      startForeground(ID, notification)
    }
    instance = this
    hold(true)
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    hold(false)
    if (instance === this) instance = null
    super.onDestroy()
  }

  /** Takes or drops the Wi-Fi and wake locks, leaving the service (and its notification) up. */
  private fun hold(awake: Boolean) {
    val wifi =
      wifiLock
        ?: applicationContext
          .getSystemService(WifiManager::class.java)
          .createWifiLock(
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
              WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "t2c:serve",
          )
          .apply { setReferenceCounted(false) }
          .also { wifiLock = it }
    val wake =
      wakeLock
        ?: getSystemService(PowerManager::class.java)
          .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "t2c:serve")
          .apply { setReferenceCounted(false) }
          .also { wakeLock = it }
    if (awake) {
      if (!wifi.isHeld) wifi.acquire()
      if (!wake.isHeld) wake.acquire()
    } else {
      if (wifi.isHeld) wifi.release()
      if (wake.isHeld) wake.release()
    }
  }

  private fun notification(title: String, device: String?): Notification {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
      NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW),
    )
    val open =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, CastActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE,
      )
    val stop =
      PendingIntent.getService(
        this,
        1,
        Intent(this, CastService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE,
      )
    return Notification.Builder(this, CHANNEL)
      .setSmallIcon(android.R.drawable.ic_media_play)
      .setContentTitle(title)
      .setContentText(device?.let { "Serving to $it" } ?: "Preparing for cast")
      .setContentIntent(open)
      .setOngoing(true)
      .addAction(
        Notification.Action.Builder(null, "Stop", stop).build(),
      )
      .build()
  }

  companion object {
    private const val TAG = "CastService"
    private const val ID = 1
    private const val CHANNEL = "cast"
    private const val ACTION_STOP = "stop"
    private const val EXTRA_TITLE = "title"
    private const val EXTRA_DEVICE = "device"

    fun start(context: Context, title: String, device: String?) {
      val intent =
        Intent(context, CastService::class.java)
          .putExtra(EXTRA_TITLE, title)
          .putExtra(EXTRA_DEVICE, device)
      try {
        context.startForegroundService(intent)
      } catch (e: Exception) {
        // Started from the background (Android 12+ refuses that): the cast still runs while the
        // process lives.
        Log.w(TAG, "Could not start the foreground service", e)
      }
    }

    /** The running service, so the pipeline can drop and retake the locks; main thread only. */
    private var instance: CastService? = null

    /**
     * Keeps the phone awake while the receiver may still fetch from it or a transcode runs, and
     * lets it sleep once playback ended or failed (the session can stay connected for hours after).
     */
    fun setAwake(awake: Boolean) {
      instance?.hold(awake)
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, CastService::class.java))
    }
  }
}

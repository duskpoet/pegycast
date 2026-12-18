package expo.modules.mediasession

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

class MediaPlaybackService : Service() {

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    DebugLog.init(this)
    DebugLog.log("service", "onCreate")
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      intent?.getParcelableExtra(EXTRA_NOTIFICATION, Notification::class.java)
    } else {
      @Suppress("DEPRECATION")
      intent?.getParcelableExtra(EXTRA_NOTIFICATION)
    }
    if (notification != null) {
      try {
        startForeground(MediaSessionModule.NOTIFICATION_ID, notification)
        DebugLog.log("service", "startForeground ok startId=$startId flags=$flags")
      } catch (e: Exception) {
        DebugLog.log("service", "startForeground failed: $e")
        throw e
      }
    } else {
      DebugLog.log("service", "started without notification (intent=${intent != null}), stopping")
      stopSelf()
    }
    return START_NOT_STICKY
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    DebugLog.log("service", "onTaskRemoved (app swiped away)")
    super.onTaskRemoved(rootIntent)
  }

  override fun onTrimMemory(level: Int) {
    DebugLog.log("service", "onTrimMemory level=$level")
    super.onTrimMemory(level)
  }

  override fun onLowMemory() {
    DebugLog.log("service", "onLowMemory")
    super.onLowMemory()
  }

  override fun onDestroy() {
    DebugLog.log("service", "onDestroy")
    stopForeground(STOP_FOREGROUND_REMOVE)
    super.onDestroy()
  }

  companion object {
    const val EXTRA_NOTIFICATION = "notification"
  }
}

package expo.modules.mediasession

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MediaSessionModule : Module() {
  private var mediaSession: MediaSessionCompat? = null
  private var notificationManager: NotificationManager? = null
  private var cachedArtwork: Bitmap? = null
  private var cachedArtworkUrl: String? = null
  @Volatile private var serviceRunning = false
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null
  @Volatile private var streaming = true
  @Volatile private var lastLoggedIsPlaying: Boolean? = null
  private var audioPlaybackCallback: AudioManager.AudioPlaybackCallback? = null

  companion object {
    const val CHANNEL_ID = "podcast_playback"
    const val NOTIFICATION_ID = 1
  }

  override fun definition() = ModuleDefinition {
    Name("MediaSession")

    Events("onMediaCommand")

    OnCreate {
      val context = appContext.reactContext ?: return@OnCreate
      DebugLog.init(context)
      DebugLog.log("native", "module created pid=${Process.myPid()}")
      logDiagnostics(context)
      createNotificationChannel(context)
      setupMediaSession(context)
      registerAudioPlaybackCallback(context)
    }

    OnActivityEntersForeground {
      DebugLog.log("native", "activity entered foreground")
    }

    OnActivityEntersBackground {
      DebugLog.log("native", "activity entered background")
    }

    OnDestroy {
      DebugLog.log("native", "module destroyed")
      unregisterAudioPlaybackCallback()
      releaseLocks()
      appContext.reactContext?.let { stopPlaybackService(it) }
      mediaSession?.release()
      mediaSession = null
    }

    Function("updateNowPlaying") { info: Map<String, Any?> ->
      val context = appContext.reactContext ?: return@Function
      val title = info["title"] as? String ?: ""
      val artist = info["artist"] as? String ?: ""
      val artworkUrl = info["artwork"] as? String ?: ""
      val duration = ((info["duration"] as? Number)?.toDouble() ?: 0.0)
      val position = ((info["position"] as? Number)?.toDouble() ?: 0.0)
      val isPlaying = info["isPlaying"] as? Boolean ?: false
      streaming = info["streaming"] as? Boolean ?: true
      lastLoggedIsPlaying = isPlaying
      DebugLog.log("native", "updateNowPlaying isPlaying=$isPlaying streaming=$streaming position=${position.toInt()}s title=\"$title\"")

      val metadata = MediaMetadataCompat.Builder()
        .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
        .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
        .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, (duration * 1000).toLong())
        .build()
      mediaSession?.setMetadata(metadata)

      updatePlaybackStateInternal(isPlaying, position)
      updateLocks(context, isPlaying)

      CoroutineScope(Dispatchers.IO).launch {
        val artwork = loadArtwork(artworkUrl)
        if (artwork != null) {
          val updatedMetadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, (duration * 1000).toLong())
            .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
            .build()
          mediaSession?.setMetadata(updatedMetadata)
        }
        showNotification(context, title, artist, isPlaying, artwork)
      }
    }

    Function("updatePlaybackState") { isPlaying: Boolean, position: Double ->
      if (lastLoggedIsPlaying != isPlaying) {
        lastLoggedIsPlaying = isPlaying
        DebugLog.log("native", "updatePlaybackState isPlaying=$isPlaying position=${position.toInt()}s")
      }
      updatePlaybackStateInternal(isPlaying, position)
      val context = appContext.reactContext ?: return@Function
      updateLocks(context, isPlaying)
      val metadata = mediaSession?.controller?.metadata
      val title = metadata?.getString(MediaMetadataCompat.METADATA_KEY_TITLE) ?: ""
      val artist = metadata?.getString(MediaMetadataCompat.METADATA_KEY_ARTIST) ?: ""
      CoroutineScope(Dispatchers.IO).launch {
        showNotification(context, title, artist, isPlaying, cachedArtwork)
      }
    }

    Function("clearNowPlaying") {
      DebugLog.log("native", "clearNowPlaying")
      lastLoggedIsPlaying = null
      mediaSession?.setMetadata(null)
      releaseLocks()
      appContext.reactContext?.let { context ->
        stopPlaybackService(context)
      }
    }

    Function("appendLog") { source: String, message: String ->
      DebugLog.log(source, message)
    }

    Function("getLog") {
      appContext.reactContext?.let { DebugLog.init(it) }
      DebugLog.read()
    }

    Function("clearLog") {
      DebugLog.clear()
    }

    Function("logDiagnostics") {
      appContext.reactContext?.let { logDiagnostics(it) }
    }
  }

  private fun logDiagnostics(context: Context) {
    try {
      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val parts = mutableListOf(
        "device=${Build.MANUFACTURER} ${Build.MODEL}",
        "sdk=${Build.VERSION.SDK_INT}",
        "ignoringBatteryOptimizations=${pm.isIgnoringBatteryOptimizations(context.packageName)}",
        "powerSave=${pm.isPowerSaveMode}",
        "notificationsEnabled=${NotificationManagerCompat.from(context).areNotificationsEnabled()}",
      )
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        parts += "backgroundRestricted=${am.isBackgroundRestricted}"
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        usm?.let { parts += "standbyBucket=${it.appStandbyBucket}" }
      }
      DebugLog.log("native", "diagnostics " + parts.joinToString(" "))

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        am.getHistoricalProcessExitReasons(context.packageName, 0, 5).forEach { info ->
          DebugLog.log(
            "native",
            "previous exit pid=${info.pid} at=${java.time.Instant.ofEpochMilli(info.timestamp)} " +
              "reason=${exitReasonName(info.reason)} importance=${info.importance} " +
              "pss=${info.pss}kB rss=${info.rss}kB desc=${info.description}"
          )
        }
      }
    } catch (e: Exception) {
      DebugLog.log("native", "diagnostics failed: $e")
    }
  }

  private fun exitReasonName(reason: Int): String = when (reason) {
    ApplicationExitInfo.REASON_ANR -> "ANR"
    ApplicationExitInfo.REASON_CRASH -> "CRASH"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
    ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
    ApplicationExitInfo.REASON_OTHER -> "OTHER"
    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
    ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
    ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
    ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
    else -> "UNKNOWN($reason)"
  }

  // Logs when other apps start/stop playing audio, to spot audio-focus steals.
  // Other apps' configurations are anonymized, but usage and count are visible.
  private fun registerAudioPlaybackCallback(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    try {
      val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
      val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
          val desc = configs.joinToString(", ") { usageName(it.audioAttributes.usage) }
          DebugLog.log("native", "system audio players changed count=${configs.size} [$desc]")
        }
      }
      audioManager.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
      audioPlaybackCallback = callback
    } catch (e: Exception) {
      DebugLog.log("native", "registerAudioPlaybackCallback failed: $e")
    }
  }

  private fun unregisterAudioPlaybackCallback() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val callback = audioPlaybackCallback ?: return
    try {
      val context = appContext.reactContext ?: return
      (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        .unregisterAudioPlaybackCallback(callback)
    } catch (_: Exception) {
    }
    audioPlaybackCallback = null
  }

  private fun usageName(usage: Int): String = when (usage) {
    AudioAttributes.USAGE_MEDIA -> "media"
    AudioAttributes.USAGE_GAME -> "game"
    AudioAttributes.USAGE_NOTIFICATION -> "notification"
    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION -> "sonification"
    AudioAttributes.USAGE_ASSISTANT -> "assistant"
    AudioAttributes.USAGE_VOICE_COMMUNICATION -> "voice_call"
    AudioAttributes.USAGE_ALARM -> "alarm"
    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE -> "navigation"
    else -> "usage$usage"
  }

  private fun createNotificationChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        "Podcast Playback",
        NotificationManager.IMPORTANCE_LOW
      ).apply {
        description = "Podcast playback controls"
        setShowBadge(false)
      }
      notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      notificationManager?.createNotificationChannel(channel)
    }
  }

  private fun setupMediaSession(context: Context) {
    mediaSession = MediaSessionCompat(context, "PodcasterSession").apply {
      setCallback(object : MediaSessionCompat.Callback() {
        override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
          val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mediaButtonEvent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
          } else {
            @Suppress("DEPRECATION")
            mediaButtonEvent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
          }
          if (key?.action == KeyEvent.ACTION_DOWN) {
            DebugLog.log("native", "media button ${KeyEvent.keyCodeToString(key.keyCode)}")
          }
          return super.onMediaButtonEvent(mediaButtonEvent)
        }
        override fun onPlay() {
          DebugLog.log("native", "media session callback onPlay")
          sendEvent("onMediaCommand", mapOf("command" to "play"))
        }
        override fun onPause() {
          DebugLog.log("native", "media session callback onPause")
          sendEvent("onMediaCommand", mapOf("command" to "pause"))
        }
        override fun onStop() {
          DebugLog.log("native", "media session callback onStop")
          sendEvent("onMediaCommand", mapOf("command" to "stop"))
        }
        override fun onSkipToNext() {
          DebugLog.log("native", "media session callback onSkipToNext")
          sendEvent("onMediaCommand", mapOf("command" to "skipForward"))
        }
        override fun onSkipToPrevious() {
          DebugLog.log("native", "media session callback onSkipToPrevious")
          sendEvent("onMediaCommand", mapOf("command" to "skipBackward"))
        }
        override fun onSeekTo(pos: Long) {
          DebugLog.log("native", "media session callback onSeekTo ${pos / 1000}s")
          sendEvent("onMediaCommand", mapOf("command" to "seek", "seekTime" to (pos / 1000.0)))
        }
      })
      isActive = true
    }
  }

  private fun updatePlaybackStateInternal(isPlaying: Boolean, position: Double) {
    val state = if (isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
    val playbackState = PlaybackStateCompat.Builder()
      .setActions(
        PlaybackStateCompat.ACTION_PLAY or
        PlaybackStateCompat.ACTION_PAUSE or
        PlaybackStateCompat.ACTION_STOP or
        PlaybackStateCompat.ACTION_SEEK_TO or
        PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
        PlaybackStateCompat.ACTION_PLAY_PAUSE
      )
      .setState(state, (position * 1000).toLong(), if (isPlaying) 1.0f else 0.0f)
      .build()
    mediaSession?.setPlaybackState(playbackState)
  }

  // expo-av's ExoPlayer has no wake mode set, so without these the CPU and Wi-Fi
  // go to sleep with the screen off and playback stalls until the app is foregrounded.
  @Synchronized
  private fun updateLocks(context: Context, isPlaying: Boolean) {
    if (!isPlaying) {
      releaseLocks()
      return
    }
    try {
      val wl = wakeLock ?: (context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pegycast:playback")
        .apply { setReferenceCounted(false) }
        .also { wakeLock = it }
      if (!wl.isHeld) {
        wl.acquire()
        DebugLog.log("native", "wake lock acquired")
      }

      if (!streaming) {
        wifiLock?.let {
          if (it.isHeld) {
            it.release()
            DebugLog.log("native", "wifi lock released (local file)")
          }
        }
        return
      }
      val wifi = wifiLock ?: (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        .let {
          // On API 34+ this is silently downgraded to LOW_LATENCY (screen-on/foreground only),
          // so it only helps on Android <= 13; harmless on newer versions (same as Media3)
          @Suppress("DEPRECATION")
          it.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pegycast:playback")
        }
        .apply { setReferenceCounted(false) }
        .also { wifiLock = it }
      if (!wifi.isHeld) {
        wifi.acquire()
        DebugLog.log("native", "wifi lock acquired")
      }
    } catch (e: Exception) {
      DebugLog.log("native", "acquiring locks failed: $e")
      // Missing WAKE_LOCK permission or service unavailable; playback still works in foreground
    }
  }

  @Synchronized
  private fun releaseLocks() {
    wakeLock?.let {
      if (it.isHeld) {
        it.release()
        DebugLog.log("native", "wake lock released")
      }
    }
    wifiLock?.let {
      if (it.isHeld) {
        it.release()
        DebugLog.log("native", "wifi lock released")
      }
    }
  }

  private fun loadArtwork(url: String): Bitmap? {
    if (url == cachedArtworkUrl && cachedArtwork != null) return cachedArtwork
    return try {
      val bitmap = BitmapFactory.decodeStream(URL(url).openStream())
      cachedArtwork = bitmap
      cachedArtworkUrl = url
      bitmap
    } catch (e: Exception) {
      null
    }
  }

  private fun showNotification(context: Context, title: String, artist: String, isPlaying: Boolean, artwork: Bitmap?) {
    val sessionToken = mediaSession?.sessionToken ?: return

    val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
    val pendingIntent = PendingIntent.getActivity(
      context, 0, launchIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    val style = androidx.media.app.NotificationCompat.MediaStyle()
      .setMediaSession(sessionToken)
      .setShowActionsInCompactView(0, 1, 2)

    val builder = NotificationCompat.Builder(context, CHANNEL_ID)
      .setContentTitle(title)
      .setContentText(artist)
      .setSmallIcon(android.R.drawable.ic_media_play)
      .setLargeIcon(artwork)
      .setContentIntent(pendingIntent)
      .setStyle(style)
      .setOngoing(isPlaying)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

    // Skip backward
    builder.addAction(
      android.R.drawable.ic_media_rew, "Rewind",
      buildMediaAction(context, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
    )

    // Play/Pause
    if (isPlaying) {
      builder.addAction(
        android.R.drawable.ic_media_pause, "Pause",
        buildMediaAction(context, PlaybackStateCompat.ACTION_PAUSE)
      )
    } else {
      builder.addAction(
        android.R.drawable.ic_media_play, "Play",
        buildMediaAction(context, PlaybackStateCompat.ACTION_PLAY)
      )
    }

    // Skip forward
    builder.addAction(
      android.R.drawable.ic_media_ff, "Forward",
      buildMediaAction(context, PlaybackStateCompat.ACTION_SKIP_TO_NEXT)
    )

    val notification = builder.build()

    try {
      if (isPlaying && !serviceRunning) {
        val serviceIntent = Intent(context, MediaPlaybackService::class.java).apply {
          putExtra(MediaPlaybackService.EXTRA_NOTIFICATION, notification)
        }
        ContextCompat.startForegroundService(context, serviceIntent)
        serviceRunning = true
        DebugLog.log("native", "foreground service start requested")
      } else if (isPlaying && serviceRunning) {
        // Update the existing foreground notification
        notificationManager?.notify(NOTIFICATION_ID, notification)
      } else if (!isPlaying && serviceRunning) {
        // Paused — keep service alive but update notification (not ongoing)
        notificationManager?.notify(NOTIFICATION_ID, notification)
      } else {
        notificationManager?.notify(NOTIFICATION_ID, notification)
      }
    } catch (e: SecurityException) {
      // Missing notification permission on Android 13+
      DebugLog.log("native", "showNotification SecurityException: $e")
    } catch (e: IllegalStateException) {
      DebugLog.log("native", "showNotification IllegalStateException: $e")
      // Android 12+ refuses foreground service starts from background;
      // serviceRunning stays false so the next update retries
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        e !is android.app.ForegroundServiceStartNotAllowedException
      ) throw e
    }
  }

  private fun stopPlaybackService(context: Context) {
    if (serviceRunning) {
      DebugLog.log("native", "stopping foreground service")
      context.stopService(Intent(context, MediaPlaybackService::class.java))
      serviceRunning = false
    }
    notificationManager?.cancel(NOTIFICATION_ID)
  }

  private fun buildMediaAction(context: Context, action: Long): PendingIntent {
    val intent = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
      setPackage(context.packageName)
    }
    return PendingIntent.getBroadcast(
      context, action.toInt(), intent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
  }
}

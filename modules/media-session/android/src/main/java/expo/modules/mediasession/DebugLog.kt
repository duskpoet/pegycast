package expo.modules.mediasession

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Append-only debug log in the app's files dir, shared by native code and JS (via the
 * module's appendLog). Written synchronously so lines survive the process being killed,
 * and readable after a restart. Rotates to one backup file once it passes MAX_BYTES.
 */
object DebugLog {
  private const val TAG = "PegycastDebug"
  private const val FILE_NAME = "debug.log"
  private const val BACKUP_NAME = "debug.log.1"
  private const val MAX_BYTES = 512 * 1024L

  @Volatile private var dir: File? = null
  private val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
  }

  fun init(context: Context) {
    if (dir == null) dir = context.applicationContext.filesDir
  }

  fun log(source: String, message: String) {
    Log.i(TAG, "[$source] $message")
    val d = dir ?: return
    synchronized(this) {
      try {
        val file = File(d, FILE_NAME)
        if (file.length() > MAX_BYTES) {
          val backup = File(d, BACKUP_NAME)
          backup.delete()
          file.renameTo(backup)
        }
        file.appendText("${format.format(Date())} [$source] $message\n")
      } catch (e: Exception) {
        Log.w(TAG, "write failed", e)
      }
    }
  }

  fun read(): String {
    val d = dir ?: return ""
    synchronized(this) {
      return listOf(BACKUP_NAME, FILE_NAME)
        .map { File(d, it) }
        .filter { it.exists() }
        .joinToString("") { it.readText() }
    }
  }

  fun clear() {
    val d = dir ?: return
    synchronized(this) {
      File(d, FILE_NAME).delete()
      File(d, BACKUP_NAME).delete()
    }
  }
}

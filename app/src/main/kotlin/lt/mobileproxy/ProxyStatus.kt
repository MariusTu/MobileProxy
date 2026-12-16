package lt.mobileproxy

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Process-wide status shared between the service and the UI. Listeners run on the main thread. */
object ProxyStatus {
  data class State(
    val serviceRunning: Boolean = false,
    val listening: Boolean = false,
    val upstreamInterface: String? = null,
    val endpoints: List<String> = emptyList(),
    val activeConnections: Int = 0,
    val message: String = "Stopped",
    /** Set when the Wi-Fi/LAN could give the phone internet (it should not). */
    val lanWarning: String? = null,
  )

  @Volatile
  var state = State()
    private set

  private const val MAX_LOG_LINES = 300
  private val logLines = ArrayDeque<String>()
  private val listeners = CopyOnWriteArrayList<() -> Unit>()
  private val main = Handler(Looper.getMainLooper())
  private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

  fun update(transform: (State) -> State) {
    synchronized(this) { state = transform(state) }
    notifyListeners()
  }

  fun log(message: String) {
    android.util.Log.i("MobileProxy", message)
    synchronized(logLines) {
      logLines.addLast("${timeFormat.format(Date())}  $message")
      while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
    }
    notifyListeners()
  }

  fun logText(): String = synchronized(logLines) { logLines.reversed().joinToString("\n") }

  fun addListener(l: () -> Unit) { listeners += l }
  fun removeListener(l: () -> Unit) { listeners -= l }

  private fun notifyListeners() {
    main.post { listeners.forEach { it() } }
  }
}

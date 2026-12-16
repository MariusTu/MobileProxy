package lt.mobileproxy

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

  private lateinit var settings: ProxySettings
  private lateinit var status: TextView
  private lateinit var port: EditText
  private lateinit var requireAuth: Switch
  private lateinit var username: EditText
  private lateinit var password: EditText
  private lateinit var allowedClients: EditText
  private lateinit var lanWarning: TextView
  private lateinit var help: TextView
  private lateinit var generate: Button
  private lateinit var start: Button
  private lateinit var stop: Button
  private lateinit var log: TextView

  private val listener: () -> Unit = { render() }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)
    settings = ProxySettings(this)

    status = findViewById(R.id.status)
    port = findViewById(R.id.port)
    requireAuth = findViewById(R.id.require_auth)
    username = findViewById(R.id.username)
    password = findViewById(R.id.password)
    allowedClients = findViewById(R.id.allowed_clients)
    lanWarning = findViewById(R.id.lan_warning)
    help = findViewById(R.id.help)
    generate = findViewById(R.id.generate)
    start = findViewById(R.id.start)
    stop = findViewById(R.id.stop)
    log = findViewById(R.id.log)

    port.setText(settings.port.toString())
    username.setText(settings.username)
    password.setText(settings.password)
    allowedClients.setText(settings.allowedClients)
    requireAuth.isChecked = settings.requireAuth
    requireAuth.setOnCheckedChangeListener { _, _ -> render() }

    generate.setOnClickListener { password.setText(ProxySettings.generatePassword()) }
    start.setOnClickListener { onStartClicked() }
    stop.setOnClickListener { ProxyService.stop(this) }
    findViewById<Button>(R.id.battery).setOnClickListener {
      startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
      requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }
  }

  override fun onStart() {
    super.onStart()
    ProxyStatus.addListener(listener)
    render()
  }

  override fun onStop() {
    ProxyStatus.removeListener(listener)
    super.onStop()
  }

  private fun onStartClicked() {
    val p = port.text.toString().toIntOrNull()
    if (p == null || p !in 1024..65535) return toast("Port must be 1024–65535")
    val auth = requireAuth.isChecked
    val user = username.text.toString()
    val pass = password.text.toString()
    if (auth) {
      if (user.isEmpty() || user.toByteArray().size > 255) return toast("Username must be 1–255 bytes")
      if (pass.length < ProxySettings.MIN_PASSWORD_LENGTH || pass.toByteArray().size > 255) {
        return toast("Password must be at least ${ProxySettings.MIN_PASSWORD_LENGTH} characters")
      }
    }
    val allowedText = allowedClients.text.toString().trim()
    val allowed = try {
      Cidr.parseList(allowedText)
    } catch (e: IllegalArgumentException) {
      return toast("Allowed clients: ${e.message}")
    }
    if (!auth && allowed.isEmpty()) {
      return toast("Without username/password, enter the PC's IP address in Allowed clients")
    }

    settings.port = p
    settings.requireAuth = auth
    settings.allowedClients = allowedText
    if (auth) {
      settings.username = user
      settings.password = pass
    }
    ProxyService.start(this)
  }

  private fun render() {
    val s = ProxyStatus.state
    val sb = StringBuilder()
    sb.append(if (s.listening) "● RUNNING" else if (s.serviceRunning) "◐ STARTING" else "○ STOPPED")
    sb.append("\n").append(s.message)
    for (e in s.endpoints) sb.append("\nProxy address: ").append(e)
    if (s.upstreamInterface != null && s.listening) {
      sb.append("\nUpstream (mobile data): ").append(s.upstreamInterface)
    }
    if (s.listening) sb.append("\nActive connections: ").append(s.activeConnections)
    status.text = sb.toString()

    lanWarning.text = s.lanWarning?.let { "⚠ $it" }
    lanWarning.visibility = if (s.lanWarning != null && s.serviceRunning) View.VISIBLE else View.GONE

    val p = port.text.toString().ifEmpty { settings.port.toString() }
    val auth = requireAuth.isChecked
    val address = s.endpoints.firstOrNull() ?: "<phone Wi-Fi IP>:$p"
    help.text = "On the PC, set the app's proxy to\n" +
      "  SOCKS5  $address\n" +
      (if (auth) "with the username and password above."
      else "with no username/password.\nOnly the allowed client IPs can connect.") +
      "\n\nPhone Wi-Fi: static IP, no gateway, no DNS\n(see README)."

    val editable = !s.serviceRunning
    listOf(port, requireAuth, allowedClients).forEach { it.isEnabled = editable }
    listOf(username, password, generate).forEach { it.isEnabled = editable && auth }
    start.isEnabled = !s.serviceRunning
    stop.isEnabled = s.serviceRunning
    log.text = ProxyStatus.logText()
  }

  private fun toast(msg: String) {
    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
  }
}

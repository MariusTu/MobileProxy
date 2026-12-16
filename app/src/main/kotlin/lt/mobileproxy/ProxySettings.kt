package lt.mobileproxy

import android.content.Context
import java.security.SecureRandom

/** Persistent proxy configuration (app-private SharedPreferences; backups are disabled). */
class ProxySettings(context: Context) {
  private val prefs = context.applicationContext.getSharedPreferences("proxy", Context.MODE_PRIVATE)

  init {
    // First run: never ship a default password, generate a strong random one.
    if (!prefs.contains(KEY_PASSWORD)) {
      prefs.edit().putString(KEY_PASSWORD, generatePassword()).apply()
    }
  }

  var port: Int
    get() = prefs.getInt(KEY_PORT, 1080)
    set(v) = prefs.edit().putInt(KEY_PORT, v).apply()

  var username: String
    get() = prefs.getString(KEY_USER, "proxy") ?: "proxy"
    set(v) = prefs.edit().putString(KEY_USER, v).apply()

  var password: String
    get() = prefs.getString(KEY_PASSWORD, "") ?: ""
    set(v) = prefs.edit().putString(KEY_PASSWORD, v).apply()

  /**
   * When false, clients may connect without a username/password (SOCKS5 "no authentication").
   * Only allowed together with a non-empty [allowedClients] list.
   */
  var requireAuth: Boolean
    get() = prefs.getBoolean(KEY_REQUIRE_AUTH, true)
    set(v) = prefs.edit().putBoolean(KEY_REQUIRE_AUTH, v).apply()

  /**
   * IP addresses / CIDR ranges allowed to connect, e.g. "192.168.1.10, 192.168.1.11".
   * Empty = any host on the phone's own Wi-Fi/LAN subnet.
   */
  var allowedClients: String
    get() = prefs.getString(KEY_ALLOWED, "") ?: ""
    set(v) = prefs.edit().putString(KEY_ALLOWED, v).apply()

  companion object {
    private const val KEY_ALLOWED = "allowed_clients"
    private const val KEY_REQUIRE_AUTH = "require_auth"
    private const val KEY_PORT = "port"
    private const val KEY_USER = "username"
    private const val KEY_PASSWORD = "password"

    const val MIN_PASSWORD_LENGTH = 12

    private const val ALPHABET =
      "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

    fun generatePassword(length: Int = 24): String {
      val rnd = SecureRandom()
      return buildString(length) { repeat(length) { append(ALPHABET[rnd.nextInt(ALPHABET.length)]) } }
    }
  }
}

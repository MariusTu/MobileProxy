package lt.mobileproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Foreground service.
 *
 *  - Keeps a dedicated mobile-data network up and uses it for ALL proxy upstream traffic
 *    (outgoing connections and DNS). It never falls back to Wi-Fi.
 *  - Watches the phone's local Wi-Fi / Ethernet network ("LAN"), which is meant to be configured
 *    with a static IP and NO gateway/DNS, and listens for proxy clients (the PC) only on the
 *    phone's IPv4 address(es) on that LAN. Nothing listens on the mobile-data interface.
 *  - Warns if the LAN has a gateway, because then other apps on the phone could use Wi-Fi for
 *    internet (the proxy itself still uses mobile data only).
 */
class ProxyService : Service() {

  private lateinit var cm: ConnectivityManager
  private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "proxy-control") }
  private var cellularCallback: ConnectivityManager.NetworkCallback? = null
  private var lanCallback: ConnectivityManager.NetworkCallback? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  // Accessed only on [worker].
  private var server: Socks5Server? = null
  private var serverKey: Pair<Network, List<InetAddress>>? = null
  private var cellNetwork: Network? = null
  private var cellInterface: String? = null
  private val lanLinks = LinkedHashMap<Network, LinkProperties>()
  private val lanCaps = HashMap<Network, NetworkCapabilities>()

  // Read by server threads.
  @Volatile private var cellAddresses: List<InetAddress> = emptyList()
  @Volatile private var lanSubnets: List<Cidr> = emptyList()
  @Volatile private var allowedClients: List<Cidr> = emptyList()

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    cm = getSystemService(ConnectivityManager::class.java)
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      stopSelf()
      return START_NOT_STICKY
    }
    goForeground("Starting…")
    if (cellularCallback == null) {
      acquireLocks()
      ProxyStatus.update { it.copy(serviceRunning = true, message = "Starting…") }
      ProxyStatus.log("Service started; requesting mobile data and watching Wi-Fi/LAN")
      requestCellularNetwork()
      watchLanNetworks()
    }
    return START_STICKY
  }

  override fun onDestroy() {
    cellularCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
    lanCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
    cellularCallback = null
    lanCallback = null
    worker.execute { stopServer() }
    worker.shutdown()
    wakeLock?.let { if (it.isHeld) it.release() }
    wifiLock?.let { if (it.isHeld) it.release() }
    ProxyStatus.update { ProxyStatus.State(message = "Stopped") }
    ProxyStatus.log("Service stopped")
    super.onDestroy()
  }

  // ------------------------------------------------------------------ networks

  /** Upstream: mobile data only. */
  private fun requestCellularNetwork() {
    // Default NetworkRequest capabilities also include NOT_VPN, so we never get a VPN on top.
    val request = NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
      .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .build()

    val cb = object : ConnectivityManager.NetworkCallback() {
      override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
        worker.execute {
          if (cellNetwork != network) ProxyStatus.log("Mobile data available (${lp.interfaceName})")
          cellNetwork = network
          cellInterface = lp.interfaceName
          cellAddresses = lp.linkAddresses.map { stripScope(it.address) }
          reconcile()
        }
      }

      override fun onLost(network: Network) {
        worker.execute {
          if (network == cellNetwork) {
            ProxyStatus.log("Mobile data lost – proxy stopped (it will NOT fall back to Wi-Fi)")
            cellNetwork = null
            cellInterface = null
            cellAddresses = emptyList()
            reconcile()
          }
        }
      }
    }
    cellularCallback = cb
    try {
      cm.requestNetwork(request, cb)
    } catch (e: SecurityException) {
      ProxyStatus.log("Cannot request mobile network: ${e.message}")
      stopSelf()
    }
  }

  /** Client side: Wi-Fi or Ethernet, with or without internet. Only watched, never requested. */
  private fun watchLanNetworks() {
    val request = NetworkRequest.Builder()
      .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
      .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
      // A LAN without a gateway has no internet; match it anyway. NOT_VPN stays (default).
      .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      .build()

    val cb = object : ConnectivityManager.NetworkCallback() {
      override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        worker.execute {
          lanCaps[network] = caps
          if (lanLinks.containsKey(network)) reconcile()
        }
      }

      override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
        worker.execute {
          if (!lanLinks.containsKey(network)) ProxyStatus.log("LAN connected (${lp.interfaceName})")
          lanLinks[network] = lp
          reconcile()
        }
      }

      override fun onLost(network: Network) {
        worker.execute {
          val lp = lanLinks.remove(network)
          lanCaps.remove(network)
          if (lp != null) ProxyStatus.log("LAN disconnected (${lp.interfaceName})")
          reconcile()
        }
      }
    }
    lanCallback = cb
    cm.registerNetworkCallback(request, cb)
  }

  /** Starts, restarts or stops the server to match the current networks. Runs on [worker]. */
  private fun reconcile() {
    val lanIpv4 = lanLinks.values.flatMap { lp ->
      lp.linkAddresses.filter { la ->
        val a = la.address
        a is Inet4Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && !a.isAnyLocalAddress
      }
    }
    lanSubnets = lanIpv4.map { Cidr(it.address, it.prefixLength) }
    val listenAddresses = lanIpv4.map { it.address }.distinct()
    val warning = lanWarning()
    ProxyStatus.update { it.copy(lanWarning = warning, upstreamInterface = cellInterface) }

    val cell = cellNetwork
    if (cell == null) { stopServer(); setWaiting("Waiting for mobile data…"); return }
    if (listenAddresses.isEmpty()) { stopServer(); setWaiting("Waiting for Wi-Fi/LAN connection…"); return }

    val key = cell to listenAddresses
    if (server != null && serverKey == key) return

    stopServer()

    val settings = ProxySettings(this)
    val allowed = try {
      Cidr.parseList(settings.allowedClients)
    } catch (e: IllegalArgumentException) {
      ProxyStatus.log("Allowed clients list is invalid: ${e.message}. Refusing to start.")
      setWaiting("Invalid allowed clients list")
      return
    }
    if (settings.requireAuth && settings.password.length < ProxySettings.MIN_PASSWORD_LENGTH) {
      ProxyStatus.log("Password too short. Refusing to start.")
      setWaiting("Password too short")
      return
    }
    if (!settings.requireAuth && allowed.isEmpty()) {
      ProxyStatus.log("Authentication is off but no allowed clients are set. Refusing to start.")
      setWaiting("Set allowed clients or turn on username/password")
      return
    }
    allowedClients = allowed

    val s = Socks5Server(
      network = cell,
      listenAddresses = listenAddresses,
      port = settings.port,
      requireAuth = settings.requireAuth,
      username = settings.username,
      password = settings.password,
      isAllowedClient = ::isAllowedClient,
      ownAddresses = { cellAddresses },
      isNonCellularSubnet = ::isOnNonCellularSubnet,
      onConnectionCountChanged = { n -> ProxyStatus.update { it.copy(activeConnections = n) } },
    )
    try {
      val endpoints = s.start()
      server = s
      serverKey = key
      ProxyStatus.update {
        it.copy(
          serviceRunning = true, listening = true, endpoints = endpoints, activeConnections = 0,
          message = "Ready – clients via Wi-Fi/LAN, traffic out via mobile data",
        )
      }
      ProxyStatus.log(
        "Listening on ${endpoints.joinToString()} (" +
          (if (settings.requireAuth) "username/password required" else "NO authentication") +
          "; clients: " + (if (allowed.isEmpty()) "same subnet only" else allowed.joinToString()) +
          "); upstream via $cellInterface"
      )
      goForeground("Proxy on ${endpoints.joinToString()} – upstream via mobile data")
    } catch (e: Exception) {
      ProxyStatus.log("Failed to start SOCKS5 server: ${e.message}")
      setWaiting("Failed to start: ${e.message}")
    }
  }

  /** With no allow-list, only hosts directly on the phone's LAN subnet may connect. */
  private fun isAllowedClient(a: InetAddress): Boolean {
    val list = allowedClients
    return if (list.isNotEmpty()) list.any { it.contains(a) } else lanSubnets.any { it.contains(a) }
  }

  /** Explains if the LAN could carry internet traffic for the phone (it should not). */
  private fun lanWarning(): String? {
    val lines = mutableListOf<String>()
    for ((network, lp) in lanLinks) {
      val iface = lp.interfaceName ?: "LAN"
      if (lanCaps[network]?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) {
        lines += "$iface has WORKING INTERNET: other apps on the phone may use it instead of " +
          "mobile data (this proxy still uses mobile data only). Remove its gateway/DNS; if the " +
          "router hands out IPv6, turn IPv6 off on the router."
        continue
      }
      val gateways = lp.routes.filter { it.isDefaultRoute && it.hasGateway() }.mapNotNull { it.gateway }
      val v4 = gateways.filterIsInstance<Inet4Address>().map { it.hostAddress }.distinct()
      val v6 = gateways.filterIsInstance<Inet6Address>().map { it.hostAddress }.distinct()
      if (v4.isNotEmpty()) {
        lines += "$iface has an IPv4 gateway (${v4.joinToString()}) but no working internet. " +
          "This is fine only if no device uses that address."
      }
      if (v6.isNotEmpty()) {
        lines += "$iface gets IPv6 from the router (gateway ${v6.joinToString()}). There is no " +
          "working internet through it now, but if the router gets IPv6 internet the phone will " +
          "use Wi-Fi. Safest: turn off IPv6 on the router."
      }
    }
    return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
  }

  private fun stopServer() {
    server?.stop()
    server = null
    serverKey = null
  }

  private fun setWaiting(message: String) {
    ProxyStatus.update {
      it.copy(listening = false, endpoints = emptyList(), activeConnections = 0, message = message)
    }
    goForeground(message)
  }

  /** True if [addr] lies within a subnet of any non-cellular network (Wi-Fi, Ethernet, …). */
  private fun isOnNonCellularSubnet(addr: InetAddress): Boolean {
    @Suppress("DEPRECATION")
    for (n in cm.allNetworks) {
      if (n == cellNetwork) continue
      val caps = cm.getNetworkCapabilities(n) ?: continue
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
      val lp = cm.getLinkProperties(n) ?: continue
      for (la in lp.linkAddresses) {
        if (Cidr(la.address, la.prefixLength).contains(addr)) return true
      }
    }
    return false
  }

  private fun stripScope(a: InetAddress): InetAddress =
    if (a is Inet6Address && a.scopeId != 0) InetAddress.getByAddress(a.address) else a

  // ------------------------------------------------------------------ foreground / power

  private fun acquireLocks() {
    val pm = getSystemService(PowerManager::class.java)
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MobileProxy:server").apply {
      setReferenceCounted(false)
      acquire()
    }
    // Keeps Wi-Fi out of power-save mode while the proxy runs (lower latency, fewer stalls).
    val wm = applicationContext.getSystemService(WifiManager::class.java)
    @Suppress("DEPRECATION")
    wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MobileProxy:wifi")?.apply {
      setReferenceCounted(false)
      acquire()
    }
  }

  private fun goForeground(text: String) {
    val notification = buildNotification(text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun createNotificationChannel() {
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
      NotificationChannel(CHANNEL_ID, "Proxy server", NotificationManager.IMPORTANCE_LOW)
    )
  }

  private fun buildNotification(text: String): Notification {
    val openApp = PendingIntent.getActivity(
      this, 0, Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val stop = PendingIntent.getService(
      this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    return Notification.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_sys_upload)
      .setContentTitle("SOCKS5 proxy (mobile data only)")
      .setContentText(text)
      .setContentIntent(openApp)
      .setOngoing(true)
      .addAction(Notification.Action.Builder(null, "Stop", stop).build())
      .build()
  }

  companion object {
    private const val CHANNEL_ID = "proxy"
    private const val NOTIFICATION_ID = 1
    private const val ACTION_START = "lt.mobileproxy.START"
    private const val ACTION_STOP = "lt.mobileproxy.STOP"

    fun start(context: Context) {
      context.startForegroundService(Intent(context, ProxyService::class.java).setAction(ACTION_START))
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, ProxyService::class.java))
    }
  }
}

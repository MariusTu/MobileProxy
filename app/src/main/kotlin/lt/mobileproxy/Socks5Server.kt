package lt.mobileproxy

import android.net.Network
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * SOCKS5 server (RFC 1928) with username/password authentication (RFC 1929).
 * Only the CONNECT command is supported.
 *
 * LAN-in, mobile-data-out design:
 *  - Listening sockets are bound only to the phone's address(es) on the local Wi-Fi/Ethernet LAN
 *    ([listenAddresses]); nothing listens on the mobile-data interface or on 0.0.0.0.
 *  - Every client is checked with [isAllowedClient] before any data is read.
 *  - Outgoing sockets are explicitly bound to the cellular [Network] (Network.bindSocket) and DNS
 *    names are resolved through the cellular network's DNS (Network.getAllByName).
 *  - Username/password ([requireAuth]) can only be off when an explicit client allow-list is set
 *    (enforced by the caller).
 */
class Socks5Server(
  private val network: Network,
  private val listenAddresses: List<InetAddress>,
  private val port: Int,
  private val requireAuth: Boolean,
  username: String,
  password: String,
  private val isAllowedClient: (InetAddress) -> Boolean,
  /** The phone's own addresses on the cellular network (never valid proxy destinations). */
  private val ownAddresses: () -> List<InetAddress>,
  /** Returns true if the address belongs to a subnet of a non-cellular network (e.g. Wi-Fi LAN). */
  private val isNonCellularSubnet: (InetAddress) -> Boolean,
  private val onConnectionCountChanged: (Int) -> Unit,
) {
  private val usernameBytes = username.toByteArray(Charsets.UTF_8)
  private val passwordBytes = password.toByteArray(Charsets.UTF_8)

  private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
    Thread(r, "socks5").apply { isDaemon = true }
  }
  private val serverSockets: MutableList<ServerSocket> = java.util.concurrent.CopyOnWriteArrayList()
  private val openSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
  private val activeClients = AtomicInteger()
  /** Serializes failed logins so password guessing is limited to ~1 attempt per second in total. */
  private val authFailureLock = Any()
  @Volatile private var running = false

  /** Binds one listener per LAN address; returns the "ip:port" endpoints. */
  @Throws(IOException::class)
  fun start(): List<String> {
    require(listenAddresses.isNotEmpty()) { "No LAN address to listen on" }
    running = true
    try {
      for (addr in listenAddresses) {
        val ss = ServerSocket()
        try {
          ss.reuseAddress = true
          ss.bind(InetSocketAddress(addr, port), BACKLOG)
        } catch (e: IOException) {
          ss.closeQuietly()
          throw IOException("Cannot listen on ${addr.hostAddress}:$port: ${e.message}", e)
        }
        serverSockets += ss
      }
    } catch (e: IOException) {
      stop()
      throw e
    }
    serverSockets.forEach { ss -> executor.execute { acceptLoop(ss) } }
    return listenAddresses.map { "${it.hostAddress}:$port" }
  }

  fun stop() {
    running = false
    serverSockets.forEach { it.closeQuietly() }
    serverSockets.clear()
    openSockets.forEach { it.closeQuietly() }
    openSockets.clear()
    executor.shutdownNow()
  }

  // ---------------------------------------------------------------- accept / admission

  private fun acceptLoop(ss: ServerSocket) {
    while (running) {
      val client = try {
        ss.accept()
      } catch (e: IOException) {
        // Normal when the Wi-Fi address goes away; the service restarts the server on the new one.
        if (running) ProxyStatus.log("Listener on ${ss.localSocketAddress} closed (${e.message})")
        break
      }
      if (!isAllowedClient(client.inetAddress)) {
        logRejected(client.inetAddress)
        client.closeQuietly()
        continue
      }
      if (activeClients.get() >= MAX_CLIENTS) {
        ProxyStatus.log("Rejected client: too many connections")
        client.closeQuietly()
        continue
      }
      try {
        executor.execute { handleClient(client) }
      } catch (e: Exception) {
        client.closeQuietly()
      }
    }
  }

  private val lastRejectLog = ConcurrentHashMap<InetAddress, Long>()

  /** Logs a refused client at most once per minute per address, so scans can't flood the log. */
  private fun logRejected(a: InetAddress) {
    val now = System.currentTimeMillis()
    val last = lastRejectLog[a]
    if (last != null && now - last < 60_000) return
    if (lastRejectLog.size > 1000) lastRejectLog.clear()
    lastRejectLog[a] = now
    ProxyStatus.log("Rejected client ${a.hostAddress} (not in allowed clients)")
  }

  // ---------------------------------------------------------------- SOCKS5 protocol

  private fun handleClient(client: Socket) {
    openSockets += client
    onConnectionCountChanged(activeClients.incrementAndGet())
    var remote: Socket? = null
    val clientAddr = client.inetAddress
    try {
      client.soTimeout = HANDSHAKE_TIMEOUT_MS
      client.tcpNoDelay = true
      val input = DataInputStream(BufferedInputStream(client.getInputStream()))
      val output = client.getOutputStream()

      // --- method negotiation
      if (input.readUnsignedByte() != 5) return
      val nMethods = input.readUnsignedByte()
      val methods = ByteArray(nMethods).also { input.readFully(it) }
      val offersNoAuth = methods.any { it.toInt() == METHOD_NO_AUTH }
      val offersUserPass = methods.any { it.toInt() == METHOD_USERPASS }

      if (!requireAuth && offersNoAuth) {
        // Auth disabled and the client supports it: no credentials exchanged.
        output.write(byteArrayOf(5, METHOD_NO_AUTH.toByte())); output.flush()
      } else if (offersUserPass) {
        output.write(byteArrayOf(5, METHOD_USERPASS.toByte())); output.flush()

        // --- RFC 1929 username/password
        if (input.readUnsignedByte() != 1) return
        val user = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        val pass = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        if (requireAuth) {
          // Evaluate both comparisons (constant time each) to avoid leaking which one failed.
          val userOk = MessageDigest.isEqual(user, usernameBytes)
          val passOk = MessageDigest.isEqual(pass, passwordBytes)
          if (!(userOk and passOk)) {
            ProxyStatus.log("Auth failed (wrong username or password)")
            // Global, serialized delay: at most ~1 guess per second no matter how many connections.
            synchronized(authFailureLock) { Thread.sleep(AUTH_FAIL_DELAY_MS) }
            output.write(byteArrayOf(1, 1)); output.flush()
            return
          }
        }
        // With auth disabled, a client that insists on sending credentials is accepted as is.
        output.write(byteArrayOf(1, 0)); output.flush()
      } else {
        output.write(byteArrayOf(5, 0xFF.toByte())); output.flush()
        ProxyStatus.log(
          if (requireAuth) "Rejected client: it does not support username/password auth"
          else "Rejected client: no supported authentication method offered"
        )
        return
      }

      // --- request
      if (input.readUnsignedByte() != 5) return
      val cmd = input.readUnsignedByte()
      input.readUnsignedByte() // RSV
      val atyp = input.readUnsignedByte()
      val (hostLabel, targets) = readDestination(input, atyp) ?: run {
        reply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED); return
      }
      val dstPort = input.readUnsignedShort()
      if (cmd != CMD_CONNECT) { reply(output, REP_COMMAND_NOT_SUPPORTED); return }
      // IPv4 only: IPv6 destinations are refused, so the public address seen upstream is always
      // the mobile network's IPv4 address.
      if (atyp == ATYP_IPV6) { reply(output, REP_ADDRESS_TYPE_NOT_SUPPORTED); return }

      val resolved = try {
        targets ?: network.getAllByName(hostLabel).toList() // DNS over the cellular network
      } catch (e: UnknownHostException) {
        reply(output, REP_HOST_UNREACHABLE); return
      }
      val ipv4 = resolved.filterIsInstance<Inet4Address>()
      if (ipv4.isEmpty()) {
        ProxyStatus.log("No IPv4 address for $hostLabel (IPv6 is not served)")
        reply(output, REP_HOST_UNREACHABLE); return
      }
      val permitted = ipv4.filterNot { isForbiddenDestination(it) }
      if (permitted.isEmpty()) {
        ProxyStatus.log("Blocked ${clientAddr.hostAddress} -> $hostLabel (local/private destination)")
        reply(output, REP_NOT_ALLOWED); return
      }

      // --- connect over mobile data only
      var lastError: IOException? = null
      for (target in permitted) {
        val s = Socket()
        try {
          network.bindSocket(s) // pins the socket to the cellular network
          openSockets += s
          s.connect(InetSocketAddress(target, dstPort), CONNECT_TIMEOUT_MS)
          remote = s
          break
        } catch (e: IOException) {
          lastError = e
          openSockets -= s
          s.closeQuietly()
        }
      }
      if (remote == null) {
        reply(output, replyCodeFor(lastError))
        return
      }
      remote.tcpNoDelay = true
      reply(output, REP_SUCCEEDED, remote.localAddress, remote.localPort)

      // --- relay
      client.soTimeout = 0
      client.keepAlive = true
      remote.keepAlive = true
      relay(client, input, output, remote)
    } catch (e: EOFException) {
      // client hung up during handshake
    } catch (e: SocketTimeoutException) {
      // handshake took too long
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (e: IOException) {
      if (running) ProxyStatus.log("Connection error (${clientAddr.hostAddress}): ${e.message}")
    } finally {
      remote?.let { openSockets -= it; it.closeQuietly() }
      openSockets -= client
      client.closeQuietly()
      onConnectionCountChanged(activeClients.decrementAndGet())
    }
  }

  /** Returns host label and, for literal addresses, the address (null = needs DNS). */
  private fun readDestination(input: DataInputStream, atyp: Int): Pair<String, List<InetAddress>?>? =
    when (atyp) {
      ATYP_IPV4 -> {
        val a = InetAddress.getByAddress(ByteArray(4).also { input.readFully(it) })
        a.hostAddress!! to listOf(a)
      }
      ATYP_IPV6 -> {
        val a = InetAddress.getByAddress(ByteArray(16).also { input.readFully(it) })
        a.hostAddress!! to listOf(a)
      }
      ATYP_DOMAIN -> {
        val name = String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) }, Charsets.US_ASCII)
        name to null
      }
      else -> null
    }

  /** Don't let proxy users reach the phone itself or private networks. */
  private fun isForbiddenDestination(a: InetAddress): Boolean {
    if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress ||
      a.isMulticastAddress || a.isSiteLocalAddress) return true
    if (a is Inet6Address && (a.address[0].toInt() and 0xFE) == 0xFC) return true // fc00::/7 ULA
    if (ownAddresses().contains(a)) return true
    if (isNonCellularSubnet(a)) return true
    return false
  }

  private fun relay(client: Socket, clientIn: InputStream, clientOut: OutputStream, remote: Socket) {
    val remoteIn = remote.getInputStream()
    val remoteOut = remote.getOutputStream()
    val downstream = executor.submit {
      try {
        pipe(remoteIn, clientOut)
        runCatching { client.shutdownOutput() }
      } catch (e: IOException) {
        client.closeQuietly(); remote.closeQuietly()
      }
    }
    try {
      pipe(clientIn, remoteOut)
      runCatching { remote.shutdownOutput() }
    } catch (e: IOException) {
      client.closeQuietly(); remote.closeQuietly()
    }
    try { downstream.get() } catch (_: Exception) {}
  }

  private fun pipe(from: InputStream, to: OutputStream) {
    val buf = ByteArray(BUFFER_SIZE)
    while (true) {
      val n = from.read(buf)
      if (n < 0) return
      to.write(buf, 0, n)
      to.flush()
    }
  }

  private fun reply(out: OutputStream, code: Int, bindAddr: InetAddress? = null, bindPort: Int = 0) {
    val addr = bindAddr ?: InetAddress.getByAddress(ByteArray(4))
    val atyp = if (addr is Inet4Address) ATYP_IPV4 else ATYP_IPV6
    val msg = ByteArray(4 + addr.address.size + 2)
    msg[0] = 5; msg[1] = code.toByte(); msg[2] = 0; msg[3] = atyp.toByte()
    System.arraycopy(addr.address, 0, msg, 4, addr.address.size)
    msg[msg.size - 2] = (bindPort shr 8).toByte()
    msg[msg.size - 1] = bindPort.toByte()
    out.write(msg)
    out.flush()
  }

  private fun replyCodeFor(e: IOException?): Int = when (e) {
    is ConnectException -> REP_CONNECTION_REFUSED
    is NoRouteToHostException -> REP_HOST_UNREACHABLE
    is SocketTimeoutException -> REP_TTL_EXPIRED
    is UnknownHostException -> REP_HOST_UNREACHABLE
    else -> REP_GENERAL_FAILURE
  }

  companion object {
    private const val BACKLOG = 64
    private const val MAX_CLIENTS = 256
    private const val BUFFER_SIZE = 64 * 1024
    private const val HANDSHAKE_TIMEOUT_MS = 15_000
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val AUTH_FAIL_DELAY_MS = 1_000L

    private const val METHOD_NO_AUTH = 0x00
    private const val METHOD_USERPASS = 0x02
    private const val CMD_CONNECT = 0x01
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04

    private const val REP_SUCCEEDED = 0x00
    private const val REP_GENERAL_FAILURE = 0x01
    private const val REP_NOT_ALLOWED = 0x02
    private const val REP_HOST_UNREACHABLE = 0x04
    private const val REP_CONNECTION_REFUSED = 0x05
    private const val REP_TTL_EXPIRED = 0x06
    private const val REP_COMMAND_NOT_SUPPORTED = 0x07
    private const val REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08
  }
}

internal fun java.io.Closeable.closeQuietly() {
  try { close() } catch (_: Exception) {}
}

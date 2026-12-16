package lt.mobileproxy

import java.net.InetAddress

/** An IP network such as 203.0.113.0/24 or 2001:db8::/32 (a bare address is a /32 or /128). */
class Cidr(address: InetAddress, prefixLength: Int) {
  private val network: ByteArray = address.address
  private val prefix: Int = prefixLength.coerceIn(0, network.size * 8)

  fun contains(candidate: InetAddress): Boolean {
    val bytes = candidate.address
    if (bytes.size != network.size) return false
    var bits = prefix
    var i = 0
    while (bits > 0) {
      val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
      if ((bytes[i].toInt() and mask) != (network[i].toInt() and mask)) return false
      bits -= 8
      i++
    }
    return true
  }

  override fun toString(): String =
    "${InetAddress.getByAddress(network).hostAddress}/$prefix"

  companion object {
    private val LITERAL = Regex("^[0-9a-fA-F:.]+$")

    /**
     * Parses a numeric address or CIDR. Only numeric literals are accepted, so this never
     * triggers a DNS lookup.
     */
    fun parse(text: String): Cidr {
      val trimmed = text.trim()
      val slash = trimmed.indexOf('/')
      val addrText = if (slash >= 0) trimmed.substring(0, slash) else trimmed
      require(addrText.isNotEmpty() && LITERAL.matches(addrText)) { "Not an IP address: $text" }
      require(addrText.contains(':') || addrText.count { it == '.' } == 3) { "Not an IP address: $text" }
      val addr = InetAddress.getByName(addrText)
      val maxBits = addr.address.size * 8
      val prefix = if (slash >= 0) {
        trimmed.substring(slash + 1).toIntOrNull()?.takeIf { it in 0..maxBits }
          ?: throw IllegalArgumentException("Bad prefix length in: $text")
      } else maxBits
      return Cidr(addr, prefix)
    }

    /** Parses a comma / whitespace / newline separated list. Empty input gives an empty list. */
    fun parseList(text: String): List<Cidr> =
      text.split(',', ' ', '\n', '\t', ';').filter { it.isNotBlank() }.map { parse(it) }
  }
}

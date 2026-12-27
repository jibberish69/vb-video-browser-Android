package app.videobrowser.desk.background

import app.videobrowser.desk.DeskFiles
import app.videobrowser.player.desk.DeskMath
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path

/**
 * 🏠 Which network this PC is on (ROADMAP-5 §1.7): the default gateway's MAC address and the
 * adapter's network (its IPv4 subnet, e.g. `192.168.1.0/24`). VB Desk records it when it last
 * reached the phone, and looks for the phone in the background **only while the PC is on that
 * same network**. On any other (a café, a hotel) it sends nothing at all: "Away from home".
 *
 * Reading it sends nothing: the gateway comes from the PC's own route and neighbour tables, and
 * the adapter from a UDP socket that is only connected (no packet goes out).
 */
data class NetworkId(
    /** The default gateway's MAC, lower case, `aa:bb:cc:dd:ee:ff`. */
    val gatewayMac: String,
    /** The subnet of the adapter the default route goes out of, `a.b.c.0/prefix`. */
    val network: String,
    /** This PC's own IPv4 address on that adapter (not part of the identity; for the sweep). */
    val localAddress: String = "",
    /** The adapter's prefix length (for the sweep: only a /24 or smaller is swept). */
    val prefix: Int = 0,
) {
    /** The same home network: the same gateway (by MAC) and the same subnet. */
    fun sameNetworkAs(other: NetworkId): Boolean =
        gatewayMac.isNotEmpty() && gatewayMac.equals(other.gatewayMac, ignoreCase = true) && network == other.network

    /** How this PC tells where it is now. */
    fun interface Platform {
        /** The network now, or null when it can't be told (no gateway, no Wi-Fi, a platform this doesn't know). */
        fun current(): NetworkId?
    }

    companion object {
        private val MAC = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

        fun normalMac(s: String): String? = s.trim().lowercase().replace('-', ':').takeIf { MAC.matches(it) && it != "00:00:00:00:00:00" && it != "ff:ff:ff:ff:ff:ff" }

        /** `a.b.c.d` with [prefix] bits kept, as `a.b.c.0/24`. */
        fun subnet(address: ByteArray, prefix: Int): String {
            require(address.size == 4 && prefix in 0..32)
            val v = address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            val mask = if (prefix == 0) 0L else (0xffffffffL shl (32 - prefix)) and 0xffffffffL
            val n = v and mask
            return "${(n shr 24) and 0xff}.${(n shr 16) and 0xff}.${(n shr 8) and 0xff}.${n and 0xff}/$prefix"
        }

        /** The platform for this PC: Windows through JNA, Linux from /proc, nothing elsewhere. */
        fun forThisPc(): Platform = when {
            DeskFiles.isWindows -> Platform { runCatching { WindowsNet.current() }.getOrNull() }
            Files.isReadable(Path.of("/proc/net/route")) -> Platform { runCatching { LinuxNet.current() }.getOrNull() }
            else -> Platform { null }
        }

        /**
         * This PC's address and prefix on the adapter that would reach [gateway], without sending
         * anything (a UDP socket only connected). Null when it isn't a private IPv4 address.
         */
        internal fun adapterFor(gateway: InetAddress): Pair<Inet4Address, Int>? {
            val local = DatagramSocket().use { s -> s.connect(gateway, 9); s.localAddress } as? Inet4Address ?: return null
            if (!DeskMath.bindable(local)) return null
            val nif = NetworkInterface.getByInetAddress(local) ?: return null
            val prefix = nif.interfaceAddresses.firstOrNull { it.address == local }?.networkPrefixLength?.toInt() ?: return null
            return local to prefix
        }

        internal fun from(gateway: InetAddress, mac: String?): NetworkId? {
            val m = mac?.let(::normalMac) ?: return null
            val (local, prefix) = adapterFor(gateway) ?: return null
            return NetworkId(m, subnet(local.address, prefix), local.hostAddress, prefix)
        }
    }
}

/** Linux (a development PC): `/proc/net/route` for the default gateway, `/proc/net/arp` for its MAC. */
internal object LinuxNet {
    fun current(): NetworkId? {
        val gw = defaultGateway(Files.readAllLines(Path.of("/proc/net/route"))) ?: return null
        val mac = macOf(gw, Files.readAllLines(Path.of("/proc/net/arp")))
        return NetworkId.from(InetAddress.getByName(gw), mac)
    }

    /** The default route's gateway in a `/proc/net/route` table (little-endian hex), as `a.b.c.d`. */
    fun defaultGateway(lines: List<String>): String? {
        for (l in lines.drop(1)) {
            val f = l.trim().split(Regex("\\s+"))
            if (f.size < 4 || f[1] != "00000000") continue
            val flags = f[3].toIntOrNull(16) ?: continue
            if (flags and 0x2 == 0) continue // RTF_GATEWAY
            val g = f[2].toLongOrNull(16) ?: continue
            return "${g and 0xff}.${(g shr 8) and 0xff}.${(g shr 16) and 0xff}.${(g shr 24) and 0xff}"
        }
        return null
    }

    /** [ip]'s MAC in a `/proc/net/arp` table. */
    fun macOf(ip: String, lines: List<String>): String? =
        lines.drop(1).map { it.trim().split(Regex("\\s+")) }.firstOrNull { it.size >= 4 && it[0] == ip }?.get(3)?.let(NetworkId::normalMac)
}

/**
 * Windows: `GetBestRoute` (iphlpapi) for the default route's next hop, then `GetIpNetTable` for
 * that address's MAC. Both read tables the PC already has and send nothing. Plain structures of
 * DWORDs, so the JNA mapping is small.
 */
internal object WindowsNet {
    interface IpHlp : com.sun.jna.Library {
        fun GetBestRoute(dwDestAddr: Int, dwSourceAddr: Int, pBestRoute: com.sun.jna.Memory): Int
        fun GetIpNetTable(pIpNetTable: com.sun.jna.Memory?, pdwSize: com.sun.jna.ptr.IntByReference, bOrder: Boolean): Int
    }

    private val lib: IpHlp by lazy { com.sun.jna.Native.load("iphlpapi", IpHlp::class.java) }

    fun current(): NetworkId? {
        // MIB_IPFORWARDROW: 14 DWORDs; dwForwardNextHop is the 4th. Addresses in network order.
        val row = com.sun.jna.Memory(14 * 4L)
        if (lib.GetBestRoute(0, 0, row) != 0) return null
        val hop = row.getInt(3 * 4L)
        if (hop == 0) return null
        val gw = InetAddress.getByAddress(intToBytes(hop))
        return NetworkId.from(gw, macOf(hop))
    }

    /** MIB_IPNETTABLE: dwNumEntries, then rows of dwIndex, dwPhysAddrLen, bPhysAddr[8], dwAddr, dwType (24 bytes). */
    private fun macOf(addr: Int): String? {
        val size = com.sun.jna.ptr.IntByReference(0)
        lib.GetIpNetTable(null, size, false)
        if (size.value <= 0 || size.value > 4 * 1024 * 1024) return null
        val mem = com.sun.jna.Memory(size.value.toLong())
        if (lib.GetIpNetTable(mem, size, false) != 0) return null
        val n = mem.getInt(0)
        for (i in 0 until n) {
            val base = 4L + i * 24L
            if (base + 24 > size.value) break
            val len = mem.getInt(base + 4)
            val a = mem.getInt(base + 16)
            if (a != addr || len != 6) continue
            val mac = mem.getByteArray(base + 8, 6)
            return mac.joinToString(":") { "%02x".format(it.toInt() and 0xff) }
        }
        return null
    }

    /** A DWORD holding an IPv4 address in network order, read as a little-endian int on x64. */
    fun intToBytes(v: Int): ByteArray = byteArrayOf((v and 0xff).toByte(), ((v shr 8) and 0xff).toByte(), ((v shr 16) and 0xff).toByte(), ((v shr 24) and 0xff).toByte())
}

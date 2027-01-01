package app.videobrowser.desk.background

import app.videobrowser.desk.Sealer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** 🏠 Telling the home network apart, and the tray and window rules. */
class NetworkIdTest {
    @Test fun `the default gateway and its MAC come from the route and neighbour tables`() {
        val route = listOf(
            "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT",
            "wlan0\t0001A8C0\t00000000\t0001\t0\t0\t600\t00FFFFFF\t0\t0\t0",
            "wlan0\t00000000\t0101A8C0\t0003\t0\t0\t600\t00000000\t0\t0\t0",
        )
        assertEquals("192.168.1.1", LinuxNet.defaultGateway(route))
        assertNull(LinuxNet.defaultGateway(route.take(2)))
        // A default route without the gateway flag isn't one through a gateway.
        assertNull(LinuxNet.defaultGateway(listOf("h", "tun0\t00000000\t00000000\t0001\t0\t0\t0\t00000000\t0\t0\t0")))
        val arp = listOf(
            "IP address       HW type     Flags       HW address            Mask     Device",
            "192.168.1.7      0x1         0x2         10:20:30:40:50:60     *        wlan0",
            "192.168.1.1      0x1         0x2         A4:2B:B0:11:22:33     *        wlan0",
        )
        assertEquals("a4:2b:b0:11:22:33", LinuxNet.macOf("192.168.1.1", arp))
        assertNull(LinuxNet.macOf("192.168.1.9", arp))
    }

    @Test fun `MACs and subnets are normalised`() {
        assertEquals("a4:2b:b0:11:22:33", NetworkId.normalMac("A4-2B-B0-11-22-33"))
        assertNull(NetworkId.normalMac("00:00:00:00:00:00"))
        assertNull(NetworkId.normalMac("ff:ff:ff:ff:ff:ff"))
        assertNull(NetworkId.normalMac("a4:2b:b0:11:22"))
        assertEquals("192.168.1.0/24", NetworkId.subnet(byteArrayOf(192.toByte(), 168.toByte(), 1, 77), 24))
        assertEquals("10.20.0.0/16", NetworkId.subnet(byteArrayOf(10, 20, 30, 40), 16))
        assertEquals("192.168.1.64/26", NetworkId.subnet(byteArrayOf(192.toByte(), 168.toByte(), 1, 77), 26))
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 1), WindowsNet.intToBytes(0x0101A8C0))
    }

    @Test fun `the same network needs the same gateway and subnet`() {
        val home = NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24)
        assertTrue(home.sameNetworkAs(home.copy(localAddress = "192.168.1.11")))
        // Another router with the same addresses (a café using 192.168.1.x too).
        assertFalse(home.sameNetworkAs(home.copy(gatewayMac = "aa:bb:cc:dd:ee:02")))
        assertFalse(home.sameNetworkAs(home.copy(network = "192.168.0.0/24")))
        assertFalse(NetworkId("", "x").sameNetworkAs(NetworkId("", "x")))
    }

    @Test fun `the home network is kept sealed, per phone, and only its gateway and subnet`() {
        val dir = Files.createTempDirectory("vbdesk-home")
        try {
            val xor = object : Sealer {
                override val suffix = ".dpapi"
                override fun seal(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0x33).toByte() }
                override fun open(sealed: ByteArray) = seal(sealed)
            }
            HomeNetwork(dir, xor).set("fpA", NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24", "192.168.1.10", 24))
            val raw = String(Files.readAllBytes(dir.resolve("home-network.json.dpapi")), Charsets.ISO_8859_1)
            assertFalse(raw.contains("aa:bb") || raw.contains("192.168"))
            val back = HomeNetwork(dir, xor)
            assertEquals(NetworkId("aa:bb:cc:dd:ee:01", "192.168.1.0/24"), back.get("fpA"))
            assertNull(back.get("fpB"))
            back.forget("fpA")
            assertNull(HomeNetwork(dir, xor).get("fpA"))
            // A sealer that doesn't work keeps it in memory only.
            val broken = HomeNetwork(dir, Sealer.Unavailable("test"))
            broken.set("fpC", NetworkId("aa:bb:cc:dd:ee:01", "n"))
            assertEquals("n", broken.get("fpC")!!.network)
            assertFalse(Files.list(dir).anyMatch { it.fileName.toString().contains("fpC") })
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun `closing hides to the tray only when it may keep running there`() {
        val on = BackgroundSettings.Values(keepInTray = true)
        val off = BackgroundSettings.Values()
        assertEquals(TrayRules.Close.HIDE, TrayRules.onClose(on, traySupported = true))
        assertEquals(TrayRules.Close.QUIT, TrayRules.onClose(on, traySupported = false))
        assertEquals(TrayRules.Close.QUIT, TrayRules.onClose(off, traySupported = true))
        assertTrue(TrayRules.startHidden(arrayOf("--background"), on, true))
        assertFalse(TrayRules.startHidden(arrayOf("--background"), off, true))
        assertFalse(TrayRules.startHidden(emptyArray(), on, true))
        assertFalse(TrayRules.startHidden(arrayOf("--background"), on, false))
        assertTrue(TrayRules.showTray(on, true))
        assertFalse(TrayRules.showTray(off, true))
        assertEquals("VB Desk", TrayRules.tooltip(""))
        assertEquals("VB Desk: Away from home", TrayRules.tooltip(Background.Status.AWAY.text))
    }

    @Test fun `background settings are off by default and kept`() {
        val dir = Files.createTempDirectory("vbdesk-set")
        try {
            assertEquals(BackgroundSettings.Values(false, false), BackgroundSettings(dir).values)
            BackgroundSettings(dir).update { it.copy(keepInTray = true) }
            assertEquals(BackgroundSettings.Values(true, false), BackgroundSettings(dir).values)
            Files.writeString(dir.resolve(BackgroundSettings.FILE), "not json")
            assertEquals(BackgroundSettings.Values(), BackgroundSettings(dir).values)
            assertEquals(BackgroundSettings.Values(), BackgroundSettings(null).values)
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun `this PC's own network can be read here without sending anything`() {
        // Runs on whatever the build host has; it only has to answer (null is fine) and never throw.
        runCatching { NetworkId.forThisPc().current() }.getOrThrow()
    }
}

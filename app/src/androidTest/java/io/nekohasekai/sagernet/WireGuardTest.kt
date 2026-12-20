package io.nekohasekai.sagernet

import android.util.Base64
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxOutboundWireguardBean
import io.nekohasekai.sagernet.group.RawUpdater
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WireGuardTest {
    private fun profile(params: String = ""): String {
        val dummy = Base64.encodeToString(ByteArray(32) { 42 }, Base64.NO_WRAP)
        return """
            [Interface]
            PrivateKey = $dummy
            Address = 192.0.2.2/32
            DNS = 192.0.2.3
            $params
            [Peer]
            Endpoint = [2001:db8::1]:12345
            PublicKey = $dummy
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()
    }

    @Test fun roundTrip() {
        val bean = RawUpdater.parseWireGuard(profile("Jc=2\nJmin=4\nJmax=64\nH1=4294967295")).single()
        val copy = bean.clone()
        assertTrue(bean == copy)
        assertEquals("192.0.2.3", copy.importedDns)
        val out = buildSingBoxOutboundWireguardBean(copy)
        assertEquals("amneziawg", out.type)
        assertEquals("2001:db8::1", out.server)
        assertEquals("4294967295", out.awg["h1"])
        assertEquals(listOf("0.0.0.0/0", "::/0"), out.allowed_ips)
        assertEquals(25, out.keepalive)
    }

    @Test fun extendedProfiles() = runBlocking {
        for (fields in listOf(
            mapOf("I1" to "<b 0x01>", "I2" to "<r 10><rd 4><rc 3><t>"),
            mapOf("S3" to "5", "S4" to "9", "H1" to "100-199", "H2" to "200-299",
                "H3" to "300-399", "H4" to "400-4294967295", "I3" to "<t>",
                "I4" to "<r 1280>", "I5" to "<b 0xAA> <rd 4>")
        )) {
            val text = profile(fields.entries.joinToString("\n") { "${it.key} = ${it.value}" })
            val bean = RawUpdater.parseRaw(text, "sample.conf.txt")!!.single() as WireGuardBean
            assertEquals("sample", bean.name)
            val out = buildSingBoxOutboundWireguardBean(bean.clone())
            assertEquals("amneziawg", out.type)
            assertEquals(fields.mapKeys { it.key.lowercase() }, out.awg)
        }
    }

    @Test fun rejectsInvalidParameters() {
        for (params in listOf("I1=<b 0x0>", "I1=<r 1277><t>", "I2=<t>extra", "I6=<t>",
            "S5=1", "H1=800-799", "H1=50-60\nH2=60-70", "Jc=2\nUnknownField=1",
            "ContentPaddingAddition=1", "H1=4-10", "H2=4294967296", "Jc=-1", "S3=1\nS3=2",
            "Jc=1\nJmin=100\nJmax=10", "H1=77\nH2=77", "Jc=4\njc=5")) {
            assertThrows(params, IllegalStateException::class.java) { RawUpdater.parseWireGuard(profile(params)) }
        }
        for ((index, conf) in listOf(profile("S4=2") + "\n[Peer]\nEndpoint=localhost:80",
            profile("S4=2") + "\nEndpoint=localhost:80", profile() + "\nI1=<t>",
            profile() + "\n[Interface]\nI1=<t>").withIndex()) {
            assertThrows("case $index", IllegalStateException::class.java) { RawUpdater.parseWireGuard(conf) }
        }
    }

    @Test fun standardAndLegacy() {
        val second = profile().substringAfter("[Peer]").replace(":12345", ":12346")
        val peers = RawUpdater.parseWireGuard(profile() + "\n[Peer]$second")
        assertEquals(listOf(12345, 12346), peers.map { it.serverPort })
        val current = RawUpdater.parseWireGuard(profile()).single().clone()
        assertEquals("wireguard", buildSingBoxOutboundWireguardBean(current).type)
        val old = ByteBufferOutput(512).apply {
            writeInt(2)
            writeString(current.serverAddress)
            writeInt(current.serverPort)
            writeString(current.localAddress)
            writeString(current.privateKey)
            writeString(current.peerPublicKey)
            writeString("")
            writeInt(1380)
            writeString("1,2,3")
            writeInt(1)
            writeString("legacy")
            writeString("")
            writeString("")
        }
        val bean = WireGuardBean().apply { deserializeFromBuffer(ByteBufferInput(old.toBytes())) }
        assertEquals("legacy", bean.name)
        assertEquals(1380, bean.mtu)
        assertEquals("1,2,3", bean.reserved)
        val out = buildSingBoxOutboundWireguardBean(bean)
        assertEquals("wireguard", out.type)
        assertNull(out.awg)
    }
}

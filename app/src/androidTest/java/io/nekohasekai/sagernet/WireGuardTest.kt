package io.nekohasekai.sagernet

import android.util.Base64
import com.esotericsoftware.kryo.io.ByteBufferInput
import com.esotericsoftware.kryo.io.ByteBufferOutput
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxOutboundWireguardBean
import io.nekohasekai.sagernet.group.RawUpdater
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

    @Test fun rejectsInvalidParameters() {
        for (params in listOf("I1=<b 0x01>", "S3=5", "H1=4-10", "H2=4294967296", "Jc=-1",
            "Jc=1\nJmin=100\nJmax=10", "H1=77\nH2=77", "Jc=4\njc=5")) {
            assertThrows(params, IllegalStateException::class.java) { RawUpdater.parseWireGuard(profile(params)) }
        }
    }

    @Test fun standardAndLegacy() {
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

package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.*
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.*

class ProfileDnsTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test fun addressValidation() {
        for (address in listOf("192.0.2.1", "2001:db8::1", "tcp://[::1]:5353", "tls://dns.example",
            "udp://127.0.0.1:53") + ProfileDns.providers.keys) {
            assertTrue(address, ProfileDns.validAddress(address))
        }
        for (address in listOf("", "no address", "127.0.0.999", "192.0.2.1\n192.0.2.2", ":::",
            "tls://", "udp://192.0.2.1:0", "tcp://[::1]:65536", "https://user@dns.example",
            "tls://dns.example/path", "http://dns.example", "https://999.2.3.4/dns-query",
            "::1]/extra", "fd00::1]@dns.example/path", "::1%lo", "[::1]", "::1::2",
            "192.000.2.1", "https://${"a".repeat(64)}.example/dns-query")) {
            assertFalse(address, ProfileDns.validAddress(address))
        }
    }

    @Test fun inheritAndImport() {
        val p = ProxyEntity(wgBean = WireGuardBean().apply { importedDns = "search.test, fd00::1, 192.0.2.1" })
        assertEquals(listOf("192.0.2.2"), ProfileDns.resolve(p.remoteDns, "# comment\n 192.0.2.2 ", p))
        assertEquals(listOf("udp://[fd00::1]"), ProfileDns.resolve(ProfileDns.IMPORTED, "", p))
        assertEquals(listOf("local"), ProfileDns.resolve(ProfileDns.SYSTEM, "", p))
        assertThrows(IllegalArgumentException::class.java) { ProfileDns.resolve(ProfileDns.IMPORTED, "", ProxyEntity()) }
        assertThrows(IllegalArgumentException::class.java) { ProfileDns.resolve("invalid", "", p) }
    }

    @Test fun profileSerialization() {
        val bean = SOCKSBean().apply { initializeDefaultValues() }
        val entity = ProxyEntity(id = 42, socksBean = bean, tx = 123, rx = 456)
        // v0 ended at the dirty flag. Each empty Kryo string takes one byte.
        val bytes = KryoConverters.serialize(entity)
        val legacy = bytes.copyOf(bytes.size - 2).apply { fill(0, 0, 4) }
        entity.remoteDns = "tls://dns.example"
        entity.directDns = ProfileDns.SYSTEM
        val restored = KryoConverters.deserialize(ProxyEntity(), KryoConverters.serialize(entity))
        assertEquals(entity.remoteDns, restored.remoteDns)
        assertEquals(entity.directDns, restored.directDns)
        KryoConverters.deserialize(restored, legacy)
        assertEquals(ProfileDns.INHERIT, restored.remoteDns)
        assertEquals(ProfileDns.INHERIT, restored.directDns)
        assertEquals(123L, restored.tx)
        assertEquals(456L, restored.rx)
    }

    @Test fun systemDnsAlwaysDirect() {
        val servers = config(1080, ProfileDns.SYSTEM, ProfileDns.SYSTEM).getJSONObject("dns").getJSONArray("servers")
        for (tag in listOf("dns-remote", "dns-direct")) {
            val server = (0 until servers.length()).map { servers.getJSONObject(it) }.single { it.getString("tag") == tag }
            assertEquals("local", server.getString("address"))
            assertEquals("direct", server.getString("detour"))
        }
    }

    private fun config(port: Int, remote: String, direct: String): JSONObject {
        val bean = SOCKSBean().apply {
            serverAddress = "127.0.0.1"
            serverPort = port
            initializeDefaultValues()
        }
        return JSONObject(buildConfig(ProxyEntity(id = -1, groupId = -1, socksBean = bean,
            remoteDns = remote, directDns = direct)).config)
    }

    @Test fun remoteAndDirectQueries() {
        ServerSocket(0, 1, loopback).use { socks ->
            ServerSocket(0, 1, loopback).use { direct ->
                val options = config(socks.localPort, "tcp://192.0.2.53:5353", "tcp://127.0.0.1:${direct.localPort}")
                // Use only a loopback DNS listener, never start a TUN or management API.
                val port = DatagramSocket(0, loopback).use { it.localPort }
                val inbound = JSONObject().put("type", "direct").put("listen", "127.0.0.1")
                    .put("listen_port", port).put("network", "udp").put("override_port", 53)
                options.put("inbounds", JSONArray().put(inbound)).remove("experimental")
                options.put("route", JSONObject().put("rules", JSONArray().put(JSONObject().put("action", "hijack-dns"))))
                val dns = options.getJSONObject("dns")
                dns.put("rules", JSONArray().put(JSONObject().put("domain", "direct.test").put("server", "dns-direct")))
                val box = Libcore.newSingBoxInstance(options.toString(), LocalResolverImpl)
                try {
                    box.start()
                    query(port, "direct", direct, false)
                    query(port, "remote", socks, true)
                } finally {
                    box.close()
                }
            }
        }
    }

    private fun query(port: Int, label: String, listener: ServerSocket, proxy: Boolean) {
        val question = byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 6) +
            label.toByteArray() + byteArrayOf(4) + "test".toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        DatagramSocket(0, loopback).use { client ->
            client.soTimeout = 4000
            client.send(DatagramPacket(question, question.size, loopback, port))
            listener.soTimeout = 4000
            listener.accept().use { connection ->
                connection.soTimeout = 4000
                val input = DataInputStream(connection.getInputStream())
                val output = DataOutputStream(connection.getOutputStream())
                if (proxy) {
                    assertEquals(5, input.readUnsignedByte())
                    input.readFully(ByteArray(input.readUnsignedByte()))
                    output.write(byteArrayOf(5, 0))
                    val request = ByteArray(10).also(input::readFully)
                    assertArrayEquals(byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, 53, 20, 233.toByte()), request)
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 53))
                }
                val packet = ByteArray(input.readUnsignedShort()).also(input::readFully)
                assertArrayEquals(question.copyOfRange(12, question.size), packet.copyOfRange(12, question.size))
                packet[2] = 0x81.toByte()
                packet[3] = 0x83.toByte() // NXDOMAIN
                output.writeShort(packet.size)
                output.write(packet)
                val reply = DatagramPacket(ByteArray(512), 512)
                client.receive(reply)
                assertEquals(3, reply.data[3].toInt() and 15)
                assertArrayEquals(question.take(2).toByteArray(), reply.data.copyOf(2))
            }
        }
    }
}

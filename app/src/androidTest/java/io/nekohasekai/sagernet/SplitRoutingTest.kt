package io.nekohasekai.sagernet

import androidx.test.platform.app.InstrumentationRegistry
import io.nekohasekai.sagernet.database.AppRoutes
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.fmt.ProfileDns
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.utils.PackageCache
import kotlinx.coroutines.runBlocking
import libcore.BoxPlatformInterface
import libcore.Libcore
import libcore.NB4AInterface
import moe.matsuri.nb4a.NativeInterface
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.checkEmpty
import moe.matsuri.nb4a.net.LocalResolverImpl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SplitRoutingTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val rulesDao = SagerDatabase.rulesDao

    private val appPackage = BuildConfig.APPLICATION_ID
    private val shellPackage = "com.android.shell"

    /**
     * sing-box asks the Android platform for the owner of each accepted socket.
     * Loopback sockets have no owner UID in the platform, so the test replaces
     * the platform interface and maps client source ports to real package UIDs.
     */
    private class TestPlatformInterface : BoxPlatformInterface, NB4AInterface {
        private val delegate = NativeInterface()
        val owners = ConcurrentHashMap<Int, Int>()

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): Int = owners[sourcePort] ?: -1

        override fun packageNameByUid(uid: Int): String = delegate.packageNameByUid(uid)

        override fun uidByPackageName(packageName: String): Int = delegate.uidByPackageName(packageName)

        override fun useProcFS(): Boolean = false

        override fun autoDetectInterfaceControl(fd: Int) = delegate.autoDetectInterfaceControl(fd)

        override fun openTun(singTunOptionsJson: String, tunPlatformOptionsJson: String): Long {
            throw IllegalStateException("TUN is not used by split routing tests")
        }

        override fun wifiState(): String = delegate.wifiState()

        override fun useOfficialAssets(): Boolean = delegate.useOfficialAssets()

        override fun selector_OnProxySelected(selectorTag: String, tag: String) =
            delegate.selector_OnProxySelected(selectorTag, tag)
    }

    private class StoreSnapshot {
        private val serviceMode = DataStore.serviceMode
        private val enableFakeDns = DataStore.enableFakeDns
        private val enableDnsRouting = DataStore.enableDnsRouting
        private val enableClashAPI = DataStore.enableClashAPI
        private val trafficSniffing = DataStore.trafficSniffing
        private val bypassLanInCore = DataStore.bypassLanInCore
        private val globalCustomConfig = DataStore.globalCustomConfig
        private val logLevel = DataStore.logLevel
        private val ipv6Mode = DataStore.ipv6Mode
        private val allowAccess = DataStore.allowAccess
        private val resolveDestination = DataStore.resolveDestination

        fun restore() {
            DataStore.serviceMode = serviceMode
            DataStore.enableFakeDns = enableFakeDns
            DataStore.enableDnsRouting = enableDnsRouting
            DataStore.enableClashAPI = enableClashAPI
            DataStore.trafficSniffing = trafficSniffing
            DataStore.bypassLanInCore = bypassLanInCore
            DataStore.globalCustomConfig = globalCustomConfig
            DataStore.logLevel = logLevel
            DataStore.ipv6Mode = ipv6Mode
            DataStore.allowAccess = allowAccess
            DataStore.resolveDestination = resolveDestination
        }
    }

    private fun configureForTest() {
        DataStore.serviceMode = Key.MODE_VPN
        DataStore.enableFakeDns = false
        DataStore.enableDnsRouting = false
        DataStore.enableClashAPI = false
        DataStore.trafficSniffing = 0
        DataStore.bypassLanInCore = false
        DataStore.globalCustomConfig = ""
        DataStore.logLevel = 2
        DataStore.ipv6Mode = IPv6Mode.DISABLE
        DataStore.allowAccess = false
        DataStore.resolveDestination = false
    }

    private fun runScenario(block: suspend (MutableList<Long>) -> Unit) {
        val savedRules = rulesDao.allRules()
        val snapshot = StoreSnapshot()
        val profiles = mutableListOf<Long>()
        try {
            configureForTest()
            rulesDao.reset()
            runBlocking { block(profiles) }
        } finally {
            rulesDao.reset()
            if (savedRules.isNotEmpty()) rulesDao.insert(savedRules)
            profiles.forEach { SagerDatabase.proxyDao.deleteById(it) }
            snapshot.restore()
        }
    }

    private suspend fun createProxy(profiles: MutableList<Long>, port: Int, name: String): ProxyEntity {
        val bean = SOCKSBean().apply {
            serverAddress = "127.0.0.1"
            serverPort = port
            this.name = name
            initializeDefaultValues()
        }
        val profile = ProfileManager.createProfile(-1, bean, ProfileDns.SYSTEM, ProfileDns.SYSTEM)
        profiles += profile.id
        return profile
    }

    private fun buildTestConfig(main: ProxyEntity, mixedPort: Int): JSONObject {
        val options = JSONObject(buildConfig(main).config)
        options.remove("experimental")
        options.put("inbounds", JSONArray().put(JSONObject()
            .put("type", "mixed")
            .put("tag", "mixed-in")
            .put("listen", "127.0.0.1")
            .put("listen_port", mixedPort)
            .put("sniff", false)))
        options.getJSONObject("route").put("auto_detect_interface", false)
        return options
    }

    private fun withBox(main: ProxyEntity, block: (Int) -> Unit) {
        val mixedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        val options = buildTestConfig(main, mixedPort)
        val box = Libcore.newSingBoxInstance(options.toString(), LocalResolverImpl)
        try {
            box.start()
            block(mixedPort)
        } finally {
            box.close()
        }
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }

    private fun JSONArray.ints(): List<Int> = (0 until length()).map { getInt(it) }

    private fun JSONObject.hasStrings(key: String, value: String): Boolean =
        optJSONArray(key)?.strings()?.contains(value) == true

    private fun JSONObject.hasInts(key: String, value: Int): Boolean =
        optJSONArray(key)?.ints()?.contains(value) == true

    private fun JSONArray.indexOfRule(predicate: (JSONObject) -> Boolean): Int {
        for (i in 0 until length()) {
            if (predicate(getJSONObject(i))) return i
        }
        return -1
    }

    @Test fun emptyRuleConditions() {
        fun check(configure: SingBoxOptions.Rule_DefaultOptions.() -> Unit) {
            val rule = SingBoxOptions.Rule_DefaultOptions().apply(configure)
            assertFalse("Rule with a condition must not be empty", rule.checkEmpty())
        }
        assertTrue(SingBoxOptions.Rule_DefaultOptions().checkEmpty())
        check { inbound = listOf("tun-in") }
        check { ip_version = 4 }
        check { network = listOf("tcp") }
        check { auth_user = listOf("user") }
        check { protocol = listOf("http") }
        check { source_ip_is_private = true }
        check { ip_is_private = true }
        check { source_ip_cidr = listOf("127.0.0.1/32") }
        check { source_port = listOf(1234) }
        check { source_port_range = listOf("1234:1235") }
        check { port = listOf(80) }
        check { port_range = listOf("8000:9000") }
        check { process_name = listOf("nc") }
        check { process_path = listOf("/system/bin/nc") }
        check { package_name = listOf(shellPackage) }
        check { user = listOf("shell") }
        check { clash_mode = "rule" }
        check { user_id = listOf(2000) }
    }

    @Test fun configOrderAndConditions() = runScenario { profiles ->
        val main = createProxy(profiles, 1080, "main")
        val alt = createProxy(profiles, 1081, "alt")
        PackageCache.awaitLoadSync()
        val appUid = PackageCache[appPackage]!!
        val shellUid = PackageCache[shellPackage]!!

        AppRoutes.setRoute(appPackage, "App A", -1L)
        AppRoutes.setRoute(shellPackage, "App B", alt.id)
        // A normal rule for the same package must remain separate from the app fallback.
        val generalAppRule = ProfileManager.createRule(RuleEntity(
            name = "app domain", enabled = true, packages = setOf(appPackage),
            domains = "example.test", outbound = 0L
        ))
        // These rules are added after the app routes, yet must be evaluated first.
        ProfileManager.createRule(RuleEntity(name = "domain", domains = "localhost", outbound = -2L, enabled = true))
        ProfileManager.createRule(RuleEntity(name = "cidr", ip = "127.0.0.0/8", outbound = 0L, enabled = true))
        ProfileManager.createRule(RuleEntity(name = "network", network = "tcp", outbound = -1L, enabled = true))
        ProfileManager.createRule(RuleEntity(name = "source port", sourcePort = "1234:1235", outbound = -1L, enabled = true))
        ProfileManager.createRule(RuleEntity(name = "protocol", protocol = "http", outbound = -1L, enabled = true))
        ProfileManager.createRule(RuleEntity(name = "port", port = "443", outbound = -1L, enabled = true))

        assertFalse(AppRoutes.isDedicatedRule(
            RuleEntity(packages = setOf(appPackage), domains = "example.test")
        ))
        assertEquals(-1L, AppRoutes.findDedicatedRule(rulesDao.allRules(), appPackage)?.outbound)
        assertEquals(alt.id, AppRoutes.findDedicatedRule(rulesDao.allRules(), shellPackage)?.outbound)

        val built = buildConfig(main)
        val rules = JSONObject(built.config).getJSONObject("route").getJSONArray("rules")

        val domainIndex = rules.indexOfRule {
            it.hasStrings("domain_suffix", "localhost") && it.optString("action") == "reject"
        }
        val cidrIndex = rules.indexOfRule {
            it.hasStrings("ip_cidr", "127.0.0.0/8") && it.optString("outbound") == "proxy"
        }
        val networkIndex = rules.indexOfRule {
            it.hasStrings("network", "tcp") && it.optString("outbound") == "bypass"
        }
        val sourcePortIndex = rules.indexOfRule {
            it.hasStrings("source_port_range", "1234:1235") && it.optString("outbound") == "bypass"
        }
        val protocolIndex = rules.indexOfRule {
            it.hasStrings("protocol", "http") && it.optString("outbound") == "bypass"
        }
        val portIndex = rules.indexOfRule {
            it.hasInts("port", 443) && it.optString("outbound") == "bypass"
        }
        val appIndex = rules.indexOfRule {
            it.hasInts("user_id", appUid) && it.optString("outbound") == "bypass" &&
                it.optJSONArray("domain_suffix") == null
        }
        val shellIndex = rules.indexOfRule {
            it.hasInts("user_id", shellUid) &&
                it.optString("outbound") == built.profileTagMap[alt.id]
        }
        val generalAppIndex = rules.indexOfRule {
            it.hasInts("user_id", appUid) &&
                it.hasStrings("domain_suffix", "example.test") &&
                it.optString("outbound") == "proxy"
        }

        for ((name, index) in listOf(
            "domain" to domainIndex, "cidr" to cidrIndex, "network" to networkIndex,
            "source port" to sourcePortIndex, "protocol" to protocolIndex, "port" to portIndex,
            "app" to appIndex, "shell" to shellIndex, "general app" to generalAppIndex
        )) {
            assertTrue("Missing route rule: $name", index >= 0)
        }
        val lastGeneral = maxOf(domainIndex, cidrIndex, networkIndex, sourcePortIndex, protocolIndex, portIndex)
        assertTrue("Domain rule must precede app fallback", domainIndex < appIndex)
        assertTrue("CIDR rule must precede app fallback", cidrIndex < appIndex)
        assertTrue("General rules must precede app fallbacks", lastGeneral < appIndex && lastGeneral < shellIndex)
        assertTrue("General app rule must precede app fallback", generalAppIndex < appIndex)

        val ruleId = AppRoutes.findDedicatedRule(rulesDao.allRules(), appPackage)!!.id
        AppRoutes.setRoute(appPackage, "App A", 0L)
        assertEquals(0L, rulesDao.getById(ruleId)!!.outbound)
        assertEquals(1, rulesDao.allRules().count { AppRoutes.isDedicatedRule(it, appPackage) })
        assertEquals("example.test", rulesDao.getById(generalAppRule.id)!!.domains)
        assertEquals(0L, rulesDao.getById(generalAppRule.id)!!.outbound)
        AppRoutes.setRoute(appPackage, "App A", null)
        assertNull(AppRoutes.findDedicatedRule(rulesDao.allRules(), appPackage))
        assertNotNull(rulesDao.getById(generalAppRule.id))
        assertNotNull(AppRoutes.findDedicatedRule(rulesDao.allRules(), shellPackage))
    }

    @Test fun twoAppsAndOutboundActions() = runScenario { profiles ->
        PackageCache.awaitLoadSync()
        val appUid = PackageCache[appPackage]!!
        val shellUid = PackageCache[shellPackage]!!

        TargetServer("DIRECT").use { target ->
            SocksMarkerServer("MAIN").use { mainSocks ->
                SocksMarkerServer("ALT").use { altSocks ->
                    val main = createProxy(profiles, mainSocks.port, "main")
                    val alt = createProxy(profiles, altSocks.port, "alt")

                    AppRoutes.setRoute(appPackage, "App A", -1L)
                    AppRoutes.setRoute(shellPackage, "Shell", alt.id)
                    withBox(main) { mixedPort ->
                        val appResponse = httpGet(mixedPort, "127.0.0.1", target.port, appUid)
                        assertTrue("Expected DIRECT for app A, got: $appResponse", appResponse.contains("DIRECT"))
                        val shellResponse = httpGet(mixedPort, "127.0.0.1", target.port, shellUid)
                        assertTrue("Expected ALT for shell, got: $shellResponse", shellResponse.contains("ALT"))
                    }

                    rulesDao.reset()
                    AppRoutes.setRoute(appPackage, "App A", 0L)
                    AppRoutes.setRoute(shellPackage, "Shell", -2L)
                    withBox(main) { mixedPort ->
                        val appResponse = httpGet(mixedPort, "127.0.0.1", target.port, appUid)
                        assertTrue("Expected MAIN for app A, got: $appResponse", appResponse.contains("MAIN"))
                        val before = listOf(target.accepted.get(), mainSocks.accepted.get(), altSocks.accepted.get())
                        val shellResponse = httpGet(mixedPort, "127.0.0.1", target.port, shellUid)
                        for (marker in listOf("MAIN", "ALT", "DIRECT")) {
                            assertFalse("Blocked shell reached $marker: $shellResponse", shellResponse.contains(marker))
                        }
                        assertEquals(
                            before,
                            listOf(target.accepted.get(), mainSocks.accepted.get(), altSocks.accepted.get())
                        )
                    }

                    rulesDao.reset()
                    withBox(main) { mixedPort ->
                        val appResponse = httpGet(mixedPort, "127.0.0.1", target.port, appUid)
                        assertTrue("Expected default MAIN when following rules, got: $appResponse", appResponse.contains("MAIN"))
                    }
                }
            }
        }
    }

    @Test fun domainAndCidrRulesBeatAppRoute() = runScenario { profiles ->
        PackageCache.awaitLoadSync()
        val appUid = PackageCache[appPackage]!!
        val shellUid = PackageCache[shellPackage]!!

        TargetServer("DIRECT").use { target ->
            TargetServer("SECOND", "127.0.0.2").use { second ->
                SocksMarkerServer("MAIN").use { mainSocks ->
                    val main = createProxy(profiles, mainSocks.port, "main")
                    AppRoutes.setRoute(appPackage, "App A", -2L)
                    AppRoutes.setRoute(shellPackage, "Shell", -2L)
                    ProfileManager.createRule(RuleEntity(name = "domain", domains = "localhost", outbound = 0L, enabled = true))
                    ProfileManager.createRule(RuleEntity(name = "cidr", ip = "127.0.0.1/32", outbound = -1L, enabled = true))
                    withBox(main) { mixedPort ->
                        val domainResponse = httpGet(mixedPort, "localhost", target.port, appUid)
                        assertTrue("Expected domain rule proxy, got: $domainResponse", domainResponse.contains("MAIN"))
                        val ipResponse = httpGet(mixedPort, "127.0.0.1", target.port, appUid)
                        assertTrue("Expected CIDR rule direct, got: $ipResponse", ipResponse.contains("DIRECT"))
                        val shellIpResponse = httpGet(mixedPort, "127.0.0.1", target.port, shellUid)
                        assertTrue("Expected CIDR rule direct for shell, got: $shellIpResponse", shellIpResponse.contains("DIRECT"))
                        val blockedResponse = httpGet(mixedPort, "127.0.0.2", second.port, appUid)
                        for (marker in listOf("DIRECT", "MAIN", "SECOND")) {
                            assertFalse("App block should reject 127.0.0.2: $blockedResponse", blockedResponse.contains(marker))
                        }
                        assertEquals(0, second.accepted.get())
                    }
                }
            }
        }
    }

    private fun httpGet(mixedPort: Int, host: String, port: Int, uid: Int? = null): String {
        val request = "GET http://$host:$port/ HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n"
        return try {
            Socket().use { socket ->
                socket.bind(InetSocketAddress(loopback, 0))
                val sourcePort = socket.localPort
                if (uid != null) platform.owners[sourcePort] = uid
                try {
                    socket.soTimeout = 5000
                    socket.connect(InetSocketAddress("127.0.0.1", mixedPort), 5000)
                    socket.getOutputStream().apply {
                        write(request.toByteArray())
                        flush()
                    }
                    val input = socket.getInputStream()
                    val buffer = ByteArray(4096)
                    val result = StringBuilder()
                    while (true) {
                        val read = try {
                            input.read(buffer)
                        } catch (_: SocketTimeoutException) {
                            -1
                        } catch (_: IOException) {
                            -1
                        }
                        if (read < 0) break
                        result.append(String(buffer, 0, read, Charsets.UTF_8))
                        if (result.length > 65536) break
                    }
                    result.toString()
                } finally {
                    if (uid != null) platform.owners.remove(sourcePort)
                }
            }
        } catch (_: IOException) {
            ""
        }
    }

    private fun readHeaders(input: InputStream) {
        var state = 0
        var count = 0
        while (count < 16384) {
            val value = input.read()
            if (value < 0) return
            count++
            state = when {
                state == 0 && value == '\r'.code -> 1
                state == 1 && value == '\n'.code -> 2
                state == 2 && value == '\r'.code -> 3
                state == 3 && value == '\n'.code -> return
                value == '\r'.code -> 1
                else -> 0
            }
        }
    }

    private fun daemonPool() = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "split-routing-test").apply { isDaemon = true }
    }

    private fun writeHttpResponse(output: java.io.OutputStream, marker: String) {
        val body = marker.toByteArray()
        output.write(
            "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                .toByteArray()
        )
        output.write(body)
        output.flush()
    }

    private inner class TargetServer(
        private val marker: String,
        address: String = "127.0.0.1",
    ) : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getByName(address))
        private val pool = daemonPool()
        val port: Int = server.localPort
        val accepted = AtomicInteger()

        init {
            pool.execute {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    accepted.incrementAndGet()
                    pool.execute {
                        try {
                            socket.use {
                                it.soTimeout = 5000
                                readHeaders(it.getInputStream())
                                writeHttpResponse(it.getOutputStream(), marker)
                            }
                        } catch (_: IOException) {
                        }
                    }
                }
            }
        }

        override fun close() {
            server.close()
            pool.shutdownNow()
        }
    }

    private inner class SocksMarkerServer(private val marker: String) : Closeable {
        private val server = ServerSocket(0, 50, loopback)
        private val pool = daemonPool()
        val port: Int = server.localPort
        val accepted = AtomicInteger()

        init {
            pool.execute {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    accepted.incrementAndGet()
                    pool.execute {
                        try {
                            socket.use {
                                it.soTimeout = 5000
                                val input = DataInputStream(it.getInputStream())
                                val output = DataOutputStream(it.getOutputStream())
                                assertEquals(5, input.readUnsignedByte())
                                val methods = input.readUnsignedByte()
                                input.readFully(ByteArray(methods))
                                output.write(byteArrayOf(5, 0))
                                output.flush()
                                assertEquals(5, input.readUnsignedByte())
                                assertEquals(1, input.readUnsignedByte())
                                input.readUnsignedByte()
                                when (input.readUnsignedByte()) {
                                    1 -> input.readFully(ByteArray(4))
                                    3 -> input.readFully(ByteArray(input.readUnsignedByte()))
                                    4 -> input.readFully(ByteArray(16))
                                    else -> error("bad address type")
                                }
                                input.readUnsignedShort()
                                output.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                                output.flush()
                                readHeaders(input)
                                writeHttpResponse(output, marker)
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        override fun close() {
            server.close()
            pool.shutdownNow()
        }
    }

    companion object {
        private lateinit var platform: TestPlatformInterface
        private var originalLogLevel = 0
        private var originalLogBufSize = 0

        @JvmStatic
        @BeforeClass
        fun installPlatformInterface() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val app = instrumentation.targetContext.applicationContext as SagerNet
            originalLogLevel = DataStore.logLevel
            originalLogBufSize = DataStore.logBufSize
            app.externalAssets.mkdirs()
            platform = TestPlatformInterface()
            Libcore.initCore(
                app.process,
                app.cacheDir.absolutePath + "/",
                app.filesDir.absolutePath + "/",
                app.externalAssets.absolutePath + "/",
                originalLogBufSize,
                originalLogLevel > 0,
                platform,
                platform,
                LocalResolverImpl,
            )
        }

        @JvmStatic
        @AfterClass
        fun restorePlatformInterface() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val app = instrumentation.targetContext.applicationContext as SagerNet
            val nativeInterface = NativeInterface()
            Libcore.initCore(
                app.process,
                app.cacheDir.absolutePath + "/",
                app.filesDir.absolutePath + "/",
                app.externalAssets.absolutePath + "/",
                originalLogBufSize,
                originalLogLevel > 0,
                nativeInterface,
                nativeInterface,
                LocalResolverImpl,
            )
        }
    }
}

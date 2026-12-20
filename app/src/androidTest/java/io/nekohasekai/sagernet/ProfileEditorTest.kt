package io.nekohasekai.sagernet

import android.content.Intent
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.TwoStatePreference
import androidx.test.platform.app.InstrumentationRegistry
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.fmt.ProfileDns
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.ui.profile.*
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.config.ConfigSettingActivity
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProfileEditorTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val dao = SagerDatabase.proxyDao

    private fun edit(type: Class<out ProfileSettingsActivity<*>>, id: Long,
                     test: (ProfileSettingsActivity<*>) -> Unit) {
        val intent = Intent(instrumentation.targetContext, type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(ProfileSettingsActivity.EXTRA_PROFILE_ID, id)
        val activity = instrumentation.startActivitySync(intent) as ProfileSettingsActivity<*>
        try {
            val ready = CountDownLatch(1)
            instrumentation.runOnMainSync {
                val manager = activity.supportFragmentManager
                if (manager.findFragmentById(R.id.settings)?.view != null) ready.countDown()
                else manager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
                        if (f.id == R.id.settings) ready.countDown()
                    }
                }, false)
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            test(activity)
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }

    private fun ListPreference.choose(choice: String) {
        assertTrue(findIndexOfValue(choice) >= 0)
        assertTrue(callChangeListener(choice))
        value = choice
    }

    @Test fun createEditAndSwitch() {
        val groups = SagerDatabase.groupDao
        val group = groups.createGroup(ProxyGroup(name = "DNS test", isSelector = true))
        try {
            edit(SocksSettingsActivity::class.java, 0) { editor ->
                DataStore.editingGroup = group
                instrumentation.runOnMainSync {
                    val mode = editor.child.findPreference<ListPreference>("profileRemoteDns")!!
                    assertEquals(ProfileDns.INHERIT, mode.value)
                    mode.choose("@custom")
                    val input = editor.child.findPreference<EditTextPreference>("profileRemoteDnsAddress")!!
                    assertTrue(input.isVisible)
                    assertFalse(input.callChangeListener("bad address"))
                }
                runBlocking { editor.saveAndExit() }
                assertFalse(editor.isFinishing)
                assertTrue(dao.getIdsByGroup(group).isEmpty())
                instrumentation.runOnMainSync {
                    val input = editor.child.findPreference<EditTextPreference>("profileRemoteDnsAddress")!!
                    assertTrue(input.callChangeListener("tls://dns.example"))
                    input.text = "tls://dns.example"
                    editor.child.findPreference<ListPreference>("profileDirectDns")!!.choose(ProfileDns.SYSTEM)
                }
                runBlocking { editor.saveAndExit() }
            }
            val socks = dao.getByGroup(group).single()
            assertEquals("tls://dns.example", socks.remoteDns)
            assertEquals(ProfileDns.SYSTEM, socks.directDns)
            val other = runBlocking { ProfileManager.createProfile(group, socks.requireBean().clone()) }
            assertEquals(-1L, buildConfig(socks).selectorGroupId)
            edit(SocksSettingsActivity::class.java, socks.id) { editor ->
                instrumentation.runOnMainSync {
                    val input = editor.child.findPreference<EditTextPreference>("profileRemoteDnsAddress")!!
                    assertTrue(input.isVisible)
                    assertEquals(socks.remoteDns, input.text)
                    editor.child.findPreference<ListPreference>("profileRemoteDns")!!.choose(ProfileDns.INHERIT)
                    assertFalse(input.isVisible)
                    editor.child.findPreference<ListPreference>("profileDirectDns")!!.choose(ProfileDns.INHERIT)
                }
                runBlocking { editor.saveAndExit() }
            }
            assertEquals(group, buildConfig(dao.getById(other.id)!!).selectorGroupId)
        } finally {
            dao.deleteByGroup(group)
            groups.deleteById(group)
        }
    }

    @Test fun recreateWithPendingChanges() {
        edit(SocksSettingsActivity::class.java, 0) { editor ->
            val monitor = instrumentation.addMonitor(editor.javaClass.name, null, false)
            try {
                instrumentation.runOnMainSync {
                    editor.child.findPreference<ListPreference>("profileRemoteDns")!!.choose(ProfileDns.SYSTEM)
                    editor.recreate()
                }
                val restored = monitor.waitForActivityWithTimeout(5000) as SocksSettingsActivity
                try {
                    instrumentation.waitForIdleSync()
                    assertEquals(ProfileDns.SYSTEM, restored.child.findPreference<ListPreference>("profileRemoteDns")!!.value)
                    assertTrue("Pending changes lost", DataStore.dirty)
                } finally {
                    instrumentation.runOnMainSync { restored.finish() }
                }
            } finally {
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    @Test fun fullConfigIgnoresHiddenDns() {
        val json = """{"dns":{"servers":[{"address":"local"}]}}"""
        val bean = ConfigBean().apply { type = 1; config = json }
        val id = runBlocking { ProfileManager.createProfile(-1, bean) }.id
        try {
            edit(ConfigSettingActivity::class.java, id) { editor ->
                instrumentation.runOnMainSync {
                    editor.child.findPreference<ListPreference>("profileRemoteDns")!!.choose("@custom")
                    val toggle = editor.child.findPreference<TwoStatePreference>("isOutboundOnly")!!
                    assertTrue(toggle.callChangeListener(false))
                    toggle.isChecked = false
                }
                runBlocking { editor.saveAndExit() }
                assertTrue("Hidden DNS prevented save", editor.isFinishing)
            }
            assertEquals(json, buildConfig(dao.getById(id)!!).config)
        } finally {
            dao.deleteById(id)
        }
    }

    @Test fun editImportedAwg() {
        val bean = WireGuardBean().apply {
            initializeDefaultValues()
            awg = "jc=2\ns3=5\ns4=9\nh1=100-199\ni1=<b 0x01><t>"
            allowedIPs = "0.0.0.0/0"
            keepalive = 25
            importedDns = "192.0.2.53"
        }
        val id = runBlocking { ProfileManager.createProfile(-1, bean) }.id
        try {
            edit(WireGuardSettingsActivity::class.java, id) { editor ->
                instrumentation.runOnMainSync {
                    val awg = editor.child.findPreference<androidx.preference.Preference>("awg")!!
                    assertEquals("AmneziaWG", awg.title)
                    assertEquals(bean.awg, awg.summary)
                    editor.child.findPreference<ListPreference>("profileRemoteDns")!!.choose(ProfileDns.IMPORTED)
                    editor.child.findPreference<ListPreference>("profileDirectDns")!!.choose(ProfileDns.providers.keys.first())
                }
                runBlocking { editor.saveAndExit() }
            }
            val saved = dao.getById(id)!!
            assertEquals(ProfileDns.IMPORTED, saved.remoteDns)
            assertEquals(ProfileDns.providers.keys.first(), saved.directDns)
            assertEquals(bean.importedDns, ProfileDns.imported(saved))
            assertEquals(bean.awg, saved.wgBean!!.awg)
            assertEquals(bean.allowedIPs, saved.wgBean!!.allowedIPs)
            assertEquals(bean.keepalive, saved.wgBean!!.keepalive)
        } finally {
            dao.deleteById(id)
        }
    }
}

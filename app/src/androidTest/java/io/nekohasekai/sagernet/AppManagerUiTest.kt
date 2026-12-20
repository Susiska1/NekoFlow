package io.nekohasekai.sagernet

import android.content.Intent
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.chip.Chip
import io.nekohasekai.sagernet.database.AppRoutes
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ui.AppManagerActivity
import io.nekohasekai.sagernet.utils.PackageCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AppManagerUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val rulesDao = SagerDatabase.rulesDao
    private val shellPackage = "com.android.shell"

    @Test fun routeLabelAndOutsideVpn() {
        val oldProxyApps = DataStore.proxyApps
        val oldBypass = DataStore.bypass
        val oldIndividual = DataStore.individual
        val savedRules = rulesDao.allRules()
        var activity: AppManagerActivity? = null
        try {
            DataStore.proxyApps = true
            DataStore.bypass = false
            DataStore.individual = shellPackage
            rulesDao.reset()
            runBlocking { AppRoutes.setRoute(shellPackage, "Shell", -1L) }
            PackageCache.awaitLoadSync()

            activity = instrumentation.startActivitySync(
                Intent(SagerNet.application, AppManagerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as AppManagerActivity
            instrumentation.waitForIdleSync()

            val list = activity.findViewById<RecyclerView>(R.id.list)
            val search = activity.findViewById<EditText>(R.id.search)
            await("app list") { list.adapter?.itemCount ?: 0 > 0 }
            instrumentation.runOnMainSync { search.setText(shellPackage) }

            val direct = activity.getString(R.string.app_route_direct)
            awaitRouteText(list, activity.getString(R.string.app_route_summary, direct))

            instrumentation.runOnMainSync {
                activity.findViewById<Chip>(R.id.appProxyModeBypass).performClick()
            }
            awaitRouteText(list, activity.getString(R.string.app_route_outside_vpn))
        } finally {
            instrumentation.runOnMainSync { activity?.finish() }
            rulesDao.reset()
            if (savedRules.isNotEmpty()) rulesDao.insert(savedRules)
            DataStore.proxyApps = oldProxyApps
            DataStore.bypass = oldBypass
            DataStore.individual = oldIndividual
        }
    }

    private fun awaitRouteText(list: RecyclerView, expected: String) {
        await("route '$expected'") {
            var actual: String? = null
            instrumentation.runOnMainSync {
                for (i in 0 until list.childCount) {
                    val child = list.getChildAt(i)
                    val desc = child.findViewById<TextView>(R.id.desc)?.text?.toString()
                    if (desc?.contains(shellPackage) == true) {
                        actual = child.findViewById<TextView>(R.id.route)?.text?.toString()
                        break
                    }
                }
            }
            actual == expected
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail("Timed out waiting for $what")
    }
}

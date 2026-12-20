package io.nekohasekai.sagernet.ui.profile

import android.text.InputType
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.ProfileDns

internal object ProfileDnsPreferences {
    const val REMOTE = "profileRemoteDns"
    const val DIRECT = "profileDirectDns"
    private const val CUSTOM = "@custom"
    private val cache get() = DataStore.profileCacheStore

    fun init(profile: ProxyEntity?) {
        fun load(key: String, choice: String) {
            val custom = choice !in ProfileDns.providers && choice != ProfileDns.INHERIT &&
                choice != ProfileDns.IMPORTED && choice != ProfileDns.SYSTEM
            cache.putString(key, if (custom) CUSTOM else choice)
            cache.putString(key + "Address", if (custom) choice else "")
        }
        load(REMOTE, profile?.remoteDns.orEmpty())
        load(DIRECT, profile?.directDns.orEmpty())
    }

    fun read(key: String): String = when (val mode = cache.getString(key).orEmpty()) {
        CUSTOM -> cache.getString(key + "Address").orEmpty().trim().also {
            require(ProfileDns.validAddress(it))
        }
        else -> mode
    }

    fun add(fragment: PreferenceFragmentCompat, profile: ProxyEntity?) = with(fragment) {
        val ctx = preferenceManager.context
        val category = PreferenceCategory(ctx).apply { setTitle(R.string.profile_dns) }
        preferenceScreen.addPreference(category)
        findPreference<Preference>("isOutboundOnly")?.let {
            category.isVisible = cache.getBoolean(it.key, false)
            it.setOnPreferenceChangeListener { _, value -> category.isVisible = value == true; true }
        }
        val choices = linkedMapOf(
            ProfileDns.INHERIT to getString(R.string.profile_dns_global),
            ProfileDns.SYSTEM to getString(R.string.profile_dns_system)
        )
        ProfileDns.imported(profile)?.let {
            choices[ProfileDns.IMPORTED] = getString(R.string.profile_dns_import, it)
        }
        choices.putAll(ProfileDns.providers)
        choices[CUSTOM] = getString(R.string.profile_dns_custom)

        fun addChoice(keyName: String, label: Int) {
            val mode = ListPreference(ctx).apply {
                key = keyName
                setTitle(label)
                entries = choices.values.toTypedArray()
                entryValues = choices.keys.toTypedArray()
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            }
            category.addPreference(mode)
            val address = EditTextPreference(ctx).apply {
                key = keyName + "Address"
                setTitle(R.string.profile_dns_address)
                setDialogMessage(R.string.profile_dns_hint)
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                isVisible = mode.value == CUSTOM
                setOnBindEditTextListener { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
                setOnPreferenceChangeListener { _, value ->
                    ProfileDns.validAddress(value.toString().trim()).also { valid ->
                        if (!valid) Toast.makeText(ctx, R.string.profile_dns_invalid, Toast.LENGTH_LONG).show()
                    }
                }
            }
            category.addPreference(address)
            mode.setOnPreferenceChangeListener { _, value -> address.isVisible = value == CUSTOM; true }
        }
        addChoice(REMOTE, R.string.profile_dns_remote)
        addChoice(DIRECT, R.string.profile_dns_direct)
    }
}

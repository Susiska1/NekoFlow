package io.nekohasekai.sagernet.database

/**
 * Per-app outbound shortcuts are routing rules with only a package filter.
 * ConfigBuilder appends them after ordinary user rules, so domain, IP, port
 * and protocol rules always take priority over the app's default outbound.
 */
object AppRoutes {

    fun isDedicatedRule(rule: RuleEntity): Boolean {
        return rule.packages.size == 1 &&
            rule.config.isBlank() &&
            rule.domains.isBlank() &&
            rule.ip.isBlank() &&
            rule.port.isBlank() &&
            rule.sourcePort.isBlank() &&
            rule.network.isBlank() &&
            rule.source.isBlank() &&
            rule.protocol.isBlank()
    }

    fun isDedicatedRule(rule: RuleEntity, packageName: String): Boolean {
        return rule.packages == setOf(packageName) && isDedicatedRule(rule)
    }

    fun findDedicatedRule(rules: List<RuleEntity>, packageName: String): RuleEntity? {
        return rules.firstOrNull { it.enabled && isDedicatedRule(it, packageName) }
    }

    suspend fun setRoute(packageName: String, name: String, outbound: Long?) {
        val existing = SagerDatabase.rulesDao.allRules()
            .filter { isDedicatedRule(it, packageName) }
        if (outbound == null) {
            existing.forEach { ProfileManager.deleteRule(it.id) }
            return
        }
        val rule = existing.firstOrNull()
        if (rule != null) {
            rule.outbound = outbound
            rule.enabled = true
            if (rule.name.isBlank()) rule.name = name
            ProfileManager.updateRule(rule)
            existing.drop(1).forEach { ProfileManager.deleteRule(it.id) }
        } else {
            ProfileManager.createRule(RuleEntity(
                name = name,
                enabled = true,
                packages = setOf(packageName),
                outbound = outbound,
            ))
        }
    }

}

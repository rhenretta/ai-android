package com.personal.pixelagent.gatekeeper

import android.app.NotificationManager
import android.content.Context
import com.personal.pixelagent.data.settings.SecureSettingsStore

/** Retires the global quiet rule installed by older versions of Gatekeeper. */
class ZenModeController(
    private val context: Context,
    private val settingsStore: SecureSettingsStore
) {
    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(NotificationManager::class.java)
    }

    @Synchronized
    fun removeLegacyGatekeeperRule() {
        if (!notificationManager.isNotificationPolicyAccessGranted) return

        try {
            val legacyCondition = "condition://${context.packageName}/gatekeeper_mode"
            val legacyRuleIds = notificationManager.automaticZenRules
                .filterValues { it.conditionId.toString() == legacyCondition }
                .keys
            var removed = true
            for (ruleId in legacyRuleIds) {
                if (!notificationManager.removeAutomaticZenRule(ruleId) &&
                    notificationManager.getAutomaticZenRule(ruleId) != null
                ) {
                    removed = false
                }
            }
            if (removed && settingsStore.getZenRuleId() != null) {
                settingsStore.setZenRuleId(null)
            }
        } catch (_: SecurityException) {
            // Policy access may be revoked between checking it and removing the rule.
        }
    }
}

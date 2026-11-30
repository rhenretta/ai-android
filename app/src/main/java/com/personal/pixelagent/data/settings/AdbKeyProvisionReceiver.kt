package com.personal.pixelagent.data.settings

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.personal.pixelagent.BuildConfig
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.widget.AgentVoiceWidgetProvider

/**
 * Zero-paste ADB provisioning receiver invoked by scripts/deploy_and_grant_pixel.sh:
 *   adb shell am broadcast -a com.personal.pixelagent.PROVISION_API_KEY -n com.personal.pixelagent/.data.settings.AdbKeyProvisionReceiver --es api_key "..."
 * Debug-build receiver protected by the platform DUMP permission granted to the ADB shell.
 */
class AdbKeyProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_PROVISION_API_KEY) return
        if (!BuildConfig.DEBUG) {
            Log.w("PixelAgent/Provision", "Rejected key provision broadcast in non-debug build.")
            return
        }

        val apiKey = intent.getStringExtra(EXTRA_API_KEY)?.trim()
        if (apiKey.isNullOrEmpty()) {
            Log.w("PixelAgent/Provision", "PROVISION_API_KEY received with empty api_key extra.")
            return
        }

        val app = context.applicationContext as PixelAgentApp
        app.container.settingsStore.saveApiKey(apiKey)
        app.container.zenModeController.removeLegacyGatekeeperRule()
        AgentVoiceWidgetProvider.requestRefresh(context)
        resultCode = Activity.RESULT_OK
        Log.i("PixelAgent/Provision", "OpenAI API key provisioned into encrypted settings.")
    }

    companion object {
        const val ACTION_PROVISION_API_KEY = "com.personal.pixelagent.PROVISION_API_KEY"
        const val EXTRA_API_KEY = "api_key"
    }
}

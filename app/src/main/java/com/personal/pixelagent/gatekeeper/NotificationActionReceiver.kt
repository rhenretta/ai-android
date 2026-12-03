package com.personal.pixelagent.gatekeeper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.voice.LiveVoiceForegroundService
import kotlinx.coroutines.launch
import java.util.UUID

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? PixelAgentApp ?: return
        when (intent?.action) {
            ACTION_CLEAR_DIGEST -> {
                val pendingResult = goAsync()
                app.applicationScope.launch {
                    try {
                        val ids = intent.getLongArrayExtra(EXTRA_DIGEST_RECORD_IDS)
                        val times = intent.getLongArrayExtra(EXTRA_DIGEST_POST_TIMES)
                        val versions = if (ids != null && times != null) {
                            ids.zip(times).toMap()
                        } else {
                            app.container.database.agentDao().getActiveDigestItems().associate { it.id to it.postedAt }
                        }
                        app.container.triageEngine.clearDigestVersions(versions)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            ACTION_STOP_VOICE -> {
                LiveVoiceForegroundService.stop(context)
            }
        }
    }

    companion object {
        const val ACTION_CLEAR_DIGEST = "com.personal.pixelagent.ACTION_CLEAR_DIGEST"
        const val ACTION_STOP_VOICE = "com.personal.pixelagent.ACTION_STOP_VOICE"
        private const val EXTRA_DIGEST_RECORD_IDS = "digest_record_ids"
        private const val EXTRA_DIGEST_POST_TIMES = "digest_post_times"

        internal fun clearDigestIntent(context: Context, items: List<NotificationRecordEntity>) =
            Intent(context, NotificationActionReceiver::class.java).apply {
                action = ACTION_CLEAR_DIGEST
                data = Uri.parse("pixelagent://digest/clear/${UUID.randomUUID()}")
                putExtra(EXTRA_DIGEST_RECORD_IDS, items.map { it.id }.toLongArray())
                putExtra(EXTRA_DIGEST_POST_TIMES, items.map { it.postedAt }.toLongArray())
            }
    }
}

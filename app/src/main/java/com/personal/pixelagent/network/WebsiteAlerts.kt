package com.personal.pixelagent.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.personal.pixelagent.R
import com.personal.pixelagent.ui.WebsiteActivity

private const val CHANNEL = "website_work"
private const val APPROVAL = "site-decision."
private const val ALERT = "site-alert"

private fun post(context: Context, tag: String, title: String, text: String, decision: String = "") {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Website requests",
        NotificationManager.IMPORTANCE_HIGH).apply { lockscreenVisibility = Notification.VISIBILITY_PRIVATE })
    val target = Intent(context, WebsiteActivity::class.java)
        .setData(Uri.Builder().scheme("joan").authority("website").appendPath(tag).build())
        .putExtra("decision", decision)
    val tap = PendingIntent.getActivity(context, 0, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    manager.notify(tag, 1, Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_agent_shield)
        .setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setContentTitle(title)
        .setContentText(text)
        .setContentIntent(tap)
        .setOngoing(decision.isNotEmpty())
        .setAutoCancel(decision.isEmpty())
        .setStyle(Notification.BigTextStyle().bigText(text))
        .build())
}

internal fun siteAlert(context: Context, title: String, text: String) {
    runCatching { post(context, ALERT, title, text) }
}

internal fun showSiteQuestions(context: Context, questions: Map<String, SiteQuestion>) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications.forEach {
        val tag = it.tag ?: return@forEach
        if (tag.startsWith(APPROVAL) && tag.removePrefix(APPROVAL) !in questions) manager.cancel(tag, it.id)
    }
    questions.forEach { (key, review) ->
        post(context, APPROVAL + key, "🤖 Joan · Review website request",
            if (review.checkThread) "Check your conversation before confirming a decision."
            else review.summary.take(300), key)
    }
}

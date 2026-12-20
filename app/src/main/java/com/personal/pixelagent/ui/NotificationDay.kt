package com.personal.pixelagent.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.personal.pixelagent.data.local.NotificationRecordEntity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Half-open calendar day on the phone. Midnight can be 23 or 25 hours away. */
internal data class NotificationDay(val date: LocalDate, val zone: ZoneId) {
    val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    fun today(records: List<NotificationRecordEntity>) =
        records.filter { it.postedAt >= start && it.postedAt < end }

    fun dateOf(timestamp: Long): LocalDate = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()

    companion object {
        fun current(zone: ZoneId = ZoneId.systemDefault()) = NotificationDay(LocalDate.now(zone), zone)
    }
}

@Composable
internal fun rememberNotificationDay(): NotificationDay {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var day by remember { mutableStateOf(NotificationDay.current()) }
    DisposableEffect(context, lifecycle) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                day = NotificationDay.current()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) day = NotificationDay.current()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }
    return day
}

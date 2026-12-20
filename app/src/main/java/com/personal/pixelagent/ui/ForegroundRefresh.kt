package com.personal.pixelagent.ui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.personal.pixelagent.network.DeviceLockedException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive

/** The activity can resume before Android has finished dismissing the keyguard. */
internal class ForegroundRefresh(activity: ComponentActivity, private val onUnlock: () -> Unit) {
    private val lifecycle = activity.lifecycle
    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    private val locked = MutableStateFlow(keyguard.isDeviceLocked)

    init {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> locked.value = true
                    Intent.ACTION_USER_PRESENT -> checkLock()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = activity.unregisterReceiver(receiver)
        })
    }

    private fun checkLock() {
        val nowLocked = keyguard.isDeviceLocked
        if (locked.value && !nowLocked) onUnlock()
        locked.value = nowLocked
    }

    // Only for foreground reads. A send or phone action must never be replayed here.
    suspend fun poll(intervalMs: Long, refresh: suspend () -> Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            checkLock()
            locked.collectLatest { waiting ->
                if (waiting) {
                    // Also handle a delayed keyguard update or a missed USER_PRESENT.
                    while (isActive && locked.value) {
                        delay(1_000)
                        checkLock()
                    }
                    return@collectLatest
                }
                while (isActive) {
                    try {
                        refresh()
                    } catch (_: DeviceLockedException) {
                        // The screen locked while connecting. The request never left the phone.
                        locked.value = true
                        return@collectLatest
                    }
                    delay(intervalMs)
                }
            }
        }
    }
}

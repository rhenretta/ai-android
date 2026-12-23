package com.personal.pixelagent.ui

import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf

private val LocalCaptureGuard = staticCompositionLocalOf<CaptureGuard?> { null }

/** Each activity owns its own window, including when two screens overlap. */
internal fun ComponentActivity.setJoanContent(content: @Composable () -> Unit) {
    setRecentsScreenshotEnabled(false)
    val guard = CaptureGuard(window)
    setContent { CompositionLocalProvider(LocalCaptureGuard provides guard, content = content) }
}

/** Apply during composition, before drawing. Separate dialog windows also need SecureOn. */
@Composable
internal fun SensitiveContent(visible: Boolean = true) {
    if (!visible) return
    val guard = LocalCaptureGuard.current ?: return
    DisposableEffect(guard) {
        guard.enter()
        onDispose { guard.leave() }
    }
}

private class CaptureGuard(private val window: Window) {
    private var count = 0
    private var generation = 0

    fun enter() {
        if (count++ == 0) {
            generation++
            window.addFlags(FLAG_SECURE)
        }
    }

    fun leave() {
        if (--count != 0) return
        val view = window.decorView
        val expected = generation
        // Keep the last private frame protected until its replacement is ready.
        // A new private surface can arrive during that interval.
        val release = Runnable {
            if (generation == expected && count == 0 && view.isAttachedToWindow) {
                window.clearFlags(FLAG_SECURE)
            }
        }
        if (view.isHardwareAccelerated) {
            view.viewTreeObserver.registerFrameCommitCallback(release)
            view.invalidate()
        } else {
            view.postOnAnimation { view.postOnAnimation(release) }
        }
    }
}

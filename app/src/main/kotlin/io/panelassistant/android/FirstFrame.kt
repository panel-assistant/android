package io.panelassistant.android

import android.app.Activity
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver

private const val FIRST_FRAME_HOLD_MS = 5_000L // a config store still opening may not hide the app for longer

/** Keep what was on screen up until this page has something to draw, instead of showing an empty window. */
internal fun Activity.holdFirstFrame(ready: () -> Boolean) {
    val content = findViewById<View>(android.R.id.content)
    val giveUpAt = SystemClock.uptimeMillis() + FIRST_FRAME_HOLD_MS
    content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
            if (!ready() && SystemClock.uptimeMillis() < giveUpAt) return false
            content.viewTreeObserver.removeOnPreDrawListener(this)
            return true
        }
    })
}

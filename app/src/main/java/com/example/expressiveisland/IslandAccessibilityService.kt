package com.example.expressiveisland

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

class IslandAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        ensureOverlayRunning()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> ensureOverlayRunning()
        }
    }

    override fun onInterrupt() {
    }

    private fun ensureOverlayRunning() {
        if (!Settings.canDrawOverlays(this)) return
        if (!OverlayService.isRunning) {
            try {
                startForegroundService(Intent(this, OverlayService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}

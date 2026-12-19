package com.saman.tvcast

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Lets the phone's own volume buttons change the TV's volume while something is shown on
 * the TV (mirroring or a sent video). At all other times the buttons work as usual.
 * Android only allows this through an accessibility service, which the user turns on once.
 */
class VolumeKeyService : AccessibilityService() {

    companion object {
        fun isEnabled(ctx: Context): Boolean {
            val me = ComponentName(ctx, VolumeKeyService::class.java).flattenToString()
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            return list.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        val down = event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!up && !down) return false
        val mirroring = MirrorService.running
        val casting = CastService.running
        if (!mirroring && !casting) return false // normal phone volume
        if (event.action == KeyEvent.ACTION_DOWN) {
            val cmd = if (up) "vol:+" else "vol:-"
            if (mirroring) MirrorService.command(cmd) else CastService.command(cmd)
        }
        return true // the phone's own volume does not change
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}
}

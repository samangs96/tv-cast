package com.saman.tvcast

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.widget.Button

/** Picks the mode once (TV box = receiver, phone/tablet = sender) and remembers it. */
class MainActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!intent.getBooleanExtra("choose", false)) {
            val mode = Prefs.mode(this) ?: if (isTv()) "receiver" else null
            if (mode != null) {
                go(mode)
                return
            }
        }
        setContentView(R.layout.activity_main)
        findViewById<Button>(R.id.btnReceiver).setOnClickListener {
            Prefs.setMode(this, "receiver")
            go("receiver")
        }
        findViewById<Button>(R.id.btnSender).setOnClickListener {
            Prefs.setMode(this, "sender")
            go("sender")
        }
    }

    private fun isTv(): Boolean {
        val um = getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        return um.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun go(mode: String) {
        val cls = if (mode == "receiver") ReceiverActivity::class.java else SenderActivity::class.java
        startActivity(Intent(this, cls))
        finish()
    }
}

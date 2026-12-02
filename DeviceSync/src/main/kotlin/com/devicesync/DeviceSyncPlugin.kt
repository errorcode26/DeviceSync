package com.devicesync

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DeviceSyncPlugin : Plugin() {

    override fun load(context: Context) {
        appContext = context.applicationContext
        AutoSync.start(context.applicationContext)

        openSettings = { ctx ->
            val activity = ctx.findActivity()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                SyncSettingsDialog(activity).show()
            }
        }
    }

    override fun beforeUnload() {
        AutoSync.stop()
        SyncSession.stop()
        currentActivity = null
    }

    companion object {
        // 3 adds per-episode marked-watched state and episode progress rows.
        const val PROTOCOL_VERSION = 3

        @Volatile
        var appContext: Context? = null
            private set

        /**
         * The activity showing the sync dialog. Plugin installs need an Activity,
         * and the plugin only ever holds one while its own screen is open.
         */
        @Volatile
        var currentActivity: Activity? = null
    }
}

internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

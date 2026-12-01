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

        openSettings = { ctx ->
            val activity = ctx.findActivity()
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                SyncSettingsDialog(activity).show()
            }
        }
    }

    override fun beforeUnload() {
        SyncSession.stop()
        currentActivity = null
    }

    companion object {
        // 2 adds account/profile fields to the wire format. Devices on
        // different versions refuse to pair instead of merging the wrong
        // profile's data.
        const val PROTOCOL_VERSION = 2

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

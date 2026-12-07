package com.devicesync

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.util.Log
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Entry point used by the plugin's settings item.
 *
 * Compose is the only screen. A plugin cannot assume the host app ships the
 * exact Compose build it was compiled against, so a failure surfaces a
 * diagnostic dialog instead of silently disappearing: most devices installing
 * a plugin this way have no adb attached, and the exception is the only way to
 * find out what the host app rejected.
 */
class SyncSettingsDialog(private val activity: Activity) {

    fun show() {
        DeviceSyncPlugin.currentActivity = activity

        try {
            ComposeSyncScreen(activity).show()
        } catch (t: Throwable) {
            Log.e(TAG, "Compose screen unavailable", t)
            showDiagnostic(t)
        }
    }

    private fun showDiagnostic(error: Throwable) {
        try {
            val body = TextView(activity).apply {
                text = describe(error)
                typeface = Typeface.MONOSPACE
                textSize = 12f
                setTextIsSelectable(true)
                setPadding(32, 32, 32, 32)
            }
            val scroll = ScrollView(activity).apply { addView(body) }

            AlertDialog.Builder(activity)
                .setTitle("DeviceSync could not open")
                .setView(scroll)
                .setPositiveButton("Copy details") { _, _ -> copy(describe(error)) }
                .setNegativeButton("Close", null)
                .setCancelable(false)
                .show()
        } catch (t: Throwable) {
            Log.e(TAG, "Could not show the diagnostic dialog", t)
        }
    }

    private fun describe(error: Throwable): String = buildString {
        append("Plugin version: ").append(BuildConfig.PLUGIN_VERSION).append('\n')
        append("Android ").append(android.os.Build.VERSION.RELEASE)
        append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n")
        append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append('\n')
        append('\n')
        append(Log.getStackTraceString(error))
    }

    private fun copy(text: String) {
        try {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("DeviceSync error", text))
            Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Log.e(TAG, "Could not copy the error", t)
        }
    }

    private companion object {
        const val TAG = "DeviceSync"
    }
}

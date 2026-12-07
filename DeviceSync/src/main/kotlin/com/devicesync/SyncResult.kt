package com.devicesync

import java.util.Locale

data class SyncResult(
    val ok: Boolean,
    val message: String? = null,
    val durationMs: Long = 0L,
    val historyAdded: Int = 0,
    val historyUpdated: Int = 0,
    val historyDeleted: Int = 0,
    val bookmarksAdded: Int = 0,
    val bookmarksUpdated: Int = 0,
    val bookmarksDeleted: Int = 0,
    val pluginsInstalled: Int = 0,
    val pluginsSent: Int = 0,
    val reposAdded: Int = 0,
    val peerDevice: String? = null,
    val peerWasNew: Boolean = false,
    val errors: List<String> = emptyList(),
    val watchedAdded: Int = 0,
    val watchedDeleted: Int = 0,
    val progressUpdated: Int = 0,
    val pluginsDeleted: Int = 0,
    val reposDeleted: Int = 0,
    val settingsUpdated: Int = 0,
    val settingsDeleted: Int = 0,
    val pluginsRepaired: Int = 0,
    val pushed: Boolean = false,
    val resetDetected: Boolean = false,
    val localThrottleWaitMs: Long = 0L,
) {
    val localChangeCount: Int
        get() = historyAdded + historyUpdated + historyDeleted +
            bookmarksAdded + bookmarksUpdated + bookmarksDeleted +
            pluginsInstalled + pluginsDeleted + reposAdded + reposDeleted +
            watchedAdded + watchedDeleted + progressUpdated +
            settingsUpdated + settingsDeleted + pluginsRepaired

    fun shortBannerText(): String {
        if (!ok) return "Sync paused · Check DeviceSync"
        val parts = buildList {
            val hist = historyAdded + historyUpdated + historyDeleted
            if (hist > 0) add("$hist history")
            val bmk = bookmarksAdded + bookmarksUpdated + bookmarksDeleted
            if (bmk > 0) add("$bmk bookmark${if (bmk == 1) "" else "s"}")
            val wat = watchedAdded + watchedDeleted
            if (wat > 0) add("$wat watched")
            val plug = pluginsInstalled + pluginsDeleted + pluginsRepaired
            if (plug > 0) add("$plug plugin${if (plug == 1) "" else "s"}")
            val rep = reposAdded + reposDeleted
            if (rep > 0 && plug == 0) add("$rep repo${if (rep == 1) "" else "s"}")
            val sett = settingsUpdated + settingsDeleted
            if (sett > 0) add("$sett setting${if (sett == 1) "" else "s"}")
        }
        return if (parts.isEmpty()) {
            if (pushed) "Synced to cloud" else "Cloud in sync"
        } else {
            "Synced · ${parts.joinToString(", ")}"
        }
    }

    fun summary(): String {
        if (!ok) return message ?: "Sync failed."

        val lines = mutableListOf<String>()

        if (peerWasNew && peerDevice != null) {
            lines += "$peerDevice was empty, so it received a full copy."
        }

        val history = historyAdded + historyUpdated + historyDeleted
        if (history > 0) {
            lines += "History: $historyAdded new, $historyUpdated updated, $historyDeleted removed"
        }

        val watched = watchedAdded + watchedDeleted
        if (watched > 0) {
            lines += "Watched episodes: $watchedAdded marked, $watchedDeleted unmarked"
        }

        if (progressUpdated > 0) {
            lines += "Episode progress: $progressUpdated updated"
        }

        val bookmarks = bookmarksAdded + bookmarksUpdated + bookmarksDeleted
        if (bookmarks > 0) {
            lines += "Bookmarks: $bookmarksAdded new, $bookmarksUpdated updated, $bookmarksDeleted removed"
        }

        if (pluginsInstalled > 0) lines += "Plugins installed: $pluginsInstalled"
        if (pluginsRepaired > 0) lines += "Plugins repaired: $pluginsRepaired"
        if (pluginsDeleted > 0) lines += "Plugins removed: $pluginsDeleted"
        if (pluginsSent > 0) lines += "Plugins sent: $pluginsSent"
        if (reposAdded > 0) lines += "Repositories added: $reposAdded"
        if (reposDeleted > 0) lines += "Repositories removed: $reposDeleted"
        if (settingsUpdated > 0) lines += "Plugin settings updated: $settingsUpdated"
        if (settingsDeleted > 0) lines += "Plugin settings cleared: $settingsDeleted"

        if (!message.isNullOrBlank()) {
            lines.add(0, message)
        } else if (lines.isEmpty()) {
            lines += "Already up to date."
        }

        lines += "Finished in " + String.format(Locale.US, "%.1f", durationMs / 1000.0) + "s"

        if (errors.isNotEmpty()) {
            lines += "Problems:"
            errors.take(6).forEach { lines += "- $it" }
            if (errors.size > 6) lines += "- and ${errors.size - 6} more"
        }

        return lines.joinToString("\n")
    }
}

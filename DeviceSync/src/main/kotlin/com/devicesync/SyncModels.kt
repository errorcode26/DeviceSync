package com.devicesync

import java.util.Locale

/**
 * Everything exchanged between two devices. This file is plain Kotlin on
 * purpose: the merge rules can be unit tested without Android.
 */

data class HistoryRecord(
    val parentId: Int,
    val episodeId: Int?,
    val episode: Int?,
    val season: Int?,
    val updateTime: Long,
    val isFromDownload: Boolean,
    val name: String,
    val url: String,
    val apiName: String,
    val type: String,
    val poster: String?,
    val position: Long,
    val duration: Long,
)

data class BookmarkRecord(
    val id: Int,
    val watchState: Int,
    val bookmarkedTime: Long,
    val latestUpdatedTime: Long,
    val name: String,
    val url: String,
    val apiName: String,
    val type: String,
    val posterUrl: String?,
    val year: Int?,
    val plot: String?,
)

data class PluginRecord(
    val internalName: String,
    val version: Int,
    val fileName: String,
    val sha256: String,
    val size: Long,
    val repositoryUrl: String,
    val url: String?,
)

data class Tombstone(val id: Int, val time: Long)

data class SyncScope(
    val plugins: Boolean,
    val history: Boolean,
    val bookmarks: Boolean,
) {
    val any: Boolean get() = plugins || history || bookmarks

    fun asQuery(): String = buildString {
        append("plugins=").append(if (plugins) 1 else 0)
        append("&history=").append(if (history) 1 else 0)
        append("&bookmarks=").append(if (bookmarks) 1 else 0)
    }

    companion object {
        val ALL = SyncScope(plugins = true, history = true, bookmarks = true)

        fun fromQuery(value: (String) -> String?): SyncScope = SyncScope(
            plugins = value("plugins") == "1",
            history = value("history") == "1",
            bookmarks = value("bookmarks") == "1",
        )
    }
}

data class DeviceInventory(
    val history: Int,
    val bookmarks: Int,
    val plugins: Int,
) {
    val isNew: Boolean get() = history == 0 && bookmarks == 0 && plugins == 0

    fun describe(): String = when {
        isNew -> "new device, nothing to overwrite"
        else -> "$history history, $bookmarks bookmarks, $plugins plugins"
    }
}

/**
 * What the user is about to do, in words, before anything is written.
 * Built from the two manifests so the screen can show which device holds the
 * newest data and which direction the copy will go.
 */
data class SyncPreview(
    val localName: String,
    val peerName: String,
    val localAccount: String,
    val peerAccount: String,
    val localAccountIndex: Int = -1,
    val peerAccountIndex: Int = -1,
    val local: DeviceInventory,
    val peer: DeviceInventory,
    val localNewestHistory: Long = 0L,
    val peerNewestHistory: Long = 0L,
    val localNewestBookmark: Long = 0L,
    val peerNewestBookmark: Long = 0L,
) {
    /**
     * Profiles are identified by index, not by name: two devices may both be
     * on profile 0 while calling it something different. Names are only a
     * fallback for older payloads that carry no index.
     */
    val accountsMatch: Boolean
        get() = when {
            localAccountIndex >= 0 && peerAccountIndex >= 0 ->
                localAccountIndex == peerAccountIndex
            localAccount.isBlank() || peerAccount.isBlank() -> true
            else -> localAccount.equals(peerAccount, ignoreCase = true)
        }

    val peerIsNew: Boolean get() = peer.isNew
    val localIsNew: Boolean get() = local.isNew

    /** One line that says what is about to happen. */
    fun headline(): String = when {
        peerIsNew -> "$peerName is empty. It will receive everything from this device."
        localIsNew -> "This device is empty. It will receive everything from $peerName."
        else -> "Both devices merge. Nothing here is replaced unless the other copy is newer."
    }

    fun detailLines(now: Long = System.currentTimeMillis()): List<String> = buildList {
        add("This device: ${local.describe()}")
        add("Other device: ${peer.describe()}")
        if (!accountsMatch) {
            add(
                "Different profiles: this device is on ${profile(localAccount, localAccountIndex)}, " +
                    "the other on ${profile(peerAccount, peerAccountIndex)}. " +
                    "Switch both to the same profile before syncing."
            )
        }
        add("Newest history: ${newestSide(localNewestHistory, peerNewestHistory, now)}")
        add("Newest bookmarks: ${newestSide(localNewestBookmark, peerNewestBookmark, now)}")
    }

    private fun newestSide(mine: Long, theirs: Long, now: Long): String = when {
        mine <= 0L && theirs <= 0L -> "none on either device"
        theirs > mine -> "$peerName, ${relative(theirs, now)}"
        mine > theirs -> "this device, ${relative(mine, now)}"
        else -> "same on both, ${relative(mine, now)}"
    }

    private fun profile(name: String, index: Int): String = when {
        name.isNotBlank() && index >= 0 -> "\"$name\" (profile ${index + 1})"
        name.isNotBlank() -> "\"$name\""
        index >= 0 -> "profile ${index + 1}"
        else -> "an unknown profile"
    }

    companion object {
        fun from(local: SyncPayload, peer: SyncPayload): SyncPreview = SyncPreview(
            localName = local.device,
            peerName = peer.device,
            localAccount = local.account,
            peerAccount = peer.account,
            localAccountIndex = local.accountIndex,
            peerAccountIndex = peer.accountIndex,
            local = DeviceInventory(local.historyCount, local.bookmarkCount, local.plugins.size),
            peer = DeviceInventory(peer.historyCount, peer.bookmarkCount, peer.plugins.size),
            localNewestHistory = local.newestHistoryTime,
            peerNewestHistory = peer.newestHistoryTime,
            localNewestBookmark = local.newestBookmarkTime,
            peerNewestBookmark = peer.newestBookmarkTime,
        )

        fun relative(time: Long, now: Long = System.currentTimeMillis()): String {
            if (time <= 0L) return "never"
            val delta = (now - time).coerceAtLeast(0L)
            val minutes = delta / 60_000
            val hours = delta / 3_600_000
            val days = delta / 86_400_000
            return when {
                minutes < 1 -> "just now"
                minutes < 60 -> "$minutes min ago"
                hours < 24 -> if (hours == 1L) "1 hour ago" else "$hours hours ago"
                days == 1L -> "yesterday"
                days < 30 -> "$days days ago"
                days < 365 -> "${days / 30} months ago"
                else -> "over a year ago"
            }
        }
    }
}

data class SyncPayload(
    val device: String = "device",
    val isNewDevice: Boolean = false,
    val account: String = "",
    val accountIndex: Int = -1,
    val historyCount: Int = 0,
    val bookmarkCount: Int = 0,
    val newestHistoryTime: Long = 0L,
    val newestBookmarkTime: Long = 0L,
    val history: List<HistoryRecord> = emptyList(),
    val bookmarks: List<BookmarkRecord> = emptyList(),
    val plugins: List<PluginRecord> = emptyList(),
    val repos: List<String> = emptyList(),
    val historyTombstones: List<Tombstone> = emptyList(),
    val bookmarkTombstones: List<Tombstone> = emptyList(),
    val warnings: List<String> = emptyList(),
) {
    /** Keeps only the sections the user asked to sync. */
    fun filtered(scope: SyncScope): SyncPayload = copy(
        history = if (scope.history) history else emptyList(),
        historyTombstones = if (scope.history) historyTombstones else emptyList(),
        bookmarks = if (scope.bookmarks) bookmarks else emptyList(),
        bookmarkTombstones = if (scope.bookmarks) bookmarkTombstones else emptyList(),
        plugins = if (scope.plugins) plugins else emptyList(),
        repos = if (scope.plugins) repos else emptyList(),
    )
}

data class MergePlan(
    val historyWrites: List<HistoryRecord>,
    val historyDeletes: List<Int>,
    val bookmarkWrites: List<BookmarkRecord>,
    val bookmarkDeletes: List<Int>,
    val pluginsToInstall: List<PluginRecord>,
    val reposToAdd: List<String>,
    val historyTombstonesToStore: List<Tombstone>,
    val bookmarkTombstonesToStore: List<Tombstone>,
    val historyAdded: Int,
    val historyUpdated: Int,
    val bookmarksAdded: Int,
    val bookmarksUpdated: Int,
) {
    val isEmpty: Boolean
        get() = historyWrites.isEmpty() && historyDeletes.isEmpty() &&
            bookmarkWrites.isEmpty() && bookmarkDeletes.isEmpty() &&
            pluginsToInstall.isEmpty() && reposToAdd.isEmpty()
}

/**
 * Decides what a device has to change to reach the union of both sides.
 * Newest write wins; deletions only win over older data.
 */
object MergePlanner {

    fun plan(local: SyncPayload, remote: SyncPayload): MergePlan {
        val localHistory = local.history.associateBy { it.parentId }
        val incomingHistory = remote.history
            .groupBy { it.parentId }
            .mapValues { (_, rows) -> rows.maxByOrNull { it.updateTime }!! }

        val historyWrites = mutableListOf<HistoryRecord>()
        var historyAdded = 0
        var historyUpdated = 0
        val writtenHistory = mutableSetOf<Int>()

        incomingHistory.forEach { (id, record) ->
            val tomb = remote.historyTombstones.firstOrNull { it.id == id }
            // The peer deleted this item after the copy it is sending us.
            if (tomb != null && tomb.time >= record.updateTime) return@forEach

            val mine = localHistory[id]
            when {
                mine == null -> {
                    historyWrites += record
                    historyAdded++
                    writtenHistory += id
                }
                record.updateTime > mine.updateTime -> {
                    historyWrites += record
                    historyUpdated++
                    writtenHistory += id
                }
            }
        }

        val historyDeletes = remote.historyTombstones.mapNotNull { tomb ->
            if (tomb.id in writtenHistory) return@mapNotNull null
            val mine = localHistory[tomb.id] ?: return@mapNotNull null
            if (mine.updateTime <= tomb.time) tomb.id else null
        }.distinct()

        val keptHistory = localHistory.keys - historyDeletes.toSet()
        val historyTombstonesToStore = remote.historyTombstones.filter { it.id !in keptHistory }

        val localBookmarks = local.bookmarks.associateBy { it.id }
        val incomingBookmarks = remote.bookmarks
            .groupBy { it.id }
            .mapValues { (_, rows) -> rows.maxByOrNull { it.bookmarkedTime }!! }

        val bookmarkWrites = mutableListOf<BookmarkRecord>()
        var bookmarksAdded = 0
        var bookmarksUpdated = 0
        val writtenBookmarks = mutableSetOf<Int>()

        incomingBookmarks.forEach { (id, record) ->
            val tomb = remote.bookmarkTombstones.firstOrNull { it.id == id }
            if (tomb != null && tomb.time >= record.bookmarkedTime) return@forEach

            val mine = localBookmarks[id]
            when {
                mine == null -> {
                    bookmarkWrites += record
                    bookmarksAdded++
                    writtenBookmarks += id
                }
                record.bookmarkedTime > mine.bookmarkedTime -> {
                    bookmarkWrites += record
                    bookmarksUpdated++
                    writtenBookmarks += id
                }
            }
        }

        val bookmarkDeletes = remote.bookmarkTombstones.mapNotNull { tomb ->
            if (tomb.id in writtenBookmarks) return@mapNotNull null
            val mine = localBookmarks[tomb.id] ?: return@mapNotNull null
            if (mine.bookmarkedTime <= tomb.time) tomb.id else null
        }.distinct()

        val keptBookmarks = localBookmarks.keys - bookmarkDeletes.toSet()
        val bookmarkTombstonesToStore = remote.bookmarkTombstones.filter { it.id !in keptBookmarks }

        val localPlugins = local.plugins.associateBy { it.internalName }
        val pluginsToInstall = remote.plugins.filter { candidate ->
            val mine = localPlugins[candidate.internalName]
            // Only move forward; equal versions with different builds must not ping-pong.
            mine == null || candidate.version > mine.version
        }

        val reposToAdd = remote.repos
            .filter { it.isNotBlank() && it !in local.repos }
            .distinct()

        return MergePlan(
            historyWrites = historyWrites,
            historyDeletes = historyDeletes,
            bookmarkWrites = bookmarkWrites,
            bookmarkDeletes = bookmarkDeletes,
            pluginsToInstall = pluginsToInstall,
            reposToAdd = reposToAdd,
            historyTombstonesToStore = historyTombstonesToStore,
            bookmarkTombstonesToStore = bookmarkTombstonesToStore,
            historyAdded = historyAdded,
            historyUpdated = historyUpdated,
            bookmarksAdded = bookmarksAdded,
            bookmarksUpdated = bookmarksUpdated,
        )
    }
}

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
) {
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

        val bookmarks = bookmarksAdded + bookmarksUpdated + bookmarksDeleted
        if (bookmarks > 0) {
            lines += "Bookmarks: $bookmarksAdded new, $bookmarksUpdated updated, $bookmarksDeleted removed"
        }

        if (pluginsInstalled > 0) lines += "Plugins installed: $pluginsInstalled"
        if (pluginsSent > 0) lines += "Plugins sent: $pluginsSent"
        if (reposAdded > 0) lines += "Repositories added: $reposAdded"

        if (lines.isEmpty()) lines += "Already up to date."

        lines += "Finished in " + String.format(Locale.US, "%.1f", durationMs / 1000.0) + "s"

        if (errors.isNotEmpty()) {
            lines += "Problems:"
            errors.take(6).forEach { lines += "- $it" }
            if (errors.size > 6) lines += "- and ${errors.size - 6} more"
        }

        return lines.joinToString("\n")
    }
}

/**
 * Line based wire format. Every field is escaped so `|` and newlines inside
 * titles cannot corrupt the payload.
 *
 * DS1
 * device=...
 * new=1
 * account=...
 * accountIndex=0
 * ih=...
 * ib=...
 * nht=...
 * nbt=...
 * H|parentId|episodeId|episode|season|updateTime|isFromDownload|name|url|apiName|type|poster|pos|dur
 * B|id|watchState|bookmarkedTime|latestUpdatedTime|name|url|apiName|type|poster|year|plot
 * P|internalName|version|fileName|sha256|size|repositoryUrl|url
 * R|url
 * TH|id|time
 * TB|id|time
 */
object SyncWire {

    private const val HEADER = "DS1"

    fun encode(payload: SyncPayload): String = buildString {
        append(HEADER).append('\n')
        append("device=").append(escape(payload.device)).append('\n')
        append("new=").append(if (payload.isNewDevice) "1" else "0").append('\n')
        append("account=").append(escape(payload.account)).append('\n')
        append("accountIndex=").append(payload.accountIndex).append('\n')
        append("ih=").append(payload.historyCount).append('\n')
        append("ib=").append(payload.bookmarkCount).append('\n')
        append("nht=").append(payload.newestHistoryTime).append('\n')
        append("nbt=").append(payload.newestBookmarkTime).append('\n')

        payload.history.forEach { row ->
            append("H")
            append('|').append(row.parentId)
            append('|').append(row.episodeId ?: "")
            append('|').append(row.episode ?: "")
            append('|').append(row.season ?: "")
            append('|').append(row.updateTime)
            append('|').append(if (row.isFromDownload) "1" else "0")
            append('|').append(escape(row.name))
            append('|').append(escape(row.url))
            append('|').append(escape(row.apiName))
            append('|').append(escape(row.type))
            append('|').append(escape(row.poster))
            append('|').append(row.position)
            append('|').append(row.duration)
            append('\n')
        }

        payload.bookmarks.forEach { row ->
            append("B")
            append('|').append(row.id)
            append('|').append(row.watchState)
            append('|').append(row.bookmarkedTime)
            append('|').append(row.latestUpdatedTime)
            append('|').append(escape(row.name))
            append('|').append(escape(row.url))
            append('|').append(escape(row.apiName))
            append('|').append(escape(row.type))
            append('|').append(escape(row.posterUrl))
            append('|').append(row.year ?: "")
            append('|').append(escape(row.plot))
            append('\n')
        }

        payload.plugins.forEach { row ->
            append("P")
            append('|').append(escape(row.internalName))
            append('|').append(row.version)
            append('|').append(escape(row.fileName))
            append('|').append(escape(row.sha256))
            append('|').append(row.size)
            append('|').append(escape(row.repositoryUrl))
            append('|').append(escape(row.url))
            append('\n')
        }

        payload.repos.forEach { url ->
            append("R|").append(escape(url)).append('\n')
        }

        payload.historyTombstones.forEach { tomb ->
            append("TH|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.bookmarkTombstones.forEach { tomb ->
            append("TB|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }
    }

    /** Returns null when the text is not a DeviceSync payload at all. */
    fun decode(text: String): SyncPayload? {
        val lines = text.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() }
            .toList()

        if (lines.isEmpty() || lines.first() != HEADER) return null

        var device = "device"
        var isNew = false
        var account = ""
        var accountIndex = -1
        var historyCount = 0
        var bookmarkCount = 0
        var newestHistoryTime = 0L
        var newestBookmarkTime = 0L
        val history = mutableListOf<HistoryRecord>()
        val bookmarks = mutableListOf<BookmarkRecord>()
        val plugins = mutableListOf<PluginRecord>()
        val repos = mutableListOf<String>()
        val historyTombstones = mutableListOf<Tombstone>()
        val bookmarkTombstones = mutableListOf<Tombstone>()
        val warnings = mutableListOf<String>()

        lines.drop(1).forEach { line ->
            when {
                line.startsWith("device=") -> device = unescape(line.substringAfter('='))
                line.startsWith("new=") -> isNew = line.substringAfter('=') == "1"
                line.startsWith("account=") -> account = unescape(line.substringAfter('='))
                line.startsWith("accountIndex=") -> accountIndex = line.substringAfter('=').toIntOrNull() ?: -1
                line.startsWith("ih=") -> historyCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("ib=") -> bookmarkCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("nht=") -> newestHistoryTime = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("nbt=") -> newestBookmarkTime = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("H|") -> {
                    val parsed = decodeHistory(line)
                    if (parsed == null) warnings += "Skipped a malformed history row."
                    else history += parsed
                }
                line.startsWith("B|") -> {
                    val parsed = decodeBookmark(line)
                    if (parsed == null) warnings += "Skipped a malformed bookmark row."
                    else bookmarks += parsed
                }
                line.startsWith("P|") -> {
                    val parsed = decodePlugin(line)
                    if (parsed == null) warnings += "Skipped a malformed plugin row."
                    else plugins += parsed
                }
                line.startsWith("R|") -> {
                    val url = unescape(line.substringAfter('|'))
                    if (url.isNotBlank()) repos += url
                }
                line.startsWith("TH|") -> decodeTombstone(line)?.let { historyTombstones += it }
                line.startsWith("TB|") -> decodeTombstone(line)?.let { bookmarkTombstones += it }
                else -> warnings += "Skipped an unknown row."
            }
        }

        return SyncPayload(
            device = device,
            isNewDevice = isNew,
            account = account,
            accountIndex = accountIndex,
            historyCount = historyCount,
            bookmarkCount = bookmarkCount,
            newestHistoryTime = newestHistoryTime,
            newestBookmarkTime = newestBookmarkTime,
            history = history,
            bookmarks = bookmarks,
            plugins = plugins,
            repos = repos,
            historyTombstones = historyTombstones,
            bookmarkTombstones = bookmarkTombstones,
            warnings = warnings,
        )
    }

    private fun decodeHistory(line: String): HistoryRecord? {
        val f = line.split('|')
        if (f.size < 14) return null
        val parentId = f[1].toIntOrNull() ?: return null
        val updateTime = f[5].toLongOrNull() ?: return null
        return HistoryRecord(
            parentId = parentId,
            episodeId = f[2].toIntOrNull(),
            episode = f[3].toIntOrNull(),
            season = f[4].toIntOrNull(),
            updateTime = updateTime,
            isFromDownload = f[6] == "1",
            name = unescape(f[7]),
            url = unescape(f[8]),
            apiName = unescape(f[9]),
            type = unescape(f[10]),
            poster = unescape(f[11]).ifEmpty { null },
            position = f[12].toLongOrNull() ?: 0L,
            duration = f[13].toLongOrNull() ?: 0L,
        )
    }

    private fun decodeBookmark(line: String): BookmarkRecord? {
        val f = line.split('|')
        if (f.size < 12) return null
        val id = f[1].toIntOrNull() ?: return null
        val watchState = f[2].toIntOrNull() ?: return null
        val bookmarkedTime = f[3].toLongOrNull() ?: return null
        val latestUpdatedTime = f[4].toLongOrNull() ?: return null
        return BookmarkRecord(
            id = id,
            watchState = watchState,
            bookmarkedTime = bookmarkedTime,
            latestUpdatedTime = latestUpdatedTime,
            name = unescape(f[5]),
            url = unescape(f[6]),
            apiName = unescape(f[7]),
            type = unescape(f[8]),
            posterUrl = unescape(f[9]).ifEmpty { null },
            year = f[10].toIntOrNull(),
            plot = unescape(f[11]).ifEmpty { null },
        )
    }

    private fun decodePlugin(line: String): PluginRecord? {
        val f = line.split('|')
        if (f.size < 8) return null
        val version = f[2].toIntOrNull() ?: return null
        val size = f[5].toLongOrNull() ?: return null
        return PluginRecord(
            internalName = unescape(f[1]),
            version = version,
            fileName = unescape(f[3]),
            sha256 = unescape(f[4]),
            size = size,
            repositoryUrl = unescape(f[6]),
            url = unescape(f[7]).ifEmpty { null },
        )
    }

    private fun decodeTombstone(line: String): Tombstone? {
        val f = line.split('|')
        if (f.size < 3) return null
        val id = f[1].toIntOrNull() ?: return null
        val time = f[2].toLongOrNull() ?: return null
        return Tombstone(id, time)
    }

    fun escape(value: String?): String {
        if (value == null) return ""
        val builder = StringBuilder(value.length + 8)
        for (char in value) {
            when (char) {
                '%' -> builder.append("%25")
                '|' -> builder.append("%7C")
                '\n' -> builder.append("%0A")
                '\r' -> builder.append("%0D")
                else -> builder.append(char)
            }
        }
        return builder.toString()
    }

    fun unescape(value: String): String {
        if (value.indexOf('%') < 0) return value
        val builder = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%' && index + 2 < value.length) {
                val code = value.substring(index + 1, index + 3).toIntOrNull(16)
                if (code != null) {
                    builder.append(code.toChar())
                    index += 3
                    continue
                }
            }
            builder.append(char)
            index++
        }
        return builder.toString()
    }
}

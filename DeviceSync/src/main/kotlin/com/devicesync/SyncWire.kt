package com.devicesync

/**
 * Line-based wire format. Every string field is `%`-escaped so `|` and newlines inside
 * titles, URLs, or descriptions never corrupt a row.
 *
 * DS1
 * device=...
 * new=0|1
 * account=...
 * accountIndex=...
 * ih=...
 * ib=...
 * iw=...
 * nht=...
 * nbt=...
 * H|parentId|episodeId|episode|season|updateTime|isFromDownload|name|url|apiName|type|poster|pos|dur
 * B|id|watchState|bookmarkedTime|latestUpdatedTime|name|url|apiName|type|poster|year|plot
 * P|internalName|version|fileName|sha256|size|repositoryUrl|url[|updatedAt]
 * R|url[|updatedAt]
 * WE|episodeId|updatedAt
 * EP|episodeId|position|duration
 * PS|compositeKey|type|value|updatedAt
 * TPS|compositeKey|time
 * TH|id|time
 * TB|id|time
 * TW|id|time
 * TP|internalName|time
 * TR|repoUrl|time
 * D|deviceId|deviceName|accountIndex|accountName|lastSeenAt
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
        if (payload.watchedCount > 0) {
            append("iw=").append(payload.watchedCount).append('\n')
        }
        append("nht=").append(payload.newestHistoryTime).append('\n')
        append("nbt=").append(payload.newestBookmarkTime).append('\n')
        if (payload.dbEpoch > 0L) {
            append("epoch=").append(payload.dbEpoch).append('\n')
        }
        if (payload.hlcTime > 0L) {
            append("hlc=").append(payload.hlcTime).append(':').append(payload.hlcLogical).append('\n')
        }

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
            if (row.updatedAt > 0L) append('|').append(row.updatedAt)
            append('\n')
        }

        payload.repos.forEach { url ->
            append("R|").append(escape(url))
            val ts = payload.repoUpdatedAt[url] ?: 0L
            if (ts > 0L) append('|').append(ts)
            append('\n')
        }

        payload.historyTombstones.forEach { tomb ->
            append("TH|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.bookmarkTombstones.forEach { tomb ->
            append("TB|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.watchedEpisodes.forEach { row ->
            append("WE|").append(row.id).append('|').append(row.updatedAt).append('\n')
        }

        payload.episodeProgress.forEach { row ->
            append("EP|").append(row.episodeId).append('|').append(row.position).append('|').append(row.duration).append('\n')
        }

        payload.watchedTombstones.forEach { tomb ->
            append("TW|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.pluginTombstones.forEach { tomb ->
            append("TP|").append(escape(tomb.key)).append('|').append(tomb.time).append('\n')
        }

        payload.repoTombstones.forEach { tomb ->
            append("TR|").append(escape(tomb.key)).append('|').append(tomb.time).append('\n')
        }

        payload.pluginSettings.forEach { setting ->
            append("PS|").append(escape(setting.key))
                .append('|').append(escape(setting.valueType))
                .append('|').append(escape(setting.value))
                .append('|').append(setting.updatedAt)
                .append('\n')
        }

        payload.pluginSettingTombstones.forEach { tomb ->
            append("TPS|").append(escape(tomb.key)).append('|').append(tomb.time).append('\n')
        }

        payload.knownDevices.forEach { dev ->
            append("D")
            append('|').append(escape(dev.deviceId))
            append('|').append(escape(dev.deviceName))
            append('|').append(dev.accountIndex)
            append('|').append(escape(dev.accountName))
            append('|').append(dev.lastSeenAt)
            append('\n')
        }
    }

    /** Returns null when the text is not a DeviceSync payload at all. */
    fun decode(text: String): SyncPayload? = decodeInternal(text, requireHeader = true, fallbackAccountIndex = -1)

    /**
     * Best-effort recovery parser for corrupted or truncated `.ds1` backups whose header
     * line was damaged. Extracts every valid record so merge rules can heal the database.
     */
    fun decodeLenient(text: String, fallbackAccountIndex: Int = -1): SyncPayload? =
        decode(text) ?: decodeInternal(text, requireHeader = false, fallbackAccountIndex = fallbackAccountIndex)

    private fun decodeInternal(
        text: String,
        requireHeader: Boolean,
        fallbackAccountIndex: Int,
    ): SyncPayload? {
        val lines = text.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() }
            .toList()

        if (lines.isEmpty()) return null
        val hasHeader = lines.first() == HEADER
        if (requireHeader && !hasHeader) return null

        var device = "device"
        var isNew = false
        var account = ""
        var accountIndex = fallbackAccountIndex
        var historyCount = 0
        var bookmarkCount = 0
        var watchedCount = 0
        var newestHistoryTime = 0L
        var newestBookmarkTime = 0L
        var dbEpoch = 0L
        var hlcTime = 0L
        var hlcLogical = 0
        var parsedValidRecordOrMeta = false

        val history = mutableListOf<HistoryRecord>()
        val bookmarks = mutableListOf<BookmarkRecord>()
        val plugins = mutableListOf<PluginRecord>()
        val repos = mutableListOf<String>()
        val historyTombstones = mutableListOf<Tombstone>()
        val bookmarkTombstones = mutableListOf<Tombstone>()
        val watchedEpisodes = mutableListOf<WatchedEpisodeRecord>()
        val episodeProgress = mutableListOf<EpisodeProgressRecord>()
        val watchedTombstones = mutableListOf<Tombstone>()
        val knownDevices = mutableListOf<DeviceRecord>()
        val pluginTombstones = mutableListOf<KeyTombstone>()
        val repoTombstones = mutableListOf<KeyTombstone>()
        val repoUpdatedAt = linkedMapOf<String, Long>()
        val pluginSettings = mutableListOf<PluginSettingRecord>()
        val pluginSettingTombstones = mutableListOf<KeyTombstone>()
        val warnings = mutableListOf<String>()
        if (!hasHeader) warnings += "Missing header; recovered valid rows."

        val bodyLines = if (hasHeader) lines.drop(1) else lines
        bodyLines.forEach { line ->
            when {
                line.startsWith("device=") -> {
                    device = unescape(line.substringAfter('='))
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("new=") -> isNew = line.substringAfter('=') == "1"
                line.startsWith("account=") -> {
                    account = unescape(line.substringAfter('='))
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("accountIndex=") -> {
                    accountIndex = line.substringAfter('=').toIntOrNull() ?: fallbackAccountIndex
                }
                line.startsWith("ih=") -> historyCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("ib=") -> bookmarkCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("iw=") -> watchedCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("nht=") -> newestHistoryTime = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("nbt=") -> newestBookmarkTime = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("epoch=") -> dbEpoch = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("hlc=") -> HlcTimestamp.parse(line.substringAfter('='))?.let {
                    hlcTime = it.physicalMs
                    hlcLogical = it.logical
                }
                line.startsWith("H|") -> {
                    val parsed = decodeHistory(line)
                    if (parsed == null) warnings += "Skipped a malformed history row."
                    else {
                        history += parsed
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("B|") -> {
                    val parsed = decodeBookmark(line)
                    if (parsed == null) warnings += "Skipped a malformed bookmark row."
                    else {
                        bookmarks += parsed
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("P|") -> {
                    val parsed = decodePlugin(line)
                    if (parsed == null) warnings += "Skipped a malformed plugin row."
                    else {
                        plugins += parsed
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("R|") -> {
                    val parts = line.split('|')
                    val url = parts.getOrNull(1)?.let(::unescape).orEmpty()
                    if (url.isNotBlank()) {
                        repos += url
                        parts.getOrNull(2)?.toLongOrNull()?.let { if (it > 0L) repoUpdatedAt[url] = it }
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("TH|") -> decodeTombstone(line)?.let {
                    historyTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TB|") -> decodeTombstone(line)?.let {
                    bookmarkTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("WE|") -> decodeTombstone(line)?.let {
                    watchedEpisodes += WatchedEpisodeRecord(it.id, it.time)
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("EP|") -> decodeEpisodeProgress(line)?.let {
                    episodeProgress += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TW|") -> decodeTombstone(line)?.let {
                    watchedTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TP|") -> decodeKeyTombstone(line)?.let {
                    pluginTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TR|") -> decodeKeyTombstone(line)?.let {
                    repoTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("PS|") -> decodePluginSetting(line)?.let {
                    pluginSettings += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TPS|") -> decodeKeyTombstone(line)?.let {
                    pluginSettingTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("D|") -> decodeDevice(line)?.let {
                    knownDevices += it
                    parsedValidRecordOrMeta = true
                }
                else -> warnings += "Skipped an unknown row."
            }
        }

        if (!hasHeader && !parsedValidRecordOrMeta) return null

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
            watchedCount = watchedCount,
            watchedEpisodes = watchedEpisodes,
            episodeProgress = episodeProgress,
            watchedTombstones = watchedTombstones,
            knownDevices = knownDevices,
            pluginTombstones = pluginTombstones,
            repoTombstones = repoTombstones,
            repoUpdatedAt = repoUpdatedAt,
            pluginSettings = pluginSettings,
            pluginSettingTombstones = pluginSettingTombstones,
            dbEpoch = dbEpoch,
            hlcTime = hlcTime,
            hlcLogical = hlcLogical,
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
            updatedAt = f.getOrNull(8)?.toLongOrNull() ?: 0L,
        )
    }

    private fun decodeTombstone(line: String): Tombstone? {
        val f = line.split('|')
        if (f.size < 3) return null
        val id = f[1].toIntOrNull() ?: return null
        val time = f[2].toLongOrNull() ?: return null
        return Tombstone(id, time)
    }

    private fun decodeKeyTombstone(line: String): KeyTombstone? {
        val f = line.split('|')
        if (f.size < 3) return null
        val key = unescape(f[1]).takeIf { it.isNotBlank() } ?: return null
        val time = f[2].toLongOrNull() ?: return null
        return KeyTombstone(key, time)
    }

    private fun decodePluginSetting(line: String): PluginSettingRecord? {
        val f = line.split('|')
        if (f.size < 5) return null
        val key = unescape(f[1]).takeIf { it.isNotBlank() } ?: return null
        val valueType = unescape(f[2]).takeIf { it in VALID_SETTING_TYPES } ?: return null
        val value = unescape(f[3])
        val updatedAt = f[4].toLongOrNull() ?: return null
        return PluginSettingRecord(key, valueType, value, updatedAt)
    }

    private val VALID_SETTING_TYPES = setOf("S", "B", "I", "L", "F", "SS")

    private fun decodeEpisodeProgress(line: String): EpisodeProgressRecord? {
        val f = line.split('|')
        if (f.size < 4) return null
        val episodeId = f[1].toIntOrNull() ?: return null
        val position = f[2].toLongOrNull() ?: return null
        val duration = f[3].toLongOrNull() ?: return null
        return EpisodeProgressRecord(episodeId, position, duration)
    }

    private fun decodeDevice(line: String): DeviceRecord? {
        val f = line.split('|')
        if (f.size < 6) return null
        val deviceId = unescape(f[1]).takeIf { it.isNotBlank() } ?: return null
        val accountIndex = f[3].toIntOrNull() ?: -1
        val lastSeenAt = f[5].toLongOrNull() ?: return null
        return DeviceRecord(
            deviceId = deviceId,
            deviceName = unescape(f[2]),
            accountIndex = accountIndex,
            accountName = unescape(f[4]),
            lastSeenAt = lastSeenAt,
        )
    }

    fun escape(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        val builder = StringBuilder(value.length)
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

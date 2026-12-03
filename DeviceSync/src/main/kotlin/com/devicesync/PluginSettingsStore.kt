package com.devicesync

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import com.lagradost.cloudstream3.utils.RESULT_RESUME_WATCHING
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE_DATA
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR
import com.lagradost.cloudstream3.utils.VIDEO_WATCH_STATE
import java.io.File

/**
 * Reads and writes CloudStream extension/plugin settings across:
 * 1. CloudStream's shared plugin store (`PREFERENCES_NAME` = `"rebuild_preference"` via `CloudStreamApp.setKey`)
 * 2. Custom plugin-created `SharedPreferences` XML files in `<dataDir>/shared_prefs/`
 *
 * Strictly excludes DeviceSync auth/ledger prefs, CloudStream history/bookmarks/plugin binaries,
 * third-party tracker OAuth tokens, and large cached blobs.
 */
object PluginSettingsStore {

    internal const val MAX_VALUE_CHARS = 16_384
    internal const val MAX_SETTING_COUNT = 250

    private val excludedDataStorePrefixesOrParts = listOf(
        "plugins_key",
        "repositories_key",
        VIDEO_POS_DUR.lowercase(),
        VIDEO_WATCH_STATE.lowercase(),
        RESULT_WATCH_STATE_DATA.lowercase(),
        RESULT_WATCH_STATE.lowercase(),
        "result_subscribed_state_data",
        "result_favorites_state_data",
        RESULT_RESUME_WATCHING.lowercase(),
        "result_resume_watching",
        "result_episode",
        "result_season",
        "result_dub",
        DOWNLOAD_HEADER_CACHE.lowercase(),
        DOWNLOAD_HEADER_CACHE_BACKUP.lowercase(),
        DOWNLOAD_EPISODE_CACHE.lowercase(),
        DOWNLOAD_EPISODE_CACHE_BACKUP.lowercase(),
        "anilist_",
        "kitsu_",
        "mal_",
        "simkl_",
        "account_token",
        "account_ids",
        "biometric_key",
        "nginx_user",
        "open_subtitles_user",
        "subdl_user",
        "download_path",
        "backup_path",
        "backup_dir_path",
        "download_info",
        "resume_in_queue",
        "resume_packages",
        "queue_key",
        "auto_download_plugins",
        "cs3-votes/",
        "last_opened",
        "version_name",
        "file_delete",
        "home_key_",
        "current_account",
        "video_player_alpha_key",
        "jsdelivr_proxy",
        "devicesync",
    )

    private val excludedPrefFileExact = setOf(
        PREFERENCES_NAME.lowercase(),
        GitHubAuth.PREFS.lowercase(),
        GitHubAuth.PREFS_IDENTITY.lowercase(),
        "devicesync_ledger",
    )

    private val excludedPrefFilePrefixes = listOf(
        "devicesync",
        "com.lagradost.",
        "com.google.",
        "androidx.",
        "org.acra",
        "acra",
        "webview",
        "exoplayer",
        "firebase",
        "coil",
        "ktor",
        "cronet",
        "workmanager",
        "bugsnag",
        "leakcanary",
        "chucker",
        "okhttp",
        "gms",
    )

    private val volatileOrSecretParts = listOf(
        "_token",
        "token_",
        "_secret",
        "secret_",
        "password",
        "passwd",
        "private_key",
        "oauth",
        "jwt",
        "bearer",
        "api_key",
        "apikey",
        "session",
        "cookie",
        "csrf",
        "_timestamp",
        "timestamp_",
        "_last_check",
        "_last_sync",
        "_last_fetch",
        "_last_update",
        "_last_run",
        "_last_used",
        "_expiry",
        "_expires",
        "expires_at",
        "expire_at",
        "ttl_ms",
        "_etag",
        "etag_",
        "_nonce",
        "_cursor",
        "backoff",
        "_retry",
        "rate_limit",
    )

    internal sealed class SettingTarget {
        data class DataStoreKey(val rawKey: String) : SettingTarget()
        data class SharedPrefKey(val prefName: String, val rawKey: String) : SettingTarget()
    }

    internal fun isVolatileOrSecretKey(lowerKey: String): Boolean {
        if (lowerKey.startsWith("cached_") || lowerKey.startsWith("tmp_") ||
            lowerKey.endsWith("_cache") || lowerKey.endsWith("_cached") ||
            lowerKey.endsWith("_html") || lowerKey.contains("_cache_") ||
            lowerKey == "token" || lowerKey == "secret"
        ) {
            return true
        }
        return volatileOrSecretParts.any { lowerKey.contains(it) }
    }

    internal fun isSyncablePrefFile(fileName: String, appPackageName: String? = null): Boolean {
        val base = fileName.trim().removeSuffix(".xml")
        if (base.isBlank() || '/' in base || '\\' in base) return false
        val lower = base.lowercase()
        if (lower in excludedPrefFileExact) return false
        if (!appPackageName.isNullOrBlank() && lower == "${appPackageName.lowercase()}_preferences") {
            return false
        }
        if (lower == "com.lagradost.cloudstream3_preferences" ||
            lower == "com.lagradost.cloudstream3.prerelease_preferences"
        ) {
            return false
        }
        return excludedPrefFilePrefixes.none { lower.startsWith(it) }
    }

    internal fun isSyncableDataStoreKey(rawKey: String, activeAccountIndex: Int): Boolean {
        if (rawKey.isBlank() || rawKey.length > 512) return false
        val slash = rawKey.indexOf('/')
        val bare = if (slash > 0 && rawKey.substring(0, slash).all { it in '0'..'9' }) {
            if (rawKey.substring(0, slash) != activeAccountIndex.coerceAtLeast(0).toString()) {
                return false
            }
            rawKey.substring(slash + 1)
        } else {
            rawKey
        }
        if (bare.isBlank()) return false
        val lower = bare.lowercase()
        if (isVolatileOrSecretKey(lower)) return false
        return excludedDataStorePrefixesOrParts.none { excluded ->
            lower == excluded || lower.contains(excluded)
        }
    }

    internal fun isSyncableCustomKey(rawKey: String): Boolean {
        if (rawKey.isBlank() || rawKey.length > 512) return false
        return !isVolatileOrSecretKey(rawKey.lowercase())
    }

    internal fun compositeKeyForDataStore(rawKey: String): String = "ds/$rawKey"

    internal fun compositeKeyForSharedPref(prefName: String, rawKey: String): String = "sp/$prefName/$rawKey"

    internal fun parseCompositeKey(compositeKey: String): SettingTarget? {
        if (compositeKey.startsWith("ds/")) {
            val k = compositeKey.removePrefix("ds/")
            return if (k.isNotBlank()) SettingTarget.DataStoreKey(k) else null
        }
        if (compositeKey.startsWith("sp/")) {
            val rest = compositeKey.removePrefix("sp/")
            val sep = rest.indexOf('/')
            if (sep <= 0 || sep >= rest.lastIndex) return null
            val prefName = rest.substring(0, sep)
            val rawKey = rest.substring(sep + 1)
            return if (prefName.isNotBlank() && rawKey.isNotBlank()) SettingTarget.SharedPrefKey(prefName, rawKey) else null
        }
        return null
    }

    internal fun encodeValue(raw: Any?): Pair<String, String>? = when (raw) {
        is Boolean -> "B" to (if (raw) "1" else "0")
        is Int -> "I" to raw.toString()
        is Long -> "L" to raw.toString()
        is Float -> "F" to raw.toString()
        is String -> if (raw.length <= MAX_VALUE_CHARS) "S" to raw else null
        is Set<*> -> {
            val items = raw.filterIsInstance<String>()
            if (items.size != raw.size) null
            else {
                val joined = items.sorted().joinToString("\n") { SyncWire.escape(it) }
                if (joined.length <= MAX_VALUE_CHARS) "SS" to joined else null
            }
        }
        else -> null
    }

    internal fun fingerprint(valueType: String, value: String): String = "$valueType:$value"

    internal fun collectFromMaps(
        dataStoreMap: Map<String, Any?>,
        customPrefMaps: Map<String, Map<String, Any?>>,
        activeAccountIndex: Int,
        appPackageName: String? = null,
        recordedTimes: Map<String, Long> = emptyMap(),
        defaultTimestamp: Long = 1L,
    ): List<PluginSettingRecord> {
        val out = LinkedHashMap<String, PluginSettingRecord>()

        dataStoreMap.entries
            .sortedBy { it.key }
            .forEach { (key, value) ->
                if (!isSyncableDataStoreKey(key, activeAccountIndex)) return@forEach
                val (type, encoded) = encodeValue(value) ?: return@forEach
                val cKey = compositeKeyForDataStore(key)
                out[cKey] = PluginSettingRecord(
                    key = cKey,
                    valueType = type,
                    value = encoded,
                    updatedAt = recordedTimes[cKey] ?: defaultTimestamp,
                )
            }

        customPrefMaps.entries
            .sortedBy { it.key }
            .forEach { (prefName, entries) ->
                if (!isSyncablePrefFile(prefName, appPackageName)) return@forEach
                    entries.entries
                        .sortedBy { it.key }
                        .forEach { (key, value) ->
                            if (!isSyncableCustomKey(key)) return@forEach
                            val (type, encoded) = encodeValue(value) ?: return@forEach
                        val cKey = compositeKeyForSharedPref(prefName, key)
                        out[cKey] = PluginSettingRecord(
                            key = cKey,
                            valueType = type,
                            value = encoded,
                            updatedAt = recordedTimes[cKey] ?: defaultTimestamp,
                        )
                    }
            }

        return out.values.take(MAX_SETTING_COUNT)
    }

    fun readSnapshot(
        context: Context,
        activeAccountIndex: Int = DataStoreHelper.selectedKeyIndex.coerceAtLeast(0),
        recordedTimes: Map<String, Long> = emptyMap(),
        defaultTimestamp: Long = 1L,
    ): List<PluginSettingRecord> = runCatching {
        val dsPrefs = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val pkg = runCatching { context.packageName }.getOrNull()
        val customMaps = linkedMapOf<String, Map<String, Any?>>()
        val sharedPrefsDir = sharedPrefsDirectory(context)
        sharedPrefsDir?.listFiles { file ->
            file.isFile && file.extension.equals("xml", ignoreCase = true)
        }?.sortedBy { it.name }?.forEach { xmlFile ->
            val prefName = xmlFile.nameWithoutExtension
            if (!isSyncablePrefFile(prefName, pkg)) return@forEach
            val sp = runCatching { context.getSharedPreferences(prefName, Context.MODE_PRIVATE) }.getOrNull()
                ?: return@forEach
            @Suppress("UNCHECKED_CAST")
            val all = runCatching { sp.all as Map<String, Any?> }.getOrNull() ?: return@forEach
            if (all.isNotEmpty()) customMaps[prefName] = all
        }

        @Suppress("UNCHECKED_CAST")
        val dsMap = runCatching { dsPrefs.all as Map<String, Any?> }.getOrDefault(emptyMap())
        collectFromMaps(
            dataStoreMap = dsMap,
            customPrefMaps = customMaps,
            activeAccountIndex = activeAccountIndex,
            appPackageName = pkg,
            recordedTimes = recordedTimes,
            defaultTimestamp = defaultTimestamp,
        )
    }.getOrDefault(emptyList())

    fun applyChanges(
        context: Context,
        writes: List<PluginSettingRecord>,
        deletes: List<String>,
        activeAccountIndex: Int = DataStoreHelper.selectedKeyIndex.coerceAtLeast(0),
    ): Triple<Int, Int, List<String>> {
        if (writes.isEmpty() && deletes.isEmpty()) return Triple(0, 0, emptyList())
        val pkg = runCatching { context.packageName }.getOrNull()
        val errors = mutableListOf<String>()
        val editors = linkedMapOf<String, SharedPreferences.Editor>()

        fun editorFor(prefName: String): SharedPreferences.Editor =
            editors.getOrPut(prefName) {
                context.getSharedPreferences(prefName, Context.MODE_PRIVATE).edit()
            }

        var written = 0
        var deleted = 0

        writes.forEach { record ->
            val target = parseCompositeKey(record.key) ?: return@forEach
            when (target) {
                is SettingTarget.DataStoreKey -> {
                    if (!isSyncableDataStoreKey(target.rawKey, activeAccountIndex)) return@forEach
                    if (writeTypedValue(editorFor(PREFERENCES_NAME), target.rawKey, record.valueType, record.value)) {
                        written++
                    }
                }
                is SettingTarget.SharedPrefKey -> {
                    if (!isSyncablePrefFile(target.prefName, pkg) || !isSyncableCustomKey(target.rawKey)) return@forEach
                    if (writeTypedValue(editorFor(target.prefName), target.rawKey, record.valueType, record.value)) {
                        written++
                    }
                }
            }
        }

        deletes.forEach { compositeKey ->
            val target = parseCompositeKey(compositeKey) ?: return@forEach
            when (target) {
                is SettingTarget.DataStoreKey -> {
                    if (!isSyncableDataStoreKey(target.rawKey, activeAccountIndex)) return@forEach
                    editorFor(PREFERENCES_NAME).remove(target.rawKey)
                    deleted++
                }
                is SettingTarget.SharedPrefKey -> {
                    if (!isSyncablePrefFile(target.prefName, pkg) || !isSyncableCustomKey(target.rawKey)) return@forEach
                    editorFor(target.prefName).remove(target.rawKey)
                    deleted++
                }
            }
        }

        editors.forEach { (prefName, ed) ->
            try {
                ed.apply()
            } catch (e: Exception) {
                errors += "Settings ($prefName): ${e.message ?: "save failed"}"
            }
        }

        return Triple(written, deleted, errors)
    }

    internal fun writeTypedValue(
        editor: SharedPreferences.Editor,
        key: String,
        valueType: String,
        encodedValue: String,
    ): Boolean {
        return when (valueType) {
            "S" -> {
                if (encodedValue.length > MAX_VALUE_CHARS) false
                else {
                    editor.putString(key, encodedValue)
                    true
                }
            }
            "B" -> {
                val boolVal = when (encodedValue.trim().lowercase()) {
                    "1", "true" -> true
                    "0", "false" -> false
                    else -> return false
                }
                editor.putBoolean(key, boolVal)
                true
            }
            "I" -> {
                val intVal = encodedValue.toIntOrNull() ?: return false
                editor.putInt(key, intVal)
                true
            }
            "L" -> {
                val longVal = encodedValue.toLongOrNull() ?: return false
                editor.putLong(key, longVal)
                true
            }
            "F" -> {
                val floatVal = encodedValue.toFloatOrNull() ?: return false
                if (!floatVal.isFinite()) return false
                editor.putFloat(key, floatVal)
                true
            }
            "SS" -> {
                if (encodedValue.length > MAX_VALUE_CHARS) false
                else {
                    val set = if (encodedValue.isEmpty()) {
                        emptySet()
                    } else {
                        encodedValue.split('\n').mapTo(linkedSetOf(), SyncWire::unescape)
                    }
                    editor.putStringSet(key, set)
                    true
                }
            }
            else -> false
        }
    }

    private fun sharedPrefsDirectory(context: Context): File? {
        val dataDir = runCatching { context.applicationInfo?.dataDir }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: context.filesDir?.parentFile
            ?: return null
        val prefsDir = File(dataDir, "shared_prefs")
        return prefsDir.takeIf { it.isDirectory }
    }
}

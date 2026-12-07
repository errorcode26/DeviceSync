package com.devicesync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginSettingsAndRepairTest {

    @Test
    fun `PluginSettingsStore filters out core keys tokens caches and foreign profiles while round-tripping all pref types`() {
        val dsMap = mapOf<String, Any?>(
            "MY_PLUGIN_SAFE_MODE" to "false",
            "CineStream/domain" to "\"https://cinestream.example\"",
            "0/search_pref_providers" to "[\"ProviderA\"]",
            "1/search_pref_providers" to "[\"OtherProfile\"]",
            "PLUGINS_KEY" to "[]",
            "REPOSITORIES_KEY" to "[]",
            "0/video_pos_dur/123" to "{}",
            "0/result_watch_state/456" to "1",
            "download_header_cache/456" to "{}",
            "anilist_token" to "secret-anilist",
            "mal_refresh_token" to "secret-mal",
            "simkl_token" to "secret-simkl",
            "account_token" to "secret-account",
            "video_player_alpha_key" to "0.75",
            "cached_scrape_html" to "<html>...</html>",
            "CineStream/last_check_timestamp" to "1796000000",
            "provider_expiry" to "999999",
            "my_ttl_ms" to "5000",
            "huge_blob" to "x".repeat(PluginSettingsStore.MAX_VALUE_CHARS + 50),
        )
        val customPrefs = mapOf(
            "stremio_prefs" to mapOf(
                "addon_urls" to linkedSetOf("https://a.example/manifest.json|1", "https://b.example/manifest.json"),
                "use_debrid" to true,
                "max_streams" to 8,
                "cache_ttl" to 3600L,
                "min_bitrate" to 2.5f,
                "notes" to "line1\nline2|pipe",
                "cached_catalog" to "skip-me",
                "session_cookie" to "secret-cookie",
                "auth_csrf" to "secret-csrf",
            ),
            "devicesync_github" to mapOf("token" to "ghp_NEVER_EXPORT_THIS"),
            "com.google.android.gms.appid" to mapOf("id" to "ignore"),
            "com.lagradost.cloudstream3_preferences" to mapOf("ui_layout" to 2),
        )

        val collected = PluginSettingsStore.collectFromMaps(
            dataStoreMap = dsMap,
            customPrefMaps = customPrefs,
            activeAccountIndex = 0,
            appPackageName = "com.lagradost.cloudstream3",
            defaultTimestamp = 1_700_000_000_000L,
        )
        val keys = collected.map { it.key }.toSet()

        assertTrue("ds/MY_PLUGIN_SAFE_MODE" in keys)
        assertTrue("ds/CineStream/domain" in keys)
        assertTrue("ds/0/search_pref_providers" in keys)
        assertTrue("sp/stremio_prefs/addon_urls" in keys)
        assertTrue("sp/stremio_prefs/use_debrid" in keys)
        assertTrue("sp/stremio_prefs/max_streams" in keys)
        assertTrue("sp/stremio_prefs/cache_ttl" in keys)
        assertTrue("sp/stremio_prefs/min_bitrate" in keys)
        assertTrue("sp/stremio_prefs/notes" in keys)

        assertFalse("ds/1/search_pref_providers" in keys)
        assertFalse("ds/PLUGINS_KEY" in keys)
        assertFalse("ds/anilist_token" in keys)
        assertFalse("ds/mal_refresh_token" in keys)
        assertFalse("ds/simkl_token" in keys)
        assertFalse("ds/account_token" in keys)
        assertFalse("ds/video_player_alpha_key" in keys)
        assertFalse("ds/cached_scrape_html" in keys)
        assertFalse("ds/CineStream/last_check_timestamp" in keys)
        assertFalse("ds/provider_expiry" in keys)
        assertFalse("ds/my_ttl_ms" in keys)
        assertFalse("ds/huge_blob" in keys)
        assertFalse(
            keys.any {
                it.contains("devicesync") || it.contains("cloudstream3_preferences") ||
                    it.contains("cached_catalog") || it.contains("session_cookie") || it.contains("auth_csrf")
            }
        )

        // Round-trip through SyncWire & applyChanges (also blocking injected disallowed keys).
        val wire = SyncWire.encode(SyncPayload(device = "Phone", pluginSettings = collected))
        val decoded = SyncWire.decode(wire)
        assertNotNull(decoded)
        assertEquals(collected.size, decoded!!.pluginSettings.size)

        val ctx = MultiStoreTestContext()
        val forgedWrites = decoded.pluginSettings + listOf(
            PluginSettingRecord("ds/anilist_token", "S", "evil", 9_999L),
            PluginSettingRecord("sp/devicesync_github/token", "S", "evil", 9_999L),
        )
        val (written, _, errors) = PluginSettingsStore.applyChanges(
            context = ctx,
            writes = forgedWrites,
            deletes = listOf("ds/anilist_token"),
            activeAccountIndex = 0,
        )
        assertTrue(errors.isEmpty())
        assertEquals(collected.size, written)
        assertEquals("false", ctx.getSharedPreferences("rebuild_preference", Context.MODE_PRIVATE).getString("MY_PLUGIN_SAFE_MODE", null))
        assertEquals(true, ctx.getSharedPreferences("stremio_prefs", Context.MODE_PRIVATE).getBoolean("use_debrid", false))
        assertEquals(8, ctx.getSharedPreferences("stremio_prefs", Context.MODE_PRIVATE).getInt("max_streams", 0))
        assertEquals(3600L, ctx.getSharedPreferences("stremio_prefs", Context.MODE_PRIVATE).getLong("cache_ttl", 0L))
        assertEquals(2.5f, ctx.getSharedPreferences("stremio_prefs", Context.MODE_PRIVATE).getFloat("min_bitrate", 0f))
        assertEquals("line1\nline2|pipe", ctx.getSharedPreferences("stremio_prefs", Context.MODE_PRIVATE).getString("notes", null))
        assertEquals(
            setOf("https://a.example/manifest.json|1", "https://b.example/manifest.json"),
            ctx.getSharedPreferences("stremio_prefs", Context.MODE_PRIVATE).getStringSet("addon_urls", null),
        )
        assertFalse(ctx.getSharedPreferences("rebuild_preference", Context.MODE_PRIVATE).contains("anilist_token"))
        assertFalse(ctx.getSharedPreferences("devicesync_github", Context.MODE_PRIVATE).contains("token"))
    }

    @Test
    fun `reconcilePluginSettings bumps timestamps on value edits emits tombstones on clear and syncs via MergePlanner`() {
        val ctx = MultiStoreTestContext()
        val ledger = SyncLedger(ctx, account = "0")
        val now = System.currentTimeMillis()
        val t1 = now - 10_000L
        val t2 = now - 8_000L
        val tEdit = now - 5_000L
        val tClear = now - 2_000L

        val initial = listOf(
            PluginSettingRecord("ds/pluginA_key", "S", "\"v1\"", 0L),
            PluginSettingRecord("sp/p_prefs/flag", "B", "1", 0L),
        )
        SyncReconciler.reconcilePluginSettings(ledger, now = t1, explicitSettings = initial)
        assertEquals(1L, ledger.pluginSettingTimes()["ds/pluginA_key"])
        assertEquals(1L, ledger.pluginSettingTimes()["sp/p_prefs/flag"])

        // Unchanged run preserves baseline `1L`.
        SyncReconciler.reconcilePluginSettings(ledger, now = t2, explicitSettings = initial)
        assertEquals(1L, ledger.pluginSettingTimes()["ds/pluginA_key"])

        // Editing `ds/pluginA_key` bumps its timestamp to `tEdit` while untouched `sp/p_prefs/flag` stays `1L`.
        val edited = listOf(
            PluginSettingRecord("ds/pluginA_key", "S", "\"v2\"", 0L),
            PluginSettingRecord("sp/p_prefs/flag", "B", "1", 0L),
        )
        SyncReconciler.reconcilePluginSettings(ledger, now = tEdit, explicitSettings = edited)
        assertEquals(tEdit, ledger.pluginSettingTimes()["ds/pluginA_key"])
        assertEquals(1L, ledger.pluginSettingTimes()["sp/p_prefs/flag"])

        // Clearing `sp/p_prefs/flag` emits a deletion tombstone.
        val cleared = listOf(PluginSettingRecord("ds/pluginA_key", "S", "\"v2\"", 0L))
        SyncReconciler.reconcilePluginSettings(ledger, now = tClear, explicitSettings = cleared)
        assertEquals(listOf(KeyTombstone("sp/p_prefs/flag", tClear)), ledger.pluginSettingTombstones())

        // MergePlanner applies remote newer writes & deletes, and partial scope preserves unchecked remote settings.
        val local = SyncPayload(
            device = "TV",
            pluginSettings = listOf(PluginSettingRecord("ds/pluginA_key", "S", "\"v2\"", tEdit)),
            pluginSettingTombstones = ledger.pluginSettingTombstones(),
        )
        val remote = SyncPayload(
            device = "Phone",
            pluginSettings = listOf(
                PluginSettingRecord("ds/pluginA_key", "S", "\"v3\"", now - 1_000L),
                PluginSettingRecord("sp/p_prefs/flag", "B", "0", tClear - 1_000L), // older than tombstone tClear -> suppressed!
            ),
        )
        val plan = MergePlanner.plan(local, remote)
        assertEquals(listOf(PluginSettingRecord("ds/pluginA_key", "S", "\"v3\"", now - 1_000L)), plan.pluginSettingsToWrite)

        val partialPreserved = CloudPayload.buildOutgoingPayload(
            mergedLocal = local,
            remotePayload = remote,
            scope = SyncScope(plugins = false, history = true, bookmarks = true, pluginSettings = false),
        )
        assertEquals(remote.pluginSettings, partialPreserved.pluginSettings)
    }

    @Test
    fun `reconciledCounts deduplicates duplicate plugins by case canonical repos and duplicate items`() {
        val noisy = SyncPayload(
            device = "Phone",
            history = listOf(
                HistoryRecord(10, 1, 1, 1, 1_000L, false, "Old", "u", "S", "Movie", null, 10L, 100L),
                HistoryRecord(10, 2, 2, 1, 3_000L, false, "New", "u", "S", "Movie", null, 50L, 100L),
            ),
            bookmarks = listOf(
                BookmarkRecord(20, 1, 1_000L, 1_000L, "OldB", "u", "S", "Movie", null, null, null),
                BookmarkRecord(20, 2, 4_000L, 4_000L, "NewB", "u", "S", "Movie", null, null, null),
            ),
            plugins = listOf(
                PluginRecord("CineStream", 3, "cinestream.cs3", "sha1", 100L, "https://r.test", null, 1_000L),
                PluginRecord("cinestream", 5, "cinestream.cs3", "sha2", 200L, "https://r.test", null, 2_000L),
            ),
            repos = listOf(
                "cloudstreamrepo://example.test/repo.json/",
                "https://example.test/repo.json",
            ),
            pluginSettings = listOf(
                PluginSettingRecord("ds/k", "S", "old", 1_000L),
                PluginSettingRecord("ds/k", "S", "new", 2_000L),
            ),
            pluginTombstones = listOf(
                KeyTombstone("CineStream", 500L),
                KeyTombstone("cinestream", 900L),
            ),
        )

        val clean = noisy.reconciledCounts()
        assertEquals(1, clean.history.size)
        assertEquals("New", clean.history.single().name)
        assertEquals(1, clean.bookmarks.size)
        assertEquals("NewB", clean.bookmarks.single().name)
        assertEquals(1, clean.plugins.size)
        assertEquals(5, clean.plugins.single().version)
        assertEquals(1, clean.repos.size)
        assertEquals(1, clean.pluginSettings.size)
        assertEquals("new", clean.pluginSettings.single().value)
        assertEquals(1, clean.pluginTombstones.size)
        assertEquals(900L, clean.pluginTombstones.single().time)
    }

    @Test
    fun `isValidCs3File rejects empty html missing manifest and corrupt dex while accepting valid cs3 zips`(@TempDir dir: Path) {
        val validCs3 = File(dir.toFile(), "ValidPlugin.cs3")
        ZipOutputStream(validCs3.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write("""{"pluginClassName":"com.example.TestPlugin","version":4}""".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), '\n'.code.toByte(), '0'.code.toByte()))
            zos.closeEntry()
        }
        assertTrue(PluginRepoStore.isValidCs3File(validCs3))

        val emptyFile = File(dir.toFile(), "Empty.cs3").apply { writeBytes(ByteArray(0)) }
        assertFalse(PluginRepoStore.isValidCs3File(emptyFile))

        val htmlErrorPage = File(dir.toFile(), "ErrorPage.cs3").apply {
            writeText("<!DOCTYPE html><html><body>404 Not Found</body></html>")
        }
        assertFalse(PluginRepoStore.isValidCs3File(htmlErrorPage))

        val missingManifest = File(dir.toFile(), "NoManifest.cs3")
        ZipOutputStream(missingManifest.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write("dex\n035".toByteArray())
            zos.closeEntry()
        }
        assertFalse(PluginRepoStore.isValidCs3File(missingManifest))

        val missingDex = File(dir.toFile(), "NoDex.cs3")
        ZipOutputStream(missingDex.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write("""{"pluginClassName":"com.example.TestPlugin"}""".toByteArray())
            zos.closeEntry()
        }
        assertFalse(PluginRepoStore.isValidCs3File(missingDex))
    }

    @Test
    fun `SyncScope fromQuery preserves legacy defaults when pluginSettings query param is absent`() {
        val legacyQuery = mapOf("plugins" to "1", "history" to "1", "bookmarks" to "0")
        val legacyScope = SyncScope.fromQuery { legacyQuery[it] }
        assertTrue(legacyScope.plugins)
        assertTrue(legacyScope.pluginSettings)

        val explicitOffQuery = mapOf("plugins" to "1", "pluginSettings" to "0", "history" to "1", "bookmarks" to "1")
        val explicitScope = SyncScope.fromQuery { explicitOffQuery[it] }
        assertTrue(explicitScope.plugins)
        assertFalse(explicitScope.pluginSettings)
        assertFalse(SyncScope.ALL.asQuery().contains("pluginSettings=0"))
        assertTrue(SyncScope.ALL.asQuery().contains("pluginSettings=1"))
    }

    private class MultiStoreTestContext : ContextWrapper(null) {
        private val stores = HashMap<String, InMemoryPrefs>()
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            stores.getOrPut(name) { InMemoryPrefs() }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val ops = mutableListOf<() -> Unit>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) ops += { if (value == null) data.remove(key) else data[key] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) ops += { if (values == null) data.remove(key) else data[key] = values.toSet() } }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) ops += { data[key] = value } }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) ops += { data[key] = value } }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) ops += { data[key] = value } }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) ops += { data[key] = value } }
            override fun remove(key: String?) = apply { if (key != null) ops += { data.remove(key) } }
            override fun clear() = apply { clearAll = true; ops.clear() }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                ops.forEach { it() }
                return true
            }
            override fun apply() { commit() }
        }
    }
}

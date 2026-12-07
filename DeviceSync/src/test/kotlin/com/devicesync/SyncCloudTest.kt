package com.devicesync

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

class SyncCloudTest {

    @Test
    fun `json parser handles nested objects escapes and booleans`() {
        val raw = """
            {
              "full_name": "alice/cloudstream-devicesync-data",
              "private": true,
              "interval": 5,
              "content": {
                "sha": "abc123",
                "text": "line1\nline2\"quoted\""
              }
            }
        """.trimIndent()

        val root = GitHubJson.parseObject(raw)
        assertNotNull(root)
        assertEquals("alice/cloudstream-devicesync-data", GitHubJson.str(root, "full_name"))
        assertEquals(true, GitHubJson.bool(root, "private"))
        assertEquals(5L, GitHubJson.long(root, "interval"))
        val nested = GitHubJson.obj(root, "content")
        assertEquals("abc123", GitHubJson.str(nested, "sha"))
        assertEquals("line1\nline2\"quoted\"", GitHubJson.str(nested, "text"))
    }

    @Test
    fun `base64 codec round trips arbitrary bytes and ignores newlines`() {
        val text = "DS1\ndevice=Pixel\nH|1|2|3|4|1000|0|Show|url|api|Movie||0|0\n"
        val encoded = Base64Codec.encode(text.toByteArray(Charsets.UTF_8))
        val chunked = encoded.chunked(12).joinToString("\n")
        val decoded = Base64Codec.decode(chunked).toString(Charsets.UTF_8)
        assertEquals(text, decoded)

        val binary = byteArrayOf(0, 1, -1, 42, -128, 127)
        assertArrayEquals(binary, Base64Codec.decode(Base64Codec.encode(binary)))
    }

    @Test
    fun `content digest ignores device name so idle devices skip pushing`() {
        val a = SyncPayload(device = "Phone", historyCount = 1, bookmarkCount = 0)
        val b = SyncPayload(device = "LivingRoomTV", historyCount = 1, bookmarkCount = 0)
        val c = SyncPayload(device = "LivingRoomTV", historyCount = 2, bookmarkCount = 0)

        assertEquals(CloudPayload.contentDigest(a), CloudPayload.contentDigest(b))
        assertNotEquals(CloudPayload.contentDigest(a), CloudPayload.contentDigest(c))
    }

    @Test
    fun `apiRequest captures etag and handles 304 without body`() {
        val server = ServerSocket(0)
        val thread = Thread {
            repeat(2) {
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    var hasIfNoneMatch = false
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("If-None-Match:", ignoreCase = true)) {
                            hasIfNoneMatch = true
                        }
                    }
                    val out = sock.getOutputStream()
                    val response = if (hasIfNoneMatch) {
                        "HTTP/1.1 304 Not Modified\r\nETag: \"v1\"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    } else {
                        val body = "{\"ok\":true}"
                        "HTTP/1.1 200 OK\r\nETag: \"v1\"\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    }
                    out.write(response.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val ok = SyncHttp.apiRequest("$base/file")
            assertTrue(ok.ok)
            assertEquals("\"v1\"", ok.etag)
            assertEquals("{\"ok\":true}", ok.body)

            val notMod = SyncHttp.apiRequest("$base/file", headers = mapOf("If-None-Match" to "\"v1\""))
            assertFalse(notMod.ok)
            assertEquals(304, notMod.code)
        } finally {
            server.close()
            thread.join(1_000)
        }
    }

    @Test
    fun `partial scope outgoing payload preserves unchecked remote plugins and collections`() {
        val remotePlugin = PluginRecord(
            internalName = "TestExt",
            version = 4,
            fileName = "TestExt.cs3",
            sha256 = "sha256-abc",
            size = 1234L,
            repositoryUrl = "https://example.invalid/repo.json",
            url = "https://example.invalid/TestExt.cs3",
        )
        val remoteHistory = HistoryRecord(
            parentId = 101,
            episodeId = 202,
            episode = 1,
            season = 1,
            updateTime = 5000L,
            isFromDownload = false,
            name = "Show A",
            url = "https://example.invalid/show-a",
            apiName = "TestExt",
            type = "TvSeries",
            poster = null,
            position = 100L,
            duration = 1000L,
        )
        val remote = SyncPayload(
            device = "DeviceA",
            account = "Default",
            accountIndex = 0,
            historyCount = 1,
            bookmarkCount = 0,
            newestHistoryTime = 5000L,
            history = listOf(remoteHistory),
            plugins = listOf(remotePlugin),
            repos = listOf("https://example.invalid/repo.json"),
        )
        // Simulate Device B after background AutoSync (`plugins = false`) merges history locally
        // while still having 0 plugins locally.
        val mergedLocal = SyncPayload(
            device = "DeviceB",
            account = "Default",
            accountIndex = 0,
            historyCount = 1,
            bookmarkCount = 0,
            newestHistoryTime = 5000L,
            history = listOf(remoteHistory),
            plugins = emptyList(),
            repos = emptyList(),
        )

        val autoSyncScope = SyncScope(plugins = false, history = true, bookmarks = true)
        val outgoing = CloudPayload.buildOutgoingPayload(mergedLocal, remote, autoSyncScope)

        assertEquals(listOf(remotePlugin), outgoing.plugins)
        assertEquals(listOf("https://example.invalid/repo.json"), outgoing.repos)
        assertFalse(outgoing.isNewDevice)
        // Content digest matches remote, so background pull does NOT push a redundant overwrite.
        assertEquals(CloudPayload.contentDigest(remote), CloudPayload.contentDigest(outgoing))
    }

    @Test
    fun `partial scope outgoing payload preserves unchecked remote history and bookmarks`() {
        val remoteHistory = HistoryRecord(
            parentId = 1,
            episodeId = 2,
            episode = 1,
            season = 1,
            updateTime = 9000L,
            isFromDownload = false,
            name = "Remote Show",
            url = "https://example.invalid/remote",
            apiName = "Provider",
            type = "Movie",
            poster = null,
            position = 50L,
            duration = 100L,
        )
        val remoteBookmark = BookmarkRecord(
            id = 55,
            watchState = 1,
            bookmarkedTime = 8000L,
            latestUpdatedTime = 8000L,
            name = "Saved Movie",
            url = "https://example.invalid/saved",
            apiName = "Provider",
            type = "Movie",
            posterUrl = null,
            year = 2024,
            plot = null,
        )
        val localPlugin = PluginRecord(
            internalName = "NewPlugin",
            version = 1,
            fileName = "NewPlugin.cs3",
            sha256 = "sha256-xyz",
            size = 999L,
            repositoryUrl = "https://example.invalid/repo.json",
            url = "https://example.invalid/NewPlugin.cs3",
        )
        val remote = SyncPayload(
            device = "DeviceA",
            historyCount = 1,
            bookmarkCount = 1,
            newestHistoryTime = 9000L,
            newestBookmarkTime = 8000L,
            history = listOf(remoteHistory),
            bookmarks = listOf(remoteBookmark),
        )
        val localPluginsOnly = SyncPayload(
            device = "DeviceB",
            historyCount = 0,
            bookmarkCount = 0,
            plugins = listOf(localPlugin),
            repos = listOf("https://example.invalid/repo.json"),
        )

        val outgoing = CloudPayload.buildOutgoingPayload(
            localPluginsOnly,
            remote,
            SyncScope(plugins = true, history = false, bookmarks = false),
        )

        assertEquals(listOf(remoteHistory), outgoing.history)
        assertEquals(1, outgoing.historyCount)
        assertEquals(9000L, outgoing.newestHistoryTime)
        assertEquals(listOf(remoteBookmark), outgoing.bookmarks)
        assertEquals(1, outgoing.bookmarkCount)
        assertEquals(8000L, outgoing.newestBookmarkTime)
        assertEquals(listOf(localPlugin), outgoing.plugins)
    }

    @Test
    fun `sync result summary displays directional message when present`() {
        val pullSummary = SyncResult(
            ok = true,
            message = "Pulled updates from GitHub.",
            historyAdded = 2,
            durationMs = 500L,
        ).summary()
        assertTrue(pullSummary.startsWith("Pulled updates from GitHub."))
        assertTrue(pullSummary.contains("History: 2 new, 0 updated, 0 removed"))

        val upToDate = SyncResult(ok = true, durationMs = 100L).summary()
        assertTrue(upToDate.startsWith("Already up to date."))
    }

    @Test
    fun `partial scope preserves remote watched episodes when history is unchecked`() {
        val remoteWatched = listOf(WatchedEpisodeRecord(501, 9000L))
        val remoteProgress = listOf(EpisodeProgressRecord(502, 950_000L, 1_000_000L))
        val remote = SyncPayload(
            device = "DeviceA",
            watchedCount = 1,
            watchedEpisodes = remoteWatched,
            episodeProgress = remoteProgress,
            watchedTombstones = listOf(Tombstone(500, 1000L)),
        )
        val local = SyncPayload(
            device = "DeviceB",
            watchedCount = 0,
            watchedEpisodes = emptyList(),
            episodeProgress = emptyList(),
        )

        val outgoing = CloudPayload.buildOutgoingPayload(
            local,
            remote,
            SyncScope(plugins = true, history = false, bookmarks = false),
        )

        assertEquals(1, outgoing.watchedCount)
        assertEquals(remoteWatched, outgoing.watchedEpisodes)
        assertEquals(remoteProgress, outgoing.episodeProgress)
        assertEquals(listOf(Tombstone(500, 1000L)), outgoing.watchedTombstones)
    }

    @Test
    fun `patNewUrl includes device label and unique tag without colliding`() {
        val urlA = GitHubAuth.patNewUrl("Living Room TV", "a1b2")
        val urlB = GitHubAuth.patNewUrl("Living Room TV", "c3d4")
        val autoA = GitHubAuth.patNewUrl("Phone")
        val autoB = GitHubAuth.patNewUrl("Phone")

        assertTrue(urlA.startsWith("https://github.com/settings/tokens/new?description="))
        assertTrue(urlA.contains("Living%20Room%20TV"))
        assertTrue(urlA.contains("a1b2"))
        assertTrue(urlA.endsWith("&scopes=repo"))
        assertFalse(urlA == urlB)
        assertFalse(autoA == autoB)
    }

    @Test
    fun `qr code encodes github device and token urls with valid structure and alignment`() {
        val deviceQr = QrCode.encode(GitHubAuth.VERIFICATION_URL)
        val patQr = QrCode.encode(GitHubAuth.PAT_NEW_URL)
        val longQr = QrCode.encode("https://example.invalid/" + "a".repeat(95))

        assertEquals(29, deviceQr.size) // Version 3
        assertTrue(patQr.size in 33..41)
        assertTrue(longQr.size >= 45) // Version 7+ exercises edge alignment patterns

        for (m in listOf(deviceQr, patQr, longQr)) {
            val s = m.size
            // Finder outer ring corners + centers
            assertTrue(m[0, 0] && m[6, 0] && m[0, 6] && m[6, 6] && m[3, 3])
            assertTrue(m[s - 7, 0] && m[s - 1, 0] && m[s - 4, 3])
            assertTrue(m[0, s - 7] && m[0, s - 1] && m[3, s - 4])
            // 1-module white separator
            assertFalse(m[7, 0] || m[0, 7] || m[7, 7])
            // Timing strip alternates cleanly
            assertTrue(m[8, 6] && !m[9, 6] && m[10, 6])
            // Dark module at (8, size - 8)
            assertTrue(m[8, s - 8])
            // Format copies around top-left and split bottom-left/top-right match bit-for-bit
            for (i in 0..5) assertEquals(m[8, i], m[s - 1 - i, 8])
            assertEquals(m[8, 7], m[s - 7, 8])
            assertEquals(m[8, 8], m[s - 8, 8])
            for (i in 9..14) assertEquals(m[14 - i, 8], m[8, s - 15 + i])
        }

        // Version 7 alignment pattern at (22, 6) has dark center on row 6 (overriding timing where white at x=21? check 22,6 dark & 21,5 light)
        assertTrue(longQr[22, 6])
        assertFalse(longQr[21, 5])
        assertTrue(longQr[20, 4])
    }

    @Test
    fun `client id comes from BuildConfig injection cleanly`() {
        assertEquals(BuildConfig.GITHUB_CLIENT_ID, GitHubAuth.CLIENT_ID)
        assertEquals(BuildConfig.GITHUB_CLIENT_ID.isNotBlank(), GitHubAuth.hasDeviceFlowClient)
    }

    @Test
    fun `lenient decode recovers intact rows from corrupted wire payload and respects merge rules`() {
        val corruptedWire = """
            GARBAGE_HEADER
            account=Default
            accountIndex=0
            ih=99
            H|101|201|1|1|9000|0|Show Remote|https://example.invalid/s1|TestExt|TvSeries||100|1000
            H|broken|line
            B|301|1|8000|8000|Bookmark Valid|https://example.invalid/b1|TestExt|Movie||2024|
            P|TestExt|5|TestExt.cs3|sha256-abc|2048|https://example.invalid/repo.json|https://example.invalid/TestExt.cs3
        """.trimIndent()

        assertEquals(null, SyncWire.decode(corruptedWire))

        val recovered = SyncWire.decodeLenient(corruptedWire, fallbackAccountIndex = 0)
        assertNotNull(recovered)
        assertEquals(1, recovered!!.history.size)
        assertEquals(1, recovered.bookmarks.size)
        assertEquals(1, recovered.plugins.size)
        assertTrue(recovered.warnings.isNotEmpty())

        val cleaned = recovered.reconciledCounts()
        assertEquals(1, cleaned.historyCount)
        assertEquals(1, cleaned.bookmarkCount)
        assertEquals(9000L, cleaned.newestHistoryTime)
        assertTrue(cleaned.warnings.isEmpty())

        val newerLocal = SyncPayload(
            device = "Local",
            account = "Default",
            accountIndex = 0,
            historyCount = 1,
            history = listOf(
                HistoryRecord(
                    parentId = 101,
                    episodeId = 202,
                    episode = 2,
                    season = 1,
                    updateTime = 12_000L,
                    isFromDownload = false,
                    name = "Show Local Newer",
                    url = "https://example.invalid/s1",
                    apiName = "TestExt",
                    type = "TvSeries",
                    poster = null,
                    position = 500L,
                    duration = 1000L,
                )
            ),
        )
        val plan = MergePlanner.plan(newerLocal, recovered)
        // Newest local history timestamp (12000 > 9000) is preserved; missing bookmark & plugin are recovered.
        assertEquals(0, plan.historyWrites.size)
        assertEquals(1, plan.bookmarkWrites.size)
        assertEquals(1, plan.pluginsToInstall.size)
    }

    @Test
    fun `device registry round-trips merges prunes stale entries and avoids heartbeat push spam`() {
        val now = 200L * 24 * 60 * 60 * 1000
        val staleTs = now - (95L * 24 * 60 * 60 * 1000)
        val phone = DeviceRecord("dev-a", "Pixel 8", 0, "Main", now - 60_000L)
        val tv = DeviceRecord("dev-b", "Shield TV", 0, "Main", now)
        val oldTablet = DeviceRecord("dev-old", "Old Tablet", 0, "Main", staleTs)

        val base = SyncPayload(device = "Shield TV", accountIndex = 0, historyCount = 1)
        val merged = base.withMergedDevice(tv, listOf(phone, oldTablet), now = now)
        assertEquals(2, merged.knownDevices.size)
        assertEquals(listOf("dev-b", "dev-a"), merged.knownDevices.map { it.deviceId })

        val decoded = SyncWire.decode(SyncWire.encode(merged))
        assertNotNull(decoded)
        assertEquals(merged.knownDevices, decoded!!.knownDevices)

        // Updating only lastSeenAt for an already-registered device produces identical contentDigest (no extra PUTs).
        val updatedTs = merged.withMergedDevice(tv.copy(lastSeenAt = now + 120_000L), now = now + 120_000L)
        assertEquals(CloudPayload.contentDigest(merged), CloudPayload.contentDigest(updatedTs))

        // Adding a new 3rd device changes contentDigest so it registers once cleanly.
        val third = DeviceRecord("dev-c", "FireTV", 0, "Main", now + 120_000L)
        val withThird = merged.withMergedDevice(third, now = now + 120_000L)
        assertNotEquals(CloudPayload.contentDigest(merged), CloudPayload.contentDigest(withThird))
    }

    @Test
    fun `http helper parses Retry-After and X-RateLimit-Reset cleanly on 403 and 429`() {
        val server = ServerSocket(0)
        val thread = Thread {
            repeat(2) { idx ->
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    val futureEpoch = (System.currentTimeMillis() / 1000L) + 120L
                    val response = if (idx == 0) {
                        "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 45\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                    } else {
                        "HTTP/1.1 403 Forbidden\r\nX-RateLimit-Remaining: 0\r\nX-RateLimit-Reset: $futureEpoch\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                    }
                    out.write(response.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val rate429 = SyncHttp.apiRequest("$base/rate")
            assertEquals(429, rate429.code)
            assertEquals(45_000L, rate429.retryAfterMs)

            val rate403 = SyncHttp.apiRequest("$base/limit")
            assertEquals(403, rate403.code)
            assertTrue(rate403.retryAfterMs in 60_000L..125_000L)
        } finally {
            server.close()
            thread.join(1_000)
        }
    }

    @Test
    fun `shortBannerText summarizes startup updates idle state and errors`() {
        assertEquals("Cloud in sync", SyncResult(ok = true).shortBannerText())
        assertEquals(
            "Synced · 2 history, 1 bookmark, 1 plugin",
            SyncResult(ok = true, historyAdded = 1, historyUpdated = 1, bookmarksAdded = 1, pluginsInstalled = 1).shortBannerText(),
        )
        assertEquals("Sync paused · Check DeviceSync", SyncResult(ok = false, message = "rate limit").shortBannerText())
    }

    @Test
    fun `cloud nudge packet hashes username isolates accounts and rejects invalid frames`() {
        val tagAlice = CloudNudge.accountTag("AliceUser")
        val tagBob = CloudNudge.accountTag("BobUser")
        assertTrue(tagAlice.length == 12)
        assertFalse(tagAlice.contains("alice", ignoreCase = true))
        assertEquals(tagAlice, CloudNudge.accountTag(" aliceuser "))
        assertNotEquals(tagAlice, tagBob)

        val packet = CloudNudge.buildPacket(tagAlice, 1, "dev99aabb")
        val parsed = CloudNudge.parsePacket(packet)
        assertNotNull(parsed)
        assertEquals(tagAlice, parsed!!.accountTag)
        assertEquals(1, parsed.accountIndex)
        assertEquals("dev99aabb", parsed.senderDeviceId)

        assertEquals(null, CloudNudge.parsePacket("DEVICESYNC?*"))
        assertEquals(null, CloudNudge.parsePacket("DEVICESYNC_CLOUD||0|dev1"))
        assertEquals(null, CloudNudge.parsePacket("DEVICESYNC_CLOUD|$tagAlice|bad|dev1"))
    }

    @Test
    fun `negative hashCode IDs survive wire round-trip and tombstone merges cleanly`() {
        val negShowId = -192837465
        val negEpId = -88442211
        val payload = SyncPayload(
            device = "TV",
            accountIndex = 0,
            historyCount = 1,
            newestHistoryTime = 8_000L,
            history = listOf(
                HistoryRecord(
                    parentId = negShowId,
                    episodeId = negEpId,
                    episode = 3,
                    season = 1,
                    updateTime = 8_000L,
                    isFromDownload = false,
                    name = "Negative Hash Show",
                    url = "https://example.invalid/show",
                    apiName = "Provider",
                    type = "TvSeries",
                    poster = null,
                    position = 120_000L,
                    duration = 1_400_000L,
                )
            ),
            watchedEpisodes = listOf(WatchedEpisodeRecord(negEpId, 8_000L)),
            episodeProgress = listOf(EpisodeProgressRecord(negEpId, 120_000L, 1_400_000L)),
        )

        val decoded = SyncWire.decode(SyncWire.encode(payload))
        assertNotNull(decoded)
        assertEquals(negShowId, decoded!!.history.single().parentId)
        assertEquals(negEpId, decoded.watchedEpisodes.single().id)

        val peerOlderDelete = SyncPayload(historyTombstones = listOf(Tombstone(negShowId, 4_000L)))
        val pullPlan = MergePlanner.plan(peerOlderDelete, decoded)
        assertEquals(1, pullPlan.historyWrites.size)
        assertEquals(negShowId, pullPlan.historyWrites.single().parentId)

        val newerDelete = SyncPayload(historyTombstones = listOf(Tombstone(negShowId, 15_000L)))
        val deletePlan = MergePlanner.plan(decoded, newerDelete)
        assertEquals(listOf(negShowId), deletePlan.historyDeletes)
    }

    @Test
    fun `hardware IDs deduplicate same-model legacy ghosts and format clean display rows`() {
        val now = 1_000_000L
        val pixelMain = DeviceRecord("h-3f8aa1129c", "Pixel 8", 0, "Main", now - 30_000L)
        val pixelSpare = DeviceRecord("h-9c12bb34ee", "Pixel 8", 0, "Main", now - 120_000L)
        val shield = DeviceRecord("h-77aa001122", "Shield TV", 0, "Main", now - 300_000L)
        val ghost1 = DeviceRecord("old11111", "Pixel 8", 0, "Main", now - 60_000L)
        val ghost2 = DeviceRecord("old22222", "Pixel 8", 0, "Main", now - 90_000L)
        val ghostOtherOld = DeviceRecord("tvold111", "Fire TV", 0, "Main", now - 240_000L)
        val ghostOtherDup = DeviceRecord("tvold222", "Fire TV", 0, "Main", now - 180_000L)

        // All legacy non-`h-` rows matching active `h-` Pixel 8 disappear; Fire TV collapses to 1 newest row.
        val rows = DeviceRecord.displayList(
            listOf(ghost1, ghost2, pixelSpare, shield, pixelMain, ghostOtherOld, ghostOtherDup),
            selfDeviceId = "h-3f8aa1129c",
            now = now,
        )
        assertEquals(4, rows.size)
        assertEquals(listOf("h-3f8aa1129c", "h-9c12bb34ee", "tvold222", "h-77aa001122"), rows.map { it.deviceId })
        assertTrue(rows[0].isSelf && rows[0].tag == "3f8a")
        assertTrue(!rows[1].isSelf && rows[1].tag == "9c12")
        assertEquals(null, rows[2].tag) // Unique Fire TV gets no collision tag
        assertEquals(null, rows[3].tag) // Unique Shield TV gets no collision tag

        // Auto-fix resetLegacy=true prunes all non-hardware legacy rows cleanly.
        val cleaned = SyncPayload().withMergedDevice(
            localDevice = pixelMain,
            remoteDevices = listOf(pixelSpare, ghost1, ghost2, ghostOtherDup),
            resetLegacy = true,
            now = now,
        )
        assertEquals(listOf("h-3f8aa1129c", "h-9c12bb34ee"), cleaned.knownDevices.map { it.deviceId })
    }

    @Test
    fun `buildOutgoingPayload preserves remote plugin and repo tombstones when plugins scope is unchecked`() {
        val remoteTomb = KeyTombstone("DisabledPlugin", 9_000L)
        val remoteRepoTomb = KeyTombstone("https://example.test/old/repo.json", 9_500L)
        val remotePayload = SyncPayload(
            repos = listOf("https://example.test/remote/repo.json"),
            repoUpdatedAt = mapOf("https://example.test/remote/repo.json" to 4_000L),
            pluginTombstones = listOf(remoteTomb),
            repoTombstones = listOf(remoteRepoTomb),
        )
        val mergedLocal = SyncPayload(
            history = listOf(),
            pluginTombstones = emptyList(),
            repoTombstones = emptyList(),
            repoUpdatedAt = emptyMap(),
        )

        val partialOut = CloudPayload.buildOutgoingPayload(mergedLocal, remotePayload, SyncScope(plugins = false, history = true, bookmarks = true))
        assertEquals(listOf(remoteTomb), partialOut.pluginTombstones)
        assertEquals(listOf(remoteRepoTomb), partialOut.repoTombstones)
        assertEquals(4_000L, partialOut.repoUpdatedAt["https://example.test/remote/repo.json"])

        val fullOut = CloudPayload.buildOutgoingPayload(mergedLocal, remotePayload, SyncScope.ALL)
        assertTrue(fullOut.pluginTombstones.isEmpty())
        assertTrue(fullOut.repoTombstones.isEmpty())
        // Wait: un-tombstoned remote repo IS preserved when local couldn't finish adding it!
        assertEquals(listOf("https://example.test/remote/repo.json"), fullOut.repos)
    }

    @Test
    fun `buildOutgoingPayload keeps failed or deferred remote plugins and drops explicitly tombstoned ones`() {
        val deferredPlugin = PluginRecord("FailedDownloadExt", 3, "Failed.cs3", "sha", 100L, "https://example.test/r.json", null, updatedAt = 5_000L)
        val deletedPlugin = PluginRecord("UserDeletedExt", 2, "Del.cs3", "sha2", 100L, "https://example.test/r.json", null, updatedAt = 4_000L)
        val remotePayload = SyncPayload(
            plugins = listOf(deferredPlugin, deletedPlugin),
            repos = listOf("https://example.test/deferred/repo.json", "https://example.test/deleted/repo.json"),
            repoUpdatedAt = mapOf(
                "https://example.test/deferred/repo.json" to 5_000L,
                "https://example.test/deleted/repo.json" to 4_000L,
            ),
        )
        val mergedLocalWithDeletes = SyncPayload(
            plugins = emptyList(), // FailedDownloadExt didn't download due to network drop; UserDeletedExt was uninstalled locally.
            repos = emptyList(),
            pluginTombstones = listOf(KeyTombstone("UserDeletedExt", 8_000L)),
            repoTombstones = listOf(KeyTombstone("https://example.test/deleted/repo.json", 8_000L)),
        )

        val out = CloudPayload.buildOutgoingPayload(mergedLocalWithDeletes, remotePayload, SyncScope.ALL)
        assertEquals(listOf("FailedDownloadExt"), out.plugins.map { it.internalName })
        assertEquals(listOf("https://example.test/deferred/repo.json"), out.repos)
    }

    @Test
    fun `json helper serializes lists and maps and parses arrays`() {
        val raw = GitHubJson.objString(
            listOf(
                "message" to "chore: test",
                "parents" to emptyList<String>(),
                "tree" to listOf(
                    mapOf("path" to "sync_reset.json", "mode" to "100644", "type" to "blob", "content" to "{\"ok\":true}")
                ),
            )
        )
        val parsed = GitHubJson.parseObject(raw)
        assertNotNull(parsed)
        assertEquals(emptyList<Any?>(), GitHubJson.arr(parsed, "parents"))
        val tree = GitHubJson.arr(parsed, "tree")
        assertNotNull(tree)
        assertEquals(1, tree!!.size)
        @Suppress("UNCHECKED_CAST")
        val entry = tree[0] as Map<String, Any?>
        assertTrue(entry.isNotEmpty())
        assertEquals("sync_reset.json", GitHubJson.str(entry, "path"))
        assertEquals("{\"ok\":true}", GitHubJson.str(entry, "content"))

        val arrParsed = GitHubJson.parseArray("""[{"name":"base.ds1","sha":"s1"},{"name":"dev_h-1.ds1","sha":"s2"}]""")
        assertNotNull(arrParsed)
        assertEquals(2, arrParsed!!.size)
        @Suppress("UNCHECKED_CAST")
        assertEquals("base.ds1", GitHubJson.str(arrParsed[0] as Map<String, Any?>, "name"))
    }

    @Test
    fun `wire encodes dbEpoch only when positive and contentDigest reflects it`() {
        val preReset = SyncPayload(device = "Phone", dbEpoch = 0L)
        val postReset = SyncPayload(device = "Phone", dbEpoch = 1733212345678L)

        val preWire = SyncWire.encode(preReset)
        val postWire = SyncWire.encode(postReset)
        assertFalse(preWire.contains("epoch="))
        assertTrue(postWire.contains("epoch=1733212345678"))

        val decoded = SyncWire.decode(postWire)
        assertNotNull(decoded)
        assertEquals(1733212345678L, decoded!!.dbEpoch)
        assertNotEquals(CloudPayload.contentDigest(preReset), CloudPayload.contentDigest(postReset))
    }

    @Test
    fun `apiRequest supports HTTP PATCH with chunked responses`() {
        val captured = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0)
        val thread = Thread {
            server.accept().use { sock ->
                val rawReq = readRawHttpRequest(sock.getInputStream())
                captured += rawReq
                val json = """{"ref":"refs/heads/main","object":{"sha":"newsha1"}}"""
                val chunkHex = json.toByteArray(Charsets.UTF_8).size.toString(16)
                val response = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Transfer-Encoding: chunked\r\n")
                    append("Connection: close\r\n\r\n")
                    append(chunkHex).append("\r\n")
                    append(json).append("\r\n")
                    append("0\r\n\r\n")
                }
                sock.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val res = SyncHttp.apiRequest(
                url = "$base/repos/a/b/git/refs/heads/main",
                method = "PATCH",
                jsonBody = """{"sha":"newsha1","force":true}""",
                headers = mapOf("Authorization" to "Bearer tok"),
            )
            assertTrue(res.ok)
            assertEquals(200, res.code)
            assertEquals("newsha1", GitHubJson.str(GitHubJson.obj(GitHubJson.parseObject(res.body!!), "object"), "sha"))
            assertTrue(captured.single().startsWith("PATCH /repos/a/b/git/refs/heads/main HTTP/1.1"))
            assertTrue(captured.single().contains(""""force":true"""))
        } finally {
            server.close()
            thread.join(1_000)
        }
    }

    @Test
    fun `squashCommitHistory compacts commit chain skips single root and aborts on concurrent push`() {
        val ctx = InMemoryTestContext()
        GitHubAuth.prefs(ctx).edit().putString(GitHubAuth.KEY_REPO_BRANCH, "main").apply()

        var headSha = "commit2"
        var parentsJson = """[{"sha":"commit1"}]"""
        var shiftHeadOnCommitRead = false
        val requests = CopyOnWriteArrayList<String>()

        val server = ServerSocket(0)
        val running = Thread {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val raw = readRawHttpRequest(s.getInputStream())
                    val firstLine = raw.lineSequence().firstOrNull().orEmpty()
                    requests += firstLine
                    val parts = firstLine.split(' ')
                    val method = parts.getOrElse(0) { "" }
                    val path = parts.getOrElse(1) { "" }
                    val body = when {
                        method == "GET" && path == "/repos/a/b/git/ref/heads/main" ->
                            """{"object":{"sha":"$headSha"}}"""
                        method == "GET" && path == "/repos/a/b/git/commits/$headSha" -> {
                            val b = """{"sha":"$headSha","tree":{"sha":"tree9"},"parents":$parentsJson}"""
                            if (shiftHeadOnCommitRead) headSha = "concurrentCommit3"
                            b
                        }
                        method == "POST" && path == "/repos/a/b/git/commits" ->
                            """{"sha":"rootCommit99"}"""
                        method == "PATCH" && path == "/repos/a/b/git/refs/heads/main" -> {
                            headSha = "rootCommit99"
                            """{"object":{"sha":"rootCommit99"}}"""
                        }
                        else -> """{}"""
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"

            // 1. Multi-parent commit gets squashed into a single orphan root commit.
            val compacted = GitHubRepoStore.squashCommitHistory(ctx, "tok", "a/b", expectedHeadCommitSha = "commit2", apiBaseUrl = base)
            assertEquals(GitHubRepoStore.SquashResult.COMPACTED, compacted.getOrThrow())
            assertTrue(requests.any { it.startsWith("PATCH /repos/a/b/git/refs/heads/main") })
            assertEquals("rootCommit99", GitHubAuth.prefs(ctx).getString(GitHubAuth.KEY_LAST_COMMIT_SHA, null))

            // 2. Single-parentless commit is skipped cleanly without extra commits.
            requests.clear()
            parentsJson = "[]"
            val alreadyClean = GitHubRepoStore.squashCommitHistory(ctx, "tok", "a/b", apiBaseUrl = base)
            assertEquals(GitHubRepoStore.SquashResult.ALREADY_SINGLE_COMMIT, alreadyClean.getOrThrow())
            assertFalse(requests.any { it.startsWith("POST ") || it.startsWith("PATCH ") })

            // 3. Concurrent peer push detected right before PATCH aborts without touching main branch.
            requests.clear()
            headSha = "commit10"
            parentsJson = """[{"sha":"commit9"}]"""
            shiftHeadOnCommitRead = true
            val aborted = GitHubRepoStore.squashCommitHistory(ctx, "tok", "a/b", expectedHeadCommitSha = "commit10", apiBaseUrl = base)
            assertEquals(GitHubRepoStore.SquashResult.SKIPPED_CONCURRENT_PUSH, aborted.getOrThrow())
            assertFalse(requests.any { it.startsWith("PATCH ") })
        } finally {
            server.close()
            running.join(1_000)
        }
    }

    @Test
    fun `resetCloudDatabase writes sentinel root commit and fetchResetEpoch parses it`() {
        val ctx = InMemoryTestContext()
        GitHubAuth.prefs(ctx).edit().putString(GitHubAuth.KEY_REPO_BRANCH, "main").apply()

        var savedSentinelContent = ""
        val requests = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0)
        val running = Thread {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val raw = readRawHttpRequest(s.getInputStream())
                    val firstLine = raw.lineSequence().firstOrNull().orEmpty()
                    val bodySection = raw.substringAfter("\r\n\r\n", "")
                    requests += firstLine
                    val parts = firstLine.split(' ')
                    val method = parts.getOrElse(0) { "" }
                    val path = parts.getOrElse(1) { "" }
                    var code = 200
                    val respBody = when {
                        method == "POST" && path == "/repos/a/b/git/trees" -> {
                            assertFalse(bodySection.contains("base_tree"))
                            val treeArr = GitHubJson.arr(GitHubJson.parseObject(bodySection), "tree").orEmpty()
                            @Suppress("UNCHECKED_CAST")
                            savedSentinelContent = GitHubJson.str(treeArr.firstOrNull() as? Map<String, Any?>, "content").orEmpty()
                            """{"sha":"emptyTree1"}"""
                        }
                        method == "POST" && path == "/repos/a/b/git/commits" ->
                            """{"sha":"resetCommit1"}"""
                        method == "PATCH" && path == "/repos/a/b/git/refs/heads/main" ->
                            """{"object":{"sha":"resetCommit1"}}"""
                        method == "GET" && path == "/repos/a/b/contents/${GitHubAuth.RESET_SENTINEL_PATH}" -> {
                            val b64 = Base64Codec.encode(savedSentinelContent.toByteArray(Charsets.UTF_8))
                            """{"content":"$b64"}"""
                        }
                        else -> {
                            code = 404
                            "{}"
                        }
                    }
                    val resp = "HTTP/1.1 $code OK\r\nContent-Length: ${respBody.length}\r\nConnection: close\r\n\r\n$respBody"
                    s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val commitRes = GitHubRepoStore.resetCloudDatabase(
                context = ctx,
                token = "tok",
                repoFullName = "a/b",
                deviceName = "Pixel 9",
                resetAtMs = 1733999888777L,
                apiBaseUrl = base,
            )
            assertEquals("resetCommit1", commitRes.getOrThrow())
            assertEquals("resetCommit1", GitHubAuth.prefs(ctx).getString(GitHubAuth.KEY_LAST_COMMIT_SHA, null))

            val sentinel = GitHubRepoStore.fetchResetEpoch(ctx, "tok", "a/b", apiBaseUrl = base).getOrThrow()
            assertNotNull(sentinel)
            assertEquals(1733999888777L, sentinel!!.resetAt)
            assertEquals("Pixel 9", sentinel.device)

            // Confirm ledger.clearAll and clearAllCaches wipe cached sync entries cleanly.
            val ledger = SyncLedger(ctx, account = "0")
            ledger.commitWithTimes(mapOf(1 to 100L), mapOf(2 to 200L))
            ledger.storeRepoTombstones(listOf(KeyTombstone("https://example.test/r.json", 500L)))
            GitHubAuth.prefs(ctx).edit().putString("etag_0", "\"e1\"").putInt(GitHubAuth.KEY_PUSH_COUNT, 12).apply()

            ledger.clearAll()
            GitHubRepoStore.clearAllCaches(ctx)
            assertTrue(ledger.knownHistory().isEmpty())
            assertTrue(ledger.repoTombstones().isEmpty())
            assertNull(GitHubAuth.prefs(ctx).getString("etag_0", null))
            assertEquals(0, GitHubAuth.prefs(ctx).getInt(GitHubAuth.KEY_PUSH_COUNT, 0))
            assertEquals("main", GitHubAuth.prefs(ctx).getString(GitHubAuth.KEY_REPO_BRANCH, null))
        } finally {
            server.close()
            running.join(1_000)
        }
    }

    @Test
    fun `fetchDeviceStore skips unchanged blob SHAs handles 304 and folds per-device deltas atomically`() {
        val ctx = InMemoryTestContext()
        GitHubAuth.prefs(ctx).edit().putString(GitHubAuth.KEY_REPO_BRANCH, "main").apply()

        val baseWire = SyncWire.encode(SyncPayload(device = "Seed", repos = listOf("https://example.test/base.json"), repoUpdatedAt = mapOf("https://example.test/base.json" to 100L)))
        val tvWire = SyncWire.encode(SyncPayload(device = "TV", watchedEpisodes = listOf(WatchedEpisodeRecord(88, 5_000L))))
        var tvSha = "shaTv1"
        var dirEtag = "\"dirEtag1\""
        var baseExistsAfterFold = false
        val requests = CopyOnWriteArrayList<String>()

        val server = ServerSocket(0)
        val running = Thread {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val raw = readRawHttpRequest(s.getInputStream())
                    val firstLine = raw.lineSequence().firstOrNull().orEmpty()
                    val ifNoneMatch = raw.lineSequence()
                        .firstOrNull { it.startsWith("If-None-Match:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                    val bodySection = raw.substringAfter("\r\n\r\n", "")
                    requests += firstLine
                    val parts = firstLine.split(' ')
                    val method = parts.getOrElse(0) { "" }
                    val path = parts.getOrElse(1) { "" }

                    var status = "200 OK"
                    var extraHeaders = ""
                    val respBody = when {
                        method == "GET" && path == "/repos/a/b/contents/p_0" && ifNoneMatch == dirEtag -> {
                            status = "304 Not Modified"
                            extraHeaders = "ETag: $dirEtag\r\n"
                            ""
                        }
                        method == "GET" && path == "/repos/a/b/contents/p_0" -> {
                            extraHeaders = "ETag: $dirEtag\r\n"
                            if (baseExistsAfterFold) {
                                """[{"name":"base.ds1","sha":"shaBase2","type":"file"}]"""
                            } else {
                                """[{"name":"base.ds1","sha":"shaBase1","type":"file"},{"name":"dev_h-tv.ds1","sha":"$tvSha","type":"file"}]"""
                            }
                        }
                        method == "GET" && path == "/repos/a/b/contents/p_0/base.ds1" -> {
                            val b64 = Base64Codec.encode(baseWire.toByteArray(Charsets.UTF_8))
                            """{"sha":"shaBase1","content":"$b64"}"""
                        }
                        method == "GET" && path == "/repos/a/b/contents/p_0/dev_h-tv.ds1" -> {
                            val b64 = Base64Codec.encode(tvWire.toByteArray(Charsets.UTF_8))
                            """{"sha":"$tvSha","content":"$b64"}"""
                        }
                        method == "GET" && path == "/repos/a/b/git/ref/heads/main" ->
                            """{"object":{"sha":"head1"}}"""
                        method == "GET" && path == "/repos/a/b/git/commits/head1" ->
                            """{"sha":"head1","tree":{"sha":"treeHead1"},"parents":[{"sha":"head0"}]}"""
                        method == "POST" && path == "/repos/a/b/git/trees" -> {
                            assertTrue(bodySection.contains("base_tree"))
                            assertTrue(bodySection.contains("dev_h-tv.ds1"))
                            assertTrue(bodySection.contains("null"))
                            baseExistsAfterFold = true
                            """{"sha":"treeFolded","tree":[{"path":"p_0/base.ds1","sha":"shaBase2"}]}"""
                        }
                        method == "POST" && path == "/repos/a/b/git/commits" ->
                            """{"sha":"foldCommit2"}"""
                        method == "PATCH" && path == "/repos/a/b/git/refs/heads/main" ->
                            """{"object":{"sha":"foldCommit2"}}"""
                        else -> "{}"
                    }
                    val resp = "HTTP/1.1 $status\r\n${extraHeaders}Content-Length: ${respBody.length}\r\nConnection: close\r\n\r\n$respBody"
                    s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"

            // 1. First fetch downloads base.ds1 + dev_h-tv.ds1 and folds them cleanly.
            val first = GitHubRepoStore.fetchDeviceStore(ctx, "tok", "a/b", 0, "h-phone", useEtag = true, apiBaseUrl = base).getOrThrow()
            assertFalse(first.notModified)
            assertEquals(listOf("https://example.test/base.json"), first.mergedPayload?.repos)
            assertEquals(listOf(88), first.mergedPayload?.watchedEpisodes?.map { it.id })
            assertEquals(3, requests.size)

            // 2. Subsequent poll with unchanged ETag returns 304 without downloading ANY file!
            requests.clear()
            val second = GitHubRepoStore.fetchDeviceStore(ctx, "tok", "a/b", 0, "h-phone", useEtag = true, apiBaseUrl = base).getOrThrow()
            assertTrue(second.notModified)
            assertEquals(listOf(88), second.mergedPayload?.watchedEpisodes?.map { it.id })
            assertEquals(1, requests.size)

            // 3. Even if directory ETag changes (e.g. a 3rd file appeared), unchanged blobs are NOT re-fetched!
            requests.clear()
            dirEtag = "\"dirEtag2\""
            val third = GitHubRepoStore.fetchDeviceStore(ctx, "tok", "a/b", 0, "h-phone", useEtag = true, apiBaseUrl = base).getOrThrow()
            assertFalse(third.notModified)
            assertEquals(1, requests.size) // Only GET /contents/p_0; neither base.ds1 nor dev_h-tv.ds1 was downloaded!

            // 4. Atomic fold writes base.ds1 + null-deletes dev_h-tv.ds1 + moves HEAD cleanly.
            val foldedWire = SyncWire.encode(first.mergedPayload!!)
            val foldOutcome = GitHubRepoStore.foldProfileStore(
                context = ctx,
                token = "tok",
                repoFullName = "a/b",
                accountIndex = 0,
                foldedBaseWire = foldedWire,
                expectedDeltaFiles = first.deltaFiles,
                expectedBaseSha = first.baseSha,
                squashCommitHistory = true,
                apiBaseUrl = base,
            ).getOrThrow()
            assertEquals(GitHubRepoStore.SquashResult.COMPACTED, foldOutcome)
            assertEquals("shaBase2", GitHubAuth.prefs(ctx).getString("pfile_sha_0_base.ds1", null))
        } finally {
            server.close()
            running.join(1_000)
        }
    }

    @Test
    fun `resetCloudDatabase aborts on concurrent push and reconcile blocks legacy ghosts and clears multi-profile caches`() {
        val ctx = InMemoryTestContext()
        val prefs = GitHubAuth.prefs(ctx)
        prefs.edit().putString(GitHubAuth.KEY_REPO_BRANCH, "main").apply()

        var resetHeadReads = 0
        var patchCalled = false
        var sentinelResetAt = 5_000_000_000_000L // valid test timestamp > 0
        val server = ServerSocket(0)
        val running = Thread {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val raw = readRawHttpRequest(s.getInputStream())
                    val firstLine = raw.lineSequence().firstOrNull().orEmpty()
                    val parts = firstLine.split(' ')
                    val method = parts.getOrElse(0) { "" }
                    val path = parts.getOrElse(1) { "" }
                    val respBody = when {
                        method == "GET" && path == "/repos/a/b/git/ref/heads/main" -> {
                            resetHeadReads++
                            val sha = if (resetHeadReads == 1) "headBefore" else "headConcurrent"
                            """{"object":{"sha":"$sha"}}"""
                        }
                        method == "POST" && path == "/repos/a/b/git/trees" -> """{"sha":"treeReset1"}"""
                        method == "POST" && path == "/repos/a/b/git/commits" -> """{"sha":"commitReset1"}"""
                        method == "PATCH" && path == "/repos/a/b/git/refs/heads/main" -> {
                            patchCalled = true
                            """{"object":{"sha":"commitReset1"}}"""
                        }
                        method == "GET" && path == "/repos/a/b/contents/${GitHubAuth.RESET_SENTINEL_PATH}" -> {
                            val sentinelJson = """{"resetAt":$sentinelResetAt,"device":"LivingRoomTV"}"""
                            val b64 = Base64Codec.encode(sentinelJson.toByteArray(Charsets.UTF_8))
                            """{"content":"$b64"}"""
                        }
                        else -> "{}"
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${respBody.length}\r\nConnection: close\r\n\r\n$respBody"
                    s.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${server.localPort}"

            // 1. Concurrent push during Reset Cloud DB aborts without force-moving the branch.
            val concurrentReset = GitHubRepoStore.resetCloudDatabase(
                context = ctx,
                token = "tok",
                repoFullName = "a/b",
                deviceName = "Phone",
                resetAtMs = sentinelResetAt,
                apiBaseUrl = base,
            )
            assertTrue(concurrentReset.isFailure)
            assertFalse(patchCalled)

            // 2. Multi-profile prior sync: active profile 0 never synced, profile 1 did.
            //    Reconcile sees sync_reset.json, pauses auto-sync, and wipes caches across all profiles.
            val ledger0 = SyncLedger(ctx, account = "0")
            val ledger1 = SyncLedger(ctx, account = "1")
            ledger1.commitWithTimes(mapOf(42 to 100L), emptyMap())
            prefs.edit()
                .putLong("last_sync_at_1", 100L)
                .putString("etag_1", "\"e1\"")
                .putString("last_local_digest_1", "d1")
                .putBoolean(GitHubAuth.KEY_AUTO_SYNC, true)
                .apply()

            val emptyRemote = GitHubRepoStore.DeviceStoreSnapshot(
                mergedPayload = null,
                basePayload = null,
                selfDelta = null,
                peerDeltas = emptyList(),
                baseSha = null,
                selfSha = null,
                deltaFiles = emptyMap(),
                notModified = false,
                corrupted = false,
                legacyMigrated = false,
                legacyFileExists = false,
            )
            val resetMsg = GitHubSync.reconcileRemoteResetOrEpoch(ctx, prefs, "tok", "a/b", 0, ledger0, emptyRemote, base)
            assertNotNull(resetMsg)
            assertFalse(prefs.getBoolean(GitHubAuth.KEY_AUTO_SYNC, true))
            assertNull(prefs.getString("etag_1", null))
            assertNull(prefs.getString("last_local_digest_1", null))
            assertTrue(ledger1.knownHistory().isEmpty())

            // 3. Legacy 0L-epoch upload over an active reset sentinel is blocked rather than merged.
            prefs.edit().putBoolean(GitHubAuth.KEY_AUTO_SYNC, true).apply()
            val ghostRemote = emptyRemote.copy(
                mergedPayload = SyncPayload(device = "OldTV", dbEpoch = 0L),
                baseSha = "shaGhost",
            )
            val ghostMsg = GitHubSync.reconcileRemoteResetOrEpoch(ctx, prefs, "tok", "a/b", 0, ledger0, ghostRemote, base)
            assertNotNull(ghostMsg)
            assertTrue(ghostMsg!!.contains("Older pre-reset device", ignoreCase = true))
            assertFalse(prefs.getBoolean(GitHubAuth.KEY_AUTO_SYNC, true))

            // 4. Newer re-seeded dbEpoch clears ledgers AND caches on ALL profiles (not just active accountIdx=0).
            val reseedEpoch = sentinelResetAt + 10_000L
            prefs.edit()
                .putString("etag_0", "\"e0\"")
                .putString("etag_1", "\"e1\"")
                .putString("last_local_digest_1", "digest1")
                .apply()
            ledger1.commitWithTimes(mapOf(99 to 200L), emptyMap())
            val reseededRemote = emptyRemote.copy(
                mergedPayload = SyncPayload(device = "Phone", dbEpoch = reseedEpoch),
                baseSha = "shaNew",
            )
            val reseedMsg = GitHubSync.reconcileRemoteResetOrEpoch(ctx, prefs, "tok", "a/b", 0, ledger0, reseededRemote, base)
            assertNull(reseedMsg)
            assertEquals(reseedEpoch, prefs.getLong(GitHubAuth.KEY_DB_EPOCH, 0L))
            assertNull(prefs.getString("etag_0", null))
            assertNull(prefs.getString("etag_1", null))
            assertNull(prefs.getString("last_local_digest_1", null))
            assertTrue(ledger1.knownHistory().isEmpty())
        } finally {
            server.close()
            running.join(1_000)
        }
    }

    private fun readRawHttpRequest(input: java.io.InputStream): String {
        val bis = BufferedInputStream(input)
        val headerBuf = ByteArrayOutputStream()
        val window = ByteArray(4)
        var matched = 0
        while (true) {
            val b = bis.read()
            if (b == -1) break
            headerBuf.write(b)
            window[0] = window[1]
            window[1] = window[2]
            window[2] = window[3]
            window[3] = b.toByte()
            matched++
            if (matched >= 4 && window[0] == '\r'.code.toByte() && window[1] == '\n'.code.toByte() &&
                window[2] == '\r'.code.toByte() && window[3] == '\n'.code.toByte()
            ) {
                break
            }
        }
        val headerStr = headerBuf.toString(Charsets.ISO_8859_1.name())
        val contentLength = headerStr.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.toIntOrNull()
            ?: 0
        if (contentLength <= 0) return headerStr
        val bodyBytes = ByteArray(contentLength)
        var off = 0
        while (off < contentLength) {
            val r = bis.read(bodyBytes, off, contentLength - off)
            if (r <= 0) break
            off += r
        }
        return headerStr + String(bodyBytes, 0, off, Charsets.UTF_8)
    }

    private class InMemoryTestContext : ContextWrapper(null) {
        private val stores = HashMap<String, InMemorySharedPreferences>()

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            stores.getOrPut(name) { InMemorySharedPreferences() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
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
            private var clearFirst = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) ops += { if (value == null) data.remove(key) else data[key] = value }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) ops += { if (values == null) data.remove(key) else data[key] = values.toSet() }
            }
            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) ops += { data[key] = value }
            }
            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) ops += { data[key] = value }
            }
            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) ops += { data[key] = value }
            }
            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) ops += { data[key] = value }
            }
            override fun remove(key: String?) = apply {
                if (key != null) ops += { data.remove(key) }
            }
            override fun clear() = apply {
                clearFirst = true
                ops.clear()
            }
            override fun commit(): Boolean {
                if (clearFirst) data.clear()
                ops.forEach { it() }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }
}

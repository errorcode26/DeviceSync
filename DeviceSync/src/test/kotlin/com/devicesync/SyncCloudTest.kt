package com.devicesync

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.ServerSocket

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

        assertEquals(GitHubSync.contentDigest(a), GitHubSync.contentDigest(b))
        assertNotEquals(GitHubSync.contentDigest(a), GitHubSync.contentDigest(c))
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
        val outgoing = GitHubSync.buildOutgoingPayload(mergedLocal, remote, autoSyncScope)

        assertEquals(listOf(remotePlugin), outgoing.plugins)
        assertEquals(listOf("https://example.invalid/repo.json"), outgoing.repos)
        assertFalse(outgoing.isNewDevice)
        // Content digest matches remote, so background pull does NOT push a redundant overwrite.
        assertEquals(GitHubSync.contentDigest(remote), GitHubSync.contentDigest(outgoing))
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

        val outgoing = GitHubSync.buildOutgoingPayload(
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

        val outgoing = GitHubSync.buildOutgoingPayload(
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
        val urlA = GitHubSync.patNewUrl("Living Room TV", "a1b2")
        val urlB = GitHubSync.patNewUrl("Living Room TV", "c3d4")
        val autoA = GitHubSync.patNewUrl("Phone")
        val autoB = GitHubSync.patNewUrl("Phone")

        assertTrue(urlA.startsWith("https://github.com/settings/tokens/new?description="))
        assertTrue(urlA.contains("Living%20Room%20TV"))
        assertTrue(urlA.contains("a1b2"))
        assertTrue(urlA.endsWith("&scopes=repo"))
        assertFalse(urlA == urlB)
        assertFalse(autoA == autoB)
    }

    @Test
    fun `qr code encodes github device and token urls with valid structure and alignment`() {
        val deviceQr = QrCode.encode(GitHubSync.VERIFICATION_URL)
        val patQr = QrCode.encode(GitHubSync.PAT_NEW_URL)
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
        assertEquals(BuildConfig.GITHUB_CLIENT_ID, GitHubSync.CLIENT_ID)
        assertEquals(BuildConfig.GITHUB_CLIENT_ID.isNotBlank(), GitHubSync.hasDeviceFlowClient)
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
        assertEquals(GitHubSync.contentDigest(merged), GitHubSync.contentDigest(updatedTs))

        // Adding a new 3rd device changes contentDigest so it registers once cleanly.
        val third = DeviceRecord("dev-c", "FireTV", 0, "Main", now + 120_000L)
        val withThird = merged.withMergedDevice(third, now = now + 120_000L)
        assertNotEquals(GitHubSync.contentDigest(merged), GitHubSync.contentDigest(withThird))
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

        val partialOut = GitHubSync.buildOutgoingPayload(mergedLocal, remotePayload, SyncScope(plugins = false, history = true, bookmarks = true))
        assertEquals(listOf(remoteTomb), partialOut.pluginTombstones)
        assertEquals(listOf(remoteRepoTomb), partialOut.repoTombstones)
        assertEquals(4_000L, partialOut.repoUpdatedAt["https://example.test/remote/repo.json"])

        val fullOut = GitHubSync.buildOutgoingPayload(mergedLocal, remotePayload, SyncScope.ALL)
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

        val out = GitHubSync.buildOutgoingPayload(mergedLocalWithDeletes, remotePayload, SyncScope.ALL)
        assertEquals(listOf("FailedDownloadExt"), out.plugins.map { it.internalName })
        assertEquals(listOf("https://example.test/deferred/repo.json"), out.repos)
    }
}

package com.devicesync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SyncMergeTest {

    private fun history(
        id: Int,
        updateTime: Long,
        name: String = "Show $id",
        episodeId: Int? = id * 10,
        position: Long = 60_000L,
        duration: Long = 1_800_000L,
    ) = HistoryRecord(
        parentId = id,
        episodeId = episodeId,
        episode = 2,
        season = 1,
        updateTime = updateTime,
        isFromDownload = false,
        name = name,
        url = "https://example.test/show/$id",
        apiName = "Provider",
        type = "TvSeries",
        poster = "https://example.test/poster/$id.jpg",
        position = position,
        duration = duration,
    )

    private fun bookmark(
        id: Int,
        bookmarkedTime: Long,
        name: String = "Bookmark $id",
    ) = BookmarkRecord(
        id = id,
        watchState = 0,
        bookmarkedTime = bookmarkedTime,
        latestUpdatedTime = bookmarkedTime,
        name = name,
        url = "https://example.test/show/$id",
        apiName = "Provider",
        type = "Movie",
        posterUrl = null,
        year = 2020,
        plot = null,
    )

    private fun plugin(name: String, version: Int, hash: String = "hash-$name-$version") = PluginRecord(
        internalName = name,
        version = version,
        fileName = "$name.cs3",
        sha256 = hash,
        size = 1024,
        repositoryUrl = "https://example.test/repo.json",
        url = "https://example.test/$name.cs3",
    )

    // ---------------------------------------------------------------- wire

    @Test
    fun `wire round trip keeps every field`() {
        val payload = SyncPayload(
            device = "Pixel | 7\nsecond line",
            isNewDevice = false,
            historyCount = 3,
            bookmarkCount = 2,
            history = listOf(history(1, 1000L, name = "100% | real")),
            bookmarks = listOf(bookmark(5, 2000L, name = "A%B")),
            plugins = listOf(plugin("Provider", 4)),
            repos = listOf("https://example.test/repo.json"),
            historyTombstones = listOf(Tombstone(9, 3000L)),
            bookmarkTombstones = listOf(Tombstone(8, 4000L)),
        )

        val decoded = SyncWire.decode(SyncWire.encode(payload))

        assertNotNull(decoded)
        assertEquals(payload, decoded)
    }

    @Test
    fun `wire decode rejects unrelated text`() {
        assertNull(SyncWire.decode("<html>not a payload</html>"))
        assertNull(SyncWire.decode(""))
    }

    @Test
    fun `wire decode skips malformed rows but keeps the rest`() {
        val text = buildString {
            append("DS1\n")
            append("device=Phone\n")
            append("H|not-a-number|||||\n")
            append("H|1|10|2|1|1000|0|Show|url|api|TvSeries||0|0\n")
        }

        val decoded = SyncWire.decode(text)

        assertNotNull(decoded)
        assertEquals(1, decoded!!.history.size)
        assertEquals(1, decoded.warnings.size)
    }

    // ------------------------------------------------------------- history

    @Test
    fun `newer remote history wins`() {
        val local = SyncPayload(history = listOf(history(1, 1000L, name = "Old")))
        val remote = SyncPayload(history = listOf(history(1, 2000L, name = "New")))

        val plan = MergePlanner.plan(local, remote)

        assertEquals(1, plan.historyWrites.size)
        assertEquals("New", plan.historyWrites.first().name)
        assertEquals(0, plan.historyAdded)
        assertEquals(1, plan.historyUpdated)
    }

    @Test
    fun `older remote history is ignored`() {
        val local = SyncPayload(history = listOf(history(1, 5000L, name = "Mine")))
        val remote = SyncPayload(history = listOf(history(1, 1000L, name = "Theirs")))

        val plan = MergePlanner.plan(local, remote)

        assertTrue(plan.historyWrites.isEmpty())
    }

    @Test
    fun `history tombstone deletes older local row`() {
        val local = SyncPayload(history = listOf(history(1, 1000L)))
        val remote = SyncPayload(historyTombstones = listOf(Tombstone(1, 2000L)))

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf(1), plan.historyDeletes)
        assertEquals(1, plan.historyTombstonesToStore.size)
    }

    @Test
    fun `history tombstone leaves newer local row alone`() {
        val local = SyncPayload(history = listOf(history(1, 5000L)))
        val remote = SyncPayload(historyTombstones = listOf(Tombstone(1, 2000L)))

        val plan = MergePlanner.plan(local, remote)

        assertTrue(plan.historyDeletes.isEmpty())
        assertTrue(plan.historyTombstonesToStore.isEmpty())
    }

    @Test
    fun `deleted row does not come back through the same payload`() {
        val local = SyncPayload(history = listOf(history(1, 1000L)))
        val remote = SyncPayload(
            history = listOf(history(1, 1000L)),
            historyTombstones = listOf(Tombstone(1, 2000L)),
        )

        val plan = MergePlanner.plan(local, remote)

        assertTrue(plan.historyWrites.isEmpty())
        assertEquals(listOf(1), plan.historyDeletes)
    }

    // ----------------------------------------------------------- bookmarks

    @Test
    fun `bookmarks merge by bookmarked time`() {
        val local = SyncPayload(bookmarks = listOf(bookmark(1, 1000L, name = "Old")))
        val remote = SyncPayload(
            bookmarks = listOf(
                bookmark(1, 2000L, name = "New"),
                bookmark(2, 1500L, name = "Second"),
            )
        )

        val plan = MergePlanner.plan(local, remote)

        assertEquals(2, plan.bookmarkWrites.size)
        assertEquals(1, plan.bookmarksAdded)
        assertEquals(1, plan.bookmarksUpdated)
    }

    @Test
    fun `bookmark tombstone deletes older local row`() {
        val local = SyncPayload(bookmarks = listOf(bookmark(1, 1000L)))
        val remote = SyncPayload(bookmarkTombstones = listOf(Tombstone(1, 3000L)))

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf(1), plan.bookmarkDeletes)
    }

    // ------------------------------------------------------------- plugins

    @Test
    fun `plugin plan only moves forward`() {
        val local = SyncPayload(plugins = listOf(plugin("A", 3), plugin("B", 1)))
        val remote = SyncPayload(
            plugins = listOf(
                plugin("A", 2), // older, ignore
                plugin("B", 5), // newer, install
                plugin("C", 1), // missing, install
            )
        )

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf("B", "C"), plan.pluginsToInstall.map { it.internalName })
    }

    @Test
    fun `repositories are deduplicated`() {
        val local = SyncPayload(repos = listOf("https://a/repo.json"))
        val remote = SyncPayload(
            repos = listOf("https://a/repo.json", "https://b/repo.json", "https://b/repo.json")
        )

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf("https://b/repo.json"), plan.reposToAdd)
    }

    // --------------------------------------------------------------- scope

    @Test
    fun `scope filter removes disabled sections`() {
        val payload = SyncPayload(
            history = listOf(history(1, 1000L)),
            bookmarks = listOf(bookmark(1, 1000L)),
            plugins = listOf(plugin("A", 1)),
            repos = listOf("https://example.test/repo.json"),
            historyTombstones = listOf(Tombstone(2, 1000L)),
        )

        val pluginsOnly = payload.filtered(SyncScope(plugins = true, history = false, bookmarks = false))

        assertTrue(pluginsOnly.history.isEmpty())
        assertTrue(pluginsOnly.bookmarks.isEmpty())
        assertTrue(pluginsOnly.historyTombstones.isEmpty())
        assertEquals(1, pluginsOnly.plugins.size)
        assertEquals(1, pluginsOnly.repos.size)
    }

    // -------------------------------------------------------------- result

    @Test
    fun `summary lists what changed`() {
        val result = SyncResult(
            ok = true,
            durationMs = 2500L,
            historyAdded = 2,
            historyUpdated = 1,
            historyDeleted = 3,
            bookmarksAdded = 4,
            pluginsInstalled = 1,
        )

        val summary = result.summary()

        assertTrue(summary.contains("History: 2 new, 1 updated, 3 removed"))
        assertTrue(summary.contains("Bookmarks: 4 new"))
        assertTrue(summary.contains("Plugins installed: 1"))
        assertTrue(summary.contains("Finished in 2.5s"))
    }

    @Test
    fun `failed result shows the reason`() {
        val summary = SyncResult(ok = false, message = "No device found.").summary()
        assertEquals("No device found.", summary)
    }

    @Test
    fun `new device is detected from empty inventory`() {
        assertTrue(DeviceInventory(0, 0, 0).isNew)
        assertFalse(DeviceInventory(1, 0, 0).isNew)
        assertFalse(DeviceInventory(0, 0, 1).isNew)
    }

    // -------------------------------------------------------------- preview

    @Test
    fun `preview says an empty peer receives everything`() {
        val local = SyncPayload(
            device = "Phone",
            historyCount = 10,
            bookmarkCount = 2,
            account = "Me",
            accountIndex = 0,
        )
        val peer = SyncPayload(device = "Tablet", account = "Me", accountIndex = 0)

        val preview = SyncPreview.from(local, peer)

        assertTrue(preview.peerIsNew)
        assertTrue(preview.accountsMatch)
        assertTrue(preview.headline().contains("Tablet is empty"))
        assertTrue(preview.detailLines(1_000L).any { it == "Newest history: none on either device" })
    }

    @Test
    fun `preview names the device with the newest history`() {
        val now = 10_000_000L
        val local = SyncPayload(
            device = "Phone",
            historyCount = 3,
            newestHistoryTime = now - 60_000,
            accountIndex = 0,
        )
        val peer = SyncPayload(
            device = "Tablet",
            historyCount = 4,
            newestHistoryTime = now - 7_200_000,
            accountIndex = 0,
        )

        val lines = SyncPreview.from(local, peer).detailLines(now)

        assertTrue(lines.any { it == "Newest history: this device, 1 min ago" })
        assertTrue(lines.any { it == "Newest bookmarks: none on either device" })
    }

    @Test
    fun `different profile indexes block the preview`() {
        val local = SyncPayload(device = "Phone", historyCount = 3, account = "A", accountIndex = 0)
        val peer = SyncPayload(device = "Tablet", historyCount = 4, account = "B", accountIndex = 1)

        val preview = SyncPreview.from(local, peer)

        assertFalse(preview.accountsMatch)
        assertTrue(preview.detailLines(1_000L).any { it.contains("Different profiles") })
    }

    @Test
    fun `same profile index matches even when names differ`() {
        val local = SyncPayload(device = "Phone", account = "Living room", accountIndex = 0)
        val peer = SyncPayload(device = "Tablet", account = "Default", accountIndex = 0)

        assertTrue(SyncPreview.from(local, peer).accountsMatch)
    }

    @Test
    fun `wire keeps the profile and newest timestamps`() {
        val payload = SyncPayload(
            device = "Phone",
            account = "Me",
            accountIndex = 2,
            newestHistoryTime = 123L,
            newestBookmarkTime = 456L,
        )

        val decoded = SyncWire.decode(SyncWire.encode(payload))

        assertNotNull(decoded)
        assertEquals("Me", decoded!!.account)
        assertEquals(2, decoded.accountIndex)
        assertEquals(123L, decoded.newestHistoryTime)
        assertEquals(456L, decoded.newestBookmarkTime)
    }

    @Test
    fun `summary reports sent plugins and caps error list`() {
        val result = SyncResult(
            ok = true,
            durationMs = 1200L,
            pluginsInstalled = 2,
            pluginsSent = 3,
            reposAdded = 1,
            errors = (1..8).map { "err $it" },
        )

        val summary = result.summary()

        assertTrue(summary.contains("Plugins installed: 2"))
        assertTrue(summary.contains("Plugins sent: 3"))
        assertTrue(summary.contains("Repositories added: 1"))
        assertTrue(summary.contains("- err 6"))
        assertFalse(summary.contains("- err 7"))
        assertTrue(summary.contains("- and 2 more"))
    }

    @Test
    fun `wire round trip keeps watched episodes progress and tombstones`() {
        val payload = SyncPayload(
            device = "Tablet",
            watchedCount = 2,
            watchedEpisodes = listOf(
                WatchedEpisodeRecord(101, 5000L),
                WatchedEpisodeRecord(102, 6000L),
            ),
            episodeProgress = listOf(
                EpisodeProgressRecord(103, position = 950_000L, duration = 1_000_000L),
            ),
            watchedTombstones = listOf(Tombstone(99, 4500L)),
        )

        val decoded = SyncWire.decode(SyncWire.encode(payload))

        assertNotNull(decoded)
        assertEquals(payload, decoded)
    }

    @Test
    fun `merge pulls new watched episodes and episode progress`() {
        val local = SyncPayload(
            watchedEpisodes = listOf(WatchedEpisodeRecord(101, 1000L)),
            episodeProgress = listOf(EpisodeProgressRecord(201, 100_000L, 1_000_000L)),
        )
        val remote = SyncPayload(
            watchedEpisodes = listOf(
                WatchedEpisodeRecord(101, 1000L),
                WatchedEpisodeRecord(102, 2000L),
            ),
            episodeProgress = listOf(
                EpisodeProgressRecord(201, 950_000L, 1_000_000L),
                EpisodeProgressRecord(202, 400_000L, 1_000_000L),
            ),
        )

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf(WatchedEpisodeRecord(102, 2000L)), plan.watchedWrites)
        assertEquals(1, plan.watchedAdded)
        assertEquals(emptyList<Int>(), plan.watchedDeletes)
        assertEquals(2, plan.episodeProgressWrites.size)
        assertEquals(2, plan.progressUpdated)
    }

    @Test
    fun `merge deletes unmarked watched episodes unless re-marked newer`() {
        val local = SyncPayload(
            watchedEpisodes = listOf(
                WatchedEpisodeRecord(101, 1000L),
                WatchedEpisodeRecord(102, 5000L),
            ),
        )
        val remote = SyncPayload(
            watchedTombstones = listOf(
                Tombstone(101, 2000L),
                Tombstone(102, 2000L),
            ),
        )

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf(101), plan.watchedDeletes)
        assertFalse(102 in plan.watchedDeletes)
    }

    @Test
    fun `merge respects local watched tombstone against older remote record`() {
        val local = SyncPayload(
            watchedTombstones = listOf(Tombstone(101, 3000L)),
        )
        val remote = SyncPayload(
            watchedEpisodes = listOf(
                WatchedEpisodeRecord(101, 1000L),
                WatchedEpisodeRecord(102, 4000L),
            ),
        )

        val plan = MergePlanner.plan(local, remote)

        assertEquals(listOf(WatchedEpisodeRecord(102, 4000L)), plan.watchedWrites)
    }

    @Test
    fun `summary reports watched episodes and episode progress`() {
        val summary = SyncResult(
            ok = true,
            watchedAdded = 4,
            watchedDeleted = 1,
            progressUpdated = 3,
            durationMs = 400L,
        ).summary()

        assertTrue(summary.contains("Watched episodes: 4 marked, 1 unmarked"))
        assertTrue(summary.contains("Episode progress: 3 updated"))
    }

    @Test
    fun `preview verdict detects newest side mismatch and in-sync state cleanly`() {
        val mismatch = SyncPreview.from(
            SyncPayload(device = "Phone", accountIndex = 0, historyCount = 1),
            SyncPayload(device = "TV", accountIndex = 1, historyCount = 1),
        ).verdict("Cloud", now = 10_000L)
        assertEquals(VerdictKind.PROFILE_MISMATCH, mismatch.kind)

        val cloudNewer = SyncPreview.from(
            SyncPayload(device = "Phone", accountIndex = 0, historyCount = 1, newestHistoryTime = 2_000L),
            SyncPayload(device = "TV", accountIndex = 0, historyCount = 2, newestHistoryTime = 9_000L),
        ).verdict("Cloud", now = 10_000L)
        assertEquals(VerdictKind.PEER_NEWER, cloudNewer.kind)
        assertTrue(cloudNewer.title.contains("Cloud is newer"))

        val localNewer = SyncPreview.from(
            SyncPayload(device = "Phone", accountIndex = 0, historyCount = 2, newestHistoryTime = 9_500L),
            SyncPayload(device = "TV", accountIndex = 0, historyCount = 1, newestHistoryTime = 2_000L),
        ).verdict("Cloud", now = 10_000L)
        assertEquals(VerdictKind.LOCAL_NEWER, localNewer.kind)

        val localEmpty = SyncPreview.from(
            SyncPayload(device = "Phone", accountIndex = 0, historyCount = 0),
            SyncPayload(device = "TV", accountIndex = 0, historyCount = 2, plugins = listOf(plugin("Ext", 1))),
        ).verdict("Cloud", now = 10_000L)
        assertEquals(VerdictKind.LOCAL_EMPTY, localEmpty.kind)

        val inSync = SyncPreview.from(
            SyncPayload(device = "Phone", accountIndex = 0, historyCount = 1, newestHistoryTime = 5_000L),
            SyncPayload(device = "TV", accountIndex = 0, historyCount = 1, newestHistoryTime = 5_000L),
        ).verdict("Cloud", now = 10_000L)
        assertEquals(VerdictKind.IN_SYNC, inSync.kind)
    }

    @Test
    fun `re-adding bookmark after prior deletion revives item on both devices cleanly`() {
        val remoteAfterReadd = SyncPayload(
            bookmarks = listOf(bookmark(77, bookmarkedTime = 9_000L)),
        )
        val localWithOlderDelete = SyncPayload(
            bookmarkTombstones = listOf(Tombstone(77, time = 5_000L)),
        )

        // Newer addition (9000) arrives cleanly over older local deletion (5000).
        val plan = MergePlanner.plan(localWithOlderDelete, remoteAfterReadd)
        assertEquals(1, plan.bookmarksAdded)
        assertEquals(77, plan.bookmarkWrites.single().id)
        assertTrue(plan.bookmarkTombstonesToStore.isEmpty())
    }

    @Test
    fun `merge respects local history and bookmark tombstones against older cloud rows`() {
        val local = SyncPayload(
            history = listOf(history(2, 1_500L)),
            bookmarks = listOf(bookmark(6, 1_500L)),
            historyTombstones = listOf(Tombstone(1, 2_000L)),
            bookmarkTombstones = listOf(Tombstone(5, 2_000L)),
        )
        val remote = SyncPayload(
            history = listOf(history(1, 1_000L), history(2, 1_500L), history(3, 1_800L)),
            bookmarks = listOf(bookmark(5, 1_000L), bookmark(6, 1_500L), bookmark(7, 1_800L)),
        )

        val plan = MergePlanner.plan(local, remote)

        // Show 1 and Bookmark 5 were deleted locally after remote's copy, so cloud cannot bring them back.
        assertEquals(listOf(3), plan.historyWrites.map { it.parentId })
        assertEquals(1, plan.historyAdded)
        assertTrue(plan.historyDeletes.isEmpty())

        assertEquals(listOf(7), plan.bookmarkWrites.map { it.id })
        assertEquals(1, plan.bookmarksAdded)
        assertTrue(plan.bookmarkDeletes.isEmpty())
    }

    @Test
    fun `deleting show suppresses and cleans up its episode resume progress unless another show shares it`() {
        val localDeletedShow = SyncPayload(
            historyTombstones = listOf(Tombstone(1, 2_000L)),
            episodeProgress = listOf(EpisodeProgressRecord(55, 400_000L, 1_800_000L)),
        )
        val remoteStillHasShow = SyncPayload(
            history = listOf(history(1, 1_000L, episodeId = 55)),
            episodeProgress = listOf(EpisodeProgressRecord(55, 600_000L, 1_800_000L)),
        )

        val localPlan = MergePlanner.plan(localDeletedShow, remoteStillHasShow)
        assertTrue(localPlan.historyWrites.isEmpty())
        assertTrue(localPlan.episodeProgressWrites.isEmpty())
        assertEquals(listOf(55), localPlan.episodeProgressDeletes)

        // Reverse direction: remote tombstoned show 1, so local deletes show 1 and clears its episode bar.
        val localStillHasShow = SyncPayload(
            history = listOf(history(1, 1_000L, episodeId = 55)),
            episodeProgress = listOf(EpisodeProgressRecord(55, 400_000L, 1_800_000L)),
        )
        val remoteDeletedShow = SyncPayload(
            historyTombstones = listOf(Tombstone(1, 2_000L)),
        )
        val remotePlan = MergePlanner.plan(localStillHasShow, remoteDeletedShow)
        assertEquals(listOf(1), remotePlan.historyDeletes)
        assertEquals(listOf(55), remotePlan.episodeProgressDeletes)

        // If active show 2 still points at episode 55, don't clear it.
        val localWithSharedEp = localStillHasShow.copy(
            history = listOf(history(1, 1_000L, episodeId = 55), history(2, 3_000L, episodeId = 55)),
        )
        val sharedPlan = MergePlanner.plan(localWithSharedEp, remoteDeletedShow)
        assertEquals(listOf(1), sharedPlan.historyDeletes)
        assertTrue(sharedPlan.episodeProgressDeletes.isEmpty())
    }

    @Test
    fun `two devices converge cleanly when one adds and the other deletes concurrently`() {
        // Cloud initially has shows 1 and 2 from earlier sync. Device A adds show 3 (pushes first),
        // while Device B simultaneously deletes show 1 (hits conflict and retries against cloud).
        val cloudAfterA = SyncPayload(
            history = listOf(history(1, 1_000L), history(2, 1_000L), history(3, 1_900L)),
        )
        val deviceBLocalBefore = SyncPayload(
            history = listOf(history(2, 1_000L)),
            historyTombstones = listOf(Tombstone(1, 2_000L)),
        )

        // B merges cloudAfterA -> pulls show 3 and keeps show 1 deleted.
        val planOnB = MergePlanner.plan(deviceBLocalBefore, cloudAfterA)
        assertEquals(listOf(3), planOnB.historyWrites.map { it.parentId })
        assertTrue(planOnB.historyWrites.none { it.parentId == 1 })

        // Cloud after B uploads: [2, 3] + tombstone 1@2000. Now A syncs with cloud:
        val cloudAfterB = SyncPayload(
            history = listOf(history(2, 1_000L), history(3, 1_900L)),
            historyTombstones = listOf(Tombstone(1, 2_000L)),
        )
        val deviceALocal = SyncPayload(
            history = listOf(history(1, 1_000L), history(2, 1_000L), history(3, 1_900L)),
        )
        val planOnA = MergePlanner.plan(deviceALocal, cloudAfterB)
        assertEquals(listOf(1), planOnA.historyDeletes)
        assertTrue(planOnA.historyWrites.isEmpty())
    }

    @Test
    fun `stale remote tombstone is dropped when newer remote row wins`() {
        val local = SyncPayload()
        val remote = SyncPayload(
            history = listOf(history(9, 4_000L)),
            historyTombstones = listOf(Tombstone(9, 2_000L)),
            bookmarks = listOf(bookmark(10, 4_000L)),
            bookmarkTombstones = listOf(Tombstone(10, 2_000L)),
        )

        val plan = MergePlanner.plan(local, remote)
        assertEquals(listOf(9), plan.historyWrites.map { it.parentId })
        assertTrue(plan.historyTombstonesToStore.isEmpty())
        assertEquals(listOf(10), plan.bookmarkWrites.map { it.id })
        assertTrue(plan.bookmarkTombstonesToStore.isEmpty())
    }

    @Test
    fun `reconcileCollection beats clock skew on deletion and prunes obsolete tombstones`() {
        val added = mutableListOf<Tombstone>()
        val removed = mutableListOf<Int>()

        // Show 10 was synced from a phone whose clock was ahead (t=9000), while TV clock is at 5000.
        // Removing Show 10 on TV must stamp >= 9000 so phone doesn't push it back;
        // meanwhile Show 20 was deleted at 3000 and re-watched at 6000, so its dead tombstone is cleaned up.
        SyncEngine.reconcileCollection(
            now = 5_000L,
            currentIds = setOf(20),
            currentTimes = mapOf(20 to 6_000L),
            knownIds = setOf(10, 20),
            previousTimes = mapOf(10 to 9_000L, 20 to 2_000L),
            existingTombstones = listOf(Tombstone(20, 3_000L)),
            addTombstones = { added.addAll(it) },
            removeTombstones = { removed.addAll(it) },
        )

        assertEquals(listOf(Tombstone(10, 9_000L)), added)
        assertEquals(listOf(20), removed)
    }
}

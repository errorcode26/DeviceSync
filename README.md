# DeviceSync

[CloudStream 3](https://github.com/recloudstream/cloudstream) extension (`minSdk` Android Framework / API 35 compile) for syncing **watch history, episode progress, marked-watched states, bookmarks, plugins, plugin settings, and repositories** across Android phones and Android TV via **GitHub private cloud** or **direct Local Wi-Fi**.

## Install

1. CloudStream **Settings → Extensions → Add repository**:
   ```text
   https://raw.githubusercontent.com/errorcode26/DeviceSync/builds/repo.json
   ```
2. Install **DeviceSync** and open its Settings icon (`⚙`).

---

## Sync Modes

| Mode | Transport | Offline / `.cs3` Sideloaded Plugins | Multi-Network / Auto-Sync |
| :--- | :--- | :--- | :--- |
| **Cloud (GitHub)** | HTTPS to `github.com` / `api.github.com` | Online repo URLs + prebuilt repos (`RepositoryManager`) | Yes (background + foreground) |
| **Local Wi-Fi** | Direct P2P HTTP/TCP + UDP `45872` discovery | Yes (transfers raw `.cs3` binaries peer-to-peer) | Same LAN only |

---

## Project Layout

The sync logic is split by responsibility so no single file owns more than one concern:

| Area | Files |
| :--- | :--- |
| Wire model & merge | `SyncModels.kt`, `SyncPayload.kt`, `SyncResult.kt`, `MergePlanner.kt` (plan/fold/delta), `MergeDomain.kt` (per-type planners), `CloudPayload.kt` (outgoing scope merge), `SyncWire.kt` (DS1 lines) |
| Cloud transport | `GitHubSync.kt` (orchestration), `GitHubAuth.kt`, `GitHubRepoStore.kt` (repo layout), `GitHubGitApi.kt` (REST/commit plumbing), `GitHubJson.kt` (Jackson facade), `CloudCrypto.kt` (optional AES-256-GCM upload encryption), `GitHubTrafficGovernor.kt` |
| LAN transport | `SyncServer.kt`, `SyncSession.kt`, `SyncEngine.kt`, `SyncReconciler.kt`, `LanDiscovery.kt`, `LanScan.kt` |
| UI | `SyncScreen.kt`, `SyncComponents.kt` (cards), `SyncControls.kt` (inputs/buttons), `SyncTheme.kt` (palette/typography), `SyncUiState.kt` (controller), `SyncUiModels.kt` (state) |
| HTTP | `SyncHttp.kt` — OkHttp client provided by the host app; no bundled networking dependency |

---

## Cloud Sync Architecture

### Auth, Private Storage & Maintenance ([GitHubSync.kt](src/main/kotlin/com/devicesync/GitHubSync.kt), [GitHubAuth.kt](src/main/kotlin/com/devicesync/GitHubAuth.kt), [GitHubRepoStore.kt](src/main/kotlin/com/devicesync/GitHubRepoStore.kt), [LocalTokenDrop.kt](src/main/kotlin/com/devicesync/LocalTokenDrop.kt))
- **OAuth Device Flow** (`https://github.com/login/device/code` -> `access_token`) using public `BuildConfig.GITHUB_CLIENT_ID` (no `client_secret`, no backend server) or **Personal Access Token** (supports single-repo Fine-Grained PATs scoped only to `cloudstream-devicesync-data` via `PAT_FINE_GRAINED_URL`, as well as classic `repo` PATs validated via `X-OAuth-Scopes`).
- **Phone-to-TV Wi-Fi Token Drop (`LocalTokenDropServer`):** When Personal Token is opened on Android TV, the TV serves an ephemeral LAN webpage (`http://<tv-ip>:<port>/<10-char-secret>#<144-char-pad>`) behind a QR code so phones can paste a saved token (or create a fine-grained/classic token) with zero TV remote typing. The `#fragment` never leaves the browser in HTTP `GET`; client JS XOR-masks the submitted PAT into `cipher=<hex>` on `POST`, and the socket shuts down automatically after `1` valid token, `10m` TTL, or `5` failed token attempts.
- Auto-creates/verifies a **private** repo named `cloudstream-devicesync-data` on the user's own GitHub account (refuses public repos).
- Stores per-profile directories `p_<idx>/` (`p_0/base.ds1` + tiny per-device delta files `dev_<hwId>.ds1`, auto-migrating legacy `profile_<idx>.ds1`). Directory `ETag` `304` + per-blob `sha` caching skips downloading unchanged files and eliminates multi-device `409` push races; atomic CRDT folding (`foldProfileStore`) rolls deltas into `base.ds1`.
- **Git commit history compaction:** Configurable cadence inside **Sync options** (`Off`, `15`, `30` default, `50`, `100` pushes) plus manual **Clean commits now** folds active deltas and rewrites the branch tip to a single orphan root commit (`parents: []`) while aborting safely if another device pushed concurrently.
- **Cloud DB reset:** Manual **Reset Cloud DB** (with inline confirmation) replaces all remote data (`p_*/*`, `profile_*.ds1`) and commit history with a single clean `sync_reset.json` marker commit (with branch-head CAS guard), clears local sync ledgers/caches across all profiles, pauses auto-sync, aborts concurrent multi-profile uploads/retries, and blocks stale `dbEpoch == 0` ghost uploads via `sync_reset.json` + `SyncPayload.dbEpoch`.

### Auto-Sync Cadence & Quota ([AutoSync.kt](src/main/kotlin/com/devicesync/AutoSync.kt), [CloudNudge.kt](src/main/kotlin/com/devicesync/CloudNudge.kt))
- **GitHub limits:** Authenticated user token gets `5,000 req/hr` primary (`0` cost on `304 Not Modified`), `900 pts/min` secondary (`GET = 1 pt`, `PUT = 5 pts`), `~80/min` & `~500/hr` writes.

| Trigger | Timing | Mechanism |
| :--- | :--- | :--- |
| **Startup / Profile switch** | `600ms` | Priority pull; silent background updates (`bookmarksUpdatedEvent` + `reloadLibraryEvent` only, zero overlay toasts/banners during browsing or playback except critical Cloud DB reset alerts outside player) |
| **Same-LAN instant sync** | `~250ms` | 1-packet UDP broadcast nudge (`UDP 45873`, `3s` dedupe) sent after any push |
| **Foreground idle keep-fresh** | `12s -> 60s` | Adaptive `ETag` `304` poll (`12s`, `20s`, `40s`, `60s`; `0` primary quota on `304`); paused during active video playback and when backgrounded |
| **Discrete edits** | `5s` (`12s` batch) | `VIDEO_WATCH_STATE`, bookmarks, `RESULT_RESUME_WATCHING` delete, plugins/repos (`SharedPreferences` + events); rapid multi-edits batch into 1–2 pushes |
| **Playback scrobbling** | `10s` pause / `5m` max | `VIDEO_POS_DUR` slides a `10s` pause/stop detector (`800ms` on app background) with a `5m` checkpoint instead of mid-movie spam |

- **Idle fast-path & `.cs3` SHA cache:** `SyncData.quickSignature()` checks counts/timestamps/plugin versions in memory, and [PluginRepoStore.cachedFileSha256](src/main/kotlin/com/devicesync/PluginRepoStore.kt) caches `.cs3` SHA-256 digests by `(size, mtime)` to avoid repeated binary hashing.
- **Rate-limit & anti-spam circuit breakers ([SyncHttp.kt](src/main/kotlin/com/devicesync/SyncHttp.kt), [GitHubTrafficGovernor.kt](src/main/kotlin/com/devicesync/GitHubTrafficGovernor.kt)):** Enforces persistent sliding-window `api.github.com` hard caps (`40` bg req/min / `20` bg writes/min / `600` req/hr / `150` writes/hr, with extra interactive reserve headroom and silent dirty re-queue on deferrals) before opening any socket, persists exponential failure backoff (`60s -> 300s -> 900s`) across app restarts, honors `Retry-After`/`X-RateLimit-Reset`/`X-Poll-Interval`, pauses polling pre-emptively when `X-RateLimit-Remaining <= 25`, adds randomized poll/wakeup jitter, and retries `409`/`422`/`404` write conflicts up to `3` times.
- **Zero-reload list updates ([SyncData.kt](src/main/kotlin/com/devicesync/SyncData.kt)):** Fires only the CloudStream events needed for what actually changed (`bookmarksUpdatedEvent` -> `reloadStored()` for Continue Watching & Bookmarks + `reloadLibraryEvent` for Library, `afterPluginsLoadedEvent(false)`/`afterRepositoryLoadedEvent` only on plugin/repo edits — never `reloadHomeEvent(true)`).

---

## Merge Rules, Profiles & Recovery ([SyncModels.kt](src/main/kotlin/com/devicesync/SyncModels.kt), [SyncPayload.kt](src/main/kotlin/com/devicesync/SyncPayload.kt), [SyncResult.kt](src/main/kotlin/com/devicesync/SyncResult.kt), [MergePlanner.kt](src/main/kotlin/com/devicesync/MergePlanner.kt), [MergeDomain.kt](src/main/kotlin/com/devicesync/MergeDomain.kt), [CloudPayload.kt](src/main/kotlin/com/devicesync/CloudPayload.kt), [SyncClock.kt](src/main/kotlin/com/devicesync/SyncClock.kt), [SyncWire.kt](src/main/kotlin/com/devicesync/SyncWire.kt), [SyncData.kt](src/main/kotlin/com/devicesync/SyncData.kt), [PluginRepoStore.kt](src/main/kotlin/com/devicesync/PluginRepoStore.kt), [SyncEngine.kt](src/main/kotlin/com/devicesync/SyncEngine.kt), [SyncReconciler.kt](src/main/kotlin/com/devicesync/SyncReconciler.kt))

- **`DS1` Wire Protocol (`|`-escaped lines):**
  - Metadata (`device`, `new`, `account`, `accountIndex`, optional `epoch` after a Cloud DB reset, `hlc` physical:logical Hybrid Logical Clock, counts/timestamps)
  - `H|` (history + header cache + resume), `B|` (bookmarks), `P|` (plugins + install timestamp), `R|` (user repo URLs + timestamp; prebuilt CloudStream repos excluded), `PS|` (extension settings across [PluginSettingsStore.kt](src/main/kotlin/com/devicesync/PluginSettingsStore.kt), excluding core data, OAuth tokens, foreign profiles, DeviceSync prefs, caches, and >16KB blobs), `WE|` (watched episodes), `EP|` (episode progress `>= 30s`), `TH|`/`TB|`/`TW|`/`TP|`/`TR|`/`TPS|` (180-day tombstones actively swept on snapshot; re-checked inside `commitMerge`/`commitLocalSnapshot` so mid-sync deletions still emit tombstones instead of bouncing back), `D|` (device heartbeat list, 90-day TTL, max 20; `hlc` & device heartbeat timestamps ignored in `contentDigest()` so polls never spam `PUT`s).
- **Calibrated UTC & Hybrid Logical Clock (`SyncClock`):**
  - Passively calibrates UTC from GitHub HTTP `Date` headers (filtering `Age > 0` proxies and RTT spikes `> 3s`, anchored to monotonic `SystemClock.elapsedRealtime()`) with emergency UDP/123 SNTP (`time.google.com`, zero secrets sent) only when TLS fails on `1970`-boot TVs.
  - Shifts/rescues skewed device writes (`> 5s` skew or pre-2020 broken RTC timestamps), clamps rogue future timestamps at `calibratedUtc + 2m`, breaks identical-millisecond ties deterministically by `deviceId`/`deviceName`, un-poisons future HLC floors on calibration, and retires pre-offline relics older than `175d` (`injectZombieRelicTombstones`) before CloudStream's `180d` tombstone GC window.
- **Deterministic conflict resolution:**
  - Newer timestamp wins for history (`updateTime`), bookmarks (`bookmarkedTime`), watched episodes (`updatedAt`), plugins, and user repositories; episode positions keep highest progress fraction (`> 0.5%` delta).
  - Tombstones propagate deletions across Cloud and Wi-Fi unless an item was re-watched, re-bookmarked, or reinstalled at a newer timestamp (`record.time > tomb.time`), guarded by `loadedLocalPlugins && loadedOnlinePlugins` on boot so early background syncs never emit false deletes.
  - Unchecked scopes (e.g. `plugins = false`) preserve remote plugins, repositories, and their tombstones via `buildOutgoingPayload()`.
- **Profiles:** Background auto-sync stays scoped to the **active profile** (`DataStoreHelper.selectedKeyIndex`); the UI displays the real CloudStream profile name (`IdentitySummaryCard`), profile-switcher chips (`DataStoreHelper.setAccount`), and a foreground **Sync All Profiles** action (`syncAllProfiles` inside `syncLock` + `AutoSync.suppressChanges`).
- **Fault tolerance & Auto-fix:**
  - `304` with empty/corrupt local cache auto-clears cache and re-fetches fresh.
  - Corrupt `.ds1` files trigger `SyncWire.decodeLenient` + `backup_wire_<idx>` salvage + merge + clean rewrite (`reconciledCounts()`).
  - Pre-merge rollback snapshot (`backup_wire_<idx>`) protects local state if an apply throws.
  - Per-row `runCatching` + `readBookmarkedDataSafe()` key-by-key fallback prevents one corrupt JSON key from dropping bookmarks or emitting false deletion tombstones (`historyIdsOrNull()` / `bookmarkIdsOrNull()`).
  - Duplicate & corrupt `.cs3` auto-repair: validates ZIP structure, `manifest.json`, and `classes.dex` magic bytes (`isValidCs3File`), cleans duplicate/0-byte/truncated/HTML-404 `.cs3` files and duplicate repo URLs (`deduplicateRepositories`), and repairs/reinstalls broken plugins cleanly.
  - Full payload & local list deduplication across history, bookmarks, case-insensitive plugins, canonical repos, and settings.

---

## Privacy & Security

- **Zero backend servers, analytics, or IP/region telemetry.**
- **Optional upload encryption ([CloudCrypto.kt](src/main/kotlin/com/devicesync/CloudCrypto.kt)):** set a sync passphrase in **Sync options → Encryption** and every blob uploaded to GitHub is wrapped as `DSENC1:<salt>:<iv+ciphertext+tag>` with AES-256-GCM (PBKDF2-HMAC-SHA256, 120k iterations). The passphrase never leaves the device; a device without it fails the sync with a clear message instead of overwriting the encrypted repo. Without a passphrase the plugin behaves as before. Setting or changing the passphrase marks the repo for a one-shot seal: the next sync rewrites `base.ds1`, every `dev_*.ds1` and any legacy `profile_*.ds1` in a single atomic commit, so existing plaintext data becomes encrypted in one step rather than gradually. Re-saving the same passphrase does not trigger another rewrite, and a blob encrypted with a different passphrase aborts the seal instead of being overwritten. The passphrase survives sign-out and is only dropped when the GitHub account itself changes.
- Cloud requests go strictly over TLS-verified HTTPS through the host app's OkHttp client (PATCH included) to `github.com` / `api.github.com` (`User-Agent: DeviceSync-CloudStream`) and CloudStream plugin repositories when installing plugins.
- Stored device metadata is limited to `Build.MODEL` (or custom label in **Sync options**) and a permanent `h-` 10-hex SHA-256 hardware fingerprint (`ANDROID_ID` / MAC fallback) stored outside auth prefs (survives sign-out/reinstall and auto-prunes legacy duplicate ghosts).
- **LAN Sync hardening ([SyncServer.kt](src/main/kotlin/com/devicesync/SyncServer.kt), [SyncSession.kt](src/main/kotlin/com/devicesync/SyncSession.kt), [SyncProtocol.kt](src/main/kotlin/com/devicesync/SyncProtocol.kt), [LanDiscovery.kt](src/main/kotlin/com/devicesync/LanDiscovery.kt)):**
  - `6`-digit `SecureRandom` pairing PIN (`100000..999999`, `120s` TTL, `3`-attempt per-IP lockout) and `256`-bit `SecureRandom` session token (`15m` TTL) compared with `constantTimeEquals`.
  - Bearer tokens use `Authorization: Bearer ...` headers for sync RPCs, are pinned to the paired peer's IP (`pairedRemoteIp`), enforce a `10`-attempt wrong-token lockout, and restrict `/sync/staged` to loopback (`127.0.0.1`).
  - Both LAN HTTP servers reject non-local/WAN clients via `isLocalClientAddress` (loopback, link-local, RFC1918 site-local, IPv6 ULA `fc00::/7`) and bound header reads via `readHttpHeaders` (`64` lines / `8,192` bytes max per line).
  - `POST /sync/plugin` requires a matching `sha` SHA-256 digest and `http(s)://` repository URL; wildcard UDP discovery (`DEVICESYNC?*`, UDP `45872`) redacts profile names and item counts unless the probe includes the pairing code.
- `CloudNudge` (UDP `45873`) broadcasts only private subnets with a `12`-hex SHA-256 username tag to trigger a foreground GitHub HTTPS poll (never transmits tokens or sync data).
- *Note on Local Wi-Fi vs Public Wi-Fi:* LAN Sync and `LocalTokenDropServer` operate over local `http://` (the QR `#fragment` pad only defends against passive sniffing on HTTP). Use OAuth Device Flow and GitHub Cloud HTTPS on untrusted/public networks.

---

## UI & Compatibility Notes ([SyncScreen.kt](src/main/kotlin/com/devicesync/SyncScreen.kt), [SyncComponents.kt](src/main/kotlin/com/devicesync/SyncComponents.kt), [SyncControls.kt](src/main/kotlin/com/devicesync/SyncControls.kt), [SyncTheme.kt](src/main/kotlin/com/devicesync/SyncTheme.kt), [SyncUiModels.kt](src/main/kotlin/com/devicesync/SyncUiModels.kt))

- **Compose ABI (`compileOnly` `1.7.6` -> CloudStream `1.11.x`):** Pure `foundation` / `BasicText` / fractional widths (avoids Material3 and `Modifier.weight` signature drift).
- **Mobile + Android TV:** Adaptive layout (`detectWideOrTv`) switches between Phone (`MobileHeaderBar` + `DockedBottomNav`) and TV / ≥700dp widescreens (`TvSideNavRail` + two-column D-pad grids), with `THIS DEVICE` inline rename + active `PROFILE` tiles, clean `ConnectedDevicesCard` rows, D-pad focus rings (`onFocusChanged`), QR codes via pure-Kotlin `QrCode.kt`, and `decorView.rootWindowInsets` (`systemBars | displayCutout | ime`) padding.

---

## Building & Testing

### Configuration
Set your GitHub OAuth App Client ID (public, no secret needed) in gitignored `local.properties`:
```properties
sdk.dir=/path/to/Android/Sdk
DEVICESYNC_GITHUB_CLIENT_ID=your_oauth_client_id
```
*(In CI, pass `DEVICESYNC_GITHUB_CLIENT_ID` via repository secret/environment.)*

### Commands
```bash
# Unit tests (107 JVM tests: LocalTokenDropTest, PluginSettingsAndRepairTest, SyncClockTest, SyncCloudTest, SyncMergeTest, SyncProtocolTest)
./gradlew :DeviceSync:testDebugUnitTest --no-daemon

# Build plugin (.cs3) & generate plugins.json
./gradlew :DeviceSync:make makePluginsJson --no-daemon

# Host locally over Wi-Fi for testing (bump version in build.gradle.kts first)
python scripts/serve_cs3.py --port 8080
```
*(Use `.\gradlew.bat` on Windows PowerShell.)*

## License

[GNU General Public License v3.0](../LICENSE)

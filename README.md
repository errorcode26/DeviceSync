# DeviceSync

[CloudStream 3](https://github.com/recloudstream/cloudstream) extension (`minSdk` Android Framework / API 35 compile) for syncing **watch history, episode progress, marked-watched states, bookmarks, plugins, and repositories** across Android phones and Android TV via **GitHub private cloud** or **direct Local Wi-Fi**.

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

## Cloud Sync Architecture

### Auth & Private Storage ([GitHubSync.kt](DeviceSync/src/main/kotlin/com/devicesync/GitHubSync.kt))
- **OAuth Device Flow** (`https://github.com/login/device/code` -> `access_token`) using public `BuildConfig.GITHUB_CLIENT_ID` (no `client_secret`, no backend server) or **Personal Access Token** (`repo` scope).
- Auto-creates/verifies a **private** repo named `cloudstream-devicesync-data` on the user's own GitHub account (refuses public repos).
- Stores one snapshot file per profile index: `profile_0.ds1`, `profile_1.ds1`, etc.

### Auto-Sync Cadence & Quota ([AutoSync.kt](DeviceSync/src/main/kotlin/com/devicesync/AutoSync.kt), [CloudNudge.kt](DeviceSync/src/main/kotlin/com/devicesync/CloudNudge.kt))
- **GitHub limits:** Authenticated user token gets `5,000 req/hr` primary (`0` cost on `304 Not Modified`), `900 pts/min` secondary (`GET = 1 pt`, `PUT = 5 pts`), `~80/min` & `~500/hr` writes.

| Trigger | Timing | Mechanism |
| :--- | :--- | :--- |
| **Startup / Profile switch** | `600ms` | Priority pull + non-focus-stealing top pill ([SyncStatusBanner.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncStatusBanner.kt)) |
| **Same-LAN instant sync** | `~250ms` | 1-packet UDP broadcast nudge (`UDP 45873`, `3s` dedupe) sent after any push |
| **Foreground idle keep-fresh** | `20s` | `If-None-Match` (`ETag` -> `304`), `0` primary quota; stops when backgrounded |
| **Discrete edits** | `8s` debounce | `VIDEO_WATCH_STATE`, bookmarks, plugins/repos (`SharedPreferences` + events) |
| **Continuous playback** | `25s`–`45s` max hold | `VIDEO_POS_DUR` checkpoints (never starved by continuous ticks) + `800ms` exit flush |

- **Idle fast-path:** `SyncData.quickSignature()` checks counts/timestamps/plugin versions in memory before scanning `.cs3` SHA-256 hashes on disk when `304 Not Modified` returns.
- **Rate-limit & conflict protection ([SyncHttp.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncHttp.kt)):** Honors `Retry-After` and `X-RateLimit-Reset` on `403`/`429` (`60s -> 300s -> 900s` backoff), skips background traffic until cooldown expires, and handles `409`/`422`/`404` write conflicts with fresh re-fetch + re-merge retries.

---

## Merge Rules, Profiles & Recovery ([SyncModels.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncModels.kt), [SyncData.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncData.kt), [SyncEngine.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncEngine.kt))

- **`DS1` Wire Protocol (`|`-escaped lines):**
  - Metadata (`device`, `new`, `account`, `accountIndex`, counts/timestamps)
  - `H|` (history + header cache + resume), `B|` (bookmarks), `P|` (plugins), `R|` (repo URLs), `WE|` (watched episodes), `EP|` (episode progress `>= 30s`), `TH|`/`TB|`/`TW|` (180-day tombstones), `D|` (device heartbeat list, 90-day TTL, max 20; timestamp ignored in `contentDigest()` so heartbeats never spam `PUT`s).
- **Deterministic conflict resolution:**
  - Newer timestamp wins for history (`updateTime`), bookmarks (`bookmarkedTime`), and watched episodes (`updatedAt`); episode positions keep highest progress fraction (`> 0.5%` delta).
  - Tombstones propagate deletions unless an item was re-watched/re-bookmarked at a newer timestamp (`record.time > tomb.time`).
  - Plugins only install/upgrade forward (`remote.version > local.version`). Unchecked scopes are preserved from `remotePayload` via `buildOutgoingPayload()`.
- **Profiles:** Syncs **active profile only** (`DataStoreHelper.selectedKeyIndex`); switching profiles immediately flushes/syncs the newly active profile and isolates `SyncLedger` + `profile_N.ds1` per profile.
- **Fault tolerance & Auto-fix:**
  - `304` with empty/corrupt local cache auto-clears cache and re-fetches fresh.
  - Corrupt `.ds1` files trigger `SyncWire.decodeLenient` + `backup_wire_<idx>` salvage + merge + clean rewrite (`reconciledCounts()`).
  - Pre-merge rollback snapshot (`backup_wire_<idx>`) protects local state if an apply throws.
  - Per-row `runCatching` + `readBookmarkedDataSafe()` key-by-key fallback prevents one corrupt JSON key from dropping bookmarks or emitting false deletion tombstones (`historyIdsOrNull()` / `bookmarkIdsOrNull()`).

---

## Privacy & Security

- **Zero backend servers, analytics, or IP/region telemetry.**
- Requests go strictly to `github.com` / `api.github.com` (`User-Agent: DeviceSync-CloudStream`) and CloudStream plugin repositories when installing plugins.
- Stored device metadata is limited to `Build.MODEL` and a random 8-char `device_id`.
- LAN broadcasts use private interfaces (`isSiteLocalAddress`); `CloudNudge` hashes usernames (`12`-char SHA-256 prefix) and transmits no plaintext credentials or watch history.

---

## UI & Compatibility Notes ([SyncScreen.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncScreen.kt), [SyncComponents.kt](DeviceSync/src/main/kotlin/com/devicesync/SyncComponents.kt))

- **Compose ABI (`compileOnly` `1.7.6` -> CloudStream `1.11.x`):** Pure `foundation` / `BasicText` / fractional widths (avoids Material3 and `Modifier.weight` signature drift).
- **Mobile + Android TV:** D-pad focus rings (`onFocusChanged`), docked bottom navigation (`Cloud`, `Wi-Fi`, `Guide`), QR codes via pure-Kotlin `QrCode.kt`, and `decorView.rootWindowInsets` (`systemBars | displayCutout | ime`) padding to keep status bar, cutouts, navigation bar, and keyboard clear.

---

## Building & Testing

### Configuration
Set your GitHub OAuth App Client ID (public, no secret needed) in gitignored `local.properties`:
```properties
sdk.dir=/path/to/Android/Sdk
DEVICESYNC_GITHUB_CLIENT_ID=your_oauth_client_id
```
*(In GitHub Actions, store `DEVICESYNC_GITHUB_CLIENT_ID` as a repository secret — [build.yml](.github/workflows/build.yml).)*

### Commands
```bash
# Unit tests (57 JVM tests: SyncCloudTest, SyncMergeTest, SyncProtocolTest)
./gradlew :DeviceSync:testDebugUnitTest --no-daemon

# Build plugin (.cs3) & generate plugins.json
./gradlew makePluginsJson --no-daemon

# Host locally over Wi-Fi for testing (bump version in DeviceSync/build.gradle.kts first)
python scripts/serve_cs3.py --port 8080
```
*(Use `.\gradlew.bat` on Windows PowerShell.)*

## License

[GNU General Public License v3.0](LICENSE)

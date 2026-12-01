# DeviceSync

A [CloudStream 3](https://github.com/recloudstream/cloudstream) utility plugin to sync **installed plugins, repositories, watch history, and bookmarks** directly between two devices on the same Wi-Fi network — no cloud account required.

## Install in CloudStream (Testers)

1. Open CloudStream **Settings → Extensions → Add repository**.
2. Paste the repository URL:
   ```text
   https://raw.githubusercontent.com/errorcode26/DeviceSync/builds/repo.json
   ```
3. Install **DeviceSync** from the repository, then open its settings icon (⚙) to host or join a sync session.

## Features

- **Nearby Discovery & 4-Digit Pairing:** Broadcasts over LAN UDP (`45872`) with automatic `/24` subnet fallback and optional manual IP entry (`IP:port`).
- **Profile-Safe Sync:** Scopes history, bookmarks, and deletion tombstones per CloudStream profile index and blocks accidental cross-profile merges.
- **Newest-Wins Merge + Tombstones:** Merges watch history and bookmarks safely without losing newer progress, while propagating deletions tracked since the last sync.
- **Plugin & Repository Transfer:** Pulls missing/newer `.cs3` plugins from the peer, pushes newer local plugins back, and adds missing repositories.
- **TV & Phone UI:** Full-screen Compose UI with D-pad focus highlights and a classic Android `AlertDialog` fallback.

## Building & Testing Locally (Contributors)

### Prerequisites

- **JDK 17 or 21**
- **Android SDK** (`platforms;android-35`) configured via `ANDROID_HOME` or `local.properties` (`sdk.dir=/path/to/Android/Sdk`)
- **Python 3** (for local Wi-Fi hosting via `scripts/serve_cs3.py`)

### Commands

```bash
# Run unit tests
./gradlew :DeviceSync:testDebugUnitTest

# Build DeviceSync.cs3
./gradlew :DeviceSync:make

# Build DeviceSync.cs3 and generate build/plugins.json
./gradlew makePluginsJson
```

*(On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`.)*

### Host Locally Over Wi-Fi

Run the included dev server to host `DeviceSync.cs3` on your LAN with automatic rebuild detection and no-cache headers:

```bash
python scripts/serve_cs3.py --port 8080
```

Then add the printed `http://<YOUR_LAN_IP>:8080/repo.json` URL in CloudStream. Remember to increment `version` in `DeviceSync/build.gradle.kts` before rebuilding so CloudStream detects the update.

## License

[GNU General Public License v3.0](LICENSE)

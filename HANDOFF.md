# AirLink Engineering Handoff Document

> **Project**: `AirLink` (`com.airlink.cast`)  
> **Current Version**: `v1.8.0` (`versionCode = 10`)  
> **Vision & Scope**: General-purpose, low-latency **cross-device screen mirroring and interconnection** across Android phones, tablets, smart displays/TVs, and Android car head units (`minSdk = 26`, `targetSdk = 34`), designed to evolve into a broader multi-device interconnection suite.  
> **GitHub Repository**: `https://github.com/Ruling-lab/Airlink`  
> **UI Style**: Light MIUIX / HyperOS-inspired (`#EEF3FB` canvas, `#FFFFFF` 24dp grouped cards, `#2563EB` accents)

---

## 1. Executive Summary & Current State

AirLink is a **single-APK, dual-role Android screen-mirroring and remote-control app** where any Android device can act as either Sender or Receiver over Wi-Fi LAN, hotspot, or USB tethering via QR code or direct IP.

As of **v1.8.0**, the following capabilities are implemented and verified (XML/Kotlin/ViewBinding/Manifest validated):
- **Core Video Mirroring**: 60 FPS hardware H.264 (`MediaProjection` + `MediaCodec`) over TCP with Baseline profile (zero B-frames), `TCP_NODELAY`, `IPTOS_LOWDELAY`, and dual-thread receiver decoding/rendering.
- **Dynamic Orientation & Resolution Sync**: Sender listens to `DisplayManager.DisplayListener`; on rotation it recreates the encoder, resizes `VirtualDisplay`, and sends `TYPE_RESIZE` in-band so the Receiver rebuilds its decoder and auto-rotates (`TextureView` + GPU `Matrix`) cleanly on any screen aspect ratio.
- **Optional Low-Latency UDP Wi-Fi Audio (`port + 1`) & Lip-Sync Compensation**: Independent UDP stream carrying **48 kHz Mono 16-bit PCM** in 10ms (`960 B`) chunks with `[sessionId: 4B][seq: 4B]` headers via `AudioPlaybackCaptureConfiguration` -> 48 kHz Fast Track `AudioTrack`, with receiver-side zero-backlog draining (retaining at most 2 packets / 20ms) and configurable compressed-frame video delay (`audioSyncDelayMs`, `0–300ms`) for lip-sync alignment.
- **Optional Reverse Touch Control**: Full-duplex reverse channel on the main TCP socket using real-time streaming gestures (`CTRL_TOUCH_DOWN` / `CTRL_TOUCH_MOVE` / `CTRL_TOUCH_UP` via `StrokeDescription.continueStroke()`), inverse-matrix coordinate mapping, adjustable swipe sensitivity (`0.40x–1.50x`, default `0.75x`), and full Receiver back-gesture takeover until unlocked.
- **AssistiveTouch Floating Ball & Configurable HUD**: Draggable edge-snapping ball (opacity `15%–100%`) plus individually toggleable corner HUD metrics (`FPS`, `ms` RTT latency, `Mbps`, resolution).
- **Keep-Alive Diagnostics**: Live checks and OEM-aware shortcuts (Huawei/Honor, Xiaomi/HyperOS, OPPO/OnePlus, vivo/iQOO) for battery optimization, notification permission, and Accessibility service.
- **Optional GitHub Auto-Update (`UpdateManager.kt`)**: Non-mandatory in-app updater querying `https://api.github.com/repos/Ruling-lab/Airlink/releases/latest` with semantic version comparison, separate `autoCheckUpdate` (default `true`) and `autoDownloadUpdate` (default `false`) switches, manual check buttons on Home & Settings, per-version ignore support, redirect-safe APK downloader, and `FileProvider` + `REQUEST_INSTALL_PACKAGES` installation flow.
- **CI/CD & Automated Releases**: `.github/workflows/build-apk.yml` dynamically extracts `versionName`, supports optional persistent keystore secrets (`AIRLINK_KEYSTORE_BASE64`, etc.) for seamless in-place OTA upgrades, uploads `AirLink-v<ver>-release-apk`, and publishes a GitHub Release with attached APK on `v*` tags or manual `publish_release=true`.

---

## 2. System Architecture & Data Flow

```text
+-----------------------------------+          TCP Port (default 58888)           +------------------------------------+
|         SENDER (Device A)         | ==========================================> |        RECEIVER (Device B)         |
|                                   |  Handshake + H.264 Frames + TYPE_RESIZE     |                                    |
| ScreenCastService                 |  + TYPE_PONG + TYPE_HEARTBEAT               | CastServer                         |
|  - MediaProjection                |                                             |  - Socket Reader Thread            |
|  - VirtualDisplay                 | <========================================== |  - High-Priority Render Thread     |
|  - MediaCodec (H.264 Baseline)    |  Full-duplex reverse control stream:        |  - MediaCodec -> TextureView       |
|  - DisplayListener (auto-resize)  |  CTRL_TOUCH_DOWN/MOVE/UP, BACK/HOME/RECENTS |  - Matrix (fit/fill/rotate)        |
|  - RemoteControlAccessibilitySvc  |  + CTRL_PING (1Hz RTT probe)                |  - AssistiveTouch Floating Ball    |
+-----------------------------------+                                             +------------------------------------+
                 |                                                                                 ^
                 |                  Independent UDP Port (videoPort + 1, optional)                 |
                 +-------------------------------------------------------------------------------->+
               48kHz Mono 16-bit PCM, 10ms chunks [sessionId][seq] (zero-backlog drain)
```

### Threading Model
- **Sender (`ScreenCastService`)**:
  - `AirLink-Sender` (`THREAD_PRIORITY_URGENT_DISPLAY`): Socket connect, encoder drain loop, `pendingResize` handling, `pendingPongTimeMs` reply, 3s heartbeat.
  - `AirLink-CtrlRx` (`THREAD_PRIORITY_URGENT_DISPLAY`): Blocking `DataInputStream` reader on the same socket; posts touch/global actions to `RemoteControlAccessibilityService` on the main looper.
  - `AirLink-AudioTx` (`THREAD_PRIORITY_URGENT_AUDIO`): Independent UDP `DatagramSocket` to `port + 1` (`8KB` send buffer, `IPTOS_LOWDELAY`); streams 48 kHz `AudioRecord` in 10ms (`960` byte) chunks prefixed with `[sessionId: 4B][seq: 4B]`.
- **Receiver (`CastServer`)**:
  - `AirLink-Server`: `ServerSocket.accept()` loop + packet reader (`THREAD_PRIORITY_URGENT_AUDIO`) feeding `MediaCodec` directly (or pushing compressed packets into the bounded delay queue when `videoDelayMs > 0`).
  - `AirLink-VideoDelayFeeder` (`THREAD_PRIORITY_URGENT_DISPLAY`, optional): Active only when `enableAudio && audioSyncDelayMs > 0`; paces compressed video frames out of `LinkedBlockingQueue` at `releaseAtMs` without blocking `TYPE_PONG` or `TYPE_RESIZE`.
  - `AirLink-Render` (`THREAD_PRIORITY_URGENT_DISPLAY`): Dedicated loop calling `dequeueOutputBuffer` -> `releaseOutputBuffer(..., true)` and firing 1Hz stats + `CTRL_PING`.
  - `AirLink-CtrlTx` (`Thread.MAX_PRIORITY` single-thread executor): Serializes `ControlEvent` writes asynchronously so UI touch events never block.
  - `AirLink-AudioRx` (`THREAD_PRIORITY_URGENT_AUDIO`): Non-blocking `DatagramChannel` + `Selector` bound to UDP `port + 1`; drains kernel buffer per wakeup keeping at most 2 newest chunks (`20ms`), auto-flushes on `sessionId` change or `200ms` silence, and writes to 48 kHz `AudioTrack(PERFORMANCE_MODE_LOW_LATENCY)`.

---

## 3. Binary Protocol Specification (`CastProtocol.kt`)

### Handshake (Sender -> Receiver, Big-Endian)
| Field | Size | Value / Notes |
| :--- | :--- | :--- |
| `Magic` | 4 bytes | `0x59434153` (`"YCAS"`) |
| `Version` | 1 byte | `1` |
| `Width` | 4 bytes | `160..4096` (multiple of 16) |
| `Height` | 4 bytes | `160..4096` (multiple of 16) |
| `FPS` | 4 bytes | `30` or `60` |

### Forward Packets (Sender -> Receiver)
Format: `[Type: 1B] [PtsUs: 8B] [Length: 4B] [Payload: Length B]` (max `8 MB`)
- `0x01` (`TYPE_CONFIG`): H.264 SPS/PPS (`BUFFER_FLAG_CODEC_CONFIG`)
- `0x02` (`TYPE_KEYFRAME`): IDR frame (`BUFFER_FLAG_KEY_FRAME`)
- `0x03` (`TYPE_FRAME`): P-frame
- `0x04` (`TYPE_HEARTBEAT`): Empty keep-alive (sent after 3s idle)
- `0x05` (`TYPE_RESIZE`): 8-byte payload `[newWidth: 4B][newHeight: 4B]` — triggers decoder rebuild & receiver orientation sync
- `0x06` (`TYPE_PONG`): Empty payload; `PtsUs` echoes `CTRL_PING.sentTimeMs` for RTT measurement

### Reverse Control Packets (Receiver -> Sender)
- `0x10` (`CTRL_TAP`), `0x11` (`CTRL_SWIPE`): Legacy single-shot gestures (retained for compatibility)
- `0x12` (`CTRL_BACK`), `0x13` (`CTRL_HOME`), `0x14` (`CTRL_RECENTS`): Global navigation actions
- `0x15` (`CTRL_PING`): `[sentTimeMs: 8B]`
- `0x16` (`CTRL_TOUCH_DOWN`): `[xNorm: 4B][yNorm: 4B]`
- `0x17` (`CTRL_TOUCH_MOVE`): `[xNorm: 4B][yNorm: 4B]` (throttled at `14ms` / `0.004` norm delta)
- `0x18` (`CTRL_TOUCH_UP`): `[xNorm: 4B][yNorm: 4B]`

### Audio UDP Packets (Sender -> Receiver on `videoPort + 1`, Big-Endian)
- Format: `[SessionId: 4B] [Seq: 4B] [PCM Payload: 960 B]` (`48 kHz`, Mono, `PCM_16BIT`, `10ms` per datagram)
- `SessionId`: Non-zero per-session random/timestamp token; a change triggers immediate receiver `AudioTrack.flush()` and queue reset
- `Seq`: Monotonic packet counter; stale/out-of-order packets (`diff <= 0 && diff > -50`) are dropped

---

## 4. Key Engineering Decisions & Gotchas (Do Not Regress!)

1. **`TextureView` + `Matrix` instead of `SurfaceView`**:
   - Guarantees distortion-free `fitCenter` / `centerCrop` / `90°` rotation across heterogeneous screen aspect ratios, and `currentMatrix.invert(inverseMatrix)` maps touches back to exact `[0..1]` sender coordinates.
2. **Streaming `continueStroke` + Hybrid App Compatibility (`RemoteControlAccessibilityService`)**:
   - Hybrid/H5/Flutter apps drop taps shorter than ~45ms or lacking slight motion. `TouchDown` starts a `willContinue = true` stroke with a `0.5px` move, `TouchMove` chains `continueStroke(..., true)`, and `TouchUp` guarantees ≥48ms total hold before finishing. All dispatches run on `Looper.getMainLooper()` with `flagRetrieveInteractiveWindows` enabled.
3. **Swipe Sensitivity Damping (`swipeSensitivity`)**:
   - When controlling a smaller device from a larger tablet/display, raw 1:1 normalized drags cause excessive fling inertia. `ReceiverActivity.scaleMoveWithSensitivity()` scales `(dx, dy)` relative to `downNorm` by `0.40x–1.50x` (default `0.75x`).
4. **QR Scanner Orientation (`PortraitCaptureActivity`)**:
   - Overrides `zxing-android-embedded`'s hardcoded `sensorLandscape` with `fullSensor` in `AndroidManifest.xml`.
5. **Hotspot IP Detection (`NetworkUtils`)**:
   - Enumerates `NetworkInterface.getNetworkInterfaces()` directly (prioritizing `wlan*`, `ap*`, `swlan*`, `softap*`, `eth*`/`usb*`) so hotspot host devices always display their reachable IPv4.
6. **Android 14 Foreground Service & Projection Rules**:
   - Only passes `FOREGROUND_SERVICE_TYPE_MICROPHONE` to `startForeground()` when `enableAudio && RECORD_AUDIO` is granted; uses `MediaProjectionConfig.createConfigForDefaultDisplay()` on API 34+ so full-screen capture is selected by default.
7. **Release Signing & In-Place OTA Upgrades**:
   - `app/build.gradle.kts` checks `AIRLINK_KEYSTORE_PATH` / `AIRLINK_KEYSTORE_PASSWORD` / `AIRLINK_KEY_ALIAS` / `AIRLINK_KEY_PASSWORD` environment variables first and falls back to `debug` signing if unset. Because ephemeral GitHub Actions runners generate a new debug keystore per run, configuring the four `AIRLINK_KEYSTORE_*` GitHub Secrets is strongly recommended so in-app APK updates install directly over previous builds without signature mismatch errors.
8. **48 kHz UDP Audio Fast Track + Zero-Backlog Drain & Lip-Sync Compensation**:
   - Previous 44.1 kHz TCP audio bypassed Android's native 48 kHz HAL Fast Track (adding resampler/Normal-Mixer latency) and accumulated unbounded playback lag after Wi-Fi retries or clock drift. v1.7.1 switches `port + 1` to 48 kHz 10ms UDP datagrams with receiver-side socket draining (keeping ≤2 packets / 20ms) and adds an optional compressed-frame video delay (`audioSyncDelayMs`, 0–300ms) in `CastServer` to match intrinsic `AudioPlaybackCapture` or Bluetooth output latency. Note: Sender and Receiver must both run v1.7.1+ for audio compatibility.
9. **Non-Forced GitHub Self-Update (`UpdateManager` + `FileProvider`)**:
   - Startup checks are gated by `autoCheckUpdate`, run at most once per process (`hasCheckedThisLaunch`), and respect `ignored_release_tag`. APK downloads manually follow up to 6 HTTP redirects (`301/302/303/307/308`) for GitHub CDN compatibility, write atomically via `.tmp` rename into `cacheDir/updates/`, and check `canRequestPackageInstalls()` before launching `FileProvider` install intents (`resumePendingInstallIfAllowed` resumes automatically on returning from system permission settings).

---

## 5. File Inventory

| Path | Responsibility |
| :--- | :--- |
| `.github/workflows/build-apk.yml` | CI workflow (JDK 17 + Gradle 8.7, optional keystore signing, artifact upload & automated GitHub Release on `v*` tag / `publish_release`) |
| `app/build.gradle.kts` | Module dependencies, `com.airlink.cast`, `v1.8.0`, env-based release signing with debug fallback |
| `app/src/main/AndroidManifest.xml` | Permissions (incl. `REQUEST_INSTALL_PACKAGES`), Activities, Services, `FileProvider`, Accessibility registration |
| `.../protocol/CastProtocol.kt` | Binary framing, resize, ping/pong, streaming touch, 48kHz UDP audio constants & `airlink://` QR parser |
| `.../settings/CastSettings.kt` | `SharedPreferences` config model (video, audio, lip-sync delay, control, sensitivity, HUD, ball alpha, update toggles) |
| `.../settings/SettingsActivity.kt` | Settings UI + live keep-alive & accessibility status checks |
| `.../MainActivity.kt` | Unified dual-role home screen with floating pill dock |
| `.../receiver/ReceiverActivity.kt` | `TextureView` matrix renderer, AssistiveTouch ball, takeover back-intercept, HUD |
| `.../receiver/CastServer.kt` | TCP server, dual-thread H.264 decoder, optional video lip-sync delay feeder, dynamic `TYPE_RESIZE`, 1Hz RTT ping |
| `.../receiver/AudioReceiver.kt` | Non-blocking UDP 48kHz PCM `AudioTrack` player on `port + 1` with zero-backlog drain |
| `.../sender/SenderActivity.kt` | QR/IP connection UI, permission flow, keep-alive diagnostics |
| `.../sender/ScreenCastService.kt` | Foreground service, `MediaProjection`, dynamic H.264 encoder, 48kHz UDP `AudioRecord` streamer, control reader, `WakeLock`/`WifiLock` |
| `.../sender/RemoteControlAccessibilityService.kt` | Main-thread `continueStroke` gesture injector & global actions |
| `.../sender/PortraitCaptureActivity.kt` | Unlocked portrait/sensor QR scanner activity |
| `.../util/KeepAliveHelper.kt` | Battery optimization, notification, accessibility checks & OEM deep-links |
| `.../util/InsetsHelper.kt` | System bar & cutout padding helper |
| `.../util/NetworkUtils.kt` | Multi-interface IPv4 enumerator |
| `.../util/QrCodeUtils.kt` | ZXing QR bitmap generator |
| `.../util/UpdateManager.kt` | Optional GitHub Releases update checker, SemVer comparator, redirect-safe APK downloader & `FileProvider` installer |
| `app/src/main/res/xml/file_paths.xml` | `FileProvider` cache-path definition for downloaded update APKs |

---

## 6. Interconnection Roadmap (Recommended Next Milestones)

1. **Zero-Config Device Discovery (mDNS / UDP Broadcast)**: Advertise active AirLink receivers on the local network (`_airlink._tcp`) so devices appear in a "Nearby Devices" list without QR/IP entry.
2. **Bi-Directional Clipboard & Quick File Transfer**: Extend the TCP control/data channel (or add a dedicated transfer port) to sync clipboard text and transfer photos/files directly between paired devices over LAN/hotspot.
3. **Multi-Touch / Pinch-to-Zoom**: Extend `CastProtocol` from single-pointer to multi-pointer (`pointerId`) `StrokeDescription` arrays for map/photo pinch gestures.
4. **Compressed Audio (Opus / AAC-LC) & Optional H.265 (HEVC)**: Cut audio bandwidth on crowded 2.4GHz networks and improve visual quality at 3–4 Mbps.
5. **Cross-Platform Expansion (Desktop / Web / iOS)**: Build a lightweight PC/macOS receiver (Electron/Tauri or native) implementing the same `YCAS` binary protocol to bridge mobile and desktop devices.
6. **Live Mid-Session Control**: Allow toggling audio mute, bitrate, or resolution live from the receiver's Floating Ball menu without reconnecting.

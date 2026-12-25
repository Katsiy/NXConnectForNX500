# NXConnect for iOS (Phase 1 — 100% SSH-Free)

Native SwiftUI companion app for **Samsung NX500 / NX1** cameras running the **v2 daemon (port 80)** or **Reframe wireless gallery (port 8181)** — designed specifically for **AltStore / Sideloadly free Apple ID sideloading** (zero paid entitlements, zero multicast entitlement, zero SSH dependency).

## Features Included
- **Multicast-free discovery**: `getifaddrs()` local Wi-Fi IPv4 → cached `last_ip` → gateway/AP/DHCP priority hosts → bounded `/24` HTTP sweep (port 80 `/api/v1/camera/info` + `/api/v1/caps`, port 8181 `/api/v1/camera/hello` rejecting `service:"rvf"`).
- **Cellular-safe routing**: dedicated `URLSessionConfiguration.ephemeral` with `allowsCellularAccess = false`, `allowsConstrainedNetworkAccess = false`, `waitsForConnectivity = false`, and `NWPathMonitor(requiredInterfaceType: .wifi)`.
- **4-state Firmware Profile**: automatically handles `pure_reframe`, `reframe_companion`, `pure_metol` (and `"metol"`), `reframe_metol` (with LUT conflict banner), and legacy daemon fallback.
- **Gallery & Viewer**: v2 `/api/v1/fs/dirlist`, Reframe 8181 paginated `/api/v1/gallery/list`, zero-decode JPG/SRW thumbnails (handles HTTP `204`), 1616×1080 SRW preview, native 120 Hz pinch-to-zoom `UIScrollView`, `%20`-encoded downloads, Save to Photos (`PHPhotoLibrary` add-only).
- **Live View & Remote**: streaming MJPEG (`URLSession.bytes(for:)`, HQ `scale=1` / LQ `scale=2`), S1/S2 shutter sequence, silent/normal toggle, key pad, LCD/LED toggles.
- **Foreground Tethered Auto-Transfer**: SSE `/api/v1/fs/events` with `Last-Event-ID`, 64-entry daemon replay catch-up, JPG / JPG+RAW / Preview-only filters, deduplicator, `beginBackgroundTask` (~30 s grace), and dimmed Pocket Tether keep-awake overlay.
- **Shutter Sound & Metol LUT (Pure HTTP)**: `/api/v1/sound/*` (5 procedural WAV presets + `AVAudioPlayer` preview + OGG/WAV ≤512 KB upload) and `/api/v1/lut/*` (state/apply/strength/fav/reorder/trash/restore/`.bin` upload).
- **Clock Sync**: `POST /api/v1/time/sync` (v2 daemon HTTP).
- **Neutral Day/Night UI**: matches Android v1.2.0 (`#F6F6F4` warm paper / `#0E0E10` matte charcoal) with EN + `zh-Hans` strings and a 7-day sideload re-sign reminder banner.

## Requirements
- **macOS VM** with **Xcode 15+** (or GitHub Actions `macos-latest`)
- **XcodeGen** (`brew install xcodegen`)
- Windows/macOS host running **Sideloadly** or **AltStore / AltServer**
- Target iPhone/iPad running **iOS 16.0+**

---

## Build Unsigned `.ipa` on Your macOS VM

```bash
cd iosApp

# 1) Install XcodeGen once (if not already installed)
brew install xcodegen

# 2) Generate NXConnect.xcodeproj from project.yml
xcodegen generate --spec project.yml

# 3) Build unsigned Release arm64 .app (no Apple Developer account required)
xcodebuild \
  -project NXConnect.xcodeproj \
  -scheme NXConnect \
  -configuration Release \
  -sdk iphoneos \
  -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO \
  CODE_SIGNING_REQUIRED=NO \
  CODE_SIGN_IDENTITY="" \
  CODE_SIGN_ENTITLEMENTS="" \
  ONLY_ACTIVE_ARCH=NO \
  ARCHS=arm64 \
  build

# 4) Package as unsigned .ipa
rm -rf build/Payload NXConnect-unsigned.ipa
mkdir -p build/Payload
cp -R build/Build/Products/Release-iphoneos/NXConnect.app build/Payload/
(cd build && zip -qry ../NXConnect-unsigned.ipa Payload)

# Output: iosApp/NXConnect-unsigned.ipa
```

Copy `NXConnect-unsigned.ipa` back to your Windows machine (shared folder / SMB / AirDrop / cloud).

### Alternative: GitHub Actions (`macos-latest`)
Trigger the workflow **`iOS Unsigned IPA`** (`.github/workflows/ios-unsigned-ipa.yml`) via **Actions → iOS Unsigned IPA → Run workflow**. Download the `NXConnect-iOS-unsigned-ipa` artifact containing `NXConnect-unsigned.ipa` + SHA-256 checksum.

---

## Install via Sideloadly or AltStore (Free Apple ID)

### Option A: Sideloadly (Windows)
1. Open **Sideloadly**, connect your iPhone over USB (enable Wi-Fi sync in iTunes/Apple Devices for automatic 7-day refresh).
2. Drag `NXConnect-unsigned.ipa` into Sideloadly.
3. Enter your free Apple ID and click **Start**.
4. On iPhone: **Settings → General → VPN & Device Management → trust your Apple ID**.
5. Enable **Developer Mode** (iOS 16+) if prompted: **Settings → Privacy & Security → Developer Mode**.

### Option B: AltStore (Windows / AltServer)
1. Ensure **AltServer** is running and AltStore is installed on your iPhone.
2. Transfer `NXConnect-unsigned.ipa` to your iPhone (Files / iCloud Drive / LocalSend).
3. Open **AltStore → My Apps → `+`** and select `NXConnect-unsigned.ipa`.
4. Keep AltServer running on the same Wi-Fi for automatic 7-day background refreshes.

---

## Free Apple ID Notes & Troubleshooting
- **3-app limit**: Free Apple IDs allow max 3 active sideloaded apps (AltStore counts as 1).
- **Local Network dialog**: Tap **Allow** on first camera scan. If accidentally denied, enable **Settings → NXConnect → Local Network**.
- **No-internet camera AP**: iOS keeps cellular active when a Wi-Fi AP has no internet. NXConnect avoids this automatically via `allowsCellularAccess = false`.
- **Foreground tether**: Free Apple IDs do not allow persistent background sockets. Keep the **Tether** tab open (or tap the moon icon for dimmed Pocket Tether mode) while shooting.
- **OGG preview**: Camera accepts `.ogg` and `.wav` (≤512 KB), but iOS only decodes `.wav` natively for local phone preview.

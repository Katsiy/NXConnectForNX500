<div align="center">

<img src="docs/images/app-icon.png" width="104" alt="NXConnect Icon" />

# NXConnectForNX500

**Connect your Samsung NX500 / NX1 to Android · iOS · Windows · Linux · macOS**

Low-latency MJPEG live view · OSD camera screen mirror & touch · 4-state firmware detection & Reframe 8181  
RAW/SRW preview & batch transfer · SSE tethering · Metol LUT Studio · Custom shutter sound · Offline multi-frame denoise

[中文](README.md) | **English**

[![build](https://github.com/Katsiy/NXConnectForNX500/actions/workflows/build.yml/badge.svg)](https://github.com/Katsiy/NXConnectForNX500/actions/workflows/build.yml)
![version](https://img.shields.io/badge/release-v2.0.0-b34f22)
![platforms](https://img.shields.io/badge/platforms-Android%20%7C%20iOS%20%7C%20Windows%20%7C%20Linux%20%7C%20macOS-18181a)
![tests](https://img.shields.io/badge/tests-213%20passing-brightgreen)
![license](https://img.shields.io/badge/license-MITNC--1.0-blue)

</div>

---

## Screenshots

### Android (Dark · 5-Tab Navigation)

<table>
  <tr>
    <td align="center"><img src="docs/images/v2/android-connect.jpg" width="210" alt="Android Connect" /><br/><sub>Connect &amp; Camera Status</sub></td>
    <td align="center"><img src="docs/images/v2/android-gallery.jpg" width="210" alt="Android Gallery" /><br/><sub>Gallery &amp; RAW Preview</sub></td>
    <td align="center"><img src="docs/images/v2/android-live.jpg" width="210" alt="Android Live View" /><br/><sub>Live View + OSD Mirror</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/v2/android-tether.jpg" width="210" alt="Android Tether" /><br/><sub>SSE Auto-Transfer Dashboard</sub></td>
    <td align="center"><img src="docs/images/v2/android-lut.jpg" width="210" alt="Android LUT Studio" /><br/><sub>LUT Studio Live Preview</sub></td>
    <td align="center"><img src="docs/images/v2/android-tools.jpg" width="210" alt="Android Tools" /><br/><sub>Tools &amp; Appearance</sub></td>
  </tr>
</table>

### iOS (Light · Native SwiftUI / iOS 26 Liquid Glass)

<table>
  <tr>
    <td align="center"><img src="docs/images/v2/ios-connect.jpg" width="220" alt="iOS Connect" /><br/><sub>Connect &amp; Overview</sub></td>
    <td align="center"><img src="docs/images/v2/ios-live.jpg" width="220" alt="iOS Live View" /><br/><sub>NWConnection Live View + OSD + Bulb</sub></td>
    <td align="center"><img src="docs/images/v2/ios-stack.jpg" width="220" alt="iOS Stack Denoise" /><br/><sub>Tools / Offline Denoise</sub></td>
  </tr>
</table>

### Desktop (Windows · Linux · macOS)

<table>
  <tr>
    <td align="center"><img src="docs/images/v2/desktop-connect.jpg" width="420" alt="Desktop Connect" /><br/><sub>Multi-NIC Discovery, Overview &amp; v2 Daemon Manager</sub></td>
    <td align="center"><img src="docs/images/v2/desktop-live.jpg" width="420" alt="Desktop Live View" /><br/><sub>Live View, OSD Mirror, Bulb &amp; Full Keypad</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/v2/desktop-gallery.jpg" width="420" alt="Desktop Gallery" /><br/><sub>RAW + JPG Gallery Grid</sub></td>
    <td align="center"><img src="docs/images/v2/desktop-tether.jpg" width="420" alt="Desktop Tether" /><br/><sub>Atomic Hot-Folder Tether (Lightroom / Capture One)</sub></td>
  </tr>
</table>

<details>
<summary>Real Camera OSD Menu Mirror</summary>
<p align="center"><img src="docs/images/osd_menu.png" width="520" alt="Camera OSD Menu Mirror" /></p>
</details>

---

## Feature Matrix

| Feature | Android (7.0+) | iOS (16.0+) | Windows / Linux / macOS |
|---|:---:|:---:|:---:|
| Shared Architecture | KMP `:core` + Views / M3 | Native SwiftUI (Pure HTTP) | KMP `:core` + Compose Desktop |
| 4-State Firmware Detection &amp; Reframe 8181 | ✅ | ✅ | ✅ |
| UDP Broadcast / Multi-NIC Discovery | ✅ | HTTP subnet scan (no multicast entitlement) | ✅ (selectable NIC) |
| Gallery, `.SRW` RAW Preview &amp; Batch Download | ✅ | ✅ | ✅ |
| Low-Latency MJPEG Live View + NV12 Fallback | ✅ | ✅ (raw `NWConnection` TCP) | ✅ |
| zlib OSD Screen Mirror + Tap-to-Touch | ✅ | ✅ | ✅ |
| Bulb Long-Exposure Timer + Full Keypad | ✅ | ✅ (44/43 keys) | ✅ (full pad + hotkeys) |
| SSE Auto-Transfer / Hot-Folder Tethering | ✅ (FG service + orb) | ✅ (foreground + Pocket dim) | ✅ (atomic `.nxpart`) |
| Metol LUT Studio + `.cube` Compiler | ✅ | ✅ | ✅ |
| Custom Shutter Sound (5 presets + `.wav/.ogg`) | ✅ | ✅ (WAV local preview) | ✅ |
| Offline Multi-Frame Denoise (Stack) | ✅ (28MP tiled) | ✅ (Jetsam-safe streaming) | ✅ (28MP low-RAM) |
| HTTP Clock Sync (`time/sync`) | ✅ | ✅ | ✅ |
| SSH 22 → Telnet 23 / `capdtm` / Daemon v2 Upgrade | ✅ | — (Phase 1 is 100% SSH-free) | ✅ |

> **Camera compatibility**: **NX500** is verified on real hardware. **NX1** and **NX300** parameter profiles (OSD frame `720×480` vs `800×480`, EV keysym, mode keys) are derived from upstream sources and awaiting community hardware verification — see [docs/model-compatibility.md](docs/model-compatibility.md).

---

## ⚠️ Prerequisites: Camera-Side Mod Required

Stock Samsung NX firmware does not expose the APIs this app needs. Install one of the following third-party mods on your camera:

- **[Metol](https://github.com/WApaperplane/metol)** (formerly NX-WA; since Nov 2026 uses **Dropbear SSH port 22** with empty password instead of Telnet 23; enable **Remote Control** in the camera menu for ports 80/8080)
- **[Reframe](https://github.com/ottokiksmaler/nx500_nx1_modding)** (works directly over **port 8181** for gallery/downloads, or install `reframe-companion/` to unlock 20fps live view, remote shutter, SSE tethering, histogram, and custom shutter sound without touching Reframe menus, LUTs, or 2.5K video)
- **[nx-remote-controller-mod](https://github.com/mewlips/nx-remote-controller-mod)** or classic NX-KS (Telnet port 23)

Android and Desktop automatically try **SSH port 22 first, falling back to Telnet port 23**. iOS Phase 1 is 100% pure HTTP and requires zero SSH.

> ⚠️ This repository does not bundle or redistribute third-party camera firmware. Modifying camera firmware may void your warranty and carries a risk of bricking your device. Not affiliated with Samsung Electronics.

---

## Download &amp; Install

Download installers from **[Releases](https://github.com/Katsiy/NXConnectForNX500/releases)**:

- **Android**: Install `NXConnect-2.0.0.apk` (Android 7.0 / API 24+).
- **Windows**: Extract `NXConnect-Desktop-2.0.0-windows-x64-portable.zip` and run `NXConnect Desktop.exe` (no installer or system JDK required).
- **Linux**: Grab the `.tar.gz` portable archive or `.deb` package from Releases or [GitHub Actions](https://github.com/Katsiy/NXConnectForNX500/actions).
- **macOS**: Mount `.dmg` and drag to Applications (no Apple ID signing required for Desktop; if Gatekeeper prompts, run `xattr -cr "/Applications/NXConnect Desktop.app"` or Right-click → Open).
- **iOS**: Sideload `NXConnect-unsigned.ipa` with a free Apple ID via **Sideloadly** or **AltStore** (see [iosApp/README.md](iosApp/README.md)):
  - On iPhone: trust your Apple ID in *Settings → General → VPN &amp; Device Management*, enable *Developer Mode* (iOS 16+), and tap **Allow** on the *Local Network* prompt.
  - Free Apple ID limits apply (7-day re-sign cycle, max 3 active sideloaded apps).

---

## Build from Source

### 1. Android &amp; Desktop (Windows / Linux / macOS)

Requires **JDK 17+** (JDK 21 recommended for Desktop packaging) and **Android SDK 35**.

```bash
git clone https://github.com/Katsiy/NXConnectForNX500.git
cd NXConnectForNX500/NXConnect

# All unit tests (213: :core 16+163, :app 25, :desktop 9)
./gradlew :core:testDebugUnitTest :core:jvmTest :app:testDebugUnitTest :desktop:test

# Android Debug APK
./gradlew :app:assembleDebug

# Cross-platform Desktop portable app-image (Windows / Linux / macOS)
./gradlew :desktop:packagePortable

# Native Desktop installers
./gradlew :desktop:packageDmg   # macOS
./gradlew :desktop:packageDeb   # Linux
```

No signing keystore is stored in the repository; release builds fall back to debug signing when `keystore.properties` is absent. Run `tools/make-keystore.ps1` to generate your own.

### 2. iOS (macOS + Xcode 15+/26 + XcodeGen)

```bash
cd NXConnectForNX500/iosApp
brew install xcodegen   # or download prebuilt xcodegen.zip from GitHub Releases
xcodegen generate --spec project.yml
xcodebuild -project NXConnect.xcodeproj -scheme NXConnect -configuration Release \
  -sdk iphoneos -destination 'generic/platform=iOS' -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY="" CODE_SIGN_ENTITLEMENTS="" \
  ONLY_ACTIVE_ARCH=NO ARCHS=arm64 build
```

You can also run `.github/workflows/ios-unsigned-ipa.yml` on GitHub Actions.

### 3. Offline Verification (No Camera Needed)

```bash
python tools/mock_camera.py                # Dual-port mock camera (supports --model NX300)
python tools/verify_mock_camera.py         # Protocol contract check
python tools/verify_nv12.py                # NV12 decoder check
python tools/verify_mock_osd.py            # Multi-model OSD framing & incremental hash check
```

---

## Known Hardware Limitations

| Limitation | Reason |
|---|---|
| Exact battery % | Not exposed by camera hardware (reported as coarse `Lv` level) |
| Lens metadata | MCB bus is locked by the camera's native app |
| Direct exposure write | `setvar` writes shadow variables ignored by the exposure engine; use OSD mirror + key/touch injection |
| Live view resolution | Fixed by camera firmware (`720×480` on NX1/NX500, `800×480` on NX300) |
| Throughput | Single-core camera serves ~4.5–5 req/s; concurrent live view &amp; OSD share bandwidth |

---

## Documentation

| Document | Description |
|---|---|
| [docs/protocol.md](docs/protocol.md) | Full protocol contract (ports, UDP discovery, NV12, shutter sequence, CGI rules) |
| [docs/multiplatform-kmp-plan.md](docs/multiplatform-kmp-plan.md) | KMP `:core` multiplatform architecture blueprint |
| [docs/osd-mirror.md](docs/osd-mirror.md) · [docs/osd-measurements.md](docs/osd-measurements.md) | OSD mirror protocol &amp; real-hardware measurements |
| [docs/capdtm-reference.md](docs/capdtm-reference.md) | 129 `usrlist` / 66 `varlist` parameters &amp; tested boundaries |
| [docs/model-compatibility.md](docs/model-compatibility.md) | NX500 / NX1 / NX300 compatibility notes |
| [camera-daemon/](camera-daemon/) · [reframe-companion/](reframe-companion/) | v2 daemon source patches &amp; minimal Reframe Companion Pack |
| [iosApp/README.md](iosApp/README.md) | iOS sideloading &amp; troubleshooting guide |
| [CHANGELOG.md](CHANGELOG.md) · [CONTRIBUTING.md](CONTRIBUTING.md) | Release notes &amp; contributor guide |

---

## License &amp; Disclaimer

Licensed under the **MIT + NO CLAUDE License (`MITNC-1.0` / `LicenseRef-MITNC-1.0`)**. See [LICENSE](LICENSE) and [CLAUDE.md](CLAUDE.md).

Upstream camera-side projects (`nx-remote-controller-mod`, `Metol`, `nx500-reframe`) and derivative patches under [camera-daemon/](camera-daemon/) remain under their original licenses (AGPL-3.0). See [NOTICE](NOTICE).

This project is not affiliated with, endorsed by, or sponsored by **Samsung Electronics**. All trademarks belong to their respective owners. Software is provided "as is", without warranty of any kind.

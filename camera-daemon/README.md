# nx-remote-controller-daemon v2 (Camera-Side Upgrade for Samsung NX500 / NX1)

Backward-compatible **v2** extension to [`mewlips/nx-remote-controller-mod`](https://github.com/mewlips/nx-remote-controller-mod) (used in NX-KS2 and Metol), adding NEON-accelerated MJPEG live view, zlib-compressed OSD mirror, fast DCIM JSON listing, zero-decode `.JPG` / `.SRW` RAW embedded thumbnail & 1616×1080 preview slicing, whitelisted HTTP Metol LUT management, and HTTP wall-clock sync.

> **Upstream attribution**: Built on top of [`mewlips/nx-remote-controller-mod`](https://github.com/mewlips/nx-remote-controller-mod) and designed for seamless compatibility with [Metol](https://github.com/metol-nx) / NX-KS2. All existing `/api/v1/*`, `/DCIM/`, and `web_root` endpoints remain 100% intact.

## Real-Hardware Benchmarks (Samsung NX500, fw 1.12, Metol v1.15.12)

| Capability | Original v1 Daemon | **v2 Daemon** | Notes |
|---|---|---|---|
| Memory footprint (`VmRSS`) | ~1.2 MB | **1.19 MB (2 threads)** | Single 175 KB ARMv7 binary |
| Live View (720×480 HQ) | ~3.0 fps (506 KB/f, 1,506 KB/s) | **17–21 fps (10–13 KB/f, ~58 ms p50 gap)** | Direct NV12 → YUV420 via camera's NEON `/usr/lib/libjpeg.so.8`, zero RGB conversion, `TCP_NODELAY` + `TIOCOUTQ` zero-backlog |
| Live View (360×240 LQ `scale=2`) | ~6 fps (259 KB/f) | **21–25 fps (5.1 KB/f, ~39 ms p50 gap)** | Ultra-low-latency framing over weak Wi-Fi |
| OSD Mirror (`POST /api/v1/osd/get?z=1`) | 1,383 KB (779 ms) | **51.9 KB (337 ms, 26.6×)** | Camera's native `/lib/libz.so.1`, bit-identical |
| DCIM Dir Listing (388 files) | 8080 CGI + 80 HTML | **138 ms single JSON** | Includes exact byte sizes & mtime |
| `.SRW` RAW Grid Thumb (320×216) | Unsupported | **23–62 ms (5–13 KB)** | Zero-decode TIFF IFD1.SubIFD slice + 36B EXIF Orientation |
| `.SRW` RAW Fullscreen Preview (1616×1080) | Unsupported | **404–699 ms (608 KB)** | Zero-decode Samsung MakerNote `0x0035` PreviewIFD slice |
| Metol LUT State & File | ~500 ms+ over SSH | **81 ms state / 129 ms file** | Strict `fork+execv` whitelist (zero arbitrary shell) |

## New v2 Endpoints (100% Additive)

- `GET /api/v1/caps` — Capability negotiation JSON (`version`, `daemon`, `mjpeg`, `osd_z`, `fs_api`, `raw_thumb`, `lut`, `time_sync`).
- `GET /api/v1/liveview/mjpeg?q=68&fps=25&scale=1|2` — `multipart/x-mixed-replace` NEON MJPEG stream (`TCP_NODELAY`, `SO_SNDBUF=24KB`, `TIOCOUTQ` backpressure).
- `GET /api/v1/liveview/jpeg?q=70&scale=1|2` — Single NEON-encoded JPEG frame.
- `POST /api/v1/osd/get?z=1` — Optional zlib compression (`X-OSD-Encoding: zlib`); omitting `z=1` returns legacy raw stream. Also fixes original `last_hashs[NUM_BLOCKS]` stack overflow.
- `GET /api/v1/fs/dirlist?p=<rel>` — Real-time `opendir`+`stat` JSON listing with `dirs` and `files: [{name, size, mtime}]`.
- `GET /api/v1/fs/thumb?f=<rel>&size=small|large` — Zero-decode EXIF/MPF/SRW embedded JPEG slicer (auto-injects 36-byte EXIF Orientation APP1).
- `GET /api/v1/lut/state`, `GET /api/v1/lut/file?name=...&domain=std|vlog|stock`, `POST /api/v1/lut/{apply,off,fav,move,del,restore,upload}` — Whitelisted Metol `/opt/usr/nx-ks/lut.sh` HTTP wrapper.
- `POST /api/v1/time/sync?wall=YYYY-MM-DD%20HH:MM:SS` — Whitelisted wall-clock sync (`date -s` + `hwclock -w`).

## Installation

### Option A: One-Tap Inside NXConnect App (Recommended)
Install **NXConnect v1.0.0+** on Android, connect to your camera, and tap **Upgrade Camera Daemon to v2** on the home screen. NXConnect automatically backs up your original binary to `.bak.v1`, verifies the MD5 checksum, deploys atomically, verifies `/api/v1/caps`, and supports 1-tap rollback to v1 at any time.

### Option B: Manual Install over SSH (Port 22)
Download `nx-remote-controller-daemon-v2` from the Release assets and run:
```bash
./install.sh 192.168.1.14 ./nx-remote-controller-daemon-v2
```
To roll back to the original v1 daemon at any time:
```bash
./rollback.sh 192.168.1.14
```

## Building from Source (Cross-Compile with Zig 0.13)

```bash
git clone --recursive https://github.com/mewlips/nx-remote-controller-mod.git
cd nx-remote-controller-mod
git apply /path/to/nx-remote-controller-mod-v2.patch
cp /path/to/camera-daemon/src/nx_*.{c,h} nx-remote-controller-daemon/
cd nx-remote-controller-daemon

zig cc -target arm-linux-gnueabi.2.13 -mcpu=generic+v7a -marm -O2 -fno-lto -fPIC -Wl,-z,nocopyreloc -s -Wall \
  -DNX_ZIG_GLIBC213_COMPAT \
  -I../externals/mongoose \
  -DMG_DISABLE_HTTP_DIGEST_AUTH -DMG_DISABLE_MQTT -DMG_DISABLE_MD5 -DMG_DISABLE_JSON_RPC -DMG_DISABLE_SOCKETPAIR \
  -o nx-remote-controller-daemon-v2 \
  api_server.c command.c input.c lcd.c led.c liveview.c main.c ../externals/mongoose/mongoose.c \
  network.c nx_model.c osd.c shutter.c status.c util.c gallery.c \
  nx_mjpeg.c nx_fs.c nx_ext.c -lpthread -ldl
```
*(When compiling with a traditional `arm-none-linux-gnueabi-gcc` toolchain instead of Zig, omit `-DNX_ZIG_GLIBC213_COMPAT` and `-Wl,-z,nocopyreloc`.)*

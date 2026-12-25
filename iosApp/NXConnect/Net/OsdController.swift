// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import CoreGraphics
import Foundation
import UIKit

/// Camera model profile constants matching `CameraProfile.kt` and `NxOsd.kt` / `NxOsdValidator.kt`.
struct OsdCameraProfile: Equatable, Sendable {
    let model: String?
    let osdFrameW: Int
    let osdFrameH: Int
    let evKeysym: String
    let hasCustomModes: Bool
    let hasWifiMode: Bool

    var blockCount: Int {
        (osdFrameW / OsdProtocol.blockW) * (osdFrameH / OsdProtocol.blockH)
    }

    static let nx500 = OsdCameraProfile(
        model: "NX500",
        osdFrameW: OsdProtocol.newFrameW,
        osdFrameH: OsdProtocol.frameH,
        evKeysym: "XF86Reload",
        hasCustomModes: true,
        hasWifiMode: false
    )

    static let nx1 = OsdCameraProfile(
        model: "NX1",
        osdFrameW: OsdProtocol.newFrameW,
        osdFrameH: OsdProtocol.frameH,
        evKeysym: "XF86WWW",
        hasCustomModes: true,
        hasWifiMode: false
    )

    static let nx300 = OsdCameraProfile(
        model: "NX300",
        osdFrameW: OsdProtocol.oldFrameW,
        osdFrameH: OsdProtocol.frameH,
        evKeysym: "XF86Reload",
        hasCustomModes: false,
        hasWifiMode: true
    )

    static func of(model raw: String?) -> OsdCameraProfile {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return .nx500
        }
        switch trimmed.uppercased() {
        case "NX1":
            return .nx1
        case "NX500":
            return .nx500
        case "NX300":
            return .nx300
        case "NX300M", "NX2000", "NX3000":
            return OsdCameraProfile(
                model: trimmed,
                osdFrameW: OsdProtocol.oldFrameW,
                osdFrameH: OsdProtocol.frameH,
                evKeysym: "XF86Reload",
                hasCustomModes: false,
                hasWifiMode: true
            )
        default:
            return OsdCameraProfile(
                model: trimmed,
                osdFrameW: OsdProtocol.newFrameW,
                osdFrameH: OsdProtocol.frameH,
                evKeysym: "XF86Reload",
                hasCustomModes: true,
                hasWifiMode: false
            )
        }
    }
}

/// Errors produced during OSD zlib decoding or strict frame validation.
enum OsdError: LocalizedError, Sendable {
    case zlib(String)
    case parse(String)

    var errorDescription: String? {
        switch self {
        case .zlib(let msg): return msg
        case .parse(let msg): return msg
        }
    }
}

/// Parsed single OSD tile descriptor pointing directly into the backing `Data` frame.
struct OsdBlock: Sendable {
    let x: Int
    let y: Int
    let hash: UInt32
    /// Byte offset of the tile's `12800` RGBA pixel bytes within `OsdFrame.raw`.
    let pixelOffset: Int
}

/// Validated OSD delta frame (big-endian u16 header + tile records + `0xFFFF 0xFFFF` terminator).
struct OsdFrame: Sendable {
    let frameW: Int
    let frameH: Int
    let blockW: Int
    let blockH: Int
    let raw: Data
    /// Map keyed by tile index `row * columns + col` (last valid duplicate wins, matching `NxOsd.kt`).
    let blocks: [Int: OsdBlock]

    var columns: Int { frameW / blockW }
    var rows: Int { frameH / blockH }
    var blockCount: Int { columns * rows }
}

/// Pure-Swift OSD protocol decoder, strict validator, and RFC 1950 zlib inflator.
///
/// Mirrors `NxOsd.kt` and `NxOsdValidator.kt` 1:1.
enum OsdProtocol {
    /// Block dimensions are compile-time constants in the camera daemon (`osd.c`).
    static let blockW = 80
    static let blockH = 40
    static let blockBytes = blockW * blockH * 4      // 12800
    static let recordBytes = 8 + blockBytes          // 12808
    static let minBytes = 12                         // 8-byte header + 4-byte terminator

    /// Frame widths by camera generation; height is always 480.
    static let newFrameW = 720                       // NX1 / NX500 (9x12 = 108 blocks)
    static let oldFrameW = 800                       // NX300 family (10x12 = 120 blocks)
    static let frameH = 480

    /// Hard upper bound matching daemon `last_hashs[120]`.
    /// ALWAYS send exactly 120 8-char lowercase hex hashes.
    static let maxBlocks = 120

    private static let endMark: UInt16 = 0xFFFF
    private static let maxUncompressedBytes = 4 * 1024 * 1024
    private static let hexDigits: [UInt8] = Array("0123456789abcdef".utf8)

    /// Builds the `hashs` form value of exact length `min(blockCount, 120) * 8` lowercase hex chars.
    /// Positions beyond `hashes.count` are padded with `00000000` (request full tile).
    static func buildHashsParam(_ hashes: [UInt32], blockCount: Int = maxBlocks) -> String {
        let n = min(max(blockCount, 0), maxBlocks)
        var bytes: [UInt8] = []
        bytes.reserveCapacity(n * 8)
        for i in 0..<n {
            let h: UInt32 = i < hashes.count ? hashes[i] : 0
            bytes.append(hexDigits[Int((h >> 28) & 0xF)])
            bytes.append(hexDigits[Int((h >> 24) & 0xF)])
            bytes.append(hexDigits[Int((h >> 20) & 0xF)])
            bytes.append(hexDigits[Int((h >> 16) & 0xF)])
            bytes.append(hexDigits[Int((h >> 12) & 0xF)])
            bytes.append(hexDigits[Int((h >> 8) & 0xF)])
            bytes.append(hexDigits[Int((h >> 4) & 0xF)])
            bytes.append(hexDigits[Int(h & 0xF)])
        }
        return String(decoding: bytes, as: UTF8.self)
    }

    /// Strictly validates and parses a raw OSD frame before returning it for compositing.
    /// Rejects non-80x40 blocks, invalid/unaligned coordinates, truncated records, missing
    /// `0xFFFF 0xFFFF` terminator, or block counts outside `1...120`.
    static func parseStrict(_ raw: Data) throws -> OsdFrame {
        guard raw.count >= minBytes else {
            throw OsdError.parse("OSD response too short: \(raw.count) bytes (min \(minBytes))")
        }

        let start = raw.startIndex
        let w = readU16BE(raw, offset: start)
        let h = readU16BE(raw, offset: start + 2)
        let bw = readU16BE(raw, offset: start + 4)
        let bh = readU16BE(raw, offset: start + 6)

        guard bw == blockW && bh == blockH else {
            throw OsdError.parse("OSD block size \(bw)x\(bh) != \(blockW)x\(blockH)")
        }
        guard w > 0 && h > 0 else {
            throw OsdError.parse("Invalid OSD frame size \(w)x\(h)")
        }
        guard w % blockW == 0 && h % blockH == 0 else {
            throw OsdError.parse("OSD frame \(w)x\(h) not divisible by \(blockW)x\(blockH)")
        }

        let columns = w / blockW
        let rows = h / blockH
        let blockCount = columns * rows
        guard (1...maxBlocks).contains(blockCount) else {
            throw OsdError.parse("OSD block count \(blockCount) out of range 1...\(maxBlocks)")
        }

        guard (raw.count - minBytes) % recordBytes == 0 else {
            throw OsdError.parse("OSD payload misaligned: \(raw.count) bytes")
        }

        // Trailing 4 bytes must be FFFF FFFF.
        let endOffset = raw.endIndex - 4
        for i in endOffset..<raw.endIndex {
            if raw[i] != 0xFF {
                throw OsdError.parse("OSD missing FFFF FFFF terminator")
            }
        }

        // Pre-validate every record before placing into dictionary so invalid tiles
        // cannot be masked by a later valid record with the same index.
        var blocks: [Int: OsdBlock] = [:]
        var offset = start + 8
        while offset < endOffset {
            let x = readU16BE(raw, offset: offset)
            let y = readU16BE(raw, offset: offset + 2)
            try validatePosition(x: x, y: y, frameW: w, frameH: h)
            let hash = readU32BE(raw, offset: offset + 4)
            let pxOffset = offset + 8
            guard pxOffset + blockBytes <= endOffset else {
                throw OsdError.parse("OSD tile (\(x),\(y)) truncated")
            }
            let idx = (y / blockH) * columns + (x / blockW)
            guard (0..<blockCount).contains(idx) else {
                throw OsdError.parse("OSD tile index out of bounds: \(idx)")
            }
            blocks[idx] = OsdBlock(x: x, y: y, hash: hash, pixelOffset: pxOffset)
            offset += recordBytes
        }

        // Verify terminator words explicitly.
        if readU16BE(raw, offset: endOffset) != Int(endMark) ||
            readU16BE(raw, offset: endOffset + 2) != Int(endMark) {
            throw OsdError.parse("OSD missing end marker")
        }

        return OsdFrame(frameW: w, frameH: h, blockW: bw, blockH: bh, raw: raw, blocks: blocks)
    }

    static func validatePosition(x: Int, y: Int, frameW: Int, frameH: Int) throws {
        if x < 0 || x > (frameW - blockW) || y < 0 || y > (frameH - blockH) ||
            x % blockW != 0 || y % blockH != 0 {
            throw OsdError.parse("OSD tile position out of bounds or unaligned: (\(x),\(y)) in \(frameW)x\(frameH)")
        }
    }

    /// Decompresses an RFC 1950 zlib stream using Foundation's native Compression-backed `.zlib`
    /// codec (autolinked on iOS 16+ without requiring `libz.tbd` in `project.yml`).
    ///
    /// Strictly validates the 2-byte RFC 1950 header, strips header + 4-byte Adler-32 trailer
    /// for Apple's raw-DEFLATE `.zlib` decoder, and verifies the Adler-32 checksum on output.
    static func inflateZlib(_ data: Data) throws -> Data {
        let start = data.startIndex
        let end = data.endIndex
        guard end - start >= 8 else {
            throw OsdError.zlib("Zlib stream too short (\(data.count) bytes)")
        }

        let cmf = data[start]
        let flg = data[start + 1]
        let cm = cmf & 0x0F
        let cinfo = (cmf >> 4) & 0x0F
        guard cm == 8, cinfo <= 7 else {
            throw OsdError.zlib(String(format: "Invalid RFC 1950 CMF: 0x%02X", cmf))
        }
        guard ((UInt16(cmf) << 8) | UInt16(flg)) % 31 == 0 else {
            throw OsdError.zlib("Invalid RFC 1950 header check bits")
        }
        // Reject preset dictionary streams (never emitted by camera daemon).
        guard (flg & 0x20) == 0 else {
            throw OsdError.zlib("Unsupported zlib preset dictionary (FDICT=1)")
        }

        let expectedAdler = (UInt32(data[end - 4]) << 24)
            | (UInt32(data[end - 3]) << 16)
            | (UInt32(data[end - 2]) << 8)
            | UInt32(data[end - 1])

        let rawDeflate = Data(data[(start + 2)..<(end - 4)])
        let inflated: Data
        do {
            inflated = try (rawDeflate as NSData).decompressed(using: .zlib) as Data
        } catch {
            throw OsdError.zlib("Zlib decompression failed: \(error.localizedDescription)")
        }

        guard inflated.count <= maxUncompressedBytes else {
            throw OsdError.zlib("Decompressed OSD exceeds safety cap (\(inflated.count) bytes)")
        }

        let actualAdler = adler32(inflated)
        guard actualAdler == expectedAdler else {
            throw OsdError.zlib(
                String(format: "Adler-32 mismatch (got 0x%08X, expected 0x%08X)", actualAdler, expectedAdler)
            )
        }
        return inflated
    }

    static func adler32(_ data: Data) -> UInt32 {
        let mod: UInt32 = 65521
        var a: UInt32 = 1
        var b: UInt32 = 0
        data.withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            let count = raw.count
            var i = 0
            while i < count {
                let chunkEnd = min(i + 5552, count)
                while i < chunkEnd {
                    a &+= UInt32(ptr[i])
                    b &+= a
                    i += 1
                }
                a %= mod
                b %= mod
            }
        }
        return (b << 16) | a
    }

    private static func readU16BE(_ data: Data, offset: Int) -> Int {
        (Int(data[offset]) << 8) | Int(data[offset + 1])
    }

    private static func readU32BE(_ data: Data, offset: Int) -> UInt32 {
        (UInt32(data[offset]) << 24)
            | (UInt32(data[offset + 1]) << 16)
            | (UInt32(data[offset + 2]) << 8)
            | UInt32(data[offset + 3])
    }
}

/// Off-main-thread OSD canvas compositor & incremental hash tracker.
private actor OsdCanvasState {
    private(set) var canvasW: Int = OsdProtocol.newFrameW
    private(set) var canvasH: Int = OsdProtocol.frameH
    private var rgbaBytes: [UInt8] = Array(repeating: 0, count: OsdProtocol.newFrameW * OsdProtocol.frameH * 4)
    private var hashes: [UInt32] = Array(repeating: 0, count: OsdProtocol.maxBlocks)
    private var received: [Bool] = Array(repeating: false, count: OsdProtocol.maxBlocks)

    private var activeBlockCount: Int {
        (canvasW / OsdProtocol.blockW) * (canvasH / OsdProtocol.blockH)
    }

    func reset(width: Int, height: Int) {
        if width != canvasW || height != canvasH {
            canvasW = width
            canvasH = height
            rgbaBytes = Array(repeating: 0, count: width * height * 4)
        } else {
            for i in rgbaBytes.indices { rgbaBytes[i] = 0 }
        }
        for i in hashes.indices { hashes[i] = 0 }
        for i in received.indices { received[i] = false }
    }

    func resetCurrentDimensions() {
        reset(width: canvasW, height: canvasH)
    }

    /// Always emits exactly 120 8-char lowercase hex hashes (`last_hashs[120]` invariant).
    func buildHashsParam() -> String {
        OsdProtocol.buildHashsParam(hashes, blockCount: OsdProtocol.maxBlocks)
    }

    struct RenderResult: Sendable {
        let image: UIImage?
        let width: Int
        let height: Int
        let complete: Bool
        let changedBlocks: Int
    }

    /// Applies validated dirty tiles with strict pure-black colorkeying:
    /// RGB `(0,0,0)` -> alpha `0`; near-black such as `(1,0,0)` -> opaque alpha `255`.
    func apply(_ parsed: OsdFrame) -> RenderResult {
        if parsed.frameW != canvasW || parsed.frameH != canvasH {
            reset(width: parsed.frameW, height: parsed.frameH)
        }

        let w = canvasW
        let h = canvasH
        let bw = parsed.blockW
        let bh = parsed.blockH
        let raw = parsed.raw
        let blockRowBytes = bw * 4

        raw.withUnsafeBytes { rawBuf in
            guard let srcBase = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return }
            let startOffset = raw.startIndex

            for (index, block) in parsed.blocks {
                let blockSrcOffset = block.pixelOffset - startOffset
                for row in 0..<bh {
                    let dy = block.y + row
                    if dy < 0 || dy >= h { continue }
                    var srcIdx = blockSrcOffset + row * blockRowBytes
                    var dstIdx = (dy * w + block.x) * 4
                    for _ in 0..<bw {
                        let r = srcBase[srcIdx]
                        let g = srcBase[srcIdx + 1]
                        let b = srcBase[srcIdx + 2]
                        srcIdx += 4
                        // Strict pure-black colorkey: RGB(0,0,0) transparent; RGB(1,0,0) opaque.
                        if r == 0 && g == 0 && b == 0 {
                            rgbaBytes[dstIdx] = 0
                            rgbaBytes[dstIdx + 1] = 0
                            rgbaBytes[dstIdx + 2] = 0
                            rgbaBytes[dstIdx + 3] = 0
                        } else {
                            rgbaBytes[dstIdx] = r
                            rgbaBytes[dstIdx + 1] = g
                            rgbaBytes[dstIdx + 2] = b
                            rgbaBytes[dstIdx + 3] = 255
                        }
                        dstIdx += 4
                    }
                }
                if index >= 0 && index < hashes.count {
                    hashes[index] = block.hash
                    received[index] = true
                }
            }
        }

        let snapshot = Data(rgbaBytes)
        let image = Self.makeUIImage(rgbaData: snapshot, width: w, height: h)
        let count = activeBlockCount
        let complete = (0..<count).allSatisfy { received[$0] }
        return RenderResult(
            image: image,
            width: w,
            height: h,
            complete: complete,
            changedBlocks: parsed.blocks.count
        )
    }

    private static func makeUIImage(rgbaData: Data, width: Int, height: Int) -> UIImage? {
        guard width > 0, height > 0 else { return nil }
        guard let provider = CGDataProvider(data: rgbaData as CFData) else { return nil }
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue)
        guard let cgImage = CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: bitmapInfo,
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else {
            return nil
        }
        return UIImage(cgImage: cgImage)
    }
}

/// Thread-safe burst/reset signaling shared between `@MainActor` UI and background poll loop.
private final class OsdPollSignals: @unchecked Sendable {
    private let lock = NSLock()
    private var burstUntil: Date = .distantPast
    private var resetRequested = false

    func setBurst(duration: TimeInterval) {
        lock.lock()
        let target = Date().addingTimeInterval(duration)
        if target > burstUntil {
            burstUntil = target
        }
        lock.unlock()
    }

    func requestReset() {
        lock.lock()
        resetRequested = true
        lock.unlock()
    }

    func takeReset() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let value = resetRequested
        resetRequested = false
        return value
    }

    func isBursting() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return Date() < burstUntil
    }

    func clear() {
        lock.lock()
        burstUntil = .distantPast
        resetRequested = false
        lock.unlock()
    }
}

/// Pure-Swift OSD mirror polling & compositing controller (iOS 16+, zero external dependencies).
///
/// Matches Windows `DesktopOsdController.kt`:
/// - Sends `POST /api/v1/osd/get?z=1` with **exact 120** 8-char lowercase hex hashes.
/// - Automatically falls back to raw `POST /api/v1/osd/get` if zlib negotiation or decoding fails.
/// - Never wipes hash baseline on empty HTTP 200 responses, 0-block frames, or transient errors.
/// - Strict pure-black colorkey: RGB `(0,0,0)` -> alpha `0`; RGB `(1,0,0)` stays opaque.
@MainActor
final class OsdController: ObservableObject {
    @Published private(set) var frame: UIImage?
    @Published private(set) var frameWidth: Int = OsdProtocol.newFrameW
    @Published private(set) var frameHeight: Int = OsdProtocol.frameH
    @Published private(set) var isRunning: Bool = false
    @Published private(set) var hasCompleteFrame: Bool = false
    @Published private(set) var fps: Int = 0
    @Published private(set) var status: String = ""
    @Published private(set) var lastChangedBlocks: Int = 0
    @Published private(set) var usingZlib: Bool = false

    private let idleIntervalNs: UInt64
    private let activeIntervalNs: UInt64
    private let burstWindowSec: TimeInterval
    private let retryDelayNs: UInt64

    private let canvas = OsdCanvasState()
    private let signals = OsdPollSignals()
    private var pollTask: Task<Void, Never>?

    init(
        idleIntervalMs: UInt64 = 1_400,
        activeIntervalMs: UInt64 = 220,
        burstWindowSec: TimeInterval = 2.4,
        retryDelayMs: UInt64 = 400
    ) {
        self.idleIntervalNs = idleIntervalMs * 1_000_000
        self.activeIntervalNs = activeIntervalMs * 1_000_000
        self.burstWindowSec = burstWindowSec
        self.retryDelayNs = retryDelayMs * 1_000_000
    }

    /// Temporarily accelerates OSD polling after a remote key press or touch click.
    func pokeBurst() {
        signals.setBurst(duration: burstWindowSec)
    }

    /// Starts incremental OSD mirroring for `client`. Safe to call repeatedly.
    func start(client: NxCameraClient, modelHint: String? = nil) {
        if client.isReframeOnly {
            status = NSLocalizedString("live.osd_unavailable", comment: "")
            return
        }
        stop()

        let profile = OsdCameraProfile.of(model: modelHint)
        frameWidth = profile.osdFrameW
        frameHeight = profile.osdFrameH
        usingZlib = client.caps.osdZ
        isRunning = true
        hasCompleteFrame = false
        frame = nil
        fps = 0
        lastChangedBlocks = 0
        status = NSLocalizedString("live.osd_waiting", comment: "")

        let idleNs = idleIntervalNs
        let activeNs = activeIntervalNs
        let retryNs = retryDelayNs
        let burstSec = burstWindowSec
        let canvasRef = canvas
        let signalsRef = signals

        pollTask = Task.detached(priority: .userInitiated) { [weak self] in
            await canvasRef.reset(width: profile.osdFrameW, height: profile.osdFrameH)
            signalsRef.clear()
            signalsRef.setBurst(duration: burstSec)

            var tryZlib = client.caps.osdZ
            var frameCounter = 0
            var windowStart = Date()
            var firstFrameReceived = false

            while !Task.isCancelled {
                do {
                    if signalsRef.takeReset() {
                        await canvasRef.resetCurrentDimensions()
                        await MainActor.run { [weak self] in
                            self?.hasCompleteFrame = false
                            self?.frame = nil
                        }
                    }

                    // CRITICAL invariant: always send exactly 120 8-char lowercase hex hashes.
                    let hashsParam = await canvasRef.buildHashsParam()
                    var usedZlibThisTick = tryZlib
                    let raw: Data

                    if tryZlib {
                        do {
                            raw = try await client.fetchOsd(hashsParam: hashsParam, useZlib: true)
                        } catch is CancellationError {
                            break
                        } catch {
                            // Fall back to raw /api/v1/osd/get if zlib request or inflation fails.
                            usedZlibThisTick = false
                            raw = try await client.fetchOsd(hashsParam: hashsParam, useZlib: false)
                            tryZlib = false
                        }
                    } else {
                        raw = try await client.fetchOsd(hashsParam: hashsParam, useZlib: false)
                    }

                    if Task.isCancelled { break }

                    if raw.isEmpty {
                        // Camera not emitting OSD yet; preserve hash baseline and retry softly.
                        if !firstFrameReceived {
                            await MainActor.run { [weak self] in
                                self?.status = NSLocalizedString("live.osd_standby", comment: "")
                            }
                        }
                        try? await Self.interruptibleSleep(nanoseconds: retryNs, signals: signalsRef)
                        continue
                    }

                    var parsed: OsdFrame
                    do {
                        parsed = try OsdProtocol.parseStrict(raw)
                    } catch let parseErr {
                        if usedZlibThisTick {
                            // Retry once with raw endpoint in case zlib stream decoded badly.
                            let fallbackRaw = try await client.fetchOsd(hashsParam: hashsParam, useZlib: false)
                            if fallbackRaw.isEmpty {
                                throw parseErr
                            }
                            parsed = try OsdProtocol.parseStrict(fallbackRaw)
                            usedZlibThisTick = false
                            tryZlib = false
                        } else {
                            throw parseErr
                        }
                    }

                    if Task.isCancelled { break }

                    let changed = parsed.blocks.count
                    if changed > 0 {
                        let rendered = await canvasRef.apply(parsed)
                        firstFrameReceived = true
                        frameCounter += 1
                        let now = Date()
                        let elapsed = now.timeIntervalSince(windowStart)
                        var fpsUpdate: Int?
                        if elapsed >= 1.0 {
                            fpsUpdate = Int(Double(frameCounter) / elapsed)
                            frameCounter = 0
                            windowStart = now
                        }
                        let zNow = usedZlibThisTick
                        await MainActor.run { [weak self] in
                            guard let self = self, self.isRunning else { return }
                            if let img = rendered.image {
                                self.frame = img
                            }
                            self.frameWidth = rendered.width
                            self.frameHeight = rendered.height
                            self.hasCompleteFrame = rendered.complete
                            self.lastChangedBlocks = rendered.changedBlocks
                            self.usingZlib = zNow
                            self.status = zNow ? "OSD zlib" : "OSD raw"
                            if let f = fpsUpdate {
                                self.fps = f
                            }
                        }
                    } else {
                        // Zero dirty blocks: preserve canvas and hashes untouched.
                        let now = Date()
                        let elapsed = now.timeIntervalSince(windowStart)
                        if elapsed >= 1.5 {
                            let val = Int(Double(frameCounter) / elapsed)
                            frameCounter = 0
                            windowStart = now
                            await MainActor.run { [weak self] in
                                guard let self = self, self.isRunning else { return }
                                self.fps = val
                                self.lastChangedBlocks = 0
                            }
                        }
                    }

                    let delayNs = signalsRef.isBursting() ? activeNs : idleNs
                    try? await Self.interruptibleSleep(nanoseconds: delayNs, signals: signalsRef)
                } catch is CancellationError {
                    break
                } catch {
                    let msg = String(error.localizedDescription.prefix(48))
                    await MainActor.run { [weak self] in
                        guard let self = self, self.isRunning else { return }
                        self.status = "OSD retry: \(msg)"
                    }
                    try? await Self.interruptibleSleep(nanoseconds: retryNs, signals: signalsRef)
                }
            }
        }
    }

    /// Stops polling and cancels any in-flight OSD request.
    func stop() {
        pollTask?.cancel()
        pollTask = nil
        signals.clear()
        isRunning = false
        fps = 0
        lastChangedBlocks = 0
    }

    /// Forces a full-frame refresh on the next poll without restarting the polling loop.
    func reset() {
        signals.requestReset()
        hasCompleteFrame = false
        frame = nil
        pokeBurst()
    }

    /// Sleeps up to `nanoseconds`, waking early if a burst is triggered during idle cadence.
    private static func interruptibleSleep(nanoseconds: UInt64, signals: OsdPollSignals) async throws {
        let stepNs: UInt64 = 100_000_000 // 100 ms
        var remaining = nanoseconds
        while remaining > 0 {
            try Task.checkCancellation()
            let slice = min(remaining, stepNs)
            try await Task.sleep(nanoseconds: slice)
            remaining -= slice
            if remaining > stepNs && signals.isBursting() {
                // Wake early so remote key presses and touch taps get snappy feedback.
                return
            }
        }
    }
}

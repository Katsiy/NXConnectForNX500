// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import CoreGraphics
import Foundation
import UIKit

/// Pure-Swift NX500 / Metol 3D LUT codec and fast real-time software preview renderer.
///
/// Exact binary layout matches `:core` `NxLutCodec.kt` and Metol `native_codec.py`:
/// - Native table: 17×17×17 = 4,913 entries × 4 bytes `{Cr, Cb, Y, 0}` = 19,652 B
/// - Slot file: 19,652 B + 60 B tail (last entry × 3 = 12 B + 48 zero bytes) = 19,712 B
/// - Non-uniform hardware grid: `{0, 16, 32, ..., 240, 255}`
/// - Entry index: `((yIdx * 17 + cbIdx) * 17 + crIdx) * 4`
/// - Working colour transform: BT.601 full-range `RGB <-> CrCbY`
enum NxLutCodec {
    static let gridSize = 17
    static let tableBytes = gridSize * gridSize * gridSize * 4 // 19,652
    static let slotBytes = 19_712
    static let defaultMaxPreviewDim = 640

    private static let grid: [UInt8] = [
        0, 16, 32, 48, 64, 80, 96, 112, 128, 144, 160, 176, 192, 208, 224, 240, 255
    ]

    struct Cube3D: Sendable {
        let title: String?
        let size: Int
        /// Flattened `[b][g][r][3]` in `0...255` (R varies fastest, matching Adobe `.cube` spec).
        let nodesRgb255: [Float]
    }

    /// Pre-decoded opaque RGBA8 bitmap buffer for fast, allocation-light slider scrubbing.
    struct RgbaBuffer: Sendable {
        let width: Int
        let height: Int
        let pixels: [UInt8]
        let label: String
        let isBuiltInSample: Bool
        let originalImage: UIImage
    }

    enum CodecError: LocalizedError {
        case invalidCubeHeader(String)
        case unsupported1D
        case unsupportedDomain(String)
        case nodeCountMismatch(expected: Int, actual: Int)
        case invalidSlotSize(Int)
        case imageDecodeFailed

        var errorDescription: String? {
            switch self {
            case .invalidCubeHeader(let msg): return msg
            case .unsupported1D: return "1D .cube LUT is not supported (requires LUT_3D_SIZE)."
            case .unsupportedDomain(let msg): return msg
            case .nodeCountMismatch(let expected, let actual):
                return "Expected \(expected) nodes in .cube, got \(actual)."
            case .invalidSlotSize(let got):
                return "Invalid native LUT size: \(got) bytes (expected \(tableBytes) or \(slotBytes))."
            case .imageDecodeFailed:
                return "Failed to decode preview image."
            }
        }
    }

    // MARK: - Validation & naming

    /// Validates an existing camera LUT name (matches Metol `lut.sh::valid_name()`).
    static func isValidLutName(_ name: String) -> Bool {
        guard !name.isEmpty, name.count <= 64 else { return false }
        guard name.first != "_" else { return false }
        guard !name.contains("..") else { return false }
        for scalar in name.unicodeScalars {
            if scalar.value < 0x20 || scalar == "/" || scalar == "\\" || scalar == "|" ||
                scalar == ";" || scalar == "$" || scalar == "`" || scalar == "'" || scalar == "\"" {
                return false
            }
        }
        return true
    }

    /// Stricter name check for newly imported LUTs uploaded from iPhone (1–24 ASCII chars).
    static func isValidImportName(_ name: String) -> Bool {
        guard (1...24).contains(name.count) else { return false }
        guard let first = name.first, first != "_", first != "." else { return false }
        guard !name.contains("..") else { return false }
        return name.unicodeScalars.allSatisfy { s in
            (s.value >= 0x30 && s.value <= 0x39) || // 0-9
            (s.value >= 0x41 && s.value <= 0x5A) || // A-Z
            (s.value >= 0x61 && s.value <= 0x7A) || // a-z
            s == "_" || s == "-"
        }
    }

    /// Suggests a valid Metol name derived from a raw filename (matches `:core` `sanitizeLutName`).
    static func sanitizeLutName(_ raw: String) -> String {
        var base = raw
        if let slash = base.lastIndex(of: "/") {
            base = String(base[base.index(after: slash)...])
        }
        if let bslash = base.lastIndex(of: "\\") {
            base = String(base[base.index(after: bslash)...])
        }
        if let dot = base.lastIndex(of: ".") {
            base = String(base[..<dot])
        }
        base = base.lowercased()

        var out = ""
        out.reserveCapacity(24)
        var prevUnderscore = false
        for scalar in base.unicodeScalars {
            let mapped: Character
            if (scalar.value >= 0x61 && scalar.value <= 0x7A) ||
                (scalar.value >= 0x30 && scalar.value <= 0x39) ||
                scalar == "-" {
                mapped = Character(scalar)
            } else if scalar == "_" || scalar == " " || scalar == "." {
                mapped = "_"
            } else {
                continue
            }

            if mapped == "_" {
                if out.isEmpty || prevUnderscore { continue }
                prevUnderscore = true
            } else {
                prevUnderscore = false
            }
            out.append(mapped)
            if out.count >= 24 { break }
        }
        while out.hasSuffix("_") { out.removeLast() }
        return out.isEmpty ? "custom_lut" : out
    }

    /// Validates whether `data` is a 19,652 B raw table or 19,712 B native slot.
    static func isValidNativeSlot(_ data: Data) -> Bool {
        data.count == tableBytes || data.count == slotBytes
    }

    /// Normalizes a valid 19,652 B raw table or 19,712 B slot into a 19,712 B native slot.
    static func normalizeToSlot(_ data: Data) throws -> Data {
        guard isValidNativeSlot(data) else {
            throw CodecError.invalidSlotSize(data.count)
        }
        if data.count == slotBytes {
            return data
        }
        var out = [UInt8](repeating: 0, count: slotBytes)
        data.copyBytes(to: &out, count: tableBytes)
        writeSlotTail(&out)
        return Data(out)
    }

    /// Generates a mathematical identity native CrCbY slot table (19,712 B).
    static func createIdentitySlot() -> Data {
        var out = [UInt8](repeating: 0, count: slotBytes)
        var offset = 0
        for yi in 0..<gridSize {
            let y = grid[yi]
            for bi in 0..<gridSize {
                let cb = grid[bi]
                for ri in 0..<gridSize {
                    out[offset] = grid[ri]
                    out[offset + 1] = cb
                    out[offset + 2] = y
                    out[offset + 3] = 0
                    offset += 4
                }
            }
        }
        writeSlotTail(&out)
        return Data(out)
    }

    // MARK: - Adobe .cube parser

    /// Parses an Adobe `.cube` 3D LUT file (`LUT_3D_SIZE N`, e.g. 17/33/65).
    /// Supports `TITLE`, `DOMAIN_MIN`, and `DOMAIN_MAX`. Rejects 1D-only LUTs and truncated node counts.
    static func parseCube(_ text: String) throws -> Cube3D {
        var title: String?
        var size = -1
        var is1DOnly = false
        var dMinR: Float = 0, dMinG: Float = 0, dMinB: Float = 0
        var dMaxR: Float = 1, dMaxG: Float = 1, dMaxB: Float = 1

        var nodes: [Float]?
        var nodeFloatCount = 0
        var temp: [Float] = []

        let body = text.hasPrefix("\u{FEFF}") ? String(text.dropFirst()) : text

        var parseError: Error?
        body.enumerateLines { rawLine, stop in
            let s = rawLine.trimmingCharacters(in: .whitespaces)
            if s.isEmpty || s.hasPrefix("#") { return }

            let upper = s.prefix(20).uppercased()
            if upper.hasPrefix("TITLE") && (s.count == 5 || s[s.index(s.startIndex, offsetBy: 5)].isWhitespace) {
                let rest = s.dropFirst(5).trimmingCharacters(in: .whitespaces)
                    .trimmingCharacters(in: CharacterSet(charactersIn: "\""))
                title = rest.isEmpty ? nil : rest
            } else if upper.hasPrefix("LUT_3D_SIZE") {
                let parts = splitWhitespace(s)
                if parts.count >= 2 {
                    guard let parsed = Int(parts[1]) else {
                        parseError = CodecError.invalidCubeHeader("Invalid LUT_3D_SIZE: \(s)")
                        stop = true
                        return
                    }
                    guard (2...129).contains(parsed) else {
                        parseError = CodecError.invalidCubeHeader("Unsupported LUT_3D_SIZE: \(parsed)")
                        stop = true
                        return
                    }
                    size = parsed
                    nodes = [Float](repeating: 0, count: parsed * parsed * parsed * 3)
                }
            } else if upper.hasPrefix("LUT_1D_SIZE") {
                is1DOnly = true
            } else if upper.hasPrefix("DOMAIN_MIN") {
                let parts = splitWhitespace(s)
                if parts.count >= 4,
                   let r = Float(parts[1]), let g = Float(parts[2]), let b = Float(parts[3]) {
                    dMinR = r; dMinG = g; dMinB = b
                }
            } else if upper.hasPrefix("DOMAIN_MAX") {
                let parts = splitWhitespace(s)
                if parts.count >= 4,
                   let r = Float(parts[1]), let g = Float(parts[2]), let b = Float(parts[3]) {
                    dMaxR = r; dMaxG = g; dMaxB = b
                }
            } else if upper.hasPrefix("LUT_3D_INPUT_RANGE") || upper.hasPrefix("LUT_1D") {
                return
            } else {
                let parts = splitWhitespace(s)
                if parts.count >= 3,
                   let r = Float(parts[0]), let g = Float(parts[1]), let b = Float(parts[2]) {
                    if nodes != nil {
                        if nodeFloatCount + 3 <= nodes!.count {
                            nodes![nodeFloatCount] = r * 255.0
                            nodes![nodeFloatCount + 1] = g * 255.0
                            nodes![nodeFloatCount + 2] = b * 255.0
                        }
                        nodeFloatCount += 3
                    } else {
                        temp.append(r * 255.0)
                        temp.append(g * 255.0)
                        temp.append(b * 255.0)
                    }
                }
            }
        }

        if let err = parseError { throw err }

        if size < 2 {
            if is1DOnly { throw CodecError.unsupported1D }
            throw CodecError.invalidCubeHeader("Missing LUT_3D_SIZE header.")
        }

        let expectedNodes = size * size * size
        let expectedFloats = expectedNodes * 3
        var finalNodes = nodes ?? [Float](repeating: 0, count: expectedFloats)
        if !temp.isEmpty && nodeFloatCount == 0 {
            guard temp.count == expectedFloats else {
                throw CodecError.nodeCountMismatch(expected: expectedNodes, actual: temp.count / 3)
            }
            finalNodes = temp
            nodeFloatCount = expectedFloats
        }
        guard nodeFloatCount == expectedFloats else {
            throw CodecError.nodeCountMismatch(expected: expectedNodes, actual: nodeFloatCount / 3)
        }

        let eps: Float = 1e-5
        if abs(dMinR) > eps || abs(dMinG) > eps || abs(dMinB) > eps ||
            abs(dMaxR - 1.0) > eps || abs(dMaxG - 1.0) > eps || abs(dMaxB - 1.0) > eps {
            throw CodecError.unsupportedDomain(
                "Unsupported DOMAIN (\(dMinR),\(dMinG),\(dMinB))..(\(dMaxR),\(dMaxG),\(dMaxB)); must be 0..1."
            )
        }

        return Cube3D(title: title, size: size, nodesRgb255: finalNodes)
    }

    // MARK: - Compiler & blender

    /// Compiles a parsed `Cube3D` into a 19,712-byte native NX500 CrCbY slot table.
    /// Matches `:core` `NxLutCodec.compileCubeToNativeSlot` bit-for-bit.
    static func compileCubeToNativeSlot(_ cube: Cube3D) -> Data {
        let n = cube.size
        let nMinus1 = Double(n - 1)
        var out = [UInt8](repeating: 0, count: slotBytes)

        cube.nodesRgb255.withUnsafeBufferPointer { nodes in
            var offset = 0
            for yi in 0..<gridSize {
                let yVal = Double(grid[yi])
                for bi in 0..<gridSize {
                    let cbShift = Double(grid[bi]) - 128.0
                    for ri in 0..<gridSize {
                        let crShift = Double(grid[ri]) - 128.0

                        // Unclamped BT.601 YCbCr -> RGB for linear boundary extrapolation
                        let rf = yVal + 1.402 * crShift
                        let gf = yVal - 0.714136 * crShift - 0.344136 * cbShift
                        let bf = yVal + 1.772 * cbShift

                        let posR = rf * nMinus1 / 255.0
                        let posG = gf * nMinus1 / 255.0
                        let posB = bf * nMinus1 / 255.0

                        let ir = max(0, min(n - 2, Int(floor(posR))))
                        let ig = max(0, min(n - 2, Int(floor(posG))))
                        let ib = max(0, min(n - 2, Int(floor(posB))))

                        let fr = posR - Double(ir)
                        let fg = posG - Double(ig)
                        let fb = posB - Double(ib)

                        var outR = 0.0
                        var outG = 0.0
                        var outB = 0.0

                        for dz in 0...1 {
                            let wz = dz == 1 ? fb : 1.0 - fb
                            let zBase = (ib + dz) * n
                            for dy in 0...1 {
                                let wyz = wz * (dy == 1 ? fg : 1.0 - fg)
                                let yzBase = (zBase + ig + dy) * n
                                for dx in 0...1 {
                                    let w = wyz * (dx == 1 ? fr : 1.0 - fr)
                                    let idx = (yzBase + ir + dx) * 3
                                    outR += w * Double(nodes[idx])
                                    outG += w * Double(nodes[idx + 1])
                                    outB += w * Double(nodes[idx + 2])
                                }
                            }
                        }

                        let crOut = clamp255(128.0 + 0.5 * outR - 0.418688 * outG - 0.081312 * outB)
                        let cbOut = clamp255(128.0 - 0.168736 * outR - 0.331264 * outG + 0.5 * outB)
                        let yOut = clamp255(0.299 * outR + 0.587 * outG + 0.114 * outB)

                        out[offset] = UInt8(max(0, min(255, Int(crOut + 0.5))))
                        out[offset + 1] = UInt8(max(0, min(255, Int(cbOut + 0.5))))
                        out[offset + 2] = UInt8(max(0, min(255, Int(yOut + 0.5))))
                        out[offset + 3] = 0
                        offset += 4
                    }
                }
            }
        }

        writeSlotTail(&out)
        return Data(out)
    }

    /// Per-node linear blend of two native CrCbY tables:
    /// `result = (1 - pct/100) * base + (pct/100) * target`.
    static func blendSlots(_ baseSlot: Data, _ targetSlot: Data, strengthPercent: Int) -> Data {
        guard baseSlot.count >= tableBytes, targetSlot.count >= tableBytes else {
            return targetSlot
        }
        let pct = max(0, min(100, strengthPercent))
        var dst = [UInt8](repeating: 0, count: slotBytes)

        if pct == 0 {
            baseSlot.copyBytes(to: &dst, count: tableBytes)
            writeSlotTail(&dst)
            return Data(dst)
        }
        if pct == 100 {
            targetSlot.copyBytes(to: &dst, count: tableBytes)
            writeSlotTail(&dst)
            return Data(dst)
        }

        let inv = 100 - pct
        baseSlot.withUnsafeBytes { baseRaw in
            targetSlot.withUnsafeBytes { targetRaw in
                let bp = baseRaw.bindMemory(to: UInt8.self)
                let tp = targetRaw.bindMemory(to: UInt8.self)
                var i = 0
                while i < tableBytes {
                    dst[i] = UInt8((Int(bp[i]) * inv + Int(tp[i]) * pct + 50) / 100)
                    dst[i + 1] = UInt8((Int(bp[i + 1]) * inv + Int(tp[i + 1]) * pct + 50) / 100)
                    dst[i + 2] = UInt8((Int(bp[i + 2]) * inv + Int(tp[i + 2]) * pct + 50) / 100)
                    dst[i + 3] = 0
                    i += 4
                }
            }
        }
        writeSlotTail(&dst)
        return Data(dst)
    }

    // MARK: - Software preview renderer

    /// Decodes & downscales a `UIImage` (preserving orientation) into an RGBA8 buffer capped at `maxDim`.
    static func preparePreviewSource(
        _ image: UIImage,
        label: String,
        isBuiltInSample: Bool = false,
        maxDim: Int = defaultMaxPreviewDim
    ) -> RgbaBuffer? {
        let srcW = max(1, image.size.width)
        let srcH = max(1, image.size.height)
        let longest = max(srcW, srcH)
        let scale = longest <= CGFloat(maxDim) ? 1.0 : CGFloat(maxDim) / longest
        let dstW = max(1, Int((srcW * scale).rounded()))
        let dstH = max(1, Int((srcH * scale).rounded()))

        let bytesPerRow = dstW * 4
        var pixels = [UInt8](repeating: 255, count: bytesPerRow * dstH)
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let normalized = UIGraphicsImageRenderer(size: CGSize(width: dstW, height: dstH), format: format).image { _ in
            image.draw(in: CGRect(x: 0, y: 0, width: dstW, height: dstH))
        }
        guard let cgImage = normalized.cgImage else { return nil }

        let drawn = pixels.withUnsafeMutableBytes { buf -> Bool in
            guard let base = buf.baseAddress,
                  let ctx = CGContext(
                      data: base,
                      width: dstW,
                      height: dstH,
                      bitsPerComponent: 8,
                      bytesPerRow: bytesPerRow,
                      space: colorSpace,
                      bitmapInfo: bitmapInfo
                  ) else { return false }
            ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: dstW, height: dstH))
            return true
        }
        guard drawn else { return nil }

        // Ensure opaque alpha across all pixels
        var idx = 3
        while idx < pixels.count {
            pixels[idx] = 255
            idx += 4
        }

        return RgbaBuffer(
            width: dstW,
            height: dstH,
            pixels: pixels,
            label: label,
            isBuiltInSample: isBuiltInSample,
            originalImage: normalized
        )
    }

    /// Convenience wrapper applying a native 17³ CrCbY slot table to any `UIImage` (capped at `maxDim`).
    static func applySlotToImage(
        _ image: UIImage,
        slot: Data,
        strengthPercent: Int = 100,
        stockBase: Data? = nil,
        maxDim: Int = defaultMaxPreviewDim
    ) -> UIImage? {
        guard isValidNativeSlot(slot) else { return nil }
        guard let source = preparePreviewSource(image, label: "", maxDim: maxDim) else { return nil }
        return applySlotToBuffer(
            source,
            slot: slot,
            strengthPercent: strengthPercent,
            stockBase: stockBase
        )
    }

    /// Fast zero-redecode preview renderer operating directly on a prepared `RgbaBuffer`.
    static func applySlotToBuffer(
        _ source: RgbaBuffer,
        slot: Data,
        strengthPercent: Int = 100,
        stockBase: Data? = nil
    ) -> UIImage? {
        guard slot.count >= tableBytes else { return nil }
        let pct = max(0, min(100, strengthPercent))
        if pct == 0 && stockBase == nil {
            return source.originalImage
        }

        let hasStock = (stockBase?.count ?? 0) >= tableBytes
        let activeSlotData: Data
        if let stock = stockBase, hasStock, pct < 100 {
            activeSlotData = blendSlots(stock, slot, strengthPercent: pct)
        } else {
            activeSlotData = slot
        }

        let blendInOutput = (!hasStock && pct < 100)
        let alpha = Float(pct) / 100.0
        let invAlpha = 1.0 - alpha

        let inv16: Float = 1.0 / 16.0
        let inv15: Float = 1.0 / 15.0
        let strideY = 17 * 17 * 4
        let strideCb = 17 * 4
        let byteCount = source.pixels.count
        var dst = [UInt8](repeating: 255, count: byteCount)

        source.pixels.withUnsafeBufferPointer { srcPtr in
            dst.withUnsafeMutableBufferPointer { dstPtr in
                activeSlotData.withUnsafeBytes { slotRaw in
                    let sp = slotRaw.bindMemory(to: UInt8.self)
                    var i = 0
                    while i < byteCount {
                        let rIn = Float(srcPtr[i])
                        let gIn = Float(srcPtr[i + 1])
                        let bIn = Float(srcPtr[i + 2])

                        // RGB -> BT.601 full-range Cr, Cb, Y
                        var cr = 128.0 + 0.5 * rIn - 0.418688 * gIn - 0.081312 * bIn
                        var cb = 128.0 - 0.168736 * rIn - 0.331264 * gIn + 0.5 * bIn
                        var y = 0.299 * rIn + 0.587 * gIn + 0.114 * bIn

                        if cr < 0 { cr = 0 } else if cr > 255 { cr = 255 }
                        if cb < 0 { cb = 0 } else if cb > 255 { cb = 255 }
                        if y < 0 { y = 0 } else if y > 255 { y = 255 }

                        let ci: Int
                        let cf: Float
                        if cr >= 240 {
                            ci = 15
                            cf = (cr - 240) * inv15
                        } else {
                            ci = Int(cr * inv16)
                            cf = (cr - Float(ci << 4)) * inv16
                        }

                        let bi: Int
                        let bf: Float
                        if cb >= 240 {
                            bi = 15
                            bf = (cb - 240) * inv15
                        } else {
                            bi = Int(cb * inv16)
                            bf = (cb - Float(bi << 4)) * inv16
                        }

                        let yi: Int
                        let yf: Float
                        if y >= 240 {
                            yi = 15
                            yf = (y - 240) * inv15
                        } else {
                            yi = Int(y * inv16)
                            yf = (y - Float(yi << 4)) * inv16
                        }

                        let icf = 1.0 - cf
                        let ibf = 1.0 - bf
                        let iyf = 1.0 - yf

                        let w00 = icf * ibf
                        let w10 = cf * ibf
                        let w01 = icf * bf
                        let w11 = cf * bf

                        let w000 = w00 * iyf; let w100 = w10 * iyf; let w010 = w01 * iyf; let w110 = w11 * iyf
                        let w001 = w00 * yf;  let w101 = w10 * yf;  let w011 = w01 * yf;  let w111 = w11 * yf

                        let o000 = yi * strideY + bi * strideCb + (ci << 2)
                        let o100 = o000 + 4
                        let o010 = o000 + strideCb
                        let o110 = o010 + 4
                        let o001 = o000 + strideY
                        let o101 = o001 + 4
                        let o011 = o001 + strideCb
                        let o111 = o011 + 4

                        let crOut =
                            Float(sp[o000]) * w000 + Float(sp[o100]) * w100 +
                            Float(sp[o010]) * w010 + Float(sp[o110]) * w110 +
                            Float(sp[o001]) * w001 + Float(sp[o101]) * w101 +
                            Float(sp[o011]) * w011 + Float(sp[o111]) * w111

                        let cbOut =
                            Float(sp[o000 + 1]) * w000 + Float(sp[o100 + 1]) * w100 +
                            Float(sp[o010 + 1]) * w010 + Float(sp[o110 + 1]) * w110 +
                            Float(sp[o001 + 1]) * w001 + Float(sp[o101 + 1]) * w101 +
                            Float(sp[o011 + 1]) * w011 + Float(sp[o111 + 1]) * w111

                        let yOut =
                            Float(sp[o000 + 2]) * w000 + Float(sp[o100 + 2]) * w100 +
                            Float(sp[o010 + 2]) * w010 + Float(sp[o110 + 2]) * w110 +
                            Float(sp[o001 + 2]) * w001 + Float(sp[o101 + 2]) * w101 +
                            Float(sp[o011 + 2]) * w011 + Float(sp[o111 + 2]) * w111

                        let crS = crOut - 128.0
                        let cbS = cbOut - 128.0
                        var rOut = yOut + 1.402 * crS
                        var gOut = yOut - 0.714136 * crS - 0.344136 * cbS
                        var bOut = yOut + 1.772 * cbS

                        if rOut < 0 { rOut = 0 } else if rOut > 255 { rOut = 255 }
                        if gOut < 0 { gOut = 0 } else if gOut > 255 { gOut = 255 }
                        if bOut < 0 { bOut = 0 } else if bOut > 255 { bOut = 255 }

                        if blendInOutput {
                            rOut = rIn * invAlpha + rOut * alpha
                            gOut = gIn * invAlpha + gOut * alpha
                            bOut = bIn * invAlpha + bOut * alpha
                        }

                        dstPtr[i] = UInt8(max(0, min(255, Int(rOut + 0.5))))
                        dstPtr[i + 1] = UInt8(max(0, min(255, Int(gOut + 0.5))))
                        dstPtr[i + 2] = UInt8(max(0, min(255, Int(bOut + 0.5))))
                        dstPtr[i + 3] = 255
                        i += 4
                    }
                }
            }
        }

        return makeImage(fromRgba: dst, width: source.width, height: source.height)
    }

    // MARK: - Built-in procedural sample photo

    /// Generates a crisp built-in golden-hour sample photo with sky gradient, sun glow,
    /// mountain ridge, foliage, skin-tone lighting sphere, neutral sphere, gray ramp, and ColorChecker patches.
    static func createSampleChart(width: Int = 640, height: Int = 400) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let w = CGFloat(width)
        let h = CGFloat(height)
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()

        return UIGraphicsImageRenderer(size: CGSize(width: w, height: h), format: format).image { rendererCtx in
            let ctx = rendererCtx.cgContext
            ctx.setAllowsAntialiasing(true)
            ctx.setShouldAntialias(true)

            func rgb(_ r: CGFloat, _ g: CGFloat, _ b: CGFloat, _ a: CGFloat = 1.0) -> CGColor {
                UIColor(red: r / 255.0, green: g / 255.0, blue: b / 255.0, alpha: a).cgColor
            }

            // 1) Sky gradient (deep blue zenith -> soft azure -> golden-hour horizon)
            if let skyGrad = CGGradient(
                colorsSpace: colorSpace,
                colors: [
                    rgb(32, 76, 138),
                    rgb(88, 146, 200),
                    rgb(228, 180, 142),
                    rgb(248, 206, 152)
                ] as CFArray,
                locations: [0.0, 0.42, 0.78, 1.0]
            ) {
                ctx.saveGState()
                ctx.clip(to: CGRect(x: 0, y: 0, width: w, height: (h * 0.66).rounded()))
                ctx.drawLinearGradient(
                    skyGrad,
                    start: CGPoint(x: 0, y: 0),
                    end: CGPoint(x: 0, y: h * 0.60),
                    options: [.drawsAfterEndLocation]
                )
                ctx.restoreGState()
            }

            // 2) Warm sun glow
            let sunCenter = CGPoint(x: w * 0.73, y: h * 0.34)
            let sunRadius = w * 0.30
            if let sunGrad = CGGradient(
                colorsSpace: colorSpace,
                colors: [
                    rgb(255, 246, 218, 0.96),
                    rgb(252, 196, 126, 0.57),
                    rgb(240, 158, 96, 0.0)
                ] as CFArray,
                locations: [0.0, 0.35, 1.0]
            ) {
                ctx.drawRadialGradient(
                    sunGrad,
                    startCenter: sunCenter,
                    startRadius: 0,
                    endCenter: sunCenter,
                    endRadius: sunRadius,
                    options: []
                )
            }

            // 3) Distant blue-green mountain ridge
            let ridge1 = CGMutablePath()
            ridge1.move(to: CGPoint(x: 0, y: h * 0.56))
            ridge1.addQuadCurve(to: CGPoint(x: w * 0.48, y: h * 0.52), control: CGPoint(x: w * 0.22, y: h * 0.38))
            ridge1.addQuadCurve(to: CGPoint(x: w, y: h * 0.55), control: CGPoint(x: w * 0.76, y: h * 0.42))
            ridge1.addLine(to: CGPoint(x: w, y: h))
            ridge1.addLine(to: CGPoint(x: 0, y: h))
            ridge1.closeSubpath()
            if let r1Grad = CGGradient(
                colorsSpace: colorSpace,
                colors: [rgb(66, 96, 124), rgb(38, 62, 84)] as CFArray,
                locations: [0.0, 1.0]
            ) {
                ctx.saveGState()
                ctx.addPath(ridge1)
                ctx.clip()
                ctx.drawLinearGradient(
                    r1Grad,
                    start: CGPoint(x: 0, y: h * 0.40),
                    end: CGPoint(x: 0, y: h * 0.72),
                    options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
                )
                ctx.restoreGState()
            }

            // 4) Midground lush foliage hill
            let ridge2 = CGMutablePath()
            ridge2.move(to: CGPoint(x: 0, y: h * 0.63))
            ridge2.addQuadCurve(to: CGPoint(x: w * 0.56, y: h * 0.65), control: CGPoint(x: w * 0.28, y: h * 0.53))
            ridge2.addQuadCurve(to: CGPoint(x: w, y: h * 0.60), control: CGPoint(x: w * 0.80, y: h * 0.72))
            ridge2.addLine(to: CGPoint(x: w, y: h))
            ridge2.addLine(to: CGPoint(x: 0, y: h))
            ridge2.closeSubpath()
            if let r2Grad = CGGradient(
                colorsSpace: colorSpace,
                colors: [rgb(72, 124, 70), rgb(28, 56, 36)] as CFArray,
                locations: [0.0, 1.0]
            ) {
                ctx.saveGState()
                ctx.addPath(ridge2)
                ctx.clip()
                ctx.drawLinearGradient(
                    r2Grad,
                    start: CGPoint(x: 0, y: h * 0.54),
                    end: CGPoint(x: 0, y: h * 0.88),
                    options: [.drawsBeforeStartLocation, .drawsAfterEndLocation]
                )
                ctx.restoreGState()
            }

            // 5) Foreground warm sunlit foliage clusters
            let clusters: [(CGFloat, CGFloat, CGFloat, CGFloat, CGFloat)] = [
                (0.08, 0.72, 52, 108, 54),
                (0.14, 0.76, 84, 138, 64),
                (0.84, 0.70, 62, 118, 58),
                (0.92, 0.75, 98, 146, 62),
                (0.60, 0.74, 46, 94, 48)
            ]
            for (cx, cy, r, g, b) in clusters {
                let rad = w * 0.085
                let center = CGPoint(x: w * cx, y: h * cy)
                let rect = CGRect(x: center.x - rad, y: center.y - rad, width: rad * 2, height: rad * 2)
                if let fGrad = CGGradient(
                    colorsSpace: colorSpace,
                    colors: [
                        rgb(min(255, r * 1.32), min(255, g * 1.32), min(255, b * 1.32)),
                        rgb(r * 0.68, g * 0.68, b * 0.68)
                    ] as CFArray,
                    locations: [0.0, 1.0]
                ) {
                    ctx.saveGState()
                    ctx.addEllipse(in: rect)
                    ctx.clip()
                    ctx.drawRadialGradient(
                        fGrad,
                        startCenter: CGPoint(x: center.x - rad * 0.25, y: center.y - rad * 0.25),
                        startRadius: 0,
                        endCenter: center,
                        endRadius: rad,
                        options: [.drawsAfterEndLocation]
                    )
                    ctx.restoreGState()
                }
            }

            // 6) Skin-tone portrait lighting sphere
            let spCenter = CGPoint(x: w * 0.28, y: h * 0.56)
            let spR = w * 0.115
            let spRect = CGRect(x: spCenter.x - spR, y: spCenter.y - spR, width: spR * 2, height: spR * 2)
            if let skinGrad = CGGradient(
                colorsSpace: colorSpace,
                colors: [
                    rgb(246, 214, 190),
                    rgb(214, 162, 130),
                    rgb(142, 90, 68),
                    rgb(56, 36, 30)
                ] as CFArray,
                locations: [0.0, 0.42, 0.78, 1.0]
            ) {
                ctx.saveGState()
                ctx.addEllipse(in: spRect)
                ctx.clip()
                ctx.drawRadialGradient(
                    skinGrad,
                    startCenter: CGPoint(x: spCenter.x - spR * 0.28, y: spCenter.y - spR * 0.30),
                    startRadius: 0,
                    endCenter: spCenter,
                    endRadius: spR * 1.15,
                    options: [.drawsAfterEndLocation]
                )
                ctx.restoreGState()
            }

            // 7) Neutral white-balance sphere
            let nsCenter = CGPoint(x: w * 0.46, y: h * 0.62)
            let nsR = w * 0.055
            let nsRect = CGRect(x: nsCenter.x - nsR, y: nsCenter.y - nsR, width: nsR * 2, height: nsR * 2)
            if let nsGrad = CGGradient(
                colorsSpace: colorSpace,
                colors: [
                    rgb(242, 242, 240),
                    rgb(164, 164, 164),
                    rgb(62, 62, 66)
                ] as CFArray,
                locations: [0.0, 0.55, 1.0]
            ) {
                ctx.saveGState()
                ctx.addEllipse(in: nsRect)
                ctx.clip()
                ctx.drawRadialGradient(
                    nsGrad,
                    startCenter: CGPoint(x: nsCenter.x - nsR * 0.30, y: nsCenter.y - nsR * 0.30),
                    startRadius: 0,
                    endCenter: nsCenter,
                    endRadius: nsR * 1.2,
                    options: [.drawsAfterEndLocation]
                )
                ctx.restoreGState()
            }

            // 8) Neutral gray ramp
            let neutralTop = (h * 0.80).rounded()
            let neutralH = (h * 0.065).rounded()
            let grays: [CGFloat] = [16, 48, 84, 120, 156, 192, 224, 246]
            let gw = w / CGFloat(grays.count)
            for (i, v) in grays.enumerated() {
                ctx.setFillColor(rgb(v, v, v))
                ctx.fill(CGRect(x: CGFloat(i) * gw, y: neutralTop, width: gw + 1, height: neutralH))
            }

            // 9) 12-patch ColorChecker strip along bottom edge
            let patchTop = neutralTop + neutralH
            let patchH = h - patchTop
            let patches: [(CGFloat, CGFloat, CGFloat)] = [
                (198, 148, 124), // light skin
                (138, 92, 72),   // dark skin
                (198, 58, 62),   // crimson red
                (232, 122, 54),  // orange
                (230, 186, 52),  // warm yellow
                (74, 152, 82),   // foliage green
                (44, 148, 168),  // teal / cyan
                (54, 96, 174),   // sky blue
                (112, 78, 164),  // violet
                (168, 82, 148),  // magenta
                (186, 166, 134), // sand / warm neutral
                (84, 108, 128)   // slate cool neutral
            ]
            let pw = w / CGFloat(patches.count)
            for (i, p) in patches.enumerated() {
                ctx.setFillColor(rgb(p.0, p.1, p.2))
                ctx.fill(CGRect(x: CGFloat(i) * pw, y: patchTop, width: pw + 1, height: patchH))
            }
        }
    }

    // MARK: - Helpers

    private static func makeImage(fromRgba pixels: [UInt8], width: Int, height: Int) -> UIImage? {
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
        let data = Data(pixels)
        guard let provider = CGDataProvider(data: data as CFData),
              let cgImage = CGImage(
                  width: width,
                  height: height,
                  bitsPerComponent: 8,
                  bitsPerPixel: 32,
                  bytesPerRow: width * 4,
                  space: colorSpace,
                  bitmapInfo: CGBitmapInfo(rawValue: bitmapInfo),
                  provider: provider,
                  decode: nil,
                  shouldInterpolate: true,
                  intent: .defaultIntent
              ) else {
            return nil
        }
        return UIImage(cgImage: cgImage, scale: 1.0, orientation: .up)
    }

    private static func writeSlotTail(_ slot: inout [UInt8]) {
        let last = tableBytes - 4
        for rep in 0..<3 {
            let base = tableBytes + rep * 4
            slot[base] = slot[last]
            slot[base + 1] = slot[last + 1]
            slot[base + 2] = slot[last + 2]
            slot[base + 3] = slot[last + 3]
        }
        for i in (tableBytes + 12)..<slotBytes {
            slot[i] = 0
        }
    }

    private static func clamp255(_ v: Double) -> Double {
        if v < 0 { return 0 }
        if v > 255 { return 255 }
        return v
    }

    private static func splitWhitespace(_ s: String) -> [Substring] {
        s.split(whereSeparator: { $0.isWhitespace })
    }
}

/// Thread-safe pure-Swift LRU cache for downloaded camera `.bin` LUT slots and `_stock_A17.bin`.
final class LutSlotCache: @unchecked Sendable {
    private let maxEntries: Int
    private let lock = NSLock()
    private var entries: [String: Data] = [:]
    private var order: [String] = [] // oldest at index 0, most-recent at end
    private var stockTables: [String: Data] = [:]

    init(maxEntries: Int = 48) {
        self.maxEntries = max(1, maxEntries)
    }

    private func makeKey(ip: String, domain: NxLutClient.Domain, name: String) -> String {
        "\(ip)|\(domain.rawValue)|\(name)"
    }

    func getSlot(ip: String, domain: NxLutClient.Domain, name: String) -> Data? {
        let key = makeKey(ip: ip, domain: domain, name: name)
        lock.lock()
        defer { lock.unlock() }
        guard let value = entries[key] else { return nil }
        if let idx = order.firstIndex(of: key) {
            order.remove(at: idx)
            order.append(key)
        }
        return value
    }

    func putSlot(ip: String, domain: NxLutClient.Domain, name: String, data: Data) {
        guard NxLutCodec.isValidNativeSlot(data) else { return }
        let key = makeKey(ip: ip, domain: domain, name: name)
        lock.lock()
        defer { lock.unlock() }
        if entries[key] != nil {
            if let idx = order.firstIndex(of: key) {
                order.remove(at: idx)
            }
        } else if order.count >= maxEntries, let evicted = order.first {
            order.removeFirst()
            entries.removeValue(forKey: evicted)
        }
        entries[key] = data
        order.append(key)
    }

    func hasSlot(ip: String, domain: NxLutClient.Domain, name: String) -> Bool {
        let key = makeKey(ip: ip, domain: domain, name: name)
        lock.lock()
        defer { lock.unlock() }
        return entries[key] != nil
    }

    func invalidateSlot(ip: String, domain: NxLutClient.Domain, name: String) {
        let key = makeKey(ip: ip, domain: domain, name: name)
        lock.lock()
        defer { lock.unlock() }
        entries.removeValue(forKey: key)
        if let idx = order.firstIndex(of: key) {
            order.remove(at: idx)
        }
    }

    func getStock(ip: String) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return stockTables[ip]
    }

    func putStock(ip: String, data: Data) {
        guard NxLutCodec.isValidNativeSlot(data) else { return }
        lock.lock()
        defer { lock.unlock() }
        stockTables[ip] = data
    }

    func clearForCamera(ip: String) {
        let prefix = "\(ip)|"
        lock.lock()
        defer { lock.unlock() }
        order.removeAll { key in
            if key.hasPrefix(prefix) {
                entries.removeValue(forKey: key)
                return true
            }
            return false
        }
        stockTables.removeValue(forKey: ip)
    }
}

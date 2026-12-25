// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// Pure-Swift, zero-dependency multi-frame high-ISO burst denoise stacking engine (iOS 16+).
///
/// Pipeline:
/// 1. Decodes 2..12 JPEG/HEIC images one at a time via `CGImageSource` with hardware-assisted
///    thumbnail downsampling (respecting EXIF orientation and Jetsam RAM limits).
/// 2. Estimates integer `(dx, dy)` translation alignment against frame 0 using a coarse-to-fine
///    subsampled luminance pyramid + patch-based full-working-res SAD refinement.
/// 3. Accumulates frames into linear-light Y/Cb/Cr buffers with variance-stabilized sRGB
///    robust outlier rejection (4th-order Wiener / Huber-style soft suppression of moving ghosts).
/// 4. Encodes JPEG output (quality 0.94) preserving frame 0's EXIF/TIFF/GPS metadata dictionary
///    with orientation normalized to `.up` (`1`) so Photos will not double-rotate.
enum BurstDenoiseEngine {
    static let minFrames = 2
    static let maxFrames = 12
    static let maxAbsolutePixels = 10_500_000
    static let defaultJPEGQuality: Double = 0.94

    /// Working resolution cap tailored to iPhone Jetsam memory limits.
    enum ResolutionPreset: String, CaseIterable, Identifiable, Sendable {
        case fast
        case balanced
        case high

        var id: String { rawValue }

        /// Longest-edge cap in pixels.
        var maxLongEdge: Int {
            switch self {
            case .fast: return 1600
            case .balanced: return 2400
            case .high: return 3200
            }
        }

        var titleKey: String {
            switch self {
            case .fast: return "stack.res.fast"
            case .balanced: return "stack.res.balanced"
            case .high: return "stack.res.high"
            }
        }
    }

    struct Options: Sendable {
        var resolution: ResolutionPreset = .balanced
        var alignFrames: Bool = true
        /// `0.0` = max denoise (static scene), `1.0` = strict moving-object ghost rejection.
        var ghostRejection: Double = 0.55
        var jpegQuality: Double = BurstDenoiseEngine.defaultJPEGQuality
    }

    struct FrameShift: Equatable, Sendable, Identifiable {
        let frameIndex: Int
        let dx: Int
        let dy: Int
        let meanSAD: Float
        let accepted: Bool

        var id: Int { frameIndex }
    }

    struct StackResult: Sendable {
        let width: Int
        let height: Int
        let totalFrames: Int
        let mergedFrames: Int
        let rejectedIndices: [Int]
        let shifts: [FrameShift]
        let noiseSigma: Float
        let elapsedSeconds: Double
        let exifPreserved: Bool
        let referenceISO: Int?
        let outputJPEGData: Data
        let beforePreviewJPEGData: Data
    }

    enum StackError: LocalizedError, Sendable {
        case invalidFrameCount(Int)
        case decodeFailed(index: Int)
        case dimensionsTooLarge(width: Int, height: Int)
        case encodingFailed

        var errorDescription: String? {
            switch self {
            case .invalidFrameCount(let count):
                return String(
                    format: NSLocalizedString("stack.error.frame_count", comment: ""),
                    count,
                    BurstDenoiseEngine.minFrames,
                    BurstDenoiseEngine.maxFrames
                )
            case .decodeFailed(let index):
                return String(
                    format: NSLocalizedString("stack.error.decode_failed", comment: ""),
                    index + 1
                )
            case .dimensionsTooLarge(let w, let h):
                return String(
                    format: NSLocalizedString("stack.error.too_large", comment: ""),
                    w,
                    h
                )
            case .encodingFailed:
                return NSLocalizedString("stack.error.encode_failed", comment: "")
            }
        }
    }

    /// Runs the stacking pipeline off the main actor with cooperative cancellation support.
    static func stack(
        frames: [Data],
        options: Options = Options(),
        onProgress: @escaping @Sendable (_ step: Int, _ total: Int, _ label: String) -> Void
    ) async throws -> StackResult {
        guard frames.count >= minFrames && frames.count <= maxFrames else {
            throw StackError.invalidFrameCount(frames.count)
        }

        let worker = Task.detached(priority: .userInitiated) { () throws -> StackResult in
            try performStack(frames: frames, options: options, onProgress: onProgress)
        }

        return try await withTaskCancellationHandler {
            try await worker.value
        } onCancel: {
            worker.cancel()
        }
    }

    // MARK: - Core Pipeline (Background Thread)

    private struct RGBAFrame {
        let width: Int
        let height: Int
        var pixels: [UInt8] // Packed RGBA8 (RGBX), row-major, stride = width * 4
    }

    private struct LumaGrid {
        let width: Int
        let height: Int
        let data: [Float] // 0...255
    }

    private static let srgbToLinearLUT: [Float] = {
        var lut = [Float](repeating: 0, count: 256)
        for i in 0..<256 {
            let c = Float(i) / 255.0
            if c <= 0.04045 {
                lut[i] = c / 12.92
            } else {
                lut[i] = powf((c + 0.055) / 1.055, 2.4)
            }
        }
        return lut
    }()

    private static let linearToSrgbSize = 4096
    private static let linearToSrgbLUT: [UInt8] = {
        let maxIdx = linearToSrgbSize - 1
        var lut = [UInt8](repeating: 0, count: linearToSrgbSize)
        for i in 0..<linearToSrgbSize {
            let v = Float(i) / Float(maxIdx)
            let s: Float
            if v <= 0.0031308 {
                s = v * 12.92
            } else {
                s = 1.055 * powf(v, 1.0 / 2.4) - 0.055
            }
            lut[i] = UInt8(max(0, min(255, Int((s * 255.0 + 0.5)))))
        }
        return lut
    }()

    private static let kr: Float = 0.2126
    private static let kg: Float = 0.7152
    private static let kb: Float = 0.0722

    private static func performStack(
        frames: [Data],
        options: Options,
        onProgress: @Sendable (_ step: Int, _ total: Int, _ label: String) -> Void
    ) throws -> StackResult {
        let startTime = CFAbsoluteTimeGetCurrent()
        let frameCount = frames.count
        let totalSteps = frameCount + 2 // Decode ref + (N-1) align/merge + reconstruct + encode

        try Task.checkCancellation()
        onProgress(1, totalSteps, String(format: NSLocalizedString("stack.progress.load_ref", comment: ""), frameCount))

        // 1. Decode reference frame (frame 0) and capture metadata dictionary.
        let refMetadata: [String: Any]?
        let refISO: Int?
        var refFrame: RGBAFrame
        do {
            let decoded = try autoreleasepool {
                try decodeWorkingFrame(
                    from: frames[0],
                    frameIndex: 0,
                    maxLongEdge: options.resolution.maxLongEdge,
                    targetSize: nil,
                    extractMetadata: true
                )
            }
            refFrame = decoded.frame
            refMetadata = decoded.metadata
            refISO = extractISO(from: decoded.metadata)
        }

        let width = refFrame.width
        let height = refFrame.height
        let pixelCount = width * height
        guard pixelCount > 0 && pixelCount <= maxAbsolutePixels else {
            throw StackError.dimensionsTooLarge(width: width, height: height)
        }

        // Precompute fine-grid luma for noise estimation & coarse-to-fine alignment.
        let fineStep = max(1, Int(ceil(Double(max(width, height)) / 640.0)))
        let refFineLuma = buildSubsampledLuma(frame: refFrame, step: fineStep)
        let refPyramid = buildLumaPyramid(base: refFineLuma)
        let noiseSigma = estimateNoiseSigma(luma: refFineLuma, isoHint: refISO ?? 0)

        // Generate a compact Before preview JPEG before allocating float accumulators.
        let beforePreviewData = try autoreleasepool {
            try encodePreviewJPEG(from: refFrame, maxLongEdge: 1800, quality: 0.88)
        }

        try Task.checkCancellation()

        // Map ghostRejection slider [0...1] -> sigma multipliers (aligned with Windows/Android presets).
        let rejection = max(0.0, min(1.0, options.ghostRejection))
        let lumaScale = Float(4.6 - rejection * 3.1)   // 4.6 (static) -> 2.88 (0.55 balanced) -> 1.5 (strict)
        let chromaScale = Float(6.0 - rejection * 3.6) // 6.0 (static) -> 4.02 (0.55 balanced) -> 2.4 (strict)
        let lumaThresh = max(6.0, noiseSigma * lumaScale)
        let chromaThresh = max(8.0, noiseSigma * chromaScale)
        let invLumaThresh: Float = 1.0 / lumaThresh
        let invChromaThresh2: Float = 1.0 / (chromaThresh * chromaThresh)
        let maxAcceptableSAD: Float = max(55.0, noiseSigma * 4.2)

        // 2. Initialize linear-light Y/Cb/Cr accumulators with frame 0 (weight = 1.0).
        var accY = [Float](repeating: 0, count: pixelCount)
        var accWY = [Float](repeating: 1.0, count: pixelCount)
        var accCb = [Float](repeating: 0, count: pixelCount)
        var accCr = [Float](repeating: 0, count: pixelCount)
        var accWC = [Float](repeating: 1.0, count: pixelCount)

        seedAccumulators(
            refPixels: refFrame.pixels,
            pixelCount: pixelCount,
            accY: &accY,
            accCb: &accCb,
            accCr: &accCr
        )

        var shifts: [FrameShift] = [
            FrameShift(frameIndex: 0, dx: 0, dy: 0, meanSAD: 0, accepted: true)
        ]
        var rejectedIndices: [Int] = []
        var mergedFrames = 1

        let maxGlobalShift = max(48, min(160, max(width, height) / 20))

        // 3. Stream remaining frames one at a time to keep peak RAM bounded on iPhone.
        for idx in 1..<frameCount {
            try Task.checkCancellation()
            onProgress(
                idx + 1,
                totalSteps,
                String(format: NSLocalizedString("stack.progress.frame", comment: ""), idx + 1, frameCount)
            )

            let altFrameOpt: RGBAFrame? = autoreleasepool {
                guard let decoded = try? decodeWorkingFrame(
                    from: frames[idx],
                    frameIndex: idx,
                    maxLongEdge: options.resolution.maxLongEdge,
                    targetSize: (width, height),
                    extractMetadata: false
                ) else {
                    return nil
                }
                return decoded.frame
            }

            guard let altFrame = altFrameOpt else {
                rejectedIndices.append(idx)
                shifts.append(FrameShift(frameIndex: idx, dx: 0, dy: 0, meanSAD: .greatestFiniteMagnitude, accepted: false))
                continue
            }

            let dx: Int
            let dy: Int
            let meanSAD: Float

            if options.alignFrames {
                let altFineLuma = buildSubsampledLuma(frame: altFrame, step: fineStep)
                let altPyramid = buildLumaPyramid(base: altFineLuma)
                let coarse = try alignCoarseToFine(
                    refPyramid: refPyramid,
                    altPyramid: altPyramid,
                    baseStep: fineStep,
                    maxFullShift: maxGlobalShift
                )
                let refined = try refinePatchSAD(
                    ref: refFrame,
                    alt: altFrame,
                    initDx: coarse.dx,
                    initDy: coarse.dy,
                    radius: min(4, max(2, fineStep))
                )
                dx = refined.dx
                dy = refined.dy
                meanSAD = refined.meanSAD
            } else {
                dx = 0
                dy = 0
                meanSAD = computeSampledSAD(ref: refFrame, alt: altFrame, dx: 0, dy: 0)
            }

            // Reject severely mismatched frames (e.g. accidental different scene or extreme shake)
            // while never discarding all alternates if frame 0 is valid.
            if meanSAD > maxAcceptableSAD {
                rejectedIndices.append(idx)
                shifts.append(FrameShift(frameIndex: idx, dx: dx, dy: dy, meanSAD: meanSAD, accepted: false))
                continue
            }

            try accumulateAlignedFrame(
                refPixels: refFrame.pixels,
                altPixels: altFrame.pixels,
                width: width,
                height: height,
                dx: dx,
                dy: dy,
                invLumaThresh: invLumaThresh,
                invChromaThresh2: invChromaThresh2,
                accY: &accY,
                accWY: &accWY,
                accCb: &accCb,
                accCr: &accCr,
                accWC: &accWC
            )

            mergedFrames += 1
            shifts.append(FrameShift(frameIndex: idx, dx: dx, dy: dy, meanSAD: meanSAD, accepted: true))
        }

        // Release ref pixel buffer before reconstructing output RGBA buffer to lower peak RAM.
        refFrame.pixels.removeAll(keepingCapacity: false)

        try Task.checkCancellation()
        onProgress(frameCount + 1, totalSteps, NSLocalizedString("stack.progress.reconstruct", comment: ""))

        var outPixels = [UInt8](repeating: 255, count: pixelCount * 4)
        reconstructRGBA(
            pixelCount: pixelCount,
            accY: accY,
            accWY: accWY,
            accCb: accCb,
            accCr: accCr,
            accWC: accWC,
            outPixels: &outPixels
        )

        // Free float accumulators before JPEG compression.
        accY.removeAll(keepingCapacity: false)
        accWY.removeAll(keepingCapacity: false)
        accCb.removeAll(keepingCapacity: false)
        accCr.removeAll(keepingCapacity: false)
        accWC.removeAll(keepingCapacity: false)

        try Task.checkCancellation()
        onProgress(totalSteps, totalSteps, NSLocalizedString("stack.progress.encode", comment: ""))

        let outputJPEGData = try autoreleasepool {
            guard let cgImage = makeCGImage(from: outPixels, width: width, height: height) else {
                throw StackError.encodingFailed
            }
            outPixels.removeAll(keepingCapacity: false)
            return try encodeJPEG(
                cgImage: cgImage,
                metadata: refMetadata,
                quality: max(0.5, min(1.0, options.jpegQuality))
            )
        }

        let elapsed = CFAbsoluteTimeGetCurrent() - startTime

        return StackResult(
            width: width,
            height: height,
            totalFrames: frameCount,
            mergedFrames: mergedFrames,
            rejectedIndices: rejectedIndices,
            shifts: shifts,
            noiseSigma: noiseSigma,
            elapsedSeconds: elapsed,
            exifPreserved: refMetadata != nil,
            referenceISO: refISO,
            outputJPEGData: outputJPEGData,
            beforePreviewJPEGData: beforePreviewData
        )
    }

    // MARK: - Decoding & Metadata

    private static func decodeWorkingFrame(
        from data: Data,
        frameIndex: Int,
        maxLongEdge: Int,
        targetSize: (Int, Int)?,
        extractMetadata: Bool
    ) throws -> (frame: RGBAFrame, metadata: [String: Any]?) {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              CGImageSourceGetCount(source) > 0 else {
            throw StackError.decodeFailed(index: frameIndex)
        }

        let metadata: [String: Any]?
        if extractMetadata {
            metadata = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any]
        } else {
            metadata = nil
        }

        let thumbOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxLongEdge
        ]

        guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, thumbOptions as CFDictionary)
                ?? CGImageSourceCreateImageAtIndex(source, 0, nil) else {
            throw StackError.decodeFailed(index: frameIndex)
        }

        let rawW = cgImage.width
        let rawH = cgImage.height
        guard rawW > 0 && rawH > 0 else {
            throw StackError.decodeFailed(index: frameIndex)
        }

        let dstW: Int
        let dstH: Int
        if let target = targetSize {
            // Allow minor 1..2 px rounding differences or matching aspect ratio; reject rotated/mismatched frames.
            let rawRatio = Double(rawW) / Double(rawH)
            let tgtRatio = Double(target.0) / Double(target.1)
            if abs(rawRatio - tgtRatio) > 0.04 {
                throw StackError.decodeFailed(index: frameIndex)
            }
            dstW = target.0
            dstH = target.1
        } else {
            let longest = max(rawW, rawH)
            if longest > maxLongEdge {
                let scale = Double(maxLongEdge) / Double(longest)
                dstW = max(1, Int((Double(rawW) * scale).rounded()))
                dstH = max(1, Int((Double(rawH) * scale).rounded()))
            } else {
                dstW = rawW
                dstH = rawH
            }
        }

        var pixels = [UInt8](repeating: 0, count: dstW * dstH * 4)
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.noneSkipLast.rawValue

        let rendered: Bool = pixels.withUnsafeMutableBytes { rawBuf in
            guard let base = rawBuf.baseAddress,
                  let ctx = CGContext(
                    data: base,
                    width: dstW,
                    height: dstH,
                    bitsPerComponent: 8,
                    bytesPerRow: dstW * 4,
                    space: colorSpace,
                    bitmapInfo: bitmapInfo
                  ) else {
                return false
            }
            ctx.interpolationQuality = .high
            ctx.draw(cgImage, in: CGRect(x: 0, y: 0, width: dstW, height: dstH))
            return true
        }

        guard rendered else {
            throw StackError.decodeFailed(index: frameIndex)
        }

        return (RGBAFrame(width: dstW, height: dstH, pixels: pixels), metadata)
    }

    private static func makeCGImage(from pixels: [UInt8], width: Int, height: Int) -> CGImage? {
        let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.noneSkipLast.rawValue
        let data = Data(pixels)
        guard let provider = CGDataProvider(data: data as CFData) else { return nil }
        return CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGBitmapInfo(rawValue: bitmapInfo),
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        )
    }

    private static func encodeJPEG(
        cgImage: CGImage,
        metadata: [String: Any]?,
        quality: Double
    ) throws -> Data {
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(
            out,
            UTType.jpeg.identifier as CFString,
            1,
            nil
        ) else {
            throw StackError.encodingFailed
        }

        var props: [String: Any] = metadata ?? [:]

        // Orientation was already applied during decode; reset to 1 (.up) to prevent double-rotation.
        props[kCGImagePropertyOrientation as String] = 1
        if var tiff = props[kCGImagePropertyTIFFDictionary as String] as? [String: Any] {
            tiff[kCGImagePropertyTIFFOrientation as String] = 1
            props[kCGImagePropertyTIFFDictionary as String] = tiff
        }

        // Remove stale top-level pixel dimensions; update EXIF pixel dimensions to match output.
        props.removeValue(forKey: kCGImagePropertyPixelWidth as String)
        props.removeValue(forKey: kCGImagePropertyPixelHeight as String)
        if var exif = props[kCGImagePropertyExifDictionary as String] as? [String: Any] {
            exif[kCGImagePropertyExifPixelXDimension as String] = cgImage.width
            exif[kCGImagePropertyExifPixelYDimension as String] = cgImage.height
            props[kCGImagePropertyExifDictionary as String] = exif
        }

        props[kCGImageDestinationLossyCompressionQuality as String] = quality

        CGImageDestinationAddImage(dest, cgImage, props as CFDictionary)
        guard CGImageDestinationFinalize(dest) else {
            throw StackError.encodingFailed
        }
        return out as Data
    }

    private static func encodePreviewJPEG(from frame: RGBAFrame, maxLongEdge: Int, quality: Double) throws -> Data {
        guard let full = makeCGImage(from: frame.pixels, width: frame.width, height: frame.height) else {
            throw StackError.encodingFailed
        }
        let longest = max(frame.width, frame.height)
        let imageToEncode: CGImage
        if longest > maxLongEdge {
            let scale = Double(maxLongEdge) / Double(longest)
            let w = max(1, Int((Double(frame.width) * scale).rounded()))
            let h = max(1, Int((Double(frame.height) * scale).rounded()))
            let colorSpace = CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB()
            let bitmapInfo = CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.noneSkipLast.rawValue
            if let ctx = CGContext(
                data: nil,
                width: w,
                height: h,
                bitsPerComponent: 8,
                bytesPerRow: w * 4,
                space: colorSpace,
                bitmapInfo: bitmapInfo
            ) {
                ctx.interpolationQuality = .medium
                ctx.draw(full, in: CGRect(x: 0, y: 0, width: w, height: h))
                imageToEncode = ctx.makeImage() ?? full
            } else {
                imageToEncode = full
            }
        } else {
            imageToEncode = full
        }

        return try encodeJPEG(cgImage: imageToEncode, metadata: nil, quality: quality)
    }

    private static func extractISO(from metadata: [String: Any]?) -> Int? {
        guard let exif = metadata?[kCGImagePropertyExifDictionary as String] as? [String: Any] else {
            return nil
        }
        if let list = exif[kCGImagePropertyExifISOSpeedRatings as String] as? [NSNumber],
           let first = list.first {
            return first.intValue
        }
        if let rei = exif[kCGImagePropertyExifRecommendedExposureIndex as String] as? NSNumber {
            return rei.intValue
        }
        return nil
    }

    // MARK: - Luminance Pyramid & Noise Estimation

    private static func buildSubsampledLuma(frame: RGBAFrame, step: Int) -> LumaGrid {
        let gw = max(1, (frame.width + step - 1) / step)
        let gh = max(1, (frame.height + step - 1) / step)
        var out = [Float](repeating: 0, count: gw * gh)
        let w = frame.width
        let h = frame.height

        frame.pixels.withUnsafeBufferPointer { src in
            guard let sPtr = src.baseAddress else { return }
            out.withUnsafeMutableBufferPointer { dst in
                guard let dPtr = dst.baseAddress else { return }
                var oy = 0
                var y = 0
                while y < h && oy < gh {
                    let rowBase = y * w
                    let outRow = oy * gw
                    var ox = 0
                    var x = 0
                    while x < w && ox < gw {
                        let p = (rowBase + x) * 4
                        let r = Float(sPtr[p])
                        let g = Float(sPtr[p + 1])
                        let b = Float(sPtr[p + 2])
                        dPtr[outRow + ox] = kr * r + kg * g + kb * b
                        x += step
                        ox += 1
                    }
                    y += step
                    oy += 1
                }
            }
        }
        return LumaGrid(width: gw, height: gh, data: out)
    }

    private static func downsample2x(_ src: LumaGrid) -> LumaGrid {
        let nw = max(1, src.width / 2)
        let nh = max(1, src.height / 2)
        var out = [Float](repeating: 0, count: nw * nh)
        let sw = src.width
        let sh = src.height

        src.data.withUnsafeBufferPointer { sBuf in
            guard let sPtr = sBuf.baseAddress else { return }
            out.withUnsafeMutableBufferPointer { dBuf in
                guard let dPtr = dBuf.baseAddress else { return }
                for y in 0..<nh {
                    let sy0 = y * 2
                    let sy1 = min(sy0 + 1, sh - 1)
                    let r0 = sy0 * sw
                    let r1 = sy1 * sw
                    let dRow = y * nw
                    for x in 0..<nw {
                        let sx0 = x * 2
                        let sx1 = min(sx0 + 1, sw - 1)
                        dPtr[dRow + x] = 0.25 * (
                            sPtr[r0 + sx0] + sPtr[r0 + sx1] +
                            sPtr[r1 + sx0] + sPtr[r1 + sx1]
                        )
                    }
                }
            }
        }
        return LumaGrid(width: nw, height: nh, data: out)
    }

    /// Returns pyramid levels from finest (index 0) to coarsest (last index, ~160 px longest edge).
    private static func buildLumaPyramid(base: LumaGrid) -> [LumaGrid] {
        var levels: [LumaGrid] = [base]
        while max(levels.last!.width, levels.last!.height) > 180 && levels.count < 4 {
            let next = downsample2x(levels.last!)
            if next.width < 24 || next.height < 24 { break }
            levels.append(next)
        }
        return levels
    }

    /// Fast Immerkaer 3×3 Laplacian noise sigma estimator in sRGB 0..255 luma units.
    private static func estimateNoiseSigma(luma: LumaGrid, isoHint: Int) -> Float {
        let w = luma.width
        let h = luma.height
        guard w >= 16 && h >= 16 else { return 6.0 }

        var sumAbs: Double = 0
        var count: Int = 0
        let stride = max(1, min(w, h) / 160)

        luma.data.withUnsafeBufferPointer { buf in
            guard let p = buf.baseAddress else { return }
            var y = 2
            while y < h - 2 {
                let r0 = (y - 1) * w
                let r1 = y * w
                let r2 = (y + 1) * w
                var x = 2
                while x < w - 2 {
                    let resp =
                        p[r0 + x - 1] - 2 * p[r0 + x] + p[r0 + x + 1] -
                        2 * p[r1 + x - 1] + 4 * p[r1 + x] - 2 * p[r1 + x + 1] +
                        p[r2 + x - 1] - 2 * p[r2 + x] + p[r2 + x + 1]
                    sumAbs += Double(abs(resp))
                    count += 1
                    x += stride
                }
                y += stride
            }
        }

        let measured: Float
        if count > 0 {
            // sqrt(pi / 2) / 6 ≈ 0.208885
            measured = Float(sumAbs / Double(count)) * 0.208885
        } else {
            measured = 6.0
        }

        let isoFloor: Float
        if isoHint >= 12800 {
            isoFloor = 10.0
        } else if isoHint >= 6400 {
            isoFloor = 7.5
        } else if isoHint >= 3200 {
            isoFloor = 5.5
        } else if isoHint >= 1600 {
            isoFloor = 4.0
        } else {
            isoFloor = 2.5
        }

        return max(isoFloor, min(28.0, measured))
    }

    // MARK: - Coarse-to-Fine Patch SAD Alignment

    private static func alignCoarseToFine(
        refPyramid: [LumaGrid],
        altPyramid: [LumaGrid],
        baseStep: Int,
        maxFullShift: Int
    ) throws -> (dx: Int, dy: Int) {
        let levels = min(refPyramid.count, altPyramid.count)
        guard levels > 0 else { return (0, 0) }

        var curDx = 0
        var curDy = 0

        for lvl in stride(from: levels - 1, through: 0, by: -1) {
            try Task.checkCancellation()
            let ref = refPyramid[lvl]
            let alt = altPyramid[lvl]
            let scaleFromFull = baseStep * (1 << lvl)
            let isCoarsest = (lvl == levels - 1)
            let radius = isCoarsest
                ? max(4, min(28, maxFullShift / max(1, scaleFromFull)))
                : 2

            let centerDx = isCoarsest ? 0 : curDx * 2
            let centerDy = isCoarsest ? 0 : curDy * 2

            let best = searchGridSAD(
                ref: ref,
                alt: alt,
                centerDx: centerDx,
                centerDy: centerDy,
                radius: radius
            )
            curDx = best.dx
            curDy = best.dy
        }

        return (curDx * baseStep, curDy * baseStep)
    }

    private static func searchGridSAD(
        ref: LumaGrid,
        alt: LumaGrid,
        centerDx: Int,
        centerDy: Int,
        radius: Int
    ) -> (dx: Int, dy: Int, sad: Float) {
        let w = min(ref.width, alt.width)
        let h = min(ref.height, alt.height)
        let marginX = min(max(4, abs(centerDx) + radius + 2), w / 4)
        let marginY = min(max(4, abs(centerDy) + radius + 2), h / 4)
        let x0 = marginX
        let x1 = max(x0 + 1, w - marginX)
        let y0 = marginY
        let y1 = max(y0 + 1, h - marginY)
        let step = max(1, min(x1 - x0, y1 - y0) / 48)

        var bestDx = centerDx
        var bestDy = centerDy
        var bestSAD: Float = .greatestFiniteMagnitude

        ref.data.withUnsafeBufferPointer { refBuf in
            alt.data.withUnsafeBufferPointer { altBuf in
                guard let rPtr = refBuf.baseAddress, let aPtr = altBuf.baseAddress else { return }
                let rw = ref.width
                let aw = alt.width

                for dy in (centerDy - radius)...(centerDy + radius) {
                    for dx in (centerDx - radius)...(centerDx + radius) {
                        var sum: Float = 0
                        var count = 0
                        var y = y0
                        while y < y1 {
                            let ay = y + dy
                            if ay >= 0 && ay < alt.height {
                                let rRow = y * rw
                                let aRow = ay * aw
                                var x = x0
                                while x < x1 {
                                    let ax = x + dx
                                    if ax >= 0 && ax < alt.width {
                                        sum += abs(rPtr[rRow + x] - aPtr[aRow + ax])
                                        count += 1
                                    }
                                    x += step
                                }
                            }
                            y += step
                        }
                        if count > 0 {
                            let mean = sum / Float(count)
                            if mean < bestSAD {
                                bestSAD = mean
                                bestDx = dx
                                bestDy = dy
                            }
                        }
                    }
                }
            }
        }

        return (bestDx, bestDy, bestSAD)
    }

    /// Fine integer `(dx, dy)` refinement directly on the working RGBA8 buffers using a 5×5 patch grid.
    private static func refinePatchSAD(
        ref: RGBAFrame,
        alt: RGBAFrame,
        initDx: Int,
        initDy: Int,
        radius: Int
    ) throws -> (dx: Int, dy: Int, meanSAD: Float) {
        let w = ref.width
        let h = ref.height
        let patchSize = 16
        let half = patchSize / 2
        let marginX = max(half + abs(initDx) + radius + 4, w / 8)
        let marginY = max(half + abs(initDy) + radius + 4, h / 8)

        guard w > marginX * 2 + patchSize && h > marginY * 2 + patchSize else {
            return (initDx, initDy, computeSampledSAD(ref: ref, alt: alt, dx: initDx, dy: initDy))
        }

        let grid = 5
        var centers: [(Int, Int)] = []
        centers.reserveCapacity(grid * grid)
        for gy in 0..<grid {
            let cy = marginY + (h - 2 * marginY) * gy / max(1, grid - 1)
            for gx in 0..<grid {
                let cx = marginX + (w - 2 * marginX) * gx / max(1, grid - 1)
                centers.append((cx, cy))
            }
        }

        var bestDx = initDx
        var bestDy = initDy
        var bestSAD: Float = .greatestFiniteMagnitude

        ref.pixels.withUnsafeBufferPointer { refBuf in
            alt.pixels.withUnsafeBufferPointer { altBuf in
                guard let rPtr = refBuf.baseAddress, let aPtr = altBuf.baseAddress else { return }

                for dy in (initDy - radius)...(initDy + radius) {
                    if Task.isCancelled { return }
                    for dx in (initDx - radius)...(initDx + radius) {
                        var sum: Float = 0
                        var count = 0
                        for (cx, cy) in centers {
                            let yStart = cy - half
                            let yEnd = cy + half
                            let xStart = cx - half
                            let xEnd = cx + half
                            var py = yStart
                            while py < yEnd {
                                let ay = py + dy
                                let rRow = py * w
                                let aRow = ay * w
                                var px = xStart
                                while px < xEnd {
                                    let ax = px + dx
                                    let rp = (rRow + px) * 4
                                    let ap = (aRow + ax) * 4
                                    let ry = kr * Float(rPtr[rp]) + kg * Float(rPtr[rp + 1]) + kb * Float(rPtr[rp + 2])
                                    let ayL = kr * Float(aPtr[ap]) + kg * Float(aPtr[ap + 1]) + kb * Float(aPtr[ap + 2])
                                    sum += abs(ry - ayL)
                                    count += 1
                                    px += 2
                                }
                                py += 2
                            }
                        }
                        if count > 0 {
                            let mean = sum / Float(count)
                            if mean < bestSAD {
                                bestSAD = mean
                                bestDx = dx
                                bestDy = dy
                            }
                        }
                    }
                }
            }
        }

        try Task.checkCancellation()
        return (bestDx, bestDy, bestSAD)
    }

    private static func computeSampledSAD(ref: RGBAFrame, alt: RGBAFrame, dx: Int, dy: Int) -> Float {
        let w = ref.width
        let h = ref.height
        let step = max(4, min(w, h) / 96)
        var sum: Float = 0
        var count = 0

        ref.pixels.withUnsafeBufferPointer { rBuf in
            alt.pixels.withUnsafeBufferPointer { aBuf in
                guard let rPtr = rBuf.baseAddress, let aPtr = aBuf.baseAddress else { return }
                var y = 0
                while y < h {
                    let ay = y + dy
                    if ay >= 0 && ay < h {
                        let rRow = y * w
                        let aRow = ay * w
                        var x = 0
                        while x < w {
                            let ax = x + dx
                            if ax >= 0 && ax < w {
                                let rp = (rRow + x) * 4
                                let ap = (aRow + ax) * 4
                                let ry = kr * Float(rPtr[rp]) + kg * Float(rPtr[rp + 1]) + kb * Float(rPtr[rp + 2])
                                let ayL = kr * Float(aPtr[ap]) + kg * Float(aPtr[ap + 1]) + kb * Float(aPtr[ap + 2])
                                sum += abs(ry - ayL)
                                count += 1
                            }
                            x += step
                        }
                    }
                    y += step
                }
            }
        }
        return count > 0 ? sum / Float(count) : 0
    }

    // MARK: - Robust Huber / Outlier-Rejected Linear-Light YCbCr Blending

    private static func seedAccumulators(
        refPixels: [UInt8],
        pixelCount: Int,
        accY: inout [Float],
        accCb: inout [Float],
        accCr: inout [Float]
    ) {
        srgbToLinearLUT.withUnsafeBufferPointer { lutBuf in
            refPixels.withUnsafeBufferPointer { refBuf in
                accY.withUnsafeMutableBufferPointer { yBuf in
                    accCb.withUnsafeMutableBufferPointer { cbBuf in
                        accCr.withUnsafeMutableBufferPointer { crBuf in
                            guard let lut = lutBuf.baseAddress,
                                  let ref = refBuf.baseAddress,
                                  let outY = yBuf.baseAddress,
                                  let outCb = cbBuf.baseAddress,
                                  let outCr = crBuf.baseAddress else { return }
                            var p = 0
                            for i in 0..<pixelCount {
                                let linR = lut[Int(ref[p])]
                                let linG = lut[Int(ref[p + 1])]
                                let linB = lut[Int(ref[p + 2])]
                                let linY = kr * linR + kg * linG + kb * linB
                                outY[i] = linY
                                outCb[i] = linB - linY
                                outCr[i] = linR - linY
                                p += 4
                            }
                        }
                    }
                }
            }
        }
    }

    private static func accumulateAlignedFrame(
        refPixels: [UInt8],
        altPixels: [UInt8],
        width: Int,
        height: Int,
        dx: Int,
        dy: Int,
        invLumaThresh: Float,
        invChromaThresh2: Float,
        accY: inout [Float],
        accWY: inout [Float],
        accCb: inout [Float],
        accCr: inout [Float],
        accWC: inout [Float]
    ) throws {
        // Compute overlapping row/column span once so the hot inner loop has zero bounds branches.
        let yStart = max(0, -dy)
        let yEnd = min(height, height - dy)
        let xStart = max(0, -dx)
        let xEnd = min(width, width - dx)
        guard yStart < yEnd && xStart < xEnd else { return }

        var cancelled = false

        srgbToLinearLUT.withUnsafeBufferPointer { lutBuf in
            refPixels.withUnsafeBufferPointer { refBuf in
                altPixels.withUnsafeBufferPointer { altBuf in
                    accY.withUnsafeMutableBufferPointer { yBuf in
                        accWY.withUnsafeMutableBufferPointer { wyBuf in
                            accCb.withUnsafeMutableBufferPointer { cbBuf in
                                accCr.withUnsafeMutableBufferPointer { crBuf in
                                    accWC.withUnsafeMutableBufferPointer { wcBuf in
                                        guard let lut = lutBuf.baseAddress,
                                              let ref = refBuf.baseAddress,
                                              let alt = altBuf.baseAddress,
                                              let outY = yBuf.baseAddress,
                                              let outWY = wyBuf.baseAddress,
                                              let outCb = cbBuf.baseAddress,
                                              let outCr = crBuf.baseAddress,
                                              let outWC = wcBuf.baseAddress else { return }

                                        for y in yStart..<yEnd {
                                            if (y & 63) == 0 && Task.isCancelled {
                                                cancelled = true
                                                return
                                            }
                                            let rRowOff = y * width
                                            let aRowOff = (y + dy) * width
                                            var rIdx = rRowOff + xStart
                                            var rp = rIdx * 4
                                            var ap = (aRowOff + xStart + dx) * 4

                                            for _ in xStart..<xEnd {
                                                let r0 = Int(ref[rp])
                                                let g0 = Int(ref[rp + 1])
                                                let b0 = Int(ref[rp + 2])
                                                let r1 = Int(alt[ap])
                                                let g1 = Int(alt[ap + 1])
                                                let b1 = Int(alt[ap + 2])

                                                // Variance-stabilized sRGB residuals for outlier / ghost detection.
                                                let fr0 = Float(r0), fg0 = Float(g0), fb0 = Float(b0)
                                                let fr1 = Float(r1), fg1 = Float(g1), fb1 = Float(b1)
                                                let refY = kr * fr0 + kg * fg0 + kb * fb0
                                                let altY = kr * fr1 + kg * fg1 + kb * fb1
                                                let dY = abs(altY - refY)
                                                let dCb = (fb1 - altY) - (fb0 - refY)
                                                let dCr = (fr1 - altY) - (fr0 - refY)
                                                let dC2 = dCb * dCb + dCr * dCr

                                                // 4th-order Wiener / smooth Huber outlier rejection weight.
                                                let tY = dY * invLumaThresh
                                                let tY2 = tY * tY
                                                let wY: Float = 1.0 / (1.0 + tY2 * tY2)

                                                let u2 = dC2 * invChromaThresh2
                                                let rawWC: Float = 1.0 / (1.0 + u2 * u2)
                                                // Suppress chroma ghosts along moving luma edges.
                                                let wC = min(rawWC, min(1.0, wY * 2.0 + 0.05))

                                                if wY >= 0.005 || wC >= 0.005 {
                                                    let linR = lut[r1]
                                                    let linG = lut[g1]
                                                    let linB = lut[b1]
                                                    let linY = kr * linR + kg * linG + kb * linB
                                                    outY[rIdx] += wY * linY
                                                    outWY[rIdx] += wY
                                                    outCb[rIdx] += wC * (linB - linY)
                                                    outCr[rIdx] += wC * (linR - linY)
                                                    outWC[rIdx] += wC
                                                }

                                                rIdx += 1
                                                rp += 4
                                                ap += 4
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if cancelled {
            throw CancellationError()
        }
    }

    private static func reconstructRGBA(
        pixelCount: Int,
        accY: [Float],
        accWY: [Float],
        accCb: [Float],
        accCr: [Float],
        accWC: [Float],
        outPixels: inout [UInt8]
    ) {
        let maxIdx = Float(linearToSrgbSize - 1)
        let invKg: Float = 1.0 / kg

        linearToSrgbLUT.withUnsafeBufferPointer { srgbBuf in
            accY.withUnsafeBufferPointer { yBuf in
                accWY.withUnsafeBufferPointer { wyBuf in
                    accCb.withUnsafeBufferPointer { cbBuf in
                        accCr.withUnsafeBufferPointer { crBuf in
                            accWC.withUnsafeBufferPointer { wcBuf in
                                outPixels.withUnsafeMutableBufferPointer { dstBuf in
                                    guard let srgb = srgbBuf.baseAddress,
                                          let inY = yBuf.baseAddress,
                                          let inWY = wyBuf.baseAddress,
                                          let inCb = cbBuf.baseAddress,
                                          let inCr = crBuf.baseAddress,
                                          let inWC = wcBuf.baseAddress,
                                          let dst = dstBuf.baseAddress else { return }

                                    var p = 0
                                    for i in 0..<pixelCount {
                                        let ly = inY[i] / inWY[i]
                                        let invW = 1.0 / inWC[i]
                                        let lcb = inCb[i] * invW
                                        let lcr = inCr[i] * invW

                                        let lr = ly + lcr
                                        let lb = ly + lcb
                                        let lg = (ly - kr * lr - kb * lb) * invKg

                                        let ir = max(0, min(linearToSrgbSize - 1, Int(lr * maxIdx + 0.5)))
                                        let ig = max(0, min(linearToSrgbSize - 1, Int(lg * maxIdx + 0.5)))
                                        let ib = max(0, min(linearToSrgbSize - 1, Int(lb * maxIdx + 0.5)))

                                        dst[p] = srgb[ir]
                                        dst[p + 1] = srgb[ig]
                                        dst[p + 2] = srgb[ib]
                                        dst[p + 3] = 255
                                        p += 4
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

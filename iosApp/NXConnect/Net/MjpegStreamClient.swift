// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

/// Streaming multipart/x-mixed-replace MJPEG client using `URLSession.bytes(for:)`.
/// Handles both `Content-Length`-delimited parts and SOI/EOI fallback markers.
enum MjpegStreamClient {
    private static let maxFrameBytes = 2 * 1024 * 1024

    static func stream(
        url: URL,
        session: URLSession = CameraSession.shared.streamSession,
        onFrame: @escaping @Sendable (Data) async -> Void
    ) async throws {
        var req = URLRequest(url: url, timeoutInterval: 15.0)
        req.httpMethod = "GET"
        req.setValue("no-cache", forHTTPHeaderField: "Cache-Control")

        let (bytes, response) = try await session.bytes(for: req)
        guard let http = response as? HTTPURLResponse else {
            throw NxError.invalidResponse("Non-HTTP MJPEG response")
        }
        guard http.statusCode == 200 else {
            throw NxError.httpStatus(http.statusCode, "MJPEG stream unavailable")
        }

        let boundary = extractBoundary(from: http.value(forHTTPHeaderField: "Content-Type"))
        var lineBuf: [UInt8] = []
        lineBuf.reserveCapacity(128)

        var inHeaders = boundary != nil
        var contentLength: Int?
        var body = Data()
        body.reserveCapacity(65_536)

        // Fallback SOI/EOI parser state when Content-Length is absent
        var prevByte: UInt8 = 0
        var inRawJpeg = false

        var it = bytes.makeAsyncIterator()
        while let b = try await it.next() {
            if Task.isCancelled { throw CancellationError() }

            if let expected = contentLength, !inHeaders {
                body.append(b)
                if body.count >= expected {
                    let frame = body
                    body.removeAll(keepingCapacity: true)
                    contentLength = nil
                    inHeaders = true
                    if frame.count >= 4, frame[0] == 0xFF, frame[1] == 0xD8 {
                        await onFrame(frame)
                    }
                }
                continue
            }

            if inHeaders {
                if b == 0x0A { // '\n'
                    if lineBuf.last == 0x0D { lineBuf.removeLast() }
                    let line = String(decoding: lineBuf, as: UTF8.self)
                    lineBuf.removeAll(keepingCapacity: true)

                    if line.isEmpty {
                        if contentLength != nil || !body.isEmpty || boundary != nil {
                            inHeaders = false
                            body.removeAll(keepingCapacity: true)
                            if let len = contentLength, (len <= 0 || len > maxFrameBytes) {
                                contentLength = nil
                            }
                        }
                    } else if let bnd = boundary, line.contains(bnd) {
                        contentLength = nil
                        body.removeAll(keepingCapacity: true)
                    } else if line.lowercased().hasPrefix("content-length:") {
                        let value = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                        contentLength = Int(value)
                    }
                } else {
                    if lineBuf.count < 512 { lineBuf.append(b) }
                }
                continue
            }

            // No Content-Length header on this part: frame via JPEG SOI (FF D8) .. EOI (FF D9)
            if !inRawJpeg {
                if prevByte == 0xFF && b == 0xD8 {
                    inRawJpeg = true
                    body.removeAll(keepingCapacity: true)
                    body.append(0xFF)
                    body.append(0xD8)
                }
            } else {
                body.append(b)
                if body.count > maxFrameBytes {
                    inRawJpeg = false
                    body.removeAll(keepingCapacity: true)
                } else if prevByte == 0xFF && b == 0xD9 {
                    let frame = body
                    inRawJpeg = false
                    body.removeAll(keepingCapacity: true)
                    if boundary != nil { inHeaders = true }
                    await onFrame(frame)
                }
            }
            prevByte = b
        }
    }

    private static func extractBoundary(from contentType: String?) -> String? {
        guard let ct = contentType else { return nil }
        let parts = ct.split(separator: ";")
        for part in parts {
            let trimmed = part.trimmingCharacters(in: .whitespaces)
            if trimmed.lowercased().hasPrefix("boundary=") {
                let raw = String(trimmed.dropFirst("boundary=".count))
                    .trimmingCharacters(in: CharacterSet(charactersIn: "\" "))
                if !raw.isEmpty { return raw }
            }
        }
        return nil
    }
}

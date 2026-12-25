// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation

/// High-throughput `multipart/x-mixed-replace` MJPEG streaming client built on `URLSessionDataDelegate`.
///
/// Unlike `URLSession.bytes(for:)`, which suspends once per byte (~1,000,000 hops/sec at 25 fps),
/// this processes whole network `Data` chunks synchronously on a serial background queue and drops
/// stale queued frames so iOS renders 20–25 fps live view smoothly with minimal CPU and latency.
final class MjpegStreamClient: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private static let maxFrameBytes = 2 * 1024 * 1024
    private static let maxBufferBytes = 4 * 1024 * 1024

    private let onFrame: @Sendable (Data) -> Void
    private let onStatus: @Sendable (Int, String?) -> Void
    private let onFinish: @Sendable (Error?) -> Void

    private var session: URLSession?
    private var task: URLSessionDataTask?
    private var buffer = Data()
    private var expectedContentLength: Int?
    private var awaitingHeaders = true
    private var boundaryBytes: [UInt8]?
    private var finished = false
    private let lock = NSLock()

    private init(
        onFrame: @escaping @Sendable (Data) -> Void,
        onStatus: @escaping @Sendable (Int, String?) -> Void,
        onFinish: @escaping @Sendable (Error?) -> Void
    ) {
        self.onFrame = onFrame
        self.onStatus = onStatus
        self.onFinish = onFinish
        super.init()
        self.buffer.reserveCapacity(128 * 1024)
    }

    /// Streams MJPEG frames until cancelled, disconnected, or an HTTP/network error occurs.
    static func stream(
        url: URL,
        onFrame: @escaping @Sendable (Data) -> Void,
        onStatus: @escaping @Sendable (Int, String?) -> Void = { _, _ in }
    ) async throws {
        let holder = StreamHolder()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
                let client = MjpegStreamClient(
                    onFrame: onFrame,
                    onStatus: onStatus,
                    onFinish: { error in
                        if let error = error {
                            cont.resume(throwing: error)
                        } else {
                            cont.resume(returning: ())
                        }
                    }
                )
                holder.client = client
                client.start(url: url)
            }
        } onCancel: {
            holder.cancel()
        }
    }

    private func start(url: URL) {
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = false
        config.allowsConstrainedNetworkAccess = false
        config.allowsExpensiveNetworkAccess = true
        config.waitsForConnectivity = false
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpMaximumConnectionsPerHost = 2
        config.timeoutIntervalForRequest = 12.0
        config.timeoutIntervalForResource = 0

        let queue = OperationQueue()
        queue.name = "com.nxwa.nxconnect.mjpeg"
        queue.maxConcurrentOperationCount = 1
        queue.qualityOfService = .userInitiated

        let s = URLSession(configuration: config, delegate: self, delegateQueue: queue)
        var req = URLRequest(url: url, timeoutInterval: 12.0)
        req.httpMethod = "GET"
        req.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        req.setValue("close", forHTTPHeaderField: "Connection")

        lock.lock()
        if finished {
            lock.unlock()
            s.invalidateAndCancel()
            return
        }
        self.session = s
        let t = s.dataTask(with: req)
        self.task = t
        lock.unlock()
        t.resume()
    }

    func cancel() {
        finishOnce(error: CancellationError())
    }

    private func finishOnce(error: Error?) {
        lock.lock()
        if finished {
            lock.unlock()
            return
        }
        finished = true
        let t = task
        let s = session
        task = nil
        session = nil
        lock.unlock()

        t?.cancel()
        s?.invalidateAndCancel()
        onFinish(error)
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let http = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            finishOnce(error: NxError.invalidResponse("Non-HTTP MJPEG response"))
            return
        }
        let ct = http.value(forHTTPHeaderField: "Content-Type")
        onStatus(http.statusCode, ct)

        guard http.statusCode == 200 else {
            completionHandler(.cancel)
            finishOnce(error: NxError.httpStatus(http.statusCode, "MJPEG HTTP \(http.statusCode)"))
            return
        }

        if let bnd = Self.extractBoundary(from: ct) {
            boundaryBytes = Array(bnd.utf8)
        }
        awaitingHeaders = true
        expectedContentLength = nil
        buffer.removeAll(keepingCapacity: true)
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if buffer.count + data.count > Self.maxBufferBytes {
            // Reset aggressively if stream somehow desynced so memory stays bounded
            buffer.removeAll(keepingCapacity: true)
            awaitingHeaders = true
            expectedContentLength = nil
        }
        buffer.append(data)
        drainBuffer()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let err = error as? URLError, err.code == .cancelled {
            finishOnce(error: CancellationError())
            return
        }
        finishOnce(error: error)
    }

    // MARK: - Chunked Multipart Parser

    private func drainBuffer() {
        while true {
            if awaitingHeaders {
                // Find end-of-headers "\r\n\r\n" or "\n\n"
                guard let headerEnd = findHeaderEnd(in: buffer) else {
                    // Fallback: if no Content-Type boundary and raw JPEG SOI appears, switch to SOI/EOI
                    if boundaryBytes == nil, let soi = findMarker(0xFF, 0xD8, in: buffer, from: 0) {
                        buffer.removeSubrange(0..<soi)
                        awaitingHeaders = false
                        expectedContentLength = nil
                        continue
                    }
                    return
                }

                let headerData = buffer[0..<headerEnd.headerLength]
                let headerText = String(decoding: headerData, as: UTF8.self)
                buffer.removeSubrange(0..<headerEnd.consumeLength)

                var parsedLen: Int?
                for rawLine in headerText.split(whereSeparator: { $0 == "\n" || $0 == "\r" }) {
                    let line = rawLine.trimmingCharacters(in: .whitespaces)
                    if line.lowercased().hasPrefix("content-length:") {
                        let v = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                        if let n = Int(v), n > 0, n <= Self.maxFrameBytes {
                            parsedLen = n
                        }
                    }
                }
                expectedContentLength = parsedLen
                awaitingHeaders = false
            }

            if let len = expectedContentLength {
                guard buffer.count >= len else { return }
                let frame = buffer.subdata(in: 0..<len)
                buffer.removeSubrange(0..<len)
                expectedContentLength = nil
                awaitingHeaders = true

                if frame.count >= 4, frame[0] == 0xFF, frame[1] == 0xD8 {
                    onFrame(frame)
                }
                continue
            }

            // No Content-Length header on this part: scan JPEG SOI (FF D8) .. EOI (FF D9)
            guard let soi = findMarker(0xFF, 0xD8, in: buffer, from: 0) else {
                // Keep last byte in case 0xFF is split across chunks
                if buffer.count > 1 {
                    buffer.removeSubrange(0..<(buffer.count - 1))
                }
                return
            }
            if soi > 0 {
                buffer.removeSubrange(0..<soi)
            }
            guard let eoi = findMarker(0xFF, 0xD9, in: buffer, from: 2) else {
                if buffer.count > Self.maxFrameBytes {
                    buffer.removeAll(keepingCapacity: true)
                    awaitingHeaders = true
                }
                return
            }
            let frameLen = eoi + 2
            let frame = buffer.subdata(in: 0..<frameLen)
            buffer.removeSubrange(0..<frameLen)
            awaitingHeaders = (boundaryBytes != nil)
            onFrame(frame)
        }
    }

    private struct HeaderEnd {
        let headerLength: Int
        let consumeLength: Int
    }

    private func findHeaderEnd(in data: Data) -> HeaderEnd? {
        return data.withUnsafeBytes { raw -> HeaderEnd? in
            guard let ptr = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return nil }
            let n = raw.count
            if n < 2 { return nil }
            var i = 0
            while i < n {
                if ptr[i] == 0x0D && i + 3 < n && ptr[i + 1] == 0x0A && ptr[i + 2] == 0x0D && ptr[i + 3] == 0x0A {
                    return HeaderEnd(headerLength: i, consumeLength: i + 4)
                }
                if ptr[i] == 0x0A && i + 1 < n && ptr[i + 1] == 0x0A {
                    return HeaderEnd(headerLength: i, consumeLength: i + 2)
                }
                i += 1
            }
            return nil
        }
    }

    private func findMarker(_ b0: UInt8, _ b1: UInt8, in data: Data, from start: Int) -> Int? {
        return data.withUnsafeBytes { raw -> Int? in
            guard let ptr = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return nil }
            let n = raw.count
            if n < start + 2 { return nil }
            var i = start
            let limit = n - 1
            while i < limit {
                if ptr[i] == b0 && ptr[i + 1] == b1 {
                    return i
                }
                i += 1
            }
            return nil
        }
    }

    private static func extractBoundary(from contentType: String?) -> String? {
        guard let ct = contentType else { return nil }
        for part in ct.split(separator: ";") {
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

private final class StreamHolder: @unchecked Sendable {
    private let lock = NSLock()
    var client: MjpegStreamClient? {
        get {
            lock.lock(); defer { lock.unlock() }
            return _client
        }
        set {
            lock.lock(); defer { lock.unlock() }
            _client = newValue
        }
    }
    private var _client: MjpegStreamClient?

    func cancel() {
        client?.cancel()
    }
}

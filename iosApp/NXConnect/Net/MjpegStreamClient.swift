// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation
import Network

/// Low-latency raw TCP (`NWConnection`) MJPEG client for Samsung NX500 v2 daemon.
///
/// Bypasses `URLSession`/`CFNetwork` entirely so `multipart/x-mixed-replace` streams are never
/// buffered, stalled, or re-interpreted by Apple's HTTP layer. Strictly locked to Wi-Fi
/// (`prohibitedInterfaceTypes = [.cellular]`) with `TCP_NODELAY` enabled and zero paid entitlements.
final class MjpegStreamClient: @unchecked Sendable {
    private static let maxFrameBytes = 2 * 1024 * 1024
    private static let maxBufferBytes = 4 * 1024 * 1024

    private let onFrame: @Sendable (Data) -> Void
    private let onStatus: @Sendable (String) -> Void
    private let onFinish: @Sendable (Error?) -> Void

    private let queue = DispatchQueue(label: "com.nxwa.nxconnect.mjpeg-tcp", qos: .userInitiated)
    private var connection: NWConnection?
    private var buffer = Data()
    private var httpHeadersParsed = false
    private var awaitingPartHeaders = true
    private var expectedContentLength: Int?
    private var totalBytesReceived: Int = 0
    private var framesReceived: Int = 0
    private var finished = false
    private let lock = NSLock()

    private init(
        onFrame: @escaping @Sendable (Data) -> Void,
        onStatus: @escaping @Sendable (String) -> Void,
        onFinish: @escaping @Sendable (Error?) -> Void
    ) {
        self.onFrame = onFrame
        self.onStatus = onStatus
        self.onFinish = onFinish
        self.buffer.reserveCapacity(128 * 1024)
    }

    static func stream(
        url: URL,
        onFrame: @escaping @Sendable (Data) -> Void,
        onStatus: @escaping @Sendable (String) -> Void = { _ in }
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
        guard let hostStr = url.host, !hostStr.isEmpty else {
            finishOnce(error: NxError.invalidURL(url.absoluteString))
            return
        }
        let portNum = UInt16(url.port ?? 80)
        guard let port = NWEndpoint.Port(rawValue: portNum) else {
            finishOnce(error: NxError.invalidURL("Invalid port \(portNum)"))
            return
        }

        let tcpOpts = NWProtocolTCP.Options()
        tcpOpts.noDelay = true
        tcpOpts.connectionTimeout = 5

        let params = NWParameters(tls: nil, tcp: tcpOpts)
        params.requiredInterfaceType = .wifi
        params.prohibitedInterfaceTypes = [.cellular]
        params.allowLocalEndpointReuse = true

        let conn = NWConnection(host: NWEndpoint.Host(hostStr), port: port, using: params)
        lock.lock()
        if finished {
            lock.unlock()
            return
        }
        self.connection = conn
        lock.unlock()

        onStatus("TCP \(hostStr):\(portNum)…")

        let pathAndQuery: String = {
            let p = url.path.isEmpty ? "/" : url.path
            if let q = url.query, !q.isEmpty { return "\(p)?\(q)" }
            return p
        }()
        let hostHeader = portNum == 80 ? hostStr : "\(hostStr):\(portNum)"
        let requestText = "GET \(pathAndQuery) HTTP/1.1\r\nHost: \(hostHeader)\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
        let requestData = Data(requestText.utf8)

        conn.stateUpdateHandler = { [weak self] state in
            guard let self = self else { return }
            switch state {
            case .ready:
                self.onStatus("Connected, requesting stream…")
                conn.send(content: requestData, completion: .contentProcessed { [weak self] sendErr in
                    if let sendErr = sendErr {
                        self?.finishOnce(error: sendErr)
                        return
                    }
                    self?.receiveNext()
                })
            case .failed(let err):
                self.finishOnce(error: err)
            case .waiting(let err):
                self.onStatus("Waiting Wi-Fi: \(err.localizedDescription)")
            case .cancelled:
                self.finishOnce(error: CancellationError())
            default:
                break
            }
        }
        conn.start(queue: queue)
    }

    private func receiveNext() {
        lock.lock()
        let conn = self.connection
        let isDone = self.finished
        lock.unlock()
        guard let conn = conn, !isDone else { return }

        conn.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, isComplete, error in
            guard let self = self else { return }
            if let data = data, !data.isEmpty {
                self.totalBytesReceived += data.count
                if self.buffer.count + data.count > Self.maxBufferBytes {
                    self.buffer.removeAll(keepingCapacity: true)
                    self.awaitingPartHeaders = true
                    self.expectedContentLength = nil
                }
                self.buffer.append(data)
                self.drainBuffer()
            }
            if let error = error {
                self.finishOnce(error: error)
                return
            }
            if isComplete {
                self.finishOnce(error: nil)
                return
            }
            self.receiveNext()
        }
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
        let conn = connection
        connection = nil
        lock.unlock()

        conn?.cancel()
        onFinish(error)
    }

    // MARK: - Raw HTTP + Multipart MJPEG Parser

    private func drainBuffer() {
        if !httpHeadersParsed {
            guard let end = findHeaderEnd(in: buffer) else { return }
            let statusBlock = String(decoding: buffer[0..<end.headerLength], as: UTF8.self)
            buffer.removeSubrange(0..<end.consumeLength)
            httpHeadersParsed = true

            let firstLine = statusBlock.split(whereSeparator: { $0 == "\r" || $0 == "\n" }).first.map(String.init) ?? ""
            let parts = firstLine.split(separator: " ")
            let code = parts.count >= 2 ? Int(parts[1]) : nil
            if let code = code, code != 200 {
                finishOnce(error: NxError.httpStatus(code, "MJPEG HTTP \(code)"))
                return
            }
            onStatus("HTTP \(code ?? 200) · receiving…")
        }

        while true {
            if awaitingPartHeaders {
                guard let end = findHeaderEnd(in: buffer) else {
                    if let soi = findMarker(0xFF, 0xD8, in: buffer, from: 0) {
                        // Only skip ahead if there's definitely no "content-length" in the partial header
                        let prefix = String(decoding: buffer[0..<soi], as: UTF8.self).lowercased()
                        if !prefix.contains("content-length") && prefix.count > 256 {
                            buffer.removeSubrange(0..<soi)
                            awaitingPartHeaders = false
                            expectedContentLength = nil
                            continue
                        }
                    }
                    return
                }
                let headerText = String(decoding: buffer[0..<end.headerLength], as: UTF8.self)
                buffer.removeSubrange(0..<end.consumeLength)

                var parsedLen: Int?
                for rawLine in headerText.split(whereSeparator: { $0 == "\r" || $0 == "\n" }) {
                    let line = rawLine.trimmingCharacters(in: .whitespaces)
                    if line.lowercased().hasPrefix("content-length:") {
                        let v = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                        if let n = Int(v), n > 0, n <= Self.maxFrameBytes {
                            parsedLen = n
                        }
                    }
                }
                expectedContentLength = parsedLen
                awaitingPartHeaders = false
            }

            if let len = expectedContentLength {
                guard buffer.count >= len else {
                    if framesReceived == 0 {
                        onStatus("HTTP 200 · \(totalBytesReceived / 1024) KB buffered…")
                    }
                    return
                }
                let frame = buffer.subdata(in: 0..<len)
                buffer.removeSubrange(0..<len)
                expectedContentLength = nil
                awaitingPartHeaders = true

                if frame.count >= 4, frame[0] == 0xFF, frame[1] == 0xD8 {
                    framesReceived += 1
                    onFrame(frame)
                }
                continue
            }

            // Fallback when Content-Length is omitted: scan JPEG SOI (FF D8) .. EOI (FF D9)
            guard let soi = findMarker(0xFF, 0xD8, in: buffer, from: 0) else {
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
                    awaitingPartHeaders = true
                }
                return
            }
            let frameLen = eoi + 2
            let frame = buffer.subdata(in: 0..<frameLen)
            buffer.removeSubrange(0..<frameLen)
            awaitingPartHeaders = true
            framesReceived += 1
            onFrame(frame)
        }
    }

    private struct HeaderEnd {
        let headerLength: Int
        let consumeLength: Int
    }

    private func findHeaderEnd(in data: Data) -> HeaderEnd? {
        data.withUnsafeBytes { raw -> HeaderEnd? in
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
        data.withUnsafeBytes { raw -> Int? in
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
}

private final class StreamHolder: @unchecked Sendable {
    private let lock = NSLock()
    private var _client: MjpegStreamClient?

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

    func cancel() {
        client?.cancel()
    }
}

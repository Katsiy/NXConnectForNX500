// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation
import Photos
import UIKit

/// Bounded LRU deduplicator preventing duplicate saves across SSE reconnects or JPG+SRW pairs.
final class PhotoEventDeduplicator {
    private let maxEntries: Int
    private var order: [String] = []
    private var set: Set<String> = []
    private let lock = NSLock()

    init(maxEntries: Int = 512) {
        self.maxEntries = maxEntries
    }

    func markIfNew(_ event: PhotoEvent, mode: AutoTransferMode) -> Bool {
        let key: String
        if mode == .previewOnly {
            key = "preview:\(event.dir)/\(event.stem)"
        } else {
            key = "file:\(event.relPath):\(event.size)"
        }

        lock.lock()
        defer { lock.unlock() }
        if set.contains(key) { return false }
        set.insert(key)
        order.append(key)
        if order.count > maxEntries {
            let oldest = order.removeFirst()
            set.remove(oldest)
        }
        return true
    }

    func clear() {
        lock.lock()
        defer { lock.unlock() }
        set.removeAll()
        order.removeAll()
    }
}

/// Pure-HTTP SSE client for `GET /api/v1/fs/events` using `URLSession.bytes(for:)`.
///
/// NOTE: Manually splits lines on raw `\n` / `\r\n` bytes because Swift's
/// `AsyncBytes.lines` collapses empty SSE event-terminator lines on iOS 16–17.
enum PhotoEventStreamClient {
    enum StreamError: LocalizedError {
        case unsupported(Int)

        var errorDescription: String? {
            switch self {
            case .unsupported(let code): return "SSE unsupported (HTTP \(code))"
            }
        }
    }

    static func stream(
        url: URL,
        lastEventId: Int64? = nil,
        session: URLSession = CameraSession.shared.streamSession,
        onConnected: @escaping @Sendable () async -> Void = {},
        onEvent: @escaping @Sendable (PhotoEvent) async -> Void
    ) async throws {
        var req = URLRequest(url: url, timeoutInterval: 35.0)
        req.httpMethod = "GET"
        req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
        req.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        if let lastId = lastEventId, lastId > 0 {
            req.setValue(String(lastId), forHTTPHeaderField: "Last-Event-ID")
        }

        let (bytes, response) = try await session.bytes(for: req)
        guard let http = response as? HTTPURLResponse else {
            throw NxError.invalidResponse("Non-HTTP SSE response")
        }
        if http.statusCode == 404 || http.statusCode == 501 || http.statusCode == 503 {
            throw StreamError.unsupported(http.statusCode)
        }
        guard http.statusCode == 200 else {
            throw NxError.httpStatus(http.statusCode, "SSE connection failed")
        }

        await onConnected()

        var lineBytes: [UInt8] = []
        lineBytes.reserveCapacity(256)

        var currentId: Int64 = 0
        var currentEventName = "message"
        var dataLines: [String] = []

        func flushEvent() async {
            defer {
                currentId = 0
                currentEventName = "message"
                dataLines.removeAll(keepingCapacity: true)
            }
            guard !dataLines.isEmpty else { return }
            guard currentEventName == "photo" || currentEventName == "message" else { return }
            let joined = dataLines.joined(separator: "\n")
            guard let jsonData = joined.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: jsonData)) as? [String: Any],
                  let name = obj["name"] as? String, !name.isEmpty else { return }
            let id = (obj["id"] as? Int64)
                ?? (obj["id"] as? Int).map(Int64.init)
                ?? currentId
            let dir = (obj["dir"] as? String) ?? ""
            let size = (obj["size"] as? Int64)
                ?? (obj["size"] as? Int).map(Int64.init)
                ?? (obj["size"] as? Double).map(Int64.init)
                ?? -1
            let mtime = (obj["mtime"] as? Int64)
                ?? (obj["mtime"] as? Int).map(Int64.init)
                ?? 0
            let kind = (obj["kind"] as? String) ?? ""
            await onEvent(PhotoEvent(id: id, dir: dir, name: name, size: size, mtime: mtime, kind: kind))
        }

        for try await byte in bytes {
            if Task.isCancelled { throw CancellationError() }
            if byte == 0x0A {
                if lineBytes.last == 0x0D { lineBytes.removeLast() }
                let line = String(decoding: lineBytes, as: UTF8.self)
                lineBytes.removeAll(keepingCapacity: true)

                if line.isEmpty {
                    await flushEvent()
                } else if line.hasPrefix(":") {
                    // Heartbeat comment (`: ping` / `: connected`)
                    continue
                } else if line.hasPrefix("id:") {
                    let raw = line.dropFirst(3).trimmingCharacters(in: .whitespaces)
                    if let parsed = Int64(raw) { currentId = parsed }
                } else if line.hasPrefix("event:") {
                    currentEventName = line.dropFirst(6).trimmingCharacters(in: .whitespaces)
                } else if line.hasPrefix("data:") {
                    var value = String(line.dropFirst(5))
                    if value.hasPrefix(" ") { value.removeFirst() }
                    dataLines.append(value)
                }
            } else {
                if lineBytes.count < 8192 { lineBytes.append(byte) }
            }
        }
    }
}

/// Manages foreground tethered auto-transfer with `Last-Event-ID` catch-up (64-entry daemon ring),
/// `beginBackgroundTask` grace window for in-flight writes, and Pocket Tether keep-awake mode.
@MainActor
final class TetherCoordinator: ObservableObject {
    @Published var isRunning = false
    @Published var isConnected = false
    @Published var mode: AutoTransferMode = .jpgOnly
    @Published var pocketDimEnabled = false
    @Published private(set) var transferredCount = 0
    @Published private(set) var failedCount = 0
    @Published private(set) var queuedCount = 0
    @Published private(set) var activeFileName: String?
    @Published private(set) var lastPhotoName: String?
    @Published private(set) var lastError: String?

    private static let lastEventIdKey = "nx.tether.last_event_id"

    private let dedup = PhotoEventDeduplicator()
    private var sseTask: Task<Void, Never>?
    private var workerTask: Task<Void, Never>?
    private var pendingQueue: [PhotoEvent] = []
    private var bgTaskId: UIBackgroundTaskIdentifier = .invalid
    private weak var activeClient: NxCameraClient?
    private var sseBackoffNs: UInt64 = 1_000_000_000

    var lastEventId: Int64? {
        get {
            let v = UserDefaults.standard.integer(forKey: Self.lastEventIdKey)
            return v > 0 ? Int64(v) : nil
        }
        set {
            if let id = newValue, id > 0 {
                UserDefaults.standard.set(Int(id), forKey: Self.lastEventIdKey)
            }
        }
    }

    func start(client: NxCameraClient) {
        guard !isRunning else { return }
        guard client.caps.fsEvents else {
            lastError = NSLocalizedString("tether.error.unsupported", comment: "")
            return
        }
        activeClient = client
        isRunning = true
        lastError = nil
        updateIdleTimer()

        sseTask = Task { [weak self] in
            await self?.runSseLoop(client: client)
        }
        workerTask = Task { [weak self] in
            await self?.runWorkerLoop()
        }
    }

    func stop() {
        isRunning = false
        isConnected = false
        sseTask?.cancel()
        workerTask?.cancel()
        sseTask = nil
        workerTask = nil
        pendingQueue.removeAll()
        queuedCount = 0
        activeFileName = nil
        pocketDimEnabled = false
        endBackgroundGrace()
        updateIdleTimer()
    }

    func setPocketDim(_ enabled: Bool) {
        pocketDimEnabled = enabled
        updateIdleTimer()
    }

    func handleScenePhaseDidEnterBackground() {
        guard isRunning, activeFileName != nil || !pendingQueue.isEmpty else { return }
        beginBackgroundGrace()
    }

    func handleScenePhaseDidBecomeActive() {
        endBackgroundGrace()
        if isRunning, sseTask == nil, let client = activeClient {
            sseTask = Task { [weak self] in
                await self?.runSseLoop(client: client)
            }
        }
    }

    private func updateIdleTimer() {
        UIApplication.shared.isIdleTimerDisabled = isRunning
    }

    private func beginBackgroundGrace() {
        guard bgTaskId == .invalid else { return }
        bgTaskId = UIApplication.shared.beginBackgroundTask(withName: "NXConnectTetherGrace") { [weak self] in
            Task { @MainActor in
                self?.endBackgroundGrace()
            }
        }
    }

    private func endBackgroundGrace() {
        if bgTaskId != .invalid {
            UIApplication.shared.endBackgroundTask(bgTaskId)
            bgTaskId = .invalid
        }
    }

    private func runSseLoop(client: NxCameraClient) async {
        sseBackoffNs = 1_000_000_000
        while !Task.isCancelled && isRunning {
            guard let url = client.eventsURL(since: lastEventId) else {
                lastError = "Invalid SSE URL"
                stop()
                return
            }
            do {
                try await PhotoEventStreamClient.stream(
                    url: url,
                    lastEventId: lastEventId,
                    onConnected: { [weak self] in
                        await MainActor.run {
                            self?.isConnected = true
                            self?.lastError = nil
                            self?.sseBackoffNs = 1_000_000_000
                        }
                    },
                    onEvent: { [weak self] event in
                        await MainActor.run {
                            guard let self = self else { return }
                            if event.id > 0 { self.lastEventId = event.id }
                            if self.mode.matches(event) && self.dedup.markIfNew(event, mode: self.mode) {
                                self.pendingQueue.append(event)
                                self.queuedCount = self.pendingQueue.count
                            }
                        }
                    }
                )
            } catch PhotoEventStreamClient.StreamError.unsupported {
                lastError = NSLocalizedString("tether.error.unsupported", comment: "")
                stop()
                return
            } catch is CancellationError {
                return
            } catch {
                isConnected = false
                lastError = error.localizedDescription
            }

            let waitNs = sseBackoffNs
            sseBackoffNs = min(sseBackoffNs * 2, 8_000_000_000)
            try? await Task.sleep(nanoseconds: waitNs)
        }
    }

    private func runWorkerLoop() async {
        while !Task.isCancelled && isRunning {
            if pendingQueue.isEmpty {
                endBackgroundGrace()
                try? await Task.sleep(nanoseconds: 250_000_000)
                continue
            }
            let event = pendingQueue.removeFirst()
            queuedCount = pendingQueue.count
            activeFileName = event.name

            guard let client = activeClient else { break }
            let ok = await downloadAndSave(client: client, event: event, mode: mode)
            if ok {
                transferredCount += 1
                lastPhotoName = event.name
                lastError = nil
            } else {
                failedCount += 1
            }
            activeFileName = nil
        }
    }

    private func downloadAndSave(client: NxCameraClient, event: PhotoEvent, mode: AutoTransferMode) async -> Bool {
        do {
            if mode == .previewOnly {
                guard let data = try await client.fetchThumb(relPath: event.relPath, large: true) else {
                    return false
                }
                try await PhotoLibrarySaver.saveImageData(data, fileExtension: "jpg")
                return true
            } else {
                let tmpURL = try await client.downloadFile(relPath: event.relPath)
                defer { try? FileManager.default.removeItem(at: tmpURL) }
                try await PhotoLibrarySaver.saveFile(at: tmpURL, isRaw: event.isRaw)
                return true
            }
        } catch {
            lastError = "\(event.name): \(error.localizedDescription)"
            return false
        }
    }
}

/// Shared add-only Photos saver (uses `NSPhotoLibraryAddUsageDescription`).
enum PhotoLibrarySaver {
    static func requestAddAuthorization() async -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        return status == .authorized || status == .limited
    }

    static func saveImageData(_ data: Data, fileExtension: String = "jpg") async throws {
        guard await requestAddAuthorization() else {
            throw NxError.photoPermissionDenied
        }
        try await PHPhotoLibrary.shared().performChanges {
            let req = PHAssetCreationRequest.forAsset()
            let options = PHAssetResourceCreationOptions()
            options.originalFilename = "NX_\(Int(Date().timeIntervalSince1970)).\(fileExtension)"
            req.addResource(with: .photo, data: data, options: options)
        }
    }

    static func saveFile(at fileURL: URL, isRaw: Bool = false) async throws {
        guard await requestAddAuthorization() else {
            throw NxError.photoPermissionDenied
        }
        try await PHPhotoLibrary.shared().performChanges {
            let req = PHAssetCreationRequest.forAsset()
            let options = PHAssetResourceCreationOptions()
            options.shouldMoveFile = false
            req.addResource(with: isRaw ? .alternatePhoto : .photo, fileURL: fileURL, options: options)
        }
    }
}

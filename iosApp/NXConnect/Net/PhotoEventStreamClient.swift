// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import Foundation
import ImageIO
import Photos
import UIKit

/// Bounded LRU deduplicator preventing duplicate saves across SSE reconnects or JPG+SRW pairs.
final class PhotoEventDeduplicator: @unchecked Sendable {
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

/// Timestamped transfer log entry for TetherView.
struct TetherLogEntry: Identifiable, Equatable, Sendable {
    enum Level: String, Sendable {
        case info
        case success
        case warning
        case error
    }

    let id: UUID
    let timestamp: Date
    let level: Level
    let message: String

    init(id: UUID = UUID(), timestamp: Date = Date(), level: Level = .info, message: String) {
        self.id = id
        self.timestamp = timestamp
        self.level = level
        self.message = message
    }
}

/// Memory-safe ImageIO thumbnail decoder (caps decode at `maxPixelSize` — never loads 28MP bitmaps).
enum ImageDownsampler {
    static func thumbnailCGImage(data: Data, maxPixelSize: Int = 1024) -> CGImage? {
        let sourceOptions: [CFString: Any] = [
            kCGImageSourceShouldCache: false
        ]
        guard let source = CGImageSourceCreateWithData(data as CFData, sourceOptions as CFDictionary) else {
            return nil
        }
        return createThumbnail(from: source, maxPixelSize: maxPixelSize)
    }

    static func thumbnailCGImage(fileURL: URL, maxPixelSize: Int = 1024) -> CGImage? {
        let sourceOptions: [CFString: Any] = [
            kCGImageSourceShouldCache: false
        ]
        guard let source = CGImageSourceCreateWithURL(fileURL as CFURL, sourceOptions as CFDictionary) else {
            return nil
        }
        return createThumbnail(from: source, maxPixelSize: maxPixelSize)
    }

    private static func createThumbnail(from source: CGImageSource, maxPixelSize: Int) -> CGImage? {
        let thumbOptions: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, thumbOptions as CFDictionary)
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
    @Published private(set) var latestPhotoImage: UIImage?
    @Published private(set) var latestPhotoImageName: String?
    @Published private(set) var latestPhotoTime: Date?
    @Published private(set) var eventLog: [TetherLogEntry] = []
    @Published private(set) var lastError: String?

    private static let lastEventIdKey = "nx.tether.last_event_id"
    private static let maxLogEntries = 120
    private static let maxPreviewPixelSize = 1024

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
            let msg = NSLocalizedString("tether.error.unsupported", comment: "")
            lastError = msg
            appendLog(msg, level: .error)
            return
        }
        activeClient = client
        isRunning = true
        lastError = nil
        appendLog("Started (\(mode.rawValue))", level: .info)
        updateIdleTimer()

        sseTask = Task { [weak self] in
            await self?.runSseLoop(client: client)
        }
        workerTask = Task { [weak self] in
            await self?.runWorkerLoop()
        }
    }

    func stop() {
        let wasRunning = isRunning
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
        if wasRunning {
            appendLog("Stopped", level: .info)
        }
    }

    func clearLog() {
        eventLog.removeAll()
    }

    func setPocketDim(_ enabled: Bool) {
        pocketDimEnabled = enabled
        updateIdleTimer()
    }

    func handleScenePhaseDidEnterBackground() {
        guard isRunning, activeFileName != nil || !pendingQueue.isEmpty else { return }
        beginBackgroundGrace()
        appendLog("Background grace started", level: .info)
    }

    func handleScenePhaseDidBecomeActive() {
        endBackgroundGrace()
        if isRunning, sseTask == nil, let client = activeClient {
            sseTask = Task { [weak self] in
                await self?.runSseLoop(client: client)
            }
        }
    }

    private func appendLog(_ message: String, level: TetherLogEntry.Level = .info) {
        eventLog.append(TetherLogEntry(level: level, message: message))
        if eventLog.count > Self.maxLogEntries {
            eventLog.removeFirst(eventLog.count - Self.maxLogEntries)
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

    private func markSseConnected() {
        isConnected = true
        lastError = nil
        sseBackoffNs = 1_000_000_000
        appendLog("SSE connected", level: .info)
    }

    private func enqueueSseEvent(_ event: PhotoEvent) {
        if event.id > 0 { lastEventId = event.id }
        if mode.matches(event) && dedup.markIfNew(event, mode: mode) {
            pendingQueue.append(event)
            queuedCount = pendingQueue.count
            appendLog("Queued \(event.name)", level: .info)
        }
    }

    private func runSseLoop(client: NxCameraClient) async {
        sseBackoffNs = 1_000_000_000
        while !Task.isCancelled && isRunning {
            guard let url = client.eventsURL(since: lastEventId) else {
                lastError = "Invalid SSE URL"
                appendLog("Invalid SSE URL", level: .error)
                stop()
                return
            }
            do {
                try await PhotoEventStreamClient.stream(
                    url: url,
                    lastEventId: lastEventId,
                    onConnected: { [weak self] in
                        await self?.markSseConnected()
                    },
                    onEvent: { [weak self] event in
                        await self?.enqueueSseEvent(event)
                    }
                )
            } catch PhotoEventStreamClient.StreamError.unsupported(let code) {
                let msg = NSLocalizedString("tether.error.unsupported", comment: "")
                lastError = msg
                appendLog("SSE unsupported (HTTP \(code))", level: .error)
                stop()
                return
            } catch is CancellationError {
                return
            } catch {
                isConnected = false
                lastError = error.localizedDescription
                appendLog("SSE retry: \(error.localizedDescription)", level: .warning)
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
            let activeMode = mode

            guard let client = activeClient else { break }
            let result = await downloadAndSave(client: client, event: event, mode: activeMode)
            if result.ok {
                transferredCount += 1
                lastPhotoName = event.name
                let savedAt = Date()
                if let thumb = result.thumbnail {
                    latestPhotoImage = thumb
                    latestPhotoImageName = event.name
                    latestPhotoTime = savedAt
                } else if latestPhotoImage == nil {
                    latestPhotoTime = savedAt
                }
                lastError = nil
                let suffix = activeMode == .previewOnly ? " (preview)" : ""
                appendLog("Saved \(event.name)\(suffix)", level: .success)
            } else {
                failedCount += 1
                appendLog(lastError ?? "Failed \(event.name)", level: .error)
            }
            activeFileName = nil
        }
    }

    private func downloadAndSave(
        client: NxCameraClient,
        event: PhotoEvent,
        mode: AutoTransferMode
    ) async -> (ok: Bool, thumbnail: UIImage?) {
        do {
            if mode == .previewOnly {
                guard let data = try await client.fetchThumb(relPath: event.relPath, large: true) else {
                    lastError = "\(event.name): preview unavailable"
                    return (false, nil)
                }
                try await PhotoLibrarySaver.saveImageData(
                    data,
                    fileExtension: "jpg",
                    originalFilename: "\(event.stem).jpg"
                )
                let thumb = await Self.decodeThumbnail(data: data, maxPixelSize: Self.maxPreviewPixelSize)
                return (true, thumb)
            } else {
                let tmpURL = try await client.downloadFile(relPath: event.relPath)
                defer { try? FileManager.default.removeItem(at: tmpURL) }
                try await PhotoLibrarySaver.saveFile(
                    at: tmpURL,
                    isRaw: event.isRaw,
                    isVideo: event.isVideo,
                    originalFilename: event.name
                )
                var thumb = await Self.decodeThumbnail(fileURL: tmpURL, maxPixelSize: Self.maxPreviewPixelSize)
                if thumb == nil && event.isRaw {
                    if let previewData = try? await client.fetchThumb(relPath: event.relPath, large: true) {
                        thumb = await Self.decodeThumbnail(data: previewData, maxPixelSize: Self.maxPreviewPixelSize)
                    }
                }
                return (true, thumb)
            }
        } catch {
            lastError = "\(event.name): \(error.localizedDescription)"
            return (false, nil)
        }
    }

    private static func decodeThumbnail(data: Data, maxPixelSize: Int) async -> UIImage? {
        let cgImage: CGImage? = await Task.detached(priority: .utility) {
            ImageDownsampler.thumbnailCGImage(data: data, maxPixelSize: maxPixelSize)
        }.value
        return cgImage.map { UIImage(cgImage: $0) }
    }

    private static func decodeThumbnail(fileURL: URL, maxPixelSize: Int) async -> UIImage? {
        let cgImage: CGImage? = await Task.detached(priority: .utility) {
            ImageDownsampler.thumbnailCGImage(fileURL: fileURL, maxPixelSize: maxPixelSize)
        }.value
        return cgImage.map { UIImage(cgImage: $0) }
    }
}

/// Shared add-only Photos saver (uses `NSPhotoLibraryAddUsageDescription`).
enum PhotoLibrarySaver {
    static func requestAddAuthorization() async -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        return status == .authorized || status == .limited
    }

    static func saveImageData(
        _ data: Data,
        fileExtension: String = "jpg",
        originalFilename: String? = nil
    ) async throws {
        guard await requestAddAuthorization() else {
            throw NxError.photoPermissionDenied
        }
        let resolvedName: String
        if let name = originalFilename, !name.isEmpty {
            resolvedName = name
        } else {
            resolvedName = "NX_\(Int(Date().timeIntervalSince1970)).\(fileExtension)"
        }
        try await PHPhotoLibrary.shared().performChanges {
            let req = PHAssetCreationRequest.forAsset()
            let options = PHAssetResourceCreationOptions()
            options.originalFilename = resolvedName
            req.addResource(with: .photo, data: data, options: options)
        }
    }

    static func saveFile(
        at fileURL: URL,
        isRaw: Bool = false,
        isVideo: Bool = false,
        originalFilename: String? = nil
    ) async throws {
        guard await requestAddAuthorization() else {
            throw NxError.photoPermissionDenied
        }
        let resourceType: PHAssetResourceType = isVideo ? .video : (isRaw ? .alternatePhoto : .photo)
        try await PHPhotoLibrary.shared().performChanges {
            let req = PHAssetCreationRequest.forAsset()
            let options = PHAssetResourceCreationOptions()
            options.shouldMoveFile = false
            if let name = originalFilename, !name.isEmpty {
                options.originalFilename = name
            }
            req.addResource(with: resourceType, fileURL: fileURL, options: options)
        }
    }
}

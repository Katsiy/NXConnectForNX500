// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI
import UIKit

struct GalleryView: View {
    @EnvironmentObject private var appState: AppState

    @State private var folders: [String] = []
    @State private var selectedFolder: String = ""
    @State private var entries: [MediaEntry] = []
    @State private var isLoading = false
    @State private var errorMessage: String?
    @State private var viewerEntry: MediaEntry?

    // Multi-select & batch download state
    @State private var isSelecting = false
    @State private var selectedPaths: Set<String> = []
    @State private var isBatchDownloading = false
    @State private var batchDone = 0
    @State private var batchTotal = 0
    @State private var batchCurrentName = ""
    @State private var batchTask: Task<Void, Never>?

    private let columns = [
        GridItem(.adaptive(minimum: 108, maximum: 160), spacing: 4)
    ]

    private var selectedEntries: [MediaEntry] {
        entries.filter { selectedPaths.contains($0.relPath) }
    }

    private var folderTotalBytes: Int64? {
        let sizes = entries.compactMap { $0.size >= 0 ? $0.size : nil }
        guard !sizes.isEmpty else { return nil }
        return sizes.reduce(0, +)
    }

    private var selectedTotalBytes: Int64? {
        let sizes = selectedEntries.compactMap { $0.size >= 0 ? $0.size : nil }
        guard !sizes.isEmpty else { return nil }
        return sizes.reduce(0, +)
    }

    private var showBottomActionBar: Bool {
        isSelecting || isBatchDownloading
    }

    var body: some View {
        NavigationStack {
            Group {
                if let client = appState.client {
                    ZStack(alignment: .bottom) {
                        VStack(spacing: 0) {
                            if !folders.isEmpty {
                                folderBar(client: client)
                            }

                            if !entries.isEmpty {
                                summaryBar
                            }

                            if isLoading && entries.isEmpty {
                                Spacer()
                                ProgressView()
                                Spacer()
                            } else if let err = errorMessage, entries.isEmpty {
                                Spacer()
                                VStack(spacing: 10) {
                                    Image(systemName: "photo.badge.exclamationmark")
                                        .font(.largeTitle)
                                        .foregroundColor(NxTheme.onSurfaceVariant)
                                    Text(err)
                                        .font(.subheadline)
                                        .foregroundColor(NxTheme.onSurfaceVariant)
                                        .multilineTextAlignment(.center)
                                    Button(LocalizedStringKey("action.retry")) {
                                        Task { await loadFoldersAndMedia(client: client) }
                                    }
                                    .buttonStyle(.bordered)
                                }
                                .padding()
                                Spacer()
                            } else if entries.isEmpty {
                                Spacer()
                                Text(LocalizedStringKey("gallery.empty"))
                                    .font(.subheadline)
                                    .foregroundColor(NxTheme.onSurfaceVariant)
                                Spacer()
                            } else {
                                ScrollView {
                                    LazyVGrid(columns: columns, spacing: 4) {
                                        ForEach(entries) { entry in
                                            GalleryThumbCell(
                                                client: client,
                                                entry: entry,
                                                isSelecting: isSelecting,
                                                isSelected: selectedPaths.contains(entry.relPath)
                                            )
                                            .onTapGesture {
                                                handleTap(entry: entry)
                                            }
                                            .onLongPressGesture(minimumDuration: 0.35) {
                                                handleLongPress(entry: entry)
                                            }
                                        }
                                    }
                                    .padding(4)
                                    .padding(.bottom, showBottomActionBar ? 124 : 28)
                                }
                                .refreshable {
                                    await loadMedia(client: client, folder: selectedFolder)
                                }
                            }
                        }

                        if showBottomActionBar {
                            batchActionBar(client: client)
                                .transition(.move(edge: .bottom).combined(with: .opacity))
                        }
                    }
                    .animation(.easeInOut(duration: 0.2), value: showBottomActionBar)
                    .task(id: "\(client.ip):\(client.port)") {
                        await loadFoldersAndMedia(client: client)
                    }
                    .fullScreenCover(item: $viewerEntry) { entry in
                        PhotoViewerSheet(client: client, entry: entry)
                            .environmentObject(appState)
                    }
                } else {
                    VStack(spacing: 12) {
                        Image(systemName: "wifi.slash")
                            .font(.largeTitle)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                        Text(LocalizedStringKey("common.not_connected"))
                            .foregroundColor(NxTheme.onSurfaceVariant)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .background(NxTheme.background)
            .navigationTitle(LocalizedStringKey("tab.gallery"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if let client = appState.client {
                    if !entries.isEmpty {
                        ToolbarItem(placement: .navigationBarTrailing) {
                            Button {
                                toggleSelectMode()
                            } label: {
                                Text(LocalizedStringKey(isSelecting ? "gallery.done" : "gallery.select"))
                                    .fontWeight(isSelecting ? .semibold : .regular)
                            }
                            .disabled(isBatchDownloading)
                        }
                    }

                    if !isSelecting && !isBatchDownloading {
                        ToolbarItem(placement: .navigationBarTrailing) {
                            Button {
                                Task { await loadFoldersAndMedia(client: client) }
                            } label: {
                                Image(systemName: "arrow.clockwise")
                            }
                        }
                    }
                }
            }
        }
        .onDisappear {
            if isBatchDownloading {
                // Keep batchTask running if user briefly switches tabs, but stop if disconnected.
                if appState.client == nil {
                    cancelBatch()
                }
            }
        }
    }

    private func folderBar(client: NxCameraClient) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(folders, id: \.self) { folder in
                    let active = folder == selectedFolder
                    Button {
                        guard folder != selectedFolder, !isBatchDownloading else { return }
                        selectedFolder = folder
                        selectedPaths.removeAll()
                        Task { await loadMedia(client: client, folder: folder) }
                    } label: {
                        Text(folder)
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(active ? NxTheme.primary : NxTheme.surfaceVariant)
                            .foregroundColor(active ? .white : NxTheme.onSurface)
                            .clipShape(Capsule())
                    }
                    .disabled(isBatchDownloading && !active)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
        .background(NxTheme.surfaceLow)
    }

    private var summaryBar: some View {
        HStack(spacing: 8) {
            HStack(spacing: 5) {
                Image(systemName: "photo.stack")
                    .font(.caption2.weight(.semibold))
                    .foregroundColor(NxTheme.onSurfaceVariant)
                if let totalBytes = folderTotalBytes {
                    Text("\(entries.count) · \(NxURL.formatBytes(totalBytes))")
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundColor(NxTheme.onSurface)
                } else {
                    Text(String(format: NSLocalizedString("gallery.summary_items_fmt", comment: ""), entries.count))
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundColor(NxTheme.onSurface)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(NxTheme.surfaceVariant)
            .clipShape(Capsule())

            Spacer()

            if isSelecting && !isBatchDownloading {
                Button(LocalizedStringKey("gallery.select_all")) {
                    selectedPaths = Set(entries.map(\.relPath))
                }
                .font(.caption.weight(.semibold))
                .foregroundColor(NxTheme.primary)
                .disabled(selectedPaths.count == entries.count)

                Button(LocalizedStringKey("gallery.clear")) {
                    selectedPaths.removeAll()
                }
                .font(.caption.weight(.semibold))
                .foregroundColor(NxTheme.onSurfaceVariant)
                .disabled(selectedPaths.isEmpty)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .background(NxTheme.surfaceLow)
    }

    private func batchActionBar(client: NxCameraClient) -> some View {
        VStack(spacing: 10) {
            if isBatchDownloading {
                HStack(spacing: 8) {
                    ProgressView()
                        .scaleEffect(0.8)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(String(format: NSLocalizedString("gallery.batch_progress_fmt", comment: ""), batchDone, batchTotal))
                            .font(.caption.weight(.semibold).monospacedDigit())
                            .foregroundColor(NxTheme.onSurface)
                        if !batchCurrentName.isEmpty {
                            Text(batchCurrentName)
                                .font(.caption2.monospaced())
                                .foregroundColor(NxTheme.onSurfaceVariant)
                                .lineLimit(1)
                                .truncationMode(.middle)
                        }
                    }
                    Spacer()
                    Button(role: .destructive) {
                        cancelBatch()
                    } label: {
                        Text(LocalizedStringKey("action.cancel"))
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                }

                ProgressView(value: Double(batchDone), total: Double(max(1, batchTotal)))
                    .tint(NxTheme.primary)
            } else {
                HStack(spacing: 8) {
                    Text(String(format: NSLocalizedString("gallery.selected_count_fmt", comment: ""), selectedPaths.count))
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundColor(NxTheme.onSurface)
                    if let totalBytes = selectedTotalBytes {
                        Text("· \(NxURL.formatBytes(totalBytes))")
                            .font(.caption.monospacedDigit())
                            .foregroundColor(NxTheme.onSurfaceVariant)
                    }
                    Spacer()
                }

                HStack(spacing: 10) {
                    Button {
                        startBatchDownload(client: client, previewOnly: true)
                    } label: {
                        Label(LocalizedStringKey("gallery.save_preview"), systemImage: "photo")
                            .font(.subheadline.weight(.semibold))
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(selectedEntries.isEmpty)

                    Button {
                        startBatchDownload(client: client, previewOnly: false)
                    } label: {
                        Label(LocalizedStringKey("gallery.save_original"), systemImage: "arrow.down.to.line")
                            .font(.subheadline.weight(.semibold))
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(NxTheme.primary)
                    .disabled(selectedEntries.isEmpty)
                }
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .stroke(NxTheme.outlineVariant, lineWidth: 1)
        )
        .shadow(color: Color.black.opacity(0.16), radius: 12, x: 0, y: 4)
        .padding(.horizontal, 12)
        .padding(.bottom, 18)
    }

    private func handleTap(entry: MediaEntry) {
        if isSelecting {
            guard !isBatchDownloading else { return }
            if selectedPaths.contains(entry.relPath) {
                selectedPaths.remove(entry.relPath)
            } else {
                selectedPaths.insert(entry.relPath)
            }
        } else if !isBatchDownloading {
            viewerEntry = entry
        }
    }

    private func handleLongPress(entry: MediaEntry) {
        guard !isBatchDownloading else { return }
        let generator = UIImpactFeedbackGenerator(style: .medium)
        generator.impactOccurred()
        if !isSelecting {
            isSelecting = true
        }
        selectedPaths.insert(entry.relPath)
    }

    private func toggleSelectMode() {
        guard !isBatchDownloading else { return }
        isSelecting.toggle()
        if !isSelecting {
            selectedPaths.removeAll()
        }
    }

    private func startBatchDownload(client: NxCameraClient, previewOnly: Bool) {
        let targets = selectedEntries
        guard !targets.isEmpty, !isBatchDownloading else { return }

        isBatchDownloading = true
        batchDone = 0
        batchTotal = targets.count
        batchCurrentName = targets.first?.name ?? ""

        batchTask = Task {
            let authorized = await PhotoLibrarySaver.requestAddAuthorization()
            guard authorized else {
                isBatchDownloading = false
                batchCurrentName = ""
                batchTask = nil
                appState.showToast(NSLocalizedString("error.photo_permission", comment: ""))
                return
            }

            var savedCount = 0
            var failedCount = 0

            for (idx, entry) in targets.enumerated() {
                if Task.isCancelled { break }
                batchDone = idx
                batchCurrentName = entry.name

                let ok: Bool
                do {
                    if previewOnly {
                        let data: Data?
                        if let large = try await client.fetchThumb(relPath: entry.relPath, large: true) {
                            data = large
                        } else {
                            data = try await client.fetchThumb(relPath: entry.relPath, large: false)
                        }
                        if let imgData = data {
                            try await PhotoLibrarySaver.saveImageData(
                                imgData,
                                fileExtension: "jpg",
                                originalFilename: "\(entry.stem).jpg"
                            )
                            ok = true
                        } else {
                            ok = false
                        }
                    } else {
                        let tmpURL = try await client.downloadFile(relPath: entry.relPath)
                        defer { try? FileManager.default.removeItem(at: tmpURL) }
                        try await PhotoLibrarySaver.saveFile(
                            at: tmpURL,
                            isRaw: entry.isRaw,
                            isVideo: entry.isVideo,
                            originalFilename: entry.name
                        )
                        ok = true
                    }
                } catch is CancellationError {
                    break
                } catch {
                    ok = false
                }

                if ok {
                    savedCount += 1
                } else {
                    failedCount += 1
                }
                batchDone = idx + 1
            }

            let wasCancelled = Task.isCancelled
            isBatchDownloading = false
            batchCurrentName = ""
            batchTask = nil
            if wasCancelled {
                appState.showToast(String(format: NSLocalizedString("gallery.batch_cancelled_fmt", comment: ""), savedCount))
            } else if failedCount > 0 {
                appState.showToast(String(format: NSLocalizedString("gallery.batch_partial_fmt", comment: ""), savedCount, failedCount))
            } else {
                appState.showToast(String(format: NSLocalizedString("gallery.batch_done_fmt", comment: ""), savedCount))
                selectedPaths.removeAll()
                isSelecting = false
            }
        }
    }

    private func cancelBatch() {
        batchTask?.cancel()
        batchTask = nil
    }

    private func loadFoldersAndMedia(client: NxCameraClient) async {
        isLoading = true
        errorMessage = nil
        do {
            let list = try await client.listFolders()
            folders = list
            if let first = list.first {
                let target = list.contains(selectedFolder) ? selectedFolder : first
                selectedFolder = target
                await loadMedia(client: client, folder: target)
            } else {
                entries = []
                selectedPaths.removeAll()
            }
        } catch {
            errorMessage = error.localizedDescription
        }
        isLoading = false
    }

    private func loadMedia(client: NxCameraClient, folder: String) async {
        guard !folder.isEmpty else { return }
        isLoading = true
        errorMessage = nil
        do {
            let loaded = try await client.listMedia(folder: folder)
            entries = loaded
            let validPaths = Set(loaded.map(\.relPath))
            selectedPaths = selectedPaths.intersection(validPaths)
        } catch {
            errorMessage = error.localizedDescription
        }
        isLoading = false
    }
}

private struct GalleryThumbCell: View {
    let client: NxCameraClient
    let entry: MediaEntry
    let isSelecting: Bool
    let isSelected: Bool

    @State private var image: UIImage?
    @State private var unavailable = false

    var body: some View {
        ZStack {
            Color(uiColor: .secondarySystemBackground)
                .aspectRatio(3.0 / 2.0, contentMode: .fill)

            if let image = image {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
                    .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
                    .clipped()
            } else if unavailable {
                Image(systemName: entry.isRaw ? "camera.metering.matrix" : "photo")
                    .foregroundColor(NxTheme.onSurfaceVariant)
            } else {
                ProgressView()
                    .scaleEffect(0.7)
            }

            if isSelecting && isSelected {
                Color.black.opacity(0.24)
            }

            if entry.isRaw || entry.isVideo {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Text(entry.isRaw ? "RAW" : "MP4")
                            .font(.system(size: 9, weight: .bold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 5)
                            .padding(.vertical, 2)
                            .background(Color.black.opacity(0.68))
                            .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                            .padding(4)
                    }
                }
            }

            if isSelecting {
                VStack {
                    HStack {
                        Spacer()
                        ZStack {
                            Circle()
                                .fill(isSelected ? NxTheme.primary : Color.black.opacity(0.42))
                                .frame(width: 22, height: 22)
                            Circle()
                                .stroke(Color.white, lineWidth: 1.5)
                                .frame(width: 22, height: 22)
                            if isSelected {
                                Image(systemName: "checkmark")
                                    .font(.system(size: 11, weight: .bold))
                                    .foregroundColor(.white)
                            }
                        }
                        .padding(5)
                    }
                    Spacer()
                }
            }
        }
        .aspectRatio(3.0 / 2.0, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 6, style: .continuous)
                .stroke(isSelecting && isSelected ? NxTheme.primary : Color.clear, lineWidth: 2.5)
        )
        .contentShape(Rectangle())
        .task(id: entry.relPath) {
            guard image == nil, !unavailable else { return }
            do {
                if let data = try await client.fetchThumb(relPath: entry.relPath, large: false),
                   let ui = UIImage(data: data) {
                    image = ui
                } else {
                    // HTTP 204 or unavailable thumbnail
                    unavailable = true
                }
            } catch {
                unavailable = true
            }
        }
    }
}

private struct PhotoViewerSheet: View {
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss

    let client: NxCameraClient
    let entry: MediaEntry

    @State private var previewImage: UIImage?
    @State private var isLoading = true
    @State private var isSaving = false
    @State private var statusText: String?

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if let previewImage = previewImage {
                ZoomableImageView(image: previewImage)
                    .ignoresSafeArea()
            } else if isLoading {
                ProgressView()
                    .tint(.white)
            } else {
                VStack(spacing: 8) {
                    Image(systemName: "photo")
                        .font(.largeTitle)
                        .foregroundColor(.gray)
                    Text(LocalizedStringKey("gallery.preview_unavailable"))
                        .font(.subheadline)
                        .foregroundColor(.gray)
                }
            }

            VStack {
                HStack {
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.headline)
                            .foregroundColor(.white)
                            .padding(10)
                            .background(Color.black.opacity(0.55))
                            .clipShape(Circle())
                    }

                    Spacer()

                    VStack(alignment: .trailing, spacing: 2) {
                        Text(entry.name)
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.white)
                        Text(NxURL.formatBytes(entry.size))
                            .font(.caption2)
                            .foregroundColor(.white.opacity(0.8))
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(0.45))
                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                }
                .padding()

                Spacer()

                HStack(spacing: 12) {
                    if entry.isRaw {
                        Button {
                            Task { await savePreview() }
                        } label: {
                            Label(LocalizedStringKey("gallery.save_preview"), systemImage: "square.and.arrow.down")
                                .font(.subheadline.weight(.semibold))
                        }
                        .buttonStyle(.bordered)
                        .tint(.white)
                        .disabled(isSaving || previewImage == nil)
                    }

                    Button {
                        Task { await saveOriginal() }
                    } label: {
                        HStack {
                            if isSaving {
                                ProgressView().tint(.black).scaleEffect(0.8)
                            } else {
                                Image(systemName: "arrow.down.to.line")
                            }
                            Text(LocalizedStringKey("gallery.save_original"))
                                .fontWeight(.semibold)
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.white)
                    .foregroundColor(.black)
                    .disabled(isSaving)
                }
                .padding(.bottom, 8)

                if let statusText = statusText {
                    Text(statusText)
                        .font(.caption)
                        .foregroundColor(.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Color.black.opacity(0.7))
                        .clipShape(Capsule())
                        .padding(.bottom, 16)
                } else {
                    Spacer().frame(height: 22)
                }
            }
        }
        .task(id: entry.relPath) {
            isLoading = true
            if let data = try? await client.fetchThumb(relPath: entry.relPath, large: true),
               let img = UIImage(data: data) {
                previewImage = img
            } else if let small = try? await client.fetchThumb(relPath: entry.relPath, large: false),
                      let img = UIImage(data: small) {
                previewImage = img
            }
            isLoading = false
        }
    }

    private func savePreview() async {
        guard let img = previewImage, let data = img.jpegData(compressionQuality: 0.94) else { return }
        isSaving = true
        defer { isSaving = false }
        do {
            try await PhotoLibrarySaver.saveImageData(
                data,
                fileExtension: "jpg",
                originalFilename: "\(entry.stem).jpg"
            )
            statusText = NSLocalizedString("gallery.saved", comment: "")
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func saveOriginal() async {
        isSaving = true
        statusText = NSLocalizedString("gallery.downloading", comment: "")
        defer { isSaving = false }
        do {
            let tmpURL = try await client.downloadFile(relPath: entry.relPath)
            defer { try? FileManager.default.removeItem(at: tmpURL) }
            try await PhotoLibrarySaver.saveFile(
                at: tmpURL,
                isRaw: entry.isRaw,
                isVideo: entry.isVideo,
                originalFilename: entry.name
            )
            statusText = NSLocalizedString("gallery.saved", comment: "")
        } catch {
            statusText = error.localizedDescription
        }
    }
}

/// Native 120 Hz pinch-to-zoom and double-tap `UIScrollView` wrapper.
struct ZoomableImageView: UIViewRepresentable {
    let image: UIImage

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> UIScrollView {
        let scroll = UIScrollView()
        scroll.backgroundColor = .clear
        scroll.minimumZoomScale = 1.0
        scroll.maximumZoomScale = 6.0
        scroll.showsVerticalScrollIndicator = false
        scroll.showsHorizontalScrollIndicator = false
        scroll.delegate = context.coordinator

        let imageView = UIImageView(image: image)
        imageView.contentMode = .scaleAspectFit
        imageView.frame = scroll.bounds
        imageView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        scroll.addSubview(imageView)
        context.coordinator.imageView = imageView

        let doubleTap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.handleDoubleTap(_:)))
        doubleTap.numberOfTapsRequired = 2
        scroll.addGestureRecognizer(doubleTap)
        return scroll
    }

    func updateUIView(_ scroll: UIScrollView, context: Context) {
        context.coordinator.imageView?.image = image
    }

    final class Coordinator: NSObject, UIScrollViewDelegate {
        weak var imageView: UIImageView?

        func viewForZooming(in scrollView: UIScrollView) -> UIView? {
            imageView
        }

        @objc func handleDoubleTap(_ gesture: UITapGestureRecognizer) {
            guard let scroll = gesture.view as? UIScrollView else { return }
            if scroll.zoomScale > 1.05 {
                scroll.setZoomScale(1.0, animated: true)
            } else {
                let point = gesture.location(in: imageView)
                let size = CGSize(width: scroll.bounds.width / 2.5, height: scroll.bounds.height / 2.5)
                let rect = CGRect(x: point.x - size.width / 2, y: point.y - size.height / 2, width: size.width, height: size.height)
                scroll.zoom(to: rect, animated: true)
            }
        }
    }
}

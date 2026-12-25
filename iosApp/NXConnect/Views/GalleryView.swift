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

    private let columns = [
        GridItem(.adaptive(minimum: 108, maximum: 160), spacing: 4)
    ]

    var body: some View {
        NavigationStack {
            Group {
                if let client = appState.client {
                    VStack(spacing: 0) {
                        if !folders.isEmpty {
                            folderBar(client: client)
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
                                        GalleryThumbCell(client: client, entry: entry)
                                            .onTapGesture {
                                                viewerEntry = entry
                                            }
                                    }
                                }
                                .padding(4)
                            }
                            .refreshable {
                                await loadMedia(client: client, folder: selectedFolder)
                            }
                        }
                    }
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

    private func folderBar(client: NxCameraClient) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(folders, id: \.self) { folder in
                    let active = folder == selectedFolder
                    Button {
                        selectedFolder = folder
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
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
        .background(NxTheme.surfaceLow)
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
            entries = try await client.listMedia(folder: folder)
        } catch {
            errorMessage = error.localizedDescription
        }
        isLoading = false
    }
}

private struct GalleryThumbCell: View {
    let client: NxCameraClient
    let entry: MediaEntry

    @State private var image: UIImage?
    @State private var unavailable = false

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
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

            if entry.isRaw || entry.isVideo {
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
        .aspectRatio(3.0 / 2.0, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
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
            try await PhotoLibrarySaver.saveImageData(data, fileExtension: "jpg")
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
            try await PhotoLibrarySaver.saveFile(at: tmpURL, isRaw: entry.isRaw)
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

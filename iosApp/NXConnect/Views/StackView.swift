// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import ImageIO
import PhotosUI
import SwiftUI
import UIKit

/// Offline multi-frame high-ISO denoise stacking tool (works with or without a camera connection).
struct StackView: View {
    @EnvironmentObject private var appState: AppState

    @State private var pickerItems: [PhotosPickerItem] = []
    @State private var frames: [PickedFrame] = []
    @State private var isLoadingSelection = false

    @State private var resolution: BurstDenoiseEngine.ResolutionPreset = .balanced
    @State private var alignFrames = true
    @State private var ghostRejection: Double = 0.55

    @State private var isProcessing = false
    @State private var progressStep = 0
    @State private var progressTotal = 1
    @State private var progressLabel = ""
    @State private var stackTask: Task<Void, Never>?

    @State private var result: BurstDenoiseEngine.StackResult?
    @State private var beforeImage: UIImage?
    @State private var afterImage: UIImage?
    @State private var showBefore = false
    @State private var showFullScreenCompare = false
    @State private var isSaving = false
    @State private var savedToPhotos = false
    @State private var errorMessage: String?

    private struct PickedFrame: Identifiable {
        let id = UUID()
        let pickerItemIdentifier: String?
        let data: Data
        let thumbnail: UIImage
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                selectionCard
                settingsCard
                actionCard
                if let result = result, let afterImage = afterImage {
                    resultCard(result: result, afterImage: afterImage)
                }
            }
            .padding(16)
            .padding(.bottom, 28)
        }
        .background(NxTheme.background)
        .onChange(of: pickerItems) { newItems in
            Task { await loadPickedItems(newItems) }
        }
        .onDisappear {
            stackTask?.cancel()
        }
        .fullScreenCover(isPresented: $showFullScreenCompare) {
            if let afterImage = afterImage {
                StackCompareFullScreen(
                    beforeImage: beforeImage,
                    afterImage: afterImage,
                    initialShowBefore: showBefore
                )
            }
        }
    }

    // MARK: - Cards

    private var selectionCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(LocalizedStringKey("stack.section.frames"))
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(NxTheme.onSurface)
                    Text(LocalizedStringKey("stack.subtitle"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
                Spacer()
                Text("\(frames.count) / \(BurstDenoiseEngine.maxFrames)")
                    .font(.caption.monospacedDigit().weight(.semibold))
                    .foregroundColor(frames.count >= BurstDenoiseEngine.minFrames ? NxTheme.ok : NxTheme.onSurfaceVariant)
                    .padding(.horizontal, 9)
                    .padding(.vertical, 4)
                    .background(frames.count >= BurstDenoiseEngine.minFrames ? NxTheme.secondaryContainer : NxTheme.surfaceVariant)
                    .clipShape(Capsule())
            }

            if !frames.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        ForEach(Array(frames.enumerated()), id: \.element.id) { index, frame in
                            ZStack(alignment: .topTrailing) {
                                Image(uiImage: frame.thumbnail)
                                    .resizable()
                                    .scaledToFill()
                                    .frame(width: 78, height: 64)
                                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                                            .stroke(index == 0 ? NxTheme.primary : NxTheme.outlineVariant, lineWidth: index == 0 ? 2 : 1)
                                    )

                                if index == 0 {
                                    Text(LocalizedStringKey("stack.ref_badge"))
                                        .font(.system(size: 9, weight: .bold))
                                        .foregroundColor(.white)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 2)
                                        .background(NxTheme.primary)
                                        .clipShape(Capsule())
                                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomLeading)
                                        .padding(4)
                                }

                                Button {
                                    removeFrame(at: index)
                                } label: {
                                    Image(systemName: "xmark.circle.fill")
                                        .font(.system(size: 18))
                                        .foregroundStyle(.white, Color.black.opacity(0.68))
                                }
                                .padding(3)
                                .disabled(isProcessing)
                            }
                            .frame(width: 78, height: 64)
                        }
                    }
                    .padding(.vertical, 2)
                }
            }

            HStack(spacing: 10) {
                PhotosPicker(
                    selection: $pickerItems,
                    maxSelectionCount: BurstDenoiseEngine.maxFrames,
                    matching: .images,
                    preferredItemEncoding: .current
                ) {
                    Label(
                        LocalizedStringKey(frames.isEmpty ? "stack.pick_photos" : "stack.edit_photos"),
                        systemImage: "photo.stack"
                    )
                    .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .tint(NxTheme.primary)
                .disabled(isProcessing || isLoadingSelection)

                if !frames.isEmpty {
                    Button(LocalizedStringKey("stack.clear")) {
                        clearAllFrames()
                    }
                    .buttonStyle(.bordered)
                    .disabled(isProcessing || isLoadingSelection)
                }
            }

            if isLoadingSelection {
                HStack(spacing: 8) {
                    ProgressView().scaleEffect(0.8)
                    Text(LocalizedStringKey("stack.loading_photos"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
            } else if frames.count == 1 {
                Text(LocalizedStringKey("stack.hint.min_two"))
                    .font(.caption)
                    .foregroundColor(NxTheme.warn)
            }
        }
        .nxCard()
    }

    private var settingsCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(LocalizedStringKey("stack.section.settings"))
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.onSurface)

            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(LocalizedStringKey("stack.resolution"))
                        .font(.caption.weight(.medium))
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Spacer()
                    Text("\(resolution.maxLongEdge) px")
                        .font(.caption.monospacedDigit())
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
                Picker("", selection: $resolution) {
                    ForEach(BurstDenoiseEngine.ResolutionPreset.allCases) { preset in
                        Text(LocalizedStringKey(preset.titleKey)).tag(preset)
                    }
                }
                .pickerStyle(.segmented)
                .disabled(isProcessing)
            }

            Divider()

            Toggle(isOn: $alignFrames) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(LocalizedStringKey("stack.align_toggle"))
                        .font(.subheadline)
                    Text(LocalizedStringKey("stack.align_hint"))
                        .font(.caption2)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
            }
            .disabled(isProcessing)

            Divider()

            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(LocalizedStringKey("stack.ghost_rejection"))
                        .font(.subheadline)
                    Spacer()
                    Text("\(Int((ghostRejection * 100).rounded()))%")
                        .font(.caption.monospacedDigit().weight(.semibold))
                        .foregroundColor(NxTheme.primary)
                }
                Slider(value: $ghostRejection, in: 0...1, step: 0.05)
                    .tint(NxTheme.primary)
                    .disabled(isProcessing)
                HStack {
                    Text(LocalizedStringKey("stack.ghost_low"))
                    Spacer()
                    Text(LocalizedStringKey("stack.ghost_balanced"))
                    Spacer()
                    Text(LocalizedStringKey("stack.ghost_high"))
                }
                .font(.caption2)
                .foregroundColor(NxTheme.onSurfaceVariant)
            }
        }
        .nxCard()
    }

    private var actionCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                Button {
                    startStacking()
                } label: {
                    Label(
                        LocalizedStringKey(isProcessing ? "stack.processing" : "stack.process"),
                        systemImage: "sparkles"
                    )
                    .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .tint(NxTheme.primary)
                .disabled(isProcessing || isLoadingSelection || frames.count < BurstDenoiseEngine.minFrames)

                if isProcessing {
                    Button(LocalizedStringKey("action.cancel"), role: .cancel) {
                        stackTask?.cancel()
                    }
                    .buttonStyle(.bordered)
                }
            }

            if isProcessing {
                VStack(alignment: .leading, spacing: 6) {
                    ProgressView(
                        value: Double(min(progressStep, max(1, progressTotal))),
                        total: Double(max(1, progressTotal))
                    )
                    .tint(NxTheme.primary)
                    HStack {
                        Text(progressLabel)
                            .font(.caption)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                            .lineLimit(1)
                        Spacer()
                        Text("\(Int((Double(progressStep) / Double(max(1, progressTotal)) * 100).rounded()))%")
                            .font(.caption.monospacedDigit())
                            .foregroundColor(NxTheme.onSurfaceVariant)
                    }
                }
            }

            if let errorMessage = errorMessage {
                Text(errorMessage)
                    .font(.caption)
                    .foregroundColor(NxTheme.error)
            }
        }
        .nxCard()
    }

    private func resultCard(result: BurstDenoiseEngine.StackResult, afterImage: UIImage) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(LocalizedStringKey("stack.section.result"))
                    .font(.subheadline.weight(.semibold))
                    .foregroundColor(NxTheme.onSurface)
                Spacer()
                if result.exifPreserved {
                    Text(result.referenceISO.map { "EXIF · ISO \($0)" } ?? "EXIF")
                        .font(.caption2.weight(.semibold))
                        .foregroundColor(NxTheme.secondary)
                        .padding(.horizontal, 7)
                        .padding(.vertical, 3)
                        .background(NxTheme.secondaryContainer)
                        .clipShape(Capsule())
                }
            }

            // Before / After aspect-fit comparison preview
            ZStack {
                Color.black
                Image(uiImage: (showBefore ? beforeImage : afterImage) ?? afterImage)
                    .resizable()
                    .scaledToFit()

                VStack {
                    HStack {
                        Text(LocalizedStringKey(showBefore ? "stack.label.before" : "stack.label.after"))
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(showBefore ? Color.black.opacity(0.68) : NxTheme.primary.opacity(0.92))
                            .clipShape(Capsule())
                        Spacer()
                        Button {
                            showFullScreenCompare = true
                        } label: {
                            Image(systemName: "arrow.up.left.and.arrow.down.right")
                                .font(.caption.weight(.semibold))
                                .foregroundColor(.white)
                                .padding(7)
                                .background(Color.black.opacity(0.6))
                                .clipShape(Circle())
                        }
                    }
                    .padding(10)
                    Spacer()
                }
            }
            .aspectRatio(
                CGFloat(max(1, result.width)) / CGFloat(max(1, result.height)),
                contentMode: .fit
            )
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .stroke(NxTheme.outlineVariant, lineWidth: 1)
            )
            .contentShape(Rectangle())
            .onTapGesture {
                withAnimation(.easeInOut(duration: 0.12)) {
                    showBefore.toggle()
                }
            }

            HStack(spacing: 10) {
                Picker("", selection: $showBefore) {
                    Text(LocalizedStringKey("stack.label.after")).tag(false)
                    Text(LocalizedStringKey("stack.label.before")).tag(true)
                }
                .pickerStyle(.segmented)

                Text(LocalizedStringKey("stack.hold_before"))
                    .font(.caption.weight(.semibold))
                    .foregroundColor(showBefore ? .white : NxTheme.onSurface)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(showBefore ? NxTheme.primary : NxTheme.surfaceVariant)
                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                    .gesture(
                        DragGesture(minimumDistance: 0)
                            .onChanged { _ in
                                if !showBefore { showBefore = true }
                            }
                            .onEnded { _ in
                                showBefore = false
                            }
                    )
            }

            // Metadata summary
            VStack(spacing: 6) {
                metaRow(
                    key: "stack.meta.merged",
                    value: result.rejectedIndices.isEmpty
                        ? "\(result.mergedFrames) / \(result.totalFrames)"
                        : "\(result.mergedFrames) / \(result.totalFrames) (–\(result.rejectedIndices.count))"
                )
                metaRow(
                    key: "stack.meta.shifts",
                    value: formatShiftsSummary(result.shifts)
                )
                metaRow(
                    key: "stack.meta.output",
                    value: "\(result.width)×\(result.height) · \(NxURL.formatBytes(Int64(result.outputJPEGData.count)))"
                )
                metaRow(
                    key: "stack.meta.time",
                    value: String(format: "%.1f s · σ=%.1f", result.elapsedSeconds, result.noiseSigma)
                )
            }
            .padding(10)
            .background(NxTheme.surfaceLow)
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))

            Button {
                Task { await saveOutput(result.outputJPEGData) }
            } label: {
                HStack {
                    if isSaving {
                        ProgressView().tint(.white).scaleEffect(0.8)
                    } else {
                        Image(systemName: savedToPhotos ? "checkmark.circle.fill" : "square.and.arrow.down")
                    }
                    Text(LocalizedStringKey(savedToPhotos ? "stack.saved" : "stack.save_photos"))
                        .fontWeight(.semibold)
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(savedToPhotos ? NxTheme.ok : NxTheme.primary)
            .disabled(isSaving)
        }
        .nxCard()
    }

    private func metaRow(key: String, value: String) -> some View {
        HStack(alignment: .firstTextBaseline) {
            Text(LocalizedStringKey(key))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
            Spacer()
            Text(value)
                .font(.caption.monospacedDigit().weight(.medium))
                .foregroundColor(NxTheme.onSurface)
                .multilineTextAlignment(.trailing)
        }
    }

    // MARK: - Actions

    private func loadPickedItems(_ items: [PhotosPickerItem]) async {
        guard !items.isEmpty else {
            frames = []
            return
        }
        isLoadingSelection = true
        errorMessage = nil

        var existingById: [String: PickedFrame] = [:]
        for f in frames {
            if let id = f.pickerItemIdentifier {
                existingById[id] = f
            }
        }

        var loaded: [PickedFrame] = []
        loaded.reserveCapacity(min(items.count, BurstDenoiseEngine.maxFrames))

        for item in items.prefix(BurstDenoiseEngine.maxFrames) {
            if let id = item.itemIdentifier, let cached = existingById[id] {
                loaded.append(cached)
                continue
            }
            do {
                if let data = try await item.loadTransferable(type: Data.self),
                   let thumb = makeStripThumbnail(from: data, maxEdge: 200) {
                    loaded.append(
                        PickedFrame(
                            pickerItemIdentifier: item.itemIdentifier,
                            data: data,
                            thumbnail: thumb
                        )
                    )
                }
            } catch {
                errorMessage = error.localizedDescription
            }
        }

        frames = loaded
        result = nil
        beforeImage = nil
        afterImage = nil
        savedToPhotos = false
        isLoadingSelection = false
    }

    private func removeFrame(at index: Int) {
        guard frames.indices.contains(index) else { return }
        let removed = frames.remove(at: index)
        if let id = removed.pickerItemIdentifier {
            pickerItems.removeAll { $0.itemIdentifier == id }
        } else if pickerItems.indices.contains(index) {
            pickerItems.remove(at: index)
        }
        result = nil
        beforeImage = nil
        afterImage = nil
        savedToPhotos = false
    }

    private func clearAllFrames() {
        frames = []
        pickerItems = []
        result = nil
        beforeImage = nil
        afterImage = nil
        savedToPhotos = false
        errorMessage = nil
    }

    private func startStacking() {
        guard frames.count >= BurstDenoiseEngine.minFrames, !isProcessing else { return }
        isProcessing = true
        errorMessage = nil
        savedToPhotos = false
        showBefore = false
        progressStep = 0
        progressTotal = frames.count + 2
        progressLabel = NSLocalizedString("stack.processing", comment: "")

        let frameData = frames.map(\.data)
        let options = BurstDenoiseEngine.Options(
            resolution: resolution,
            alignFrames: alignFrames,
            ghostRejection: ghostRejection,
            jpegQuality: BurstDenoiseEngine.defaultJPEGQuality
        )

        stackTask = Task {
            do {
                let output = try await BurstDenoiseEngine.stack(
                    frames: frameData,
                    options: options
                ) { step, total, label in
                    Task { @MainActor in
                        guard isProcessing else { return }
                        if step >= progressStep {
                            progressStep = step
                        }
                        progressTotal = total
                        progressLabel = label
                    }
                }
                guard !Task.isCancelled else { return }
                let before = UIImage(data: output.beforePreviewJPEGData)
                let after = UIImage(data: output.outputJPEGData)
                result = output
                beforeImage = before
                afterImage = after
                appState.showToast(NSLocalizedString("stack.toast.done", comment: ""))
            } catch is CancellationError {
                appState.showToast(NSLocalizedString("stack.toast.cancelled", comment: ""))
            } catch {
                errorMessage = error.localizedDescription
            }
            isProcessing = false
            stackTask = nil
        }
    }

    private func saveOutput(_ jpegData: Data) async {
        guard !isSaving else { return }
        isSaving = true
        defer { isSaving = false }
        do {
            try await PhotoLibrarySaver.saveImageData(jpegData, fileExtension: "jpg")
            savedToPhotos = true
            appState.showToast(NSLocalizedString("gallery.saved", comment: ""))
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func makeStripThumbnail(from data: Data, maxEdge: Int) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maxEdge
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(source, 0, opts as CFDictionary) else {
            return UIImage(data: data)
        }
        return UIImage(cgImage: cg)
    }

    private func formatShiftsSummary(_ shifts: [BurstDenoiseEngine.FrameShift]) -> String {
        let extras = shifts.filter { $0.frameIndex > 0 && $0.accepted }
        guard !extras.isEmpty else { return "0, 0 px" }
        let parts = extras.prefix(4).map { s in
            "(\(s.dx),\(s.dy))"
        }
        let suffix = extras.count > 4 ? " …" : ""
        return parts.joined(separator: " ") + suffix + " px"
    }
}

private struct StackCompareFullScreen: View {
    @Environment(\.dismiss) private var dismiss

    let beforeImage: UIImage?
    let afterImage: UIImage
    @State private var showBefore: Bool

    init(beforeImage: UIImage?, afterImage: UIImage, initialShowBefore: Bool) {
        self.beforeImage = beforeImage
        self.afterImage = afterImage
        _showBefore = State(initialValue: initialShowBefore)
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            ZoomableImageView(image: (showBefore ? beforeImage : afterImage) ?? afterImage)
                .ignoresSafeArea()

            VStack {
                HStack {
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.headline)
                            .foregroundColor(.white)
                            .padding(10)
                            .background(Color.black.opacity(0.6))
                            .clipShape(Circle())
                    }
                    Spacer()
                    Text(LocalizedStringKey(showBefore ? "stack.label.before" : "stack.label.after"))
                        .font(.caption.weight(.bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(showBefore ? Color.black.opacity(0.7) : NxTheme.primary)
                        .clipShape(Capsule())
                }
                .padding()

                Spacer()

                Picker("", selection: $showBefore) {
                    Text(LocalizedStringKey("stack.label.after")).tag(false)
                    Text(LocalizedStringKey("stack.label.before")).tag(true)
                }
                .pickerStyle(.segmented)
                .frame(maxWidth: 260)
                .padding(.bottom, 24)
            }
        }
    }
}

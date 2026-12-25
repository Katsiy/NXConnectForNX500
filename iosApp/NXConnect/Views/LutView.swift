// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private enum LutStudioTab: String, CaseIterable, Identifiable {
    case standard
    case favorites
    case vlog
    case trash

    var id: String { rawValue }
}

private struct LutPreviewSelection: Equatable {
    enum SourceKind: Equatable {
        case camera
        case imported
    }

    let label: String
    let sourceKind: SourceKind
    let domain: NxLutClient.Domain
    let slotBytes: Data
    let cameraItem: NxLutClient.LutItem?
}

private struct StagedLutImport {
    let fileName: String
    let format: String
    let cubeSize: Int?
    let title: String?
    let suggestedName: String
    let slotBytes: Data
}

@MainActor
private final class LutStudioController: ObservableObject {
    let slotCache = LutSlotCache(maxEntries: 48)

    @Published var previewSource: NxLutCodec.RgbaBuffer
    @Published var renderedImage: UIImage?
    @Published var previewSelection: LutPreviewSelection?

    @Published var strengthPct: Double = 100
    @Published var isHoldingOriginal = false
    @Published var isToggleOriginal = false

    @Published var lutState: NxLutClient.CameraLutState?
    @Published var stockA17Bytes: Data?
    @Published var cacheVersion: Int = 0
    @Published var currentTab: LutStudioTab = .standard
    @Published var searchQuery: String = ""

    @Published var isLoadingState = false
    @Published var isBusy = false
    @Published var isPreviewLoading = false
    @Published var statusMessage: String?
    @Published var errorMessage: String?

    @Published var stagedImport: StagedLutImport?
    @Published var importNameInput: String = ""
    @Published var importDomain: NxLutClient.Domain = .std

    @Published var pendingTrashItem: NxLutClient.LutItem?

    private var attachedClientIP: String?
    private var renderTask: Task<Void, Never>?
    private var fetchSlotTask: Task<Void, Never>?
    private var loadStateTask: Task<Void, Never>?

    init() {
        let chart = NxLutCodec.createSampleChart(width: 640, height: 400)
        if let buffer = NxLutCodec.preparePreviewSource(
            chart,
            label: NSLocalizedString("lut.source.sample", comment: ""),
            isBuiltInSample: true,
            maxDim: NxLutCodec.defaultMaxPreviewDim
        ) {
            self.previewSource = buffer
        } else {
            self.previewSource = NxLutCodec.RgbaBuffer(
                width: 1,
                height: 1,
                pixels: [128, 128, 128, 255],
                label: NSLocalizedString("lut.source.sample", comment: ""),
                isBuiltInSample: true,
                originalImage: chart
            )
        }
    }

    func attach(client: NxCameraClient?) {
        let ip = client?.ip
        guard attachedClientIP != ip else { return }
        attachedClientIP = ip
        loadStateTask?.cancel()
        fetchSlotTask?.cancel()
        lutState = nil
        stockA17Bytes = nil
        errorMessage = nil

        if let client = client, client.caps.lut {
            stockA17Bytes = slotCache.getStock(ip: client.ip)
            reload(client: client, clearCache: false)
        } else if previewSelection?.sourceKind == .camera {
            previewSelection = nil
            renderedImage = nil
        }
    }

    func reload(client: NxCameraClient, clearCache: Bool = false) {
        loadStateTask?.cancel()
        isLoadingState = true
        errorMessage = nil

        loadStateTask = Task { [weak self] in
            guard let self = self else { return }
            if clearCache {
                self.slotCache.clearForCamera(ip: client.ip)
                self.cacheVersion &+= 1
                self.stockA17Bytes = nil
            }
            do {
                let loaded = try await NxLutClient.fetchState(client: client)
                guard !Task.isCancelled, self.attachedClientIP == client.ip else { return }
                self.lutState = loaded

                if !loaded.supported {
                    self.statusMessage = NSLocalizedString("lut.v2_required", comment: "")
                } else {
                    if loaded.stockPresent && self.stockA17Bytes == nil {
                        if let cached = self.slotCache.getStock(ip: client.ip) {
                            self.stockA17Bytes = cached
                        } else if let fetched = await NxLutClient.downloadStockA17(client: client) {
                            guard !Task.isCancelled, self.attachedClientIP == client.ip else { return }
                            self.slotCache.putStock(ip: client.ip, data: fetched)
                            self.stockA17Bytes = fetched
                            self.triggerRender()
                        }
                    }

                    if self.previewSelection == nil && self.stagedImport == nil,
                       let activeBase = loaded.activeBaseName {
                        let initial = loaded.standard.first(where: { $0.name == activeBase })
                            ?? loaded.vlog.first(where: { $0.name == activeBase })
                        if let item = initial {
                            self.previewCameraLut(client: client, item: item)
                        }
                    }
                }
            } catch {
                guard !Task.isCancelled else { return }
                self.errorMessage = error.localizedDescription
            }
            self.isLoadingState = false
        }
    }

    func selectSampleChart() {
        errorMessage = nil
        isPreviewLoading = true
        let label = NSLocalizedString("lut.source.sample", comment: "")
        Task.detached(priority: .userInitiated) { [weak self] in
            let chart = NxLutCodec.createSampleChart(width: 640, height: 400)
            let buf = NxLutCodec.preparePreviewSource(
                chart,
                label: label,
                isBuiltInSample: true,
                maxDim: NxLutCodec.defaultMaxPreviewDim
            )
            await MainActor.run {
                guard let self = self else { return }
                if let buf = buf {
                    self.previewSource = buf
                    self.triggerRender()
                }
                self.isPreviewLoading = false
            }
        }
    }

    func loadPickedPhoto(data: Data, label: String) {
        errorMessage = nil
        isPreviewLoading = true
        Task.detached(priority: .userInitiated) { [weak self] in
            guard let img = UIImage(data: data),
                  let buf = NxLutCodec.preparePreviewSource(
                      img,
                      label: label,
                      isBuiltInSample: false,
                      maxDim: NxLutCodec.defaultMaxPreviewDim
                  ) else {
                await MainActor.run {
                    self?.errorMessage = NSLocalizedString("lut.error.decode_photo", comment: "")
                    self?.isPreviewLoading = false
                }
                return
            }
            await MainActor.run {
                guard let self = self else { return }
                self.previewSource = buf
                self.triggerRender()
                self.isPreviewLoading = false
            }
        }
    }

    func loadCameraThumbnail(client: NxCameraClient) {
        errorMessage = nil
        isPreviewLoading = true
        Task { [weak self] in
            guard let self = self else { return }
            do {
                let folders = try await client.listFolders()
                guard !folders.isEmpty else {
                    throw NxError.invalidResponse(NSLocalizedString("lut.error.no_camera_photo", comment: ""))
                }
                var picked: MediaEntry?
                for folder in folders {
                    let entries = try await client.listMedia(folder: folder)
                    if let jpg = entries.first(where: { $0.isJpeg }) {
                        picked = jpg
                        break
                    }
                    if !client.isReframeOnly && client.caps.fsApi,
                       let raw = entries.first(where: { $0.isRaw }) {
                        picked = raw
                        break
                    }
                }
                guard let entry = picked,
                      let data = try await client.fetchThumb(relPath: entry.relPath, large: true) else {
                    throw NxError.invalidResponse(NSLocalizedString("lut.error.no_camera_photo", comment: ""))
                }
                self.loadPickedPhoto(data: data, label: entry.name)
            } catch {
                self.errorMessage = error.localizedDescription
                self.isPreviewLoading = false
            }
        }
    }

    func updateStrength(_ newPct: Double) {
        let clamped = min(max(newPct.rounded(), 0), 100)
        strengthPct = clamped
        triggerRender()
    }

    func previewCameraLut(client: NxCameraClient, item: NxLutClient.LutItem) {
        fetchSlotTask?.cancel()
        errorMessage = nil

        if let cached = slotCache.getSlot(ip: client.ip, domain: item.domain, name: item.name) {
            stagedImport = nil
            previewSelection = LutPreviewSelection(
                label: item.name,
                sourceKind: .camera,
                domain: item.domain,
                slotBytes: cached,
                cameraItem: item
            )
            isToggleOriginal = false
            triggerRender()
            return
        }

        isPreviewLoading = true
        fetchSlotTask = Task { [weak self] in
            guard let self = self else { return }
            do {
                let bytes = try await NxLutClient.downloadLutSlot(
                    client: client,
                    name: item.name,
                    domain: item.domain
                )
                guard !Task.isCancelled else { return }
                self.slotCache.putSlot(ip: client.ip, domain: item.domain, name: item.name, data: bytes)
                self.cacheVersion &+= 1
                self.stagedImport = nil
                self.previewSelection = LutPreviewSelection(
                    label: item.name,
                    sourceKind: .camera,
                    domain: item.domain,
                    slotBytes: bytes,
                    cameraItem: item
                )
                self.isToggleOriginal = false
                self.triggerRender()
            } catch {
                guard !Task.isCancelled else { return }
                self.errorMessage = error.localizedDescription
            }
            self.isPreviewLoading = false
        }
    }

    func importFile(url: URL) {
        errorMessage = nil
        isPreviewLoading = true
        let fileName = url.lastPathComponent
        let ext = url.pathExtension.lowercased()

        Task.detached(priority: .userInitiated) { [weak self] in
            let accessed = url.startAccessingSecurityScopedResource()
            defer { if accessed { url.stopAccessingSecurityScopedResource() } }
            do {
                let raw = try Data(contentsOf: url)
                let staged: StagedLutImport

                if ext == "bin" || (ext != "cube" && NxLutCodec.isValidNativeSlot(raw)) {
                    let normalized = try NxLutCodec.normalizeToSlot(raw)
                    staged = StagedLutImport(
                        fileName: fileName,
                        format: ".bin (\(raw.count) B)",
                        cubeSize: NxLutCodec.gridSize,
                        title: nil,
                        suggestedName: NxLutCodec.sanitizeLutName(fileName),
                        slotBytes: normalized
                    )
                } else {
                    guard let text = String(data: raw, encoding: .utf8) ?? String(data: raw, encoding: .ascii) else {
                        throw NxLutCodec.CodecError.invalidCubeHeader("Unable to read .cube file as UTF-8 text.")
                    }
                    let cube = try NxLutCodec.parseCube(text)
                    let slot = NxLutCodec.compileCubeToNativeSlot(cube)
                    staged = StagedLutImport(
                        fileName: fileName,
                        format: ".cube \(cube.size)³",
                        cubeSize: cube.size,
                        title: cube.title,
                        suggestedName: NxLutCodec.sanitizeLutName(fileName),
                        slotBytes: slot
                    )
                }

                await MainActor.run {
                    guard let self = self else { return }
                    self.stagedImport = staged
                    self.importNameInput = staged.suggestedName
                    self.importDomain = self.currentTab == .vlog ? .vlog : .std
                    self.previewSelection = LutPreviewSelection(
                        label: staged.suggestedName,
                        sourceKind: .imported,
                        domain: self.importDomain,
                        slotBytes: staged.slotBytes,
                        cameraItem: nil
                    )
                    self.isToggleOriginal = false
                    self.isPreviewLoading = false
                    self.triggerRender()
                }
            } catch {
                await MainActor.run {
                    self?.errorMessage = error.localizedDescription
                    self?.isPreviewLoading = false
                }
            }
        }
    }

    func discardStagedImport() {
        stagedImport = nil
        if previewSelection?.sourceKind == .imported {
            previewSelection = nil
            renderedImage = nil
        }
    }

    func uploadStagedImport(
        client: NxCameraClient,
        applyAfter: Bool,
        toast: @escaping @MainActor (String) -> Void
    ) {
        guard let staged = stagedImport else { return }
        let name = importNameInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard NxLutCodec.isValidImportName(name) else {
            errorMessage = NSLocalizedString("lut.error.invalid_name", comment: "")
            return
        }
        let domain = importDomain
        let pct = Int(strengthPct.rounded())
        isBusy = true
        errorMessage = nil

        Task { [weak self] in
            guard let self = self else { return }
            defer { self.isBusy = false }
            do {
                let uploadMsg = try await NxLutClient.uploadLutSlot(
                    client: client,
                    name: name,
                    slotBytes: staged.slotBytes,
                    domain: domain
                )
                self.slotCache.putSlot(ip: client.ip, domain: domain, name: name, data: staged.slotBytes)
                self.cacheVersion &+= 1
                self.stagedImport = nil

                var msg = uploadMsg
                if applyAfter {
                    let applyMsg = try await NxLutClient.apply(client: client, name: name, strengthPct: pct)
                    msg = applyMsg
                }
                let loaded = try await NxLutClient.fetchState(client: client)
                if self.attachedClientIP == client.ip {
                    self.lutState = loaded
                    let pool = domain == .vlog ? loaded.vlog : loaded.standard
                    let item = pool.first(where: { $0.name == name })
                    self.previewSelection = LutPreviewSelection(
                        label: name,
                        sourceKind: .camera,
                        domain: domain,
                        slotBytes: staged.slotBytes,
                        cameraItem: item
                    )
                    self.currentTab = domain == .vlog ? .vlog : .standard
                }
                toast(msg)
            } catch {
                self.errorMessage = error.localizedDescription
            }
        }
    }

    func runOp(
        client: NxCameraClient,
        invalidateItem: NxLutClient.LutItem? = nil,
        toast: @escaping @MainActor (String) -> Void,
        op: @escaping (NxCameraClient) async throws -> String
    ) {
        isBusy = true
        errorMessage = nil
        Task { [weak self] in
            guard let self = self else { return }
            defer { self.isBusy = false }
            do {
                let msg = try await op(client)
                if let inv = invalidateItem {
                    self.slotCache.invalidateSlot(ip: client.ip, domain: inv.domain, name: inv.name)
                    self.cacheVersion &+= 1
                    if self.previewSelection?.sourceKind == .camera &&
                        self.previewSelection?.label == inv.name {
                        self.previewSelection = nil
                        self.renderedImage = nil
                    }
                }
                let loaded = try await NxLutClient.fetchState(client: client)
                if self.attachedClientIP == client.ip {
                    self.lutState = loaded
                }
                toast(msg)
            } catch {
                self.errorMessage = error.localizedDescription
            }
        }
    }

    func triggerRender() {
        renderTask?.cancel()
        guard let selection = previewSelection else {
            renderedImage = nil
            return
        }
        let source = previewSource
        let pct = Int(strengthPct.rounded())
        let stock = stockA17Bytes
        let slot = selection.slotBytes

        renderTask = Task.detached(priority: .userInitiated) { [weak self] in
            if Task.isCancelled { return }
            let rendered = NxLutCodec.applySlotToBuffer(
                source,
                slot: slot,
                strengthPercent: pct,
                stockBase: stock
            )
            if Task.isCancelled { return }
            await MainActor.run {
                guard !Task.isCancelled else { return }
                self?.renderedImage = rendered
            }
        }
    }

    func cancelAll() {
        renderTask?.cancel()
        fetchSlotTask?.cancel()
        loadStateTask?.cancel()
    }
}

struct LutView: View {
    @EnvironmentObject private var appState: AppState
    @StateObject private var controller = LutStudioController()

    @State private var showImporter = false
    @State private var selectedPhotoItem: PhotosPickerItem?

    private var activeClient: NxCameraClient? {
        guard let client = appState.client, client.caps.lut else { return nil }
        return client
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                if appState.profile.hasLutConflictWarning && !appState.dismissLutConflictBanner {
                    conflictBanner
                }

                previewCard

                importSection

                if let client = activeClient {
                    libraryCard(client: client)
                } else {
                    offlineNoticeCard
                }

                if let err = controller.errorMessage {
                    errorBanner(err)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 12)
            .padding(.bottom, 24)
        }
        .background(NxTheme.background)
        .onAppear {
            controller.attach(client: appState.client)
        }
        .onChange(of: appState.client?.ip) { _ in
            controller.attach(client: appState.client)
        }
        .onDisappear {
            controller.cancelAll()
        }
        .onChange(of: selectedPhotoItem) { newItem in
            guard let item = newItem else { return }
            Task {
                do {
                    if let data = try await item.loadTransferable(type: Data.self) {
                        controller.loadPickedPhoto(
                            data: data,
                            label: NSLocalizedString("lut.source.phone_photo", comment: "")
                        )
                    }
                } catch {
                    controller.errorMessage = error.localizedDescription
                }
                selectedPhotoItem = nil
            }
        }
        .fileImporter(
            isPresented: $showImporter,
            allowedContentTypes: [.data, .plainText, .item],
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                controller.importFile(url: url)
            case .failure(let err):
                controller.errorMessage = err.localizedDescription
            }
        }
        .confirmationDialog(
            LocalizedStringKey("lut.trash_confirm.title"),
            isPresented: Binding(
                get: { controller.pendingTrashItem != nil },
                set: { if !$0 { controller.pendingTrashItem = nil } }
            ),
            titleVisibility: .visible
        ) {
            if let item = controller.pendingTrashItem, let client = activeClient {
                Button(LocalizedStringKey("lut.delete"), role: .destructive) {
                    controller.pendingTrashItem = nil
                    controller.runOp(client: client, invalidateItem: item, toast: appState.showToast) {
                        try await NxLutClient.trash(client: $0, name: item.name)
                    }
                }
            }
            Button(LocalizedStringKey("action.cancel"), role: .cancel) {
                controller.pendingTrashItem = nil
            }
        } message: {
            if let item = controller.pendingTrashItem {
                Text(String(format: NSLocalizedString("lut.trash_confirm.body", comment: ""), item.name))
            }
        }
    }

    // MARK: - Conflict banner

    private var conflictBanner: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundColor(NxTheme.warn)
            Text(LocalizedStringKey("banner.lut_conflict"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurface)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button {
                appState.dismissLutConflictBanner = true
            } label: {
                Image(systemName: "xmark")
                    .font(.caption.weight(.bold))
                    .foregroundColor(NxTheme.onSurfaceVariant)
            }
            .buttonStyle(.plain)
        }
        .padding(12)
        .background(NxTheme.tertiaryContainer)
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(NxTheme.tertiary.opacity(0.45), lineWidth: 1)
        )
    }

    // MARK: - Preview card

    private var previewCard: some View {
        let showingOriginal = controller.isHoldingOriginal || controller.isToggleOriginal
        let displayImage = showingOriginal
            ? controller.previewSource.originalImage
            : (controller.renderedImage ?? controller.previewSource.originalImage)
        let selection = controller.previewSelection

        return VStack(alignment: .leading, spacing: 10) {
            // Source selector header
            HStack(spacing: 8) {
                Text(controller.previewSource.label)
                    .font(.caption.weight(.semibold))
                    .foregroundColor(NxTheme.onSurface)
                    .lineLimit(1)

                Spacer()

                Button {
                    controller.selectSampleChart()
                } label: {
                    Label(LocalizedStringKey("lut.source.sample_short"), systemImage: "swatchpalette")
                        .font(.caption2.weight(.semibold))
                }
                .buttonStyle(.bordered)
                .controlSize(.mini)

                PhotosPicker(selection: $selectedPhotoItem, matching: .images) {
                    Label(LocalizedStringKey("lut.source.photo_short"), systemImage: "photo")
                        .font(.caption2.weight(.semibold))
                }
                .buttonStyle(.bordered)
                .controlSize(.mini)

                if let client = appState.client {
                    Button {
                        controller.loadCameraThumbnail(client: client)
                    } label: {
                        Label(LocalizedStringKey("lut.source.cam_short"), systemImage: "camera")
                            .font(.caption2.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.mini)
                    .disabled(controller.isPreviewLoading)
                }
            }

            // Image viewport
            ZStack {
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(NxTheme.surfaceLow)

                Image(uiImage: displayImage)
                    .resizable()
                    .scaledToFit()
                    .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))

                if controller.isPreviewLoading {
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(Color.black.opacity(0.32))
                    ProgressView()
                        .tint(.white)
                }

                // Top badges
                VStack {
                    HStack {
                        if let sel = selection {
                            HStack(spacing: 5) {
                                Text(sel.label)
                                    .font(.caption2.weight(.semibold))
                                    .lineLimit(1)
                                Text(sel.sourceKind == .imported ? "IMPORT" : (controller.stockA17Bytes != nil ? "A17" : "RGB"))
                                    .font(.system(size: 9, weight: .bold))
                                    .padding(.horizontal, 4)
                                    .padding(.vertical, 1)
                                    .background(Color.white.opacity(0.22))
                                    .clipShape(Capsule())
                            }
                            .foregroundColor(.white)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(Color.black.opacity(0.60))
                            .clipShape(Capsule())
                        }
                        Spacer()
                        if showingOriginal && selection != nil {
                            Text(LocalizedStringKey("lut.original"))
                                .font(.caption2.weight(.bold))
                                .foregroundColor(.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(NxTheme.primary.opacity(0.88))
                                .clipShape(Capsule())
                        }
                    }
                    .padding(8)
                    Spacer()
                }
            }
            .frame(maxWidth: .infinity)
            .frame(height: 228)
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .stroke(NxTheme.outlineVariant, lineWidth: 1)
            )

            // Strength slider
            HStack(spacing: 8) {
                Text(LocalizedStringKey("lut.strength"))
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)

                Slider(
                    value: Binding(
                        get: { controller.strengthPct },
                        set: { controller.updateStrength($0) }
                    ),
                    in: 0...100,
                    step: 1
                )
                .tint(NxTheme.primary)

                Text("\(Int(controller.strengthPct.rounded()))%")
                    .font(.caption.monospacedDigit().weight(.semibold))
                    .foregroundColor(NxTheme.onSurface)
                    .frame(width: 40, alignment: .trailing)
            }

            // Compare + quick apply controls
            HStack(spacing: 8) {
                // Dedicated press-and-hold compare control (doesn't fight ScrollView gestures)
                HStack(spacing: 4) {
                    Image(systemName: "eye")
                    Text(LocalizedStringKey("lut.hold_compare"))
                }
                .font(.caption.weight(.semibold))
                .foregroundColor(controller.isHoldingOriginal ? .white : NxTheme.onSurface)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(controller.isHoldingOriginal ? NxTheme.primary : NxTheme.surfaceVariant)
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { _ in
                            guard selection != nil else { return }
                            if !controller.isHoldingOriginal {
                                controller.isHoldingOriginal = true
                            }
                        }
                        .onEnded { _ in
                            controller.isHoldingOriginal = false
                        }
                )
                .disabled(selection == nil)
                .opacity(selection == nil ? 0.5 : 1.0)

                Button {
                    controller.isToggleOriginal.toggle()
                } label: {
                    Text(LocalizedStringKey(controller.isToggleOriginal ? "lut.showing_original" : "lut.original"))
                        .font(.caption.weight(.semibold))
                }
                .buttonStyle(.bordered)
                .controlSize(.small)
                .tint(controller.isToggleOriginal ? NxTheme.primary : nil)
                .disabled(selection == nil)

                Spacer()

                if let client = activeClient,
                   let sel = selection,
                   sel.sourceKind == .camera {
                    Button {
                        let pct = Int(controller.strengthPct.rounded())
                        controller.runOp(client: client, toast: appState.showToast) {
                            try await NxLutClient.apply(client: $0, name: sel.label, strengthPct: pct)
                        }
                    } label: {
                        Text(LocalizedStringKey("lut.apply"))
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.small)
                    .tint(NxTheme.primary)
                    .disabled(controller.isBusy)
                }
            }
        }
        .nxCard()
    }

    // MARK: - Import & staging card

    private var importSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(LocalizedStringKey("lut.import_title"))
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(NxTheme.onSurface)
                    Text(LocalizedStringKey("lut.import_hint"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
                Spacer()
                Button {
                    showImporter = true
                } label: {
                    Label(LocalizedStringKey("lut.pick_file"), systemImage: "square.and.arrow.down")
                        .font(.caption.weight(.semibold))
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.small)
                .tint(NxTheme.secondary)
                .disabled(controller.isBusy || controller.isPreviewLoading)
            }

            if let staged = controller.stagedImport {
                Divider()
                stagedImportCard(staged)
            }
        }
        .nxCard()
    }

    private func stagedImportCard(_ staged: StagedLutImport) -> some View {
        let trimmedName = controller.importNameInput.trimmingCharacters(in: .whitespacesAndNewlines)
        let nameValid = NxLutCodec.isValidImportName(trimmedName)

        return VStack(alignment: .leading, spacing: 10) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(staged.fileName)
                        .font(.caption.weight(.semibold))
                        .foregroundColor(NxTheme.onSurface)
                        .lineLimit(1)
                    HStack(spacing: 6) {
                        Text(staged.format)
                            .font(.system(size: 10, weight: .bold).monospaced())
                            .foregroundColor(NxTheme.secondary)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(NxTheme.secondaryContainer)
                            .clipShape(Capsule())
                        if let title = staged.title {
                            Text(title)
                                .font(.caption2)
                                .foregroundColor(NxTheme.onSurfaceVariant)
                                .lineLimit(1)
                        }
                    }
                }
                Spacer()
                Button {
                    controller.discardStagedImport()
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundColor(NxTheme.onSurfaceVariant)
                }
                .buttonStyle(.plain)
            }

            HStack(spacing: 8) {
                TextField(
                    NSLocalizedString("lut.import_name_placeholder", comment: ""),
                    text: $controller.importNameInput
                )
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .font(.subheadline.monospaced())
                .padding(.horizontal, 10)
                .padding(.vertical, 7)
                .background(NxTheme.surfaceLow)
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                        .stroke(nameValid ? NxTheme.outlineVariant : NxTheme.error, lineWidth: 1)
                )

                Button(LocalizedStringKey("lut.clean_name")) {
                    controller.importNameInput = NxLutCodec.sanitizeLutName(controller.importNameInput)
                }
                .font(.caption.weight(.semibold))
                .buttonStyle(.bordered)
                .controlSize(.small)
            }

            if !nameValid {
                Text(LocalizedStringKey("lut.error.invalid_name"))
                    .font(.caption2)
                    .foregroundColor(NxTheme.error)
            }

            Picker(NSLocalizedString("lut.domain", comment: ""), selection: $controller.importDomain) {
                Text("Standard").tag(NxLutClient.Domain.std)
                Text("V-Log").tag(NxLutClient.Domain.vlog)
            }
            .pickerStyle(.segmented)

            if let client = activeClient {
                HStack(spacing: 8) {
                    Button {
                        controller.uploadStagedImport(client: client, applyAfter: false, toast: appState.showToast)
                    } label: {
                        Text(LocalizedStringKey("lut.upload"))
                            .font(.caption.weight(.semibold))
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(controller.isBusy || !nameValid)

                    Button {
                        controller.uploadStagedImport(client: client, applyAfter: true, toast: appState.showToast)
                    } label: {
                        Text(LocalizedStringKey("lut.upload_and_apply"))
                            .font(.caption.weight(.semibold))
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(NxTheme.primary)
                    .disabled(controller.isBusy || !nameValid)
                }
            } else {
                Text(LocalizedStringKey("lut.offline_preview_only"))
                    .font(.caption2)
                    .foregroundColor(NxTheme.onSurfaceVariant)
            }
        }
        .padding(10)
        .background(NxTheme.surfaceLow)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    // MARK: - Library card

    private func libraryCard(client: NxCameraClient) -> some View {
        let state = controller.lutState
        let stdItems = state?.standard ?? []
        let favItems = stdItems.filter { $0.favorite }
        let vlogItems = state?.vlog ?? []
        let trashFiles = state?.trashFiles ?? []
        let query = controller.searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        let filteredStd = query.isEmpty ? stdItems : stdItems.filter { $0.name.lowercased().contains(query) }
        let filteredFav = query.isEmpty ? favItems : favItems.filter { $0.name.lowercased().contains(query) }
        let filteredVlog = query.isEmpty ? vlogItems : vlogItems.filter { $0.name.lowercased().contains(query) }
        let filteredTrash = query.isEmpty ? trashFiles : trashFiles.filter { $0.lowercased().contains(query) }

        return VStack(alignment: .leading, spacing: 10) {
            // Active look header
            HStack(spacing: 8) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(LocalizedStringKey("lut.active_label"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    HStack(spacing: 6) {
                        Text(state?.activeLabel ?? NSLocalizedString("lut.none", comment: ""))
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(NxTheme.onSurface)
                            .lineLimit(1)
                        if state?.stockPresent == true {
                            Text("A17")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundColor(NxTheme.ok)
                                .padding(.horizontal, 5)
                                .padding(.vertical, 1)
                                .background(NxTheme.ok.opacity(0.14))
                                .clipShape(Capsule())
                        }
                    }
                }
                Spacer()
                if controller.isLoadingState {
                    ProgressView().scaleEffect(0.75)
                } else {
                    Button {
                        controller.reload(client: client, clearCache: false)
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                }
                Button(LocalizedStringKey("lut.turn_off")) {
                    controller.runOp(client: client, toast: appState.showToast) {
                        try await NxLutClient.off(client: $0)
                    }
                }
                .font(.caption.weight(.semibold))
                .buttonStyle(.bordered)
                .controlSize(.small)
                .disabled(controller.isBusy || state?.activeLabel == nil)
            }

            // Domain tabs
            Picker("", selection: $controller.currentTab) {
                Text("\(NSLocalizedString("lut.tab.standard", comment: "")) (\(stdItems.count))")
                    .tag(LutStudioTab.standard)
                Text("★ (\(favItems.count))")
                    .tag(LutStudioTab.favorites)
                Text("V-Log (\(vlogItems.count))")
                    .tag(LutStudioTab.vlog)
                Text("\(NSLocalizedString("lut.tab.trash", comment: "")) (\(trashFiles.count))")
                    .tag(LutStudioTab.trash)
            }
            .pickerStyle(.segmented)

            // Search bar
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
                TextField(NSLocalizedString("lut.search_placeholder", comment: ""), text: $controller.searchQuery)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.subheadline)
                if !controller.searchQuery.isEmpty {
                    Button {
                        controller.searchQuery = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .font(.caption)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .background(NxTheme.surfaceLow)
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

            // Items list
            let _ = controller.cacheVersion // reactive refresh for CACHED badges
            switch controller.currentTab {
            case .standard:
                lutRows(client: client, items: filteredStd, allowManage: true, allowReorder: query.isEmpty)
            case .favorites:
                lutRows(client: client, items: filteredFav, allowManage: true, allowReorder: false)
            case .vlog:
                lutRows(client: client, items: filteredVlog, allowManage: false, allowReorder: false)
            case .trash:
                trashRows(client: client, files: filteredTrash)
            }
        }
        .nxCard()
    }

    @ViewBuilder
    private func lutRows(
        client: NxCameraClient,
        items: [NxLutClient.LutItem],
        allowManage: Bool,
        allowReorder: Bool
    ) -> some View {
        if items.isEmpty {
            Text(LocalizedStringKey("lut.empty"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 14)
        } else {
            VStack(spacing: 0) {
                ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                    let isSelected = controller.previewSelection?.sourceKind == .camera &&
                        controller.previewSelection?.domain == item.domain &&
                        controller.previewSelection?.label == item.name
                    let isCached = controller.slotCache.hasSlot(ip: client.ip, domain: item.domain, name: item.name)

                    HStack(spacing: 8) {
                        if allowManage {
                            Button {
                                controller.runOp(client: client, toast: appState.showToast) {
                                    try await NxLutClient.toggleFav(client: $0, name: item.name)
                                }
                            } label: {
                                Image(systemName: item.favorite ? "star.fill" : "star")
                                    .font(.subheadline)
                                    .foregroundColor(item.favorite ? NxTheme.tertiary : NxTheme.outline)
                            }
                            .buttonStyle(.plain)
                            .disabled(controller.isBusy)
                        }

                        Button {
                            controller.previewCameraLut(client: client, item: item)
                        } label: {
                            HStack(spacing: 6) {
                                Text(item.name)
                                    .font(.subheadline.weight(item.active || isSelected ? .semibold : .regular))
                                    .foregroundColor(item.active ? NxTheme.primary : NxTheme.onSurface)
                                    .lineLimit(1)

                                if item.active {
                                    Text(LocalizedStringKey("lut.badge.active"))
                                        .font(.system(size: 9, weight: .bold))
                                        .foregroundColor(NxTheme.primary)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(NxTheme.primaryContainer)
                                        .clipShape(Capsule())
                                } else if isCached {
                                    Circle()
                                        .fill(NxTheme.secondary)
                                        .frame(width: 6, height: 6)
                                }
                                Spacer(minLength: 0)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)

                        Button(LocalizedStringKey("lut.apply")) {
                            let pct = Int(controller.strengthPct.rounded())
                            controller.runOp(client: client, toast: appState.showToast) {
                                try await NxLutClient.apply(client: $0, name: item.name, strengthPct: pct)
                            }
                        }
                        .font(.caption.weight(.semibold))
                        .buttonStyle(.bordered)
                        .controlSize(.mini)
                        .disabled(controller.isBusy)

                        if allowManage {
                            Menu {
                                Button(LocalizedStringKey("lut.preview")) {
                                    controller.previewCameraLut(client: client, item: item)
                                }
                                Button(LocalizedStringKey(item.favorite ? "lut.unfav" : "lut.fav")) {
                                    controller.runOp(client: client, toast: appState.showToast) {
                                        try await NxLutClient.toggleFav(client: $0, name: item.name)
                                    }
                                }
                                if allowReorder {
                                    Divider()
                                    if index > 0 {
                                        Button(LocalizedStringKey("lut.move_top")) {
                                            controller.runOp(client: client, toast: appState.showToast) {
                                                try await NxLutClient.move(client: $0, name: item.name, direction: "top")
                                            }
                                        }
                                        Button(LocalizedStringKey("lut.move_up")) {
                                            controller.runOp(client: client, toast: appState.showToast) {
                                                try await NxLutClient.move(client: $0, name: item.name, direction: "up")
                                            }
                                        }
                                    }
                                    if index < items.count - 1 {
                                        Button(LocalizedStringKey("lut.move_down")) {
                                            controller.runOp(client: client, toast: appState.showToast) {
                                                try await NxLutClient.move(client: $0, name: item.name, direction: "down")
                                            }
                                        }
                                    }
                                }
                                Divider()
                                Button(LocalizedStringKey("lut.delete"), role: .destructive) {
                                    controller.pendingTrashItem = item
                                }
                            } label: {
                                Image(systemName: "ellipsis.circle")
                                    .foregroundColor(NxTheme.onSurfaceVariant)
                                    .frame(width: 26, height: 26)
                            }
                        }
                    }
                    .padding(.vertical, 8)
                    .padding(.horizontal, 6)
                    .background(isSelected ? NxTheme.primaryContainer.opacity(0.45) : Color.clear)
                    .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

                    if index < items.count - 1 {
                        Divider()
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func trashRows(client: NxCameraClient, files: [String]) -> some View {
        if files.isEmpty {
            Text(LocalizedStringKey("lut.trash_empty"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 14)
        } else {
            VStack(spacing: 0) {
                ForEach(Array(files.enumerated()), id: \.element) { index, file in
                    HStack {
                        Text(file)
                            .font(.caption.monospaced())
                            .foregroundColor(NxTheme.onSurfaceVariant)
                            .lineLimit(1)
                        Spacer()
                        Button(LocalizedStringKey("lut.restore")) {
                            controller.runOp(client: client, toast: appState.showToast) {
                                try await NxLutClient.restore(client: $0, fileName: file)
                            }
                        }
                        .font(.caption.weight(.semibold))
                        .buttonStyle(.bordered)
                        .controlSize(.mini)
                        .disabled(controller.isBusy)
                    }
                    .padding(.vertical, 8)
                    if index < files.count - 1 {
                        Divider()
                    }
                }
            }
        }
    }

    private var offlineNoticeCard: some View {
        HStack(spacing: 10) {
            Image(systemName: "wifi.exclamationmark")
                .foregroundColor(NxTheme.onSurfaceVariant)
            Text(LocalizedStringKey("lut.v2_required"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .nxCard()
    }

    private func errorBanner(_ message: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "exclamationmark.circle.fill")
                .foregroundColor(NxTheme.error)
            Text(message)
                .font(.caption)
                .foregroundColor(NxTheme.error)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button {
                controller.errorMessage = nil
            } label: {
                Image(systemName: "xmark")
                    .font(.caption2.weight(.bold))
                    .foregroundColor(NxTheme.error)
            }
            .buttonStyle(.plain)
        }
        .padding(10)
        .background(NxTheme.errorContainer)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
    }
}

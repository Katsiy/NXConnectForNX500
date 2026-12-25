// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI
import UniformTypeIdentifiers

struct LutView: View {
    @EnvironmentObject private var appState: AppState

    @State private var lutState: NxLutClient.CameraLutState?
    @State private var strengthPct: Double = 100
    @State private var isLoading = false
    @State private var isBusy = false
    @State private var showImporter = false
    @State private var importName = ""
    @State private var importDomain: NxLutClient.Domain = .std
    @State private var pendingImportData: Data?
    @State private var showImportSheet = false
    @State private var errorMessage: String?

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                if let client = appState.client, client.caps.lut {
                    activeCard(client: client)
                    if let st = lutState, st.supported {
                        lutListCard(client: client, titleKey: "lut.section.standard", items: st.standard, allowManage: true)
                        if !st.vlog.isEmpty {
                            lutListCard(client: client, titleKey: "lut.section.vlog", items: st.vlog, allowManage: false)
                        }
                        if !st.trashFiles.isEmpty {
                            trashCard(client: client, files: st.trashFiles)
                        }
                    }
                    importCard
                } else {
                    Text(LocalizedStringKey("lut.v2_required"))
                        .font(.subheadline)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                        .padding(.top, 40)
                }

                if let err = errorMessage {
                    Text(err)
                        .font(.caption)
                        .foregroundColor(NxTheme.error)
                        .padding(.horizontal)
                }
            }
            .padding(16)
        }
        .background(NxTheme.background)
        .task(id: appState.client?.ip) {
            if let client = appState.client, client.caps.lut {
                await reload(client: client)
            }
        }
        .fileImporter(
            isPresented: $showImporter,
            allowedContentTypes: [.data],
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                let accessed = url.startAccessingSecurityScopedResource()
                defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                do {
                    let data = try Data(contentsOf: url)
                    guard NxLutClient.isValidNativeBin(data) else {
                        errorMessage = NSLocalizedString("lut.error.invalid_size", comment: "")
                        return
                    }
                    pendingImportData = data
                    importName = url.deletingPathExtension().lastPathComponent
                        .filter { $0.isLetter || $0.isNumber || $0 == "_" || $0 == "-" }
                        .prefix(24)
                        .description
                    showImportSheet = true
                } catch {
                    errorMessage = error.localizedDescription
                }
            case .failure(let err):
                errorMessage = err.localizedDescription
            }
        }
        .sheet(isPresented: $showImportSheet) {
            importConfirmSheet
        }
    }

    private func activeCard(client: NxCameraClient) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(LocalizedStringKey("lut.active_label"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Text(lutState?.activeLabel ?? NSLocalizedString("lut.none", comment: ""))
                        .font(.headline)
                        .foregroundColor(NxTheme.onSurface)
                }
                Spacer()
                if isLoading {
                    ProgressView().scaleEffect(0.75)
                } else {
                    Button {
                        Task { await reload(client: client) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                }
                Button(LocalizedStringKey("lut.turn_off")) {
                    Task { await runOp(client: client) { try await NxLutClient.off(client: $0) } }
                }
                .font(.caption.weight(.semibold))
                .buttonStyle(.bordered)
                .disabled(isBusy || lutState?.activeLabel == nil)
            }

            HStack {
                Text(NSLocalizedString("lut.strength", comment: ""))
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
                Slider(value: $strengthPct, in: 0...100, step: 5)
                Text("\(Int(strengthPct))%")
                    .font(.caption.monospacedDigit())
                    .frame(width: 38, alignment: .trailing)
            }
        }
        .nxCard()
    }

    private func lutListCard(client: NxCameraClient, titleKey: String, items: [NxLutClient.LutItem], allowManage: Bool) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LocalizedStringKey(titleKey))
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.onSurface)

            if items.isEmpty {
                Text(LocalizedStringKey("lut.empty"))
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
            } else {
                ForEach(items) { item in
                    HStack(spacing: 10) {
                        if allowManage {
                            Button {
                                Task { await runOp(client: client) { try await NxLutClient.toggleFav(client: $0, name: item.name) } }
                            } label: {
                                Image(systemName: item.favorite ? "star.fill" : "star")
                                    .foregroundColor(item.favorite ? NxTheme.tertiary : NxTheme.outline)
                            }
                            .buttonStyle(.plain)
                        }

                        Text(item.name)
                            .font(.subheadline.weight(item.active ? .bold : .regular))
                            .foregroundColor(item.active ? NxTheme.primary : NxTheme.onSurface)

                        Spacer()

                        Button(LocalizedStringKey("lut.apply")) {
                            Task {
                                await runOp(client: client) {
                                    try await NxLutClient.apply(client: $0, name: item.name, strengthPct: Int(strengthPct))
                                }
                            }
                        }
                        .font(.caption.weight(.semibold))
                        .buttonStyle(.bordered)
                        .disabled(isBusy)

                        if allowManage {
                            Menu {
                                Button(LocalizedStringKey("lut.move_top")) {
                                    Task { await runOp(client: client) { try await NxLutClient.move(client: $0, name: item.name, direction: "top") } }
                                }
                                Button(LocalizedStringKey("lut.move_up")) {
                                    Task { await runOp(client: client) { try await NxLutClient.move(client: $0, name: item.name, direction: "up") } }
                                }
                                Button(LocalizedStringKey("lut.move_down")) {
                                    Task { await runOp(client: client) { try await NxLutClient.move(client: $0, name: item.name, direction: "down") } }
                                }
                                Divider()
                                Button(LocalizedStringKey("lut.delete"), role: .destructive) {
                                    Task { await runOp(client: client) { try await NxLutClient.trash(client: $0, name: item.name) } }
                                }
                            } label: {
                                Image(systemName: "ellipsis.circle")
                                    .foregroundColor(NxTheme.onSurfaceVariant)
                            }
                        }
                    }
                    if item.id != items.last?.id {
                        Divider()
                    }
                }
            }
        }
        .nxCard()
    }

    private func trashCard(client: NxCameraClient, files: [String]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LocalizedStringKey("lut.section.trash"))
                .font(.subheadline.weight(.semibold))
            ForEach(files, id: \.self) { file in
                HStack {
                    Text(file)
                        .font(.caption.monospaced())
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Spacer()
                    Button(LocalizedStringKey("lut.restore")) {
                        Task { await runOp(client: client) { try await NxLutClient.restore(client: $0, fileName: file) } }
                    }
                    .font(.caption.weight(.semibold))
                    .buttonStyle(.bordered)
                }
            }
        }
        .nxCard()
    }

    private var importCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LocalizedStringKey("lut.import_title"))
                .font(.subheadline.weight(.semibold))
            Text(LocalizedStringKey("lut.import_hint"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
            Button {
                showImporter = true
            } label: {
                Label(LocalizedStringKey("lut.pick_bin"), systemImage: "square.and.arrow.up")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(isBusy)
        }
        .nxCard()
    }

    private var importConfirmSheet: some View {
        NavigationStack {
            Form {
                TextField(NSLocalizedString("lut.import_name_placeholder", comment: ""), text: $importName)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Picker(NSLocalizedString("lut.domain", comment: ""), selection: $importDomain) {
                    Text("Standard").tag(NxLutClient.Domain.std)
                    Text("V-Log").tag(NxLutClient.Domain.vlog)
                }
            }
            .navigationTitle(LocalizedStringKey("lut.import_title"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(LocalizedStringKey("action.cancel")) {
                        showImportSheet = false
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(LocalizedStringKey("lut.upload")) {
                        guard let client = appState.client, let data = pendingImportData else { return }
                        showImportSheet = false
                        Task {
                            await runOp(client: client) {
                                try await NxLutClient.upload(client: $0, name: importName, domain: importDomain, binData: data)
                            }
                        }
                    }
                    .disabled(!NxLutClient.isValidImportName(importName))
                }
            }
        }
    }

    private func reload(client: NxCameraClient) async {
        isLoading = true
        errorMessage = nil
        do {
            lutState = try await NxLutClient.fetchState(client: client)
        } catch {
            errorMessage = error.localizedDescription
        }
        isLoading = false
    }

    private func runOp(client: NxCameraClient, op: (NxCameraClient) async throws -> String) async {
        isBusy = true
        errorMessage = nil
        defer { isBusy = false }
        do {
            let msg = try await op(client)
            await reload(client: client)
            appState.showToast(msg)
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}

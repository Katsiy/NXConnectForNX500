// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import SwiftUI
import UniformTypeIdentifiers

struct SoundView: View {
    @EnvironmentObject private var appState: AppState
    @StateObject private var soundClient = NxSoundClient()

    @State private var state: NxSoundClient.CameraSoundState?
    @State private var isLoading = false
    @State private var isBusy = false
    @State private var showImporter = false
    @State private var errorMessage: String?

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                if let client = appState.client, !client.isReframeOnly {
                    cameraStateCard(client: client)
                    presetsCard(client: client)
                    customUploadCard(client: client)
                } else {
                    Text(LocalizedStringKey("common.not_connected"))
                        .font(.subheadline)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                        .padding(.top, 40)
                }
            }
            .padding(16)
        }
        .background(NxTheme.background)
        .task(id: appState.client?.ip) {
            if let client = appState.client, !client.isReframeOnly {
                await reload(client: client)
            }
        }
        .fileImporter(
            isPresented: $showImporter,
            allowedContentTypes: [.wav, .audio],
            allowsMultipleSelection: false
        ) { result in
            guard let client = appState.client else { return }
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                Task { await handleImport(client: client, url: url) }
            case .failure(let err):
                errorMessage = err.localizedDescription
            }
        }
    }

    private func cameraStateCard(client: NxCameraClient) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(LocalizedStringKey("sound.section.status"))
                    .font(.subheadline.weight(.semibold))
                Spacer()
                if isLoading {
                    ProgressView().scaleEffect(0.75)
                } else {
                    Button {
                        Task { await reload(client: client) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .font(.caption)
                }
            }

            if let st = state {
                HStack {
                    Text(LocalizedStringKey("sound.custom_active"))
                        .font(.caption)
                        .foregroundColor(NxTheme.onSurfaceVariant)
                    Spacer()
                    if let fmt = st.customFormat {
                        Text("\(fmt.rawValue.uppercased()) · \(NxURL.formatBytes(st.customBytes))")
                            .font(.caption.weight(.semibold))
                    } else {
                        Text(LocalizedStringKey("sound.stock"))
                            .font(.caption.weight(.medium))
                    }
                }

                Toggle(
                    NSLocalizedString("sound.eshutter_toggle", comment: ""),
                    isOn: Binding(
                        get: { st.eshutterEnabled },
                        set: { newValue in
                            Task { await toggleEshutter(client: client, enabled: newValue) }
                        }
                    )
                )
                .font(.subheadline)
                .disabled(isBusy || !st.binaryInstalled)

                HStack(spacing: 10) {
                    Button {
                        Task { await testOnCamera(client: client) }
                    } label: {
                        Label(LocalizedStringKey("sound.test_camera"), systemImage: "speaker.wave.2")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(isBusy || !st.paplayAvailable)

                    Button {
                        Task { await resetSound(client: client) }
                    } label: {
                        Label(LocalizedStringKey("sound.reset_stock"), systemImage: "arrow.counterclockwise")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .disabled(isBusy || st.customFormat == nil)
                }
            } else if !client.caps.shutterSound {
                Text(LocalizedStringKey("sound.v2_required"))
                    .font(.caption)
                    .foregroundColor(NxTheme.onSurfaceVariant)
            }

            if let err = errorMessage {
                Text(err)
                    .font(.caption)
                    .foregroundColor(NxTheme.error)
            }
        }
        .nxCard()
    }

    private func presetsCard(client: NxCameraClient) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(LocalizedStringKey("sound.section.presets"))
                .font(.subheadline.weight(.semibold))
                .foregroundColor(NxTheme.onSurface)

            ForEach(NxSoundClient.presets) { preset in
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(LocalizedStringKey(preset.titleKey))
                            .font(.subheadline.weight(.medium))
                        Text("WAV 44.1 kHz · \(preset.durationMs) ms")
                            .font(.caption2)
                            .foregroundColor(NxTheme.onSurfaceVariant)
                    }
                    Spacer()
                    Button {
                        let wav = NxSoundClient.synthesizePresetWAV(id: preset.id)
                        _ = soundClient.previewLocally(data: wav)
                    } label: {
                        Image(systemName: "play.circle")
                            .font(.title3)
                    }
                    .buttonStyle(.plain)

                    Button(LocalizedStringKey("sound.upload")) {
                        Task { await uploadPreset(client: client, id: preset.id) }
                    }
                    .font(.caption.weight(.semibold))
                    .buttonStyle(.bordered)
                    .disabled(isBusy || !client.caps.shutterSound)
                }
                if preset.id != NxSoundClient.presets.last?.id {
                    Divider()
                }
            }
        }
        .nxCard()
    }

    private func customUploadCard(client: NxCameraClient) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LocalizedStringKey("sound.section.custom"))
                .font(.subheadline.weight(.semibold))
            Text(LocalizedStringKey("sound.custom_hint"))
                .font(.caption)
                .foregroundColor(NxTheme.onSurfaceVariant)
            Button {
                showImporter = true
            } label: {
                Label(LocalizedStringKey("sound.pick_file"), systemImage: "folder")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(isBusy || !client.caps.shutterSound)
        }
        .nxCard()
    }

    private func reload(client: NxCameraClient) async {
        guard client.caps.shutterSound else { return }
        isLoading = true
        errorMessage = nil
        do {
            state = try await soundClient.fetchState(client: client)
        } catch {
            errorMessage = error.localizedDescription
        }
        isLoading = false
    }

    private func toggleEshutter(client: NxCameraClient, enabled: Bool) async {
        isBusy = true
        defer { isBusy = false }
        do {
            _ = try await soundClient.setEshutterEnabled(client: client, enabled: enabled)
            await reload(client: client)
            appState.showToast(NSLocalizedString(enabled ? "sound.toast.enabled" : "sound.toast.disabled", comment: ""))
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func testOnCamera(client: NxCameraClient) async {
        isBusy = true
        defer { isBusy = false }
        do {
            _ = try await soundClient.testOnCamera(client: client)
            appState.showToast(NSLocalizedString("sound.toast.playing", comment: ""))
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func resetSound(client: NxCameraClient) async {
        isBusy = true
        defer { isBusy = false }
        do {
            _ = try await soundClient.resetToStock(client: client)
            await reload(client: client)
            appState.showToast(NSLocalizedString("sound.toast.reset", comment: ""))
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func uploadPreset(client: NxCameraClient, id: String) async {
        isBusy = true
        defer { isBusy = false }
        let wav = NxSoundClient.synthesizePresetWAV(id: id)
        do {
            _ = try await soundClient.upload(client: client, data: wav)
            await reload(client: client)
            appState.showToast(NSLocalizedString("sound.toast.uploaded", comment: ""))
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    private func handleImport(client: NxCameraClient, url: URL) async {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        isBusy = true
        defer { isBusy = false }
        do {
            let data = try Data(contentsOf: url)
            guard data.count <= NxSoundClient.maxSoundBytes else {
                errorMessage = NSLocalizedString("sound.error.too_large", comment: "")
                return
            }
            guard let fmt = NxSoundClient.detectFormat(data) else {
                errorMessage = NSLocalizedString("sound.error.bad_format", comment: "")
                return
            }
            if fmt == .wav {
                _ = soundClient.previewLocally(data: data)
            }
            _ = try await soundClient.upload(client: client, data: data)
            await reload(client: client)
            appState.showToast(NSLocalizedString("sound.toast.uploaded", comment: ""))
        } catch {
            errorMessage = error.localizedDescription
        }
    }
}

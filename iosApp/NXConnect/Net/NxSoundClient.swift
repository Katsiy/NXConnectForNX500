// SPDX-License-Identifier: LicenseRef-MITNC-1.0

import AVFoundation
import Foundation

/// Pure-HTTP shutter sound & audible e-shutter client (`/api/v1/sound/*`), zero SSH.
/// Includes magic-byte validation (`OggS` / `RIFF..WAVE`), 512 KB cap, procedural WAV presets,
/// and native `AVAudioPlayer` local preview for WAV files.
final class NxSoundClient: ObservableObject {
    static let maxSoundBytes = 512 * 1024

    enum SoundFormat: String, Sendable {
        case ogg
        case wav

        var mime: String {
            switch self {
            case .ogg: return "audio/ogg"
            case .wav: return "audio/wav"
            }
        }
    }

    struct CameraSoundState: Equatable, Sendable {
        var supported: Bool = false
        var binaryInstalled: Bool = false
        var running: Bool = false
        var eshutterEnabled: Bool = false
        var customFormat: SoundFormat?
        var customBytes: Int64 = 0
        var maxBytes: Int = NxSoundClient.maxSoundBytes
        var paplayAvailable: Bool = false
    }

    struct Preset: Identifiable, Sendable {
        let id: String
        let titleKey: String
        let durationMs: Int
    }

    static let presets: [Preset] = [
        Preset(id: "slr_classic", titleKey: "sound.preset.slr_classic", durationMs: 105),
        Preset(id: "rangefinder", titleKey: "sound.preset.rangefinder", durationMs: 60),
        Preset(id: "mirrorless_crisp", titleKey: "sound.preset.mirrorless_crisp", durationMs: 72),
        Preset(id: "street_soft", titleKey: "sound.preset.street_soft", durationMs: 55),
        Preset(id: "film_retro", titleKey: "sound.preset.film_retro", durationMs: 95),
    ]

    private var player: AVAudioPlayer?

    static func detectFormat(_ data: Data) -> SoundFormat? {
        guard data.count >= 4 else { return nil }
        let b = [UInt8](data.prefix(12))
        if b[0] == 0x4F && b[1] == 0x67 && b[2] == 0x67 && b[3] == 0x53 { // "OggS"
            return .ogg
        }
        if b.count >= 12 &&
            b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46 && // "RIFF"
            b[8] == 0x57 && b[9] == 0x41 && b[10] == 0x56 && b[11] == 0x45 { // "WAVE"
            return .wav
        }
        return nil
    }

    func fetchState(client: NxCameraClient) async throws -> CameraSoundState {
        let (data, http) = try await client.get(pathAndQuery: "/api/v1/sound/state", timeout: 6.0)
        guard http.statusCode == 200,
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw NxError.httpStatus(http.statusCode, "sound/state")
        }
        let customRaw = (obj["custom"] as? String)?.lowercased()
        let customBytes = (obj["custom_bytes"] as? Int64)
            ?? (obj["custom_bytes"] as? Int).map(Int64.init)
            ?? 0
        return CameraSoundState(
            supported: (obj["supported"] as? Bool) ?? false,
            binaryInstalled: (obj["binary_installed"] as? Bool) ?? false,
            running: (obj["running"] as? Bool) ?? false,
            eshutterEnabled: (obj["eshutter_enabled"] as? Bool) ?? false,
            customFormat: customRaw.flatMap(SoundFormat.init(rawValue:)),
            customBytes: customBytes,
            maxBytes: (obj["max_bytes"] as? Int) ?? Self.maxSoundBytes,
            paplayAvailable: (obj["paplay"] as? Bool) ?? false
        )
    }

    func upload(client: NxCameraClient, data: Data) async throws -> String {
        guard !data.isEmpty else { throw NxError.invalidResponse("Empty audio file") }
        guard data.count <= Self.maxSoundBytes else {
            throw NxError.invalidResponse("Audio exceeds 512 KB limit (\(data.count / 1024) KB)")
        }
        guard let fmt = Self.detectFormat(data) else {
            throw NxError.invalidResponse("Unsupported format: must be valid OGG or WAV")
        }
        let (resp, http) = try await client.post(
            pathAndQuery: "/api/v1/sound/upload?fmt=\(fmt.rawValue)",
            body: data,
            contentType: fmt.mime,
            timeout: 15.0
        )
        return try parseOp(resp, statusCode: http.statusCode)
    }

    func resetToStock(client: NxCameraClient) async throws -> String {
        let (resp, http) = try await client.post(pathAndQuery: "/api/v1/sound/reset", timeout: 6.0)
        return try parseOp(resp, statusCode: http.statusCode)
    }

    func testOnCamera(client: NxCameraClient) async throws -> String {
        let (resp, http) = try await client.post(pathAndQuery: "/api/v1/sound/test", timeout: 6.0)
        return try parseOp(resp, statusCode: http.statusCode)
    }

    func setEshutterEnabled(client: NxCameraClient, enabled: Bool) async throws -> String {
        let path = enabled ? "/api/v1/sound/enable" : "/api/v1/sound/disable"
        let (resp, http) = try await client.post(pathAndQuery: path, timeout: 8.0)
        return try parseOp(resp, statusCode: http.statusCode)
    }

    /// Plays WAV locally on iPhone via `AVAudioPlayer`. Returns false for OGG (iOS lacks native OGG decode).
    @MainActor
    func previewLocally(data: Data) -> Bool {
        guard Self.detectFormat(data) == .wav else { return false }
        do {
            try AVAudioSession.sharedInstance().setCategory(.ambient, mode: .default)
            try AVAudioSession.sharedInstance().setActive(true)
            let audioPlayer = try AVAudioPlayer(data: data)
            audioPlayer.prepareToPlay()
            audioPlayer.play()
            self.player = audioPlayer
            return true
        } catch {
            return false
        }
    }

    private func parseOp(_ data: Data, statusCode: Int) throws -> String {
        if let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
            let ok = (obj["ok"] as? Bool) ?? (200...299).contains(statusCode)
            let msg = (obj["msg"] as? String) ?? (ok ? "OK" : "HTTP \(statusCode)")
            if !ok { throw NxError.invalidResponse(msg) }
            return msg
        }
        guard (200...299).contains(statusCode) else {
            throw NxError.httpStatus(statusCode, "sound op failed")
        }
        return "OK"
    }

    // MARK: - Procedural 44.1 kHz 16-bit mono PCM WAV presets

    static func synthesizePresetWAV(id: String) -> Data {
        let sampleRate = 44_100
        let samples: [Int16]
        switch id {
        case "slr_classic": samples = synthSlrClassic(sr: sampleRate)
        case "rangefinder": samples = synthRangefinder(sr: sampleRate)
        case "street_soft": samples = synthStreetSoft(sr: sampleRate)
        case "film_retro": samples = synthFilmRetro(sr: sampleRate)
        default: samples = synthMirrorlessCrisp(sr: sampleRate)
        }
        return encodeWav16(samples: samples, sampleRate: sampleRate)
    }

    private static func lcgNoise(_ state: inout UInt64) -> Double {
        state = (state &* 1_664_525 &+ 1_013_904_223) & 0xFFFF_FFFF
        return (Double(state) / Double(0x7FFF_FFFF)) - 1.0
    }

    private static func synthSlrClassic(sr: Int) -> [Int16] {
        let n = Int(Double(sr) * 0.105)
        var out = [Int16](repeating: 0, count: n)
        var rng: UInt64 = 0x5EED_1234
        var lp1 = 0.0
        var lp2 = 0.0
        for i in 0..<n {
            let t = Double(i) / Double(sr)
            let raw = lcgNoise(&rng)
            lp1 += 0.35 * (raw - lp1)
            let hp = raw - lp1
            lp2 += 0.12 * (raw - lp2)
            let click1 = (hp * 0.85 + lp2 * 0.45) * exp(-t / 0.0085)
            let body1 = sin(2 * .pi * 210 * t) * exp(-t / 0.014) * 0.65
            var stage2 = 0.0
            let t2 = t - 0.036
            if t2 >= 0 {
                let c2 = (hp * 0.72 + lp2 * 0.50) * exp(-t2 / 0.011)
                let b2 = sin(2 * .pi * 165 * t2) * exp(-t2 / 0.018) * 0.55
                stage2 = (c2 + b2) * 0.88
            }
            out[i] = clamp16(tanh((click1 + body1 + stage2) * 1.35) * 0.92)
        }
        return out
    }

    private static func synthRangefinder(sr: Int) -> [Int16] {
        let n = Int(Double(sr) * 0.060)
        var out = [Int16](repeating: 0, count: n)
        var rng: UInt64 = 0xCAFE_BABE
        var lp = 0.0
        for i in 0..<n {
            let t = Double(i) / Double(sr)
            let raw = lcgNoise(&rng)
            lp += 0.25 * (raw - lp)
            let bp = raw - lp
            let t1 = (bp * 0.75 + sin(2 * .pi * 1850 * t) * 0.30) * exp(-t / 0.0042)
            let brass = sin(2 * .pi * 920 * t) * exp(-t / 0.009) * 0.22
            var t2v = 0.0
            let t2 = t - 0.019
            if t2 >= 0 {
                t2v = (bp * 0.55 + sin(2 * .pi * 1320 * t2) * 0.25) * exp(-t2 / 0.0055)
            }
            out[i] = clamp16(tanh((t1 + brass + t2v) * 1.25) * 0.86)
        }
        return out
    }

    private static func synthMirrorlessCrisp(sr: Int) -> [Int16] {
        let n = Int(Double(sr) * 0.072)
        var out = [Int16](repeating: 0, count: n)
        var rng: UInt64 = 0x1357_9BDF
        var lp = 0.0
        for i in 0..<n {
            let t = Double(i) / Double(sr)
            let raw = lcgNoise(&rng)
            lp += 0.30 * (raw - lp)
            let hp = raw - lp
            let p1 = (hp * 0.90 + sin(2 * .pi * 680 * t) * 0.35) * exp(-t / 0.005)
            var p2 = 0.0
            let t2 = t - 0.024
            if t2 >= 0 {
                p2 = (hp * 0.70 + sin(2 * .pi * 520 * t2) * 0.30) * exp(-t2 / 0.0065)
            }
            out[i] = clamp16(tanh((p1 + p2) * 1.2) * 0.88)
        }
        return out
    }

    private static func synthStreetSoft(sr: Int) -> [Int16] {
        let n = Int(Double(sr) * 0.055)
        var out = [Int16](repeating: 0, count: n)
        var rng: UInt64 = 0x2468_ACE0
        var lp = 0.0
        for i in 0..<n {
            let t = Double(i) / Double(sr)
            let raw = lcgNoise(&rng)
            lp += 0.18 * (raw - lp)
            let s1 = (lp * 0.7 + sin(2 * .pi * 410 * t) * 0.25) * exp(-t / 0.0055)
            var s2 = 0.0
            let t2 = t - 0.017
            if t2 >= 0 {
                s2 = (lp * 0.55 + sin(2 * .pi * 340 * t2) * 0.20) * exp(-t2 / 0.006)
            }
            out[i] = clamp16((s1 + s2) * 0.65)
        }
        return out
    }

    private static func synthFilmRetro(sr: Int) -> [Int16] {
        let n = Int(Double(sr) * 0.095)
        var out = [Int16](repeating: 0, count: n)
        var rng: UInt64 = 0x0F1E_2D3C
        var lp = 0.0
        for i in 0..<n {
            let t = Double(i) / Double(sr)
            let raw = lcgNoise(&rng)
            lp += 0.22 * (raw - lp)
            let bp = raw - lp
            let c1 = (bp * 0.65 + sin(2 * .pi * 290 * t) * 0.55) * exp(-t / 0.010)
            var c2 = 0.0
            let t2 = t - 0.042
            if t2 >= 0 {
                c2 = (bp * 0.50 + sin(2 * .pi * 230 * t2) * 0.45) * exp(-t2 / 0.013)
            }
            out[i] = clamp16(tanh((c1 + c2) * 1.15) * 0.85)
        }
        return out
    }

    private static func clamp16(_ v: Double) -> Int16 {
        let clamped = max(-1.0, min(1.0, v))
        return Int16(clamped * 32767.0)
    }

    private static func encodeWav16(samples: [Int16], sampleRate: Int) -> Data {
        let dataSize = UInt32(samples.count * 2)
        let byteRate = UInt32(sampleRate * 2)
        var data = Data(capacity: 44 + Int(dataSize))

        func appendU32(_ v: UInt32) {
            var le = v.littleEndian
            withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
        }
        func appendU16(_ v: UInt16) {
            var le = v.littleEndian
            withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
        }

        data.append(contentsOf: "RIFF".utf8)
        appendU32(36 + dataSize)
        data.append(contentsOf: "WAVE".utf8)
        data.append(contentsOf: "fmt ".utf8)
        appendU32(16)
        appendU16(1) // PCM
        appendU16(1) // mono
        appendU32(UInt32(sampleRate))
        appendU32(byteRate)
        appendU16(2) // block align
        appendU16(16) // bits per sample
        data.append(contentsOf: "data".utf8)
        appendU32(dataSize)
        for s in samples {
            var le = s.littleEndian
            withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
        }
        return data
    }
}

import AVFoundation
import AVKit
import Foundation
import Observation
import SwiftUI

// There is only one transport across chat, Search and Favorites. A row's identity
// is distinct from its message: a covered chat row cannot stop the sheet's player.
@MainActor @Observable final class AttachmentPlayback {
    struct Owner: Equatable { let messageID: String; let row: UUID }
    enum Phase { case idle, opening, playing(AVPlayer), failed }
    private(set) var owner: Owner?
    private(set) var phase = Phase.idle
    private var generation = UUID()
    private var request: Task<Void, Never>?
    private var observers: [NSKeyValueObservation] = []
    private var endFailure: NSObjectProtocol?

    func open(_ source: Owner, ticket: @escaping @MainActor () async throws -> URL) {
        if owner == source { guard case .failed = phase else { return } }
        stop()
        owner = source; phase = .opening
        let attempt = generation
        request = Task {
            defer { if generation == attempt { request = nil } }
            do {
                try Task.checkCancellation()
                let url = try await ticket()
                guard generation == attempt, !Task.isCancelled else { return }
                install(url, attempt: attempt)
            } catch is CancellationError {
                if generation == attempt { stop() }
            } catch { fail(attempt) }
        }
    }

    func stop(ifOwnedBy source: Owner) { if owner == source { stop() } }

    func stop() {
        generation = UUID()
        request?.cancel(); request = nil
        observers.forEach { $0.invalidate() }; observers.removeAll()
        if let endFailure { NotificationCenter.default.removeObserver(endFailure); self.endFailure = nil }
        if case .playing(let player) = phase { player.pause(); player.replaceCurrentItem(with: nil) }
        owner = nil; phase = .idle
    }

    private func fail(_ attempt: UUID) {
        guard generation == attempt, let source = owner else { return }
        stop(); owner = source; phase = .failed
    }

    private func install(_ url: URL, attempt: UUID) {
        let asset = AVURLAsset(url: url, options: [
            AVURLAssetReferenceRestrictionsKey: AVAssetReferenceRestrictions.forbidAll.rawValue,
            AVURLAssetHTTPCookiesKey: [HTTPCookie]()
        ])
        let item = AVPlayerItem(asset: asset), player = AVPlayer(playerItem: item)
        player.allowsExternalPlayback = false
        player.audiovisualBackgroundPlaybackPolicy = .pauses
        let failed: @Sendable () -> Void = { [weak self] in
            Task { @MainActor [weak self] in self?.fail(attempt) }
        }
        observers = [
            item.observe(\.status, options: [.initial, .new]) { @Sendable _, change in if change.newValue == .failed { failed() } },
            player.observe(\.status, options: [.initial, .new]) { @Sendable _, change in if change.newValue == .failed { failed() } }
        ]
        endFailure = NotificationCenter.default.addObserver(forName: AVPlayerItem.failedToPlayToEndTimeNotification,
                                                            object: item, queue: nil) { @Sendable _ in failed() }
        phase = .playing(player)
        player.play()
    }
}

struct AttachmentPlayer: View {
    let playback: AttachmentPlayback
    let messageID: String
    let name: String
    let kind: PlaybackKind
    /// The surface's gate. Foreground players are released when their row or session is no longer active:
    /// what replaces the list clears it; transient chrome (menus, popovers, the navigation menu, confirmation
    /// dialogs, a row's context menu) must not, or opening it would stop playback and disable Play.
    let active: Bool
    let ticket: @MainActor () async throws -> URL
    var localPreview = false
    @State private var row = UUID()
    @State private var visible = false

    private var source: AttachmentPlayback.Owner { .init(messageID: messageID, row: row) }
    private var eligible: Bool { active && visible }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            switch playback.owner == source ? playback.phase : .idle {
            case .idle: playButton(retry: false)
            case .failed:
                Text(localPreview ? "Can’t preview this recording. Retry or remove it." : "Can’t play this file. Retry or save the original.").font(.caption).foregroundStyle(.secondary)
                playButton(retry: true)
            case .opening:
                HStack { ProgressView("Opening…"); closeButton }
            case .playing(let player):
                NativePlaybackControls(player: player)
                    .frame(maxWidth: .infinity).frame(height: kind == .video ? 200 : 120)
                    .clipShape(.rect(cornerRadius: 12))
                closeButton
            }
        }
        .onScrollVisibilityChange(threshold: 0.01) { visible = $0 }
        .onChange(of: eligible) { if !eligible { playback.stop(ifOwnedBy: source) } }
        .onDisappear { visible = false; playback.stop(ifOwnedBy: source) }
    }

    private func playButton(retry: Bool) -> some View {
        Button(retry ? "Retry playback" : localPreview ? "Preview recording" : kind == .audio ? "Play audio" : "Play video", systemImage: "play.fill") {
            guard eligible else { return }
            playback.open(source, ticket: ticket)
        }
        .buttonStyle(.bordered).disabled(!eligible).accessibilityLabel("Play \(name)")
    }

    private var closeButton: some View {
        Button("Close player", systemImage: "xmark") { playback.stop(ifOwnedBy: source) }.buttonStyle(.borderless)
    }
}

private struct NativePlaybackControls: UIViewControllerRepresentable {
    let player: AVPlayer
    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        controller.allowsPictureInPicturePlayback = false
        controller.updatesNowPlayingInfoCenter = false
        controller.player = player
        return controller
    }
    func updateUIViewController(_ controller: AVPlayerViewController, context: Context) {
        if controller.player !== player { controller.player = player }
    }
    static func dismantleUIViewController(_ controller: AVPlayerViewController, coordinator: ()) { controller.player = nil }
}

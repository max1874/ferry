import AVFoundation
import AVKit
import Foundation
import Observation
import SwiftUI

// There is only one transport across chat, Search, Favorites and every other screen. A message's
// player belongs to the message, not to the row that started it: rows of a lazy list can scroll away
// and be released, and the user can move to Settings, Devices or a sheet, while the play bar carries
// the controls. AppModel ends it with the session, timeline, recall, background, camera or recording.
// A composer preview is its own owner kind: it still ends with its row and never shows the bar. So
// does every player while the play bar is turned off in Settings: then `row` names the row that owns it.
@MainActor @Observable final class AttachmentPlayback {
    struct Owner: Equatable { let messageID: String; var local = false; var row: UUID? = nil }
    enum Phase { case idle, opening, playing(AVPlayer), failed }
    private(set) var owner: Owner?
    private(set) var phase = Phase.idle
    // What the play bar shows.
    private(set) var title = ""
    /// The sent message playing, for the bar's Go to message.
    private(set) var message: MessagePayload?
    /// Go to message, for the chat to handle once.
    private(set) var reveal: PlaybackReveal?
    private(set) var elapsed: Double = 0
    private(set) var duration: Double = 0
    private(set) var playing = false
    private(set) var ended = false
    private var generation = UUID()
    private var request: Task<Void, Never>?
    @ObservationIgnored private var observers: [NSKeyValueObservation] = []
    @ObservationIgnored private var audible = false
    @ObservationIgnored private var endFailure: NSObjectProtocol?
    @ObservationIgnored private var endReached: NSObjectProtocol?
    @ObservationIgnored private var clock: (player: AVPlayer, token: Any)?

    /// Opening, playing, paused or failed, for a sent attachment: a failure stays visible until Close or another Play.
    /// Finished playback hides it until played again.
    var showsBar: Bool {
        guard let owner, !owner.local, owner.row == nil, !ended else { return false }
        switch phase {
        case .opening, .playing, .failed: return true
        case .idle: return false
        }
    }

    func open(_ source: Owner, title: String = "", message: MessagePayload? = nil, ticket: @escaping @MainActor () async throws -> URL) {
        if owner == source { guard case .failed = phase else { return } }
        stop()
        owner = source; self.title = title; self.message = message; phase = .opening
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
        for token in [endFailure, endReached].compactMap({ $0 }) { NotificationCenter.default.removeObserver(token) }
        endFailure = nil; endReached = nil
        if let clock { clock.player.removeTimeObserver(clock.token); self.clock = nil }
        if case .playing(let player) = phase { player.pause(); player.replaceCurrentItem(with: nil) }
        if audible { try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation); audible = false }
        owner = nil; phase = .idle
        title = ""; message = nil; reveal = nil; elapsed = 0; duration = 0; playing = false; ended = false
    }

    /// The bar's Go to message.
    func requestReveal() {
        guard showsBar, let message else { return }
        reveal = PlaybackReveal(message: message)
    }

    func finishReveal(_ request: PlaybackReveal) { if reveal == request { reveal = nil } }

    /// The bar's Play/Pause. The time observer confirms the state once playback starts or stops.
    func toggle() {
        guard case .playing(let player) = phase else { return }
        playing = player.timeControlStatus == .paused
        if playing { player.play() } else { player.pause() }
    }

    /// The bar's seek track, in seconds.
    func seek(to seconds: Double) {
        guard case .playing(let player) = phase, seconds.isFinite else { return }
        let target = min(max(0, seconds), duration > 0 ? duration : seconds)
        player.seek(to: CMTime(seconds: target, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
        elapsed = target
    }

    private func fail(_ attempt: UUID) {
        guard generation == attempt, let source = owner else { return }
        let (shown, original) = (title, message)
        stop(); owner = source; title = shown; message = original; phase = .failed
    }

    // On the main queue, periodically and whenever playback starts, stops or jumps, including through
    // the row's native controls. Late callbacks of a replaced or stopped attempt change nothing.
    private func tick(_ seconds: Double, _ attempt: UUID) {
        guard generation == attempt, case .playing(let player) = phase else { return }
        if seconds.isFinite { elapsed = max(0, seconds) }
        if let length = player.currentItem?.duration.seconds, length.isFinite { duration = max(0, length) }
        playing = player.timeControlStatus != .paused
        if playing { ended = false }
    }
    private func reachEnd(_ attempt: UUID) {
        guard generation == attempt else { return }
        ended = true; playing = false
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
        let finished: @Sendable () -> Void = { [weak self] in
            Task { @MainActor [weak self] in self?.reachEnd(attempt) }
        }
        observers = [
            item.observe(\.status, options: [.initial, .new]) { @Sendable _, change in if change.newValue == .failed { failed() } },
            player.observe(\.status, options: [.initial, .new]) { @Sendable _, change in if change.newValue == .failed { failed() } }
        ]
        endFailure = NotificationCenter.default.addObserver(forName: AVPlayerItem.failedToPlayToEndTimeNotification,
                                                            object: item, queue: nil) { @Sendable _ in failed() }
        endReached = NotificationCenter.default.addObserver(forName: AVPlayerItem.didPlayToEndTimeNotification,
                                                            object: item, queue: nil) { @Sendable _ in finished() }
        let token = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 4), queue: .main) { @Sendable [weak self] time in
            let seconds = time.seconds
            MainActor.assumeIsolated { _ = self?.tick(seconds, attempt) }
        }
        clock = (player, token)
        phase = .playing(player)
        // The default category obeys the Ring/Silent switch; a chosen Play should be heard.
        let session = AVAudioSession.sharedInstance()
        audible = (try? session.setCategory(.playback, mode: .default)) != nil && (try? session.setActive(true)) != nil
        player.play()
    }
}

/// One tap on the bar's Go to message.
struct PlaybackReveal: Equatable {
    let message: MessagePayload
    let token = UUID()
}

struct AttachmentPlayer: View {
    let playback: AttachmentPlayback
    let messageID: String
    let name: String
    let kind: PlaybackKind
    /// Whether a tap here may start playback: the surface is shown and not covered, and the row isn't being
    /// selected or recalled. Once started, a sent attachment's player outlives this row and its surface; the
    /// play bar carries it. Only a composer preview (`localPreview`) still ends when its row goes away.
    let active: Bool
    let ticket: @MainActor () async throws -> URL
    var localPreview = false
    /// The sent message this row plays, so the bar can return to it.
    var message: MessagePayload? = nil
    /// The row's media bar, given the Play/Opening/Pause control to place at its trailing end. The control never
    /// moves; the player's progress UI shows below the bar. Without a bar (the composer preview) Play stands alone.
    var bar: ((AnyView) -> AnyView)? = nil
    var prefs = LocalPreferences()
    @State private var visible = false
    @State private var row = UUID()

    /// Without the bar (a preview, or the bar turned off), playback belongs to this row and ends with it.
    private var rowBound: Bool { localPreview || !prefs.playBar }
    private var source: AttachmentPlayback.Owner { .init(messageID: messageID, local: localPreview, row: rowBound ? row : nil) }
    private var eligible: Bool { active && visible }

    var body: some View {
        let phase = playback.owner == source ? playback.phase : .idle
        VStack(alignment: .leading, spacing: 6) {
            if let bar { bar(AnyView(barControl(phase))) }
            switch phase {
            case .idle: if bar == nil { playButton(retry: false) }
            case .failed:
                Text(localPreview ? "Can’t preview this recording. Retry or remove it." : "Can’t play this file. Retry or save the original.").font(.caption).foregroundStyle(.secondary)
                if bar == nil { playButton(retry: true) }
            case .opening:
                if bar == nil { HStack { ProgressView("Opening…"); closeButton } } else { closeButton }
            case .playing(let player):
                // Audio under a media bar: the bar's control plays and pauses, so the row only needs the seek track.
                // Video keeps the native surface for its picture, with AVKit's own controls over it.
                if bar != nil && kind == .audio {
                    if playback.duration > 0 { SeekTrack(playback: playback, name: name) }
                } else {
                    NativePlaybackControls(player: player)
                        .frame(maxWidth: .infinity).frame(height: kind == .video ? 200 : 120)
                        .clipShape(.rect(cornerRadius: 12))
                }
                closeButton
            }
        }
        .onScrollVisibilityChange(threshold: 0.01) { visible = $0 }
        .onChange(of: eligible) { if rowBound && !eligible { playback.stop(ifOwnedBy: source) } }
        .onDisappear { visible = false; if rowBound { playback.stop(ifOwnedBy: source) } }
    }

    private func playTitle(retry: Bool) -> String {
        retry ? "Retry playback" : localPreview ? "Preview recording" : kind == .audio ? "Play audio" : "Play video"
    }

    private func start() {
        guard eligible else { return }
        playback.open(source, title: name, message: message, ticket: ticket)
    }

    private func playButton(retry: Bool) -> some View {
        Button(playTitle(retry: retry), systemImage: "play.fill") { start() }
            .buttonStyle(.bordered).disabled(!eligible).accessibilityLabel("Play \(name)")
    }

    private func barPlay(retry: Bool) -> some View {
        Button { start() } label: { barCircle(Image(systemName: retry ? "arrow.clockwise" : "play.fill")) }
            .disabled(!eligible).accessibilityLabel("Play \(name)")
    }

    /// The compact 40pt circle of the media bar's control: a translucent tint of the accent colour, so it reads on a
    /// bubble and on a group's file card alike, with the glyph in the accent colour. The whole circle takes the tap.
    private func barCircle(_ glyph: some View) -> some View {
        glyph.font(.system(size: 17, weight: .semibold)).foregroundStyle(.tint)
            .frame(width: 40, height: 40)
            .background(Color.accentColor.opacity(0.18), in: .circle)
            .contentShape(.circle)
    }

    /// The trailing control of the media bar: Play (or Retry), then a spinner while opening, then Pause/Play, always
    /// the same size in the same spot.
    private func barControl(_ phase: AttachmentPlayback.Phase) -> some View {
        Group {
            switch phase {
            case .idle: barPlay(retry: false)
            case .failed: barPlay(retry: true)
            case .opening:
                barCircle(ProgressView().controlSize(.small).tint(.accentColor)).accessibilityLabel("Opening \(name)")
            case .playing:
                Button { playback.toggle() } label: { barCircle(Image(systemName: playback.playing ? "pause.fill" : "play.fill")) }
                    .accessibilityLabel("\(playback.playing ? "Pause" : "Play") \(name)")
            }
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("media-play")
    }

    private var closeButton: some View {
        Button("Close player", systemImage: "xmark") { playback.stop(ifOwnedBy: source) }.buttonStyle(.borderless)
    }
}

/// The seek track under a playing audio row, drawn here rather than by a system Slider, whose pale unplayed track
/// can vanish on a bubble: a 4pt track in the primary colour at 30% for the rest and the accent colour for the
/// played part, with a round 16pt accent thumb, inset from the card or bubble edge. Shown only for the owner.
private struct SeekTrack: View {
    let playback: AttachmentPlayback
    let name: String
    @State private var scrubbing: Double?

    var body: some View {
        let duration = playback.duration
        let shown = min(max(0, scrubbing ?? playback.elapsed), duration)
        HStack(spacing: 8) {
            GeometryReader { proxy in
                let width = proxy.size.width
                let x = duration > 0 ? width * CGFloat(shown / duration) : 0
                ZStack(alignment: .leading) {
                    Capsule().fill(Color.primary.opacity(0.3)).frame(height: 4)
                    Capsule().fill(Color.accentColor).frame(width: x, height: 4)
                    Circle().fill(Color.accentColor).frame(width: 16, height: 16)
                        .offset(x: min(max(0, x - 8), max(0, width - 16)))
                }
                .frame(width: width, height: proxy.size.height)
                .contentShape(.rect)
                .gesture(DragGesture(minimumDistance: 0)
                    .onChanged { drag in
                        guard width > 0, duration > 0 else { return }
                        scrubbing = Double(min(max(0, drag.location.x / width), 1)) * duration
                    }
                    .onEnded { _ in
                        if let target = scrubbing { playback.seek(to: target) }
                        scrubbing = nil
                    })
            }
            .frame(height: 28)
            Text(verbatim: "\(PlaybackBar.clock(shown)) / \(PlaybackBar.clock(duration))")
                .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
        }
        .padding(.horizontal, 8)
        .accessibilityElement()
        .accessibilityLabel("Seek in \(name)")
        .accessibilityValue("\(PlaybackBar.clock(shown)) of \(PlaybackBar.clock(duration))")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: playback.seek(to: playback.elapsed + 10)
            case .decrement: playback.seek(to: playback.elapsed - 10)
            @unknown default: break
            }
        }
    }
}

/// A strip above the shown screen's own top bar while a sent attachment opens or plays: Play/Pause, name, seek,
/// time and Close. The same blue in light and dark mode, with white content.
struct PlaybackBar: View {
    let playback: AttachmentPlayback
    @State private var scrubbing: Double?
    static let blue = Color(.sRGB, red: 0, green: 0.4, blue: 0.8) // #0066CC

    private var ready: Bool { if case .playing = playback.phase { return true }; return false }
    private var failed: Bool { if case .failed = playback.phase { return true }; return false }

    var body: some View {
        HStack(spacing: 12) {
            Button(playback.playing ? "Pause" : "Play", systemImage: playback.playing ? "pause.fill" : "play.fill") { playback.toggle() }
                .labelStyle(.iconOnly).font(.title3).frame(width: 36, height: 36)
                .disabled(!ready)
                .accessibilityLabel("\(playback.playing ? "Pause" : "Play") \(playback.title)")
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: playback.title).font(.subheadline.weight(.semibold)).lineLimit(1).truncationMode(.middle)
                if ready && playback.duration > 0 {
                    Slider(value: Binding(get: { scrubbing ?? min(playback.elapsed, playback.duration) }, set: { scrubbing = $0 }),
                           in: 0...playback.duration, onEditingChanged: { editing in
                        if !editing, let target = scrubbing { playback.seek(to: target); scrubbing = nil }
                    })
                    .tint(.white).accessibilityLabel("Seek in \(playback.title)")
                } else if failed {
                    Text("Cannot play. Try again from the message or download the original.").font(.caption).lineLimit(2)
                } else if !ready {
                    Text("Opening…").font(.caption)
                }
            }
            if ready && playback.duration > 0 {
                Text(verbatim: "\(Self.clock(scrubbing ?? playback.elapsed)) / \(Self.clock(playback.duration))")
                    .font(.caption.monospacedDigit())
            }
            // Back to the playing message in the chat, from any screen or sheet.
            Button("Go to message", systemImage: "arrow.uturn.backward") { playback.requestReveal() }
                .labelStyle(.iconOnly).frame(width: 32, height: 32)
                .disabled(playback.message == nil)
                .accessibilityLabel("Go to message: \(playback.title)")
            Button("Close player", systemImage: "xmark") { playback.stop() }
                .labelStyle(.iconOnly).frame(width: 32, height: 32)
                .accessibilityLabel("Close \(playback.title)")
        }
        .buttonStyle(.plain)
        .foregroundStyle(.white)
        .padding(.horizontal, 16).padding(.vertical, 6)
        .frame(maxWidth: 760).frame(maxWidth: .infinity)
        .clearOfFold(.leading)
        .background(Self.blue, ignoresSafeAreaEdges: .horizontal)
        .environment(\.colorScheme, .dark) // Light-on-dark system controls on the blue.
        .accessibilityElement(children: .contain).accessibilityLabel("Now playing")
        .accessibilityIdentifier("play-bar")
    }

    fileprivate static func clock(_ seconds: Double) -> String {
        let total = seconds.isFinite ? Int(max(0, seconds)) : 0
        return "\(total / 60):" + String(format: "%02d", total % 60)
    }
}

extension View {
    /// The play bar above this view's own top bar, unless turned off in Settings. Sheets over the app apply it
    /// again, since they cover it.
    func playbackBar(_ playback: AttachmentPlayback) -> some View { modifier(PlaybackBarSlot(playback: playback)) }
}

private struct PlaybackBarSlot: ViewModifier {
    let playback: AttachmentPlayback
    var prefs = LocalPreferences()

    func body(content: Content) -> some View {
        VStack(spacing: 0) {
            if prefs.playBar && playback.showsBar { PlaybackBar(playback: playback) }
            content
        }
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

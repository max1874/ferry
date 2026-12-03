import AVFoundation
import AudioToolbox
import Foundation
import Observation
import UIKit

@MainActor protocol VoiceInput: AnyObject {
    func permission(_ reply: @escaping @MainActor @Sendable (Bool) -> Void)
    func start(at url: URL, limit: TimeInterval,
               finished: @escaping @MainActor @Sendable (Result<Void, TransferIssue>) -> Void) throws
    func stop()
    func close() throws
}

@MainActor @Observable final class VoiceRecording {
    static let limit: TimeInterval = 10 * 60
    enum Phase { case idle, requesting, authorized, recording, finishing }
    private(set) var phase = Phase.idle
    private(set) var issue: String?
    private let input: any VoiceInput
    private var attempt: UUID?
    private var session: UUID?
    private var presented: (() -> Bool)?
    private var file: TransferFile?
    var busy: Bool { phase != .idle }

    init(input: any VoiceInput = MicrophoneInput()) { self.input = input }

    func begin(in model: AppModel, whilePresented: @escaping () -> Bool) {
        guard !busy, !model.camera.busy, whilePresented(), model.isActive, !model.localLock.locked, model.timelineBefore != nil,
              !model.isSending, model.canQueue(1) else { return }
        model.playback.stop()
        let id = UUID()
        attempt = id; session = model.sessionID; presented = whilePresented; issue = nil; phase = .requesting
        input.permission { [weak self, weak model] allowed in
            guard let self, let model, self.attempt == id, self.phase == .requesting else { return }
            guard session == model.sessionID, presented?() == true, !model.localLock.locked else { cancel(); return }
            guard allowed else { cancel("Microphone access is off. Allow it in Settings to record a voice message."); return }
            phase = .authorized
            startIfAuthorized(in: model)
        }
    }

    // A system permission sheet may briefly make this scene inactive. Wait for
    // active, but never carry permission intent through background, lock, view
    // dismissal or a new session. An interrupted *recording* never resumes.
    func startIfAuthorized(in model: AppModel) {
        guard phase == .authorized, model.isActive, let id = attempt else { return }
        guard session == model.sessionID, presented?() == true, !model.localLock.locked, !model.isSending, model.canQueue(1) else { cancel(); return }
        do {
            let target = try TransferFile(name: "voice-\(id.uuidString.prefix(8).lowercased()).m4a")
            file = target; phase = .recording
            try input.start(at: target.url, limit: Self.limit) { [weak self, weak model] result in
                guard let self, let model, self.attempt == id else { return }
                guard session == model.sessionID, presented?() == true, model.isActive, !model.localLock.locked else { cancel(); return }
                do {
                    try result.get()
                    try stage(in: model)
                } catch { cancel(error.localizedDescription) }
            }
        } catch { cancel("Could not start recording: \(error.localizedDescription)") }
    }

    func stop() {
        guard phase == .recording else { return }
        phase = .finishing
        input.stop() // Delegate confirms finalization for both Stop and the time limit.
    }

    private func stage(in model: AppModel) throws {
        guard let file else { throw TransferIssue("Recording file is missing.") }
        let length = try file.url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard length > 0, let audio = try? AVAudioFile(forReading: file.url), audio.length > 0 else {
            throw TransferIssue("No readable audio was recorded. Try again.")
        }
        audio.close()
        guard Int64(length) <= model.maxFileBytes else { throw TransferIO.overLimit(file.url.lastPathComponent, limit: model.maxFileBytes) }
        cancel() // Release the microphone; the local reference still owns the directory.
        guard issue == nil else { return }
        try model.queueSnapshot(SelectedFile(snapshot: file, size: Int64(length), isVoiceRecording: true))
    }

    func cancel(_ reason: String? = nil) {
        attempt = nil; session = nil; presented = nil; phase = .idle; issue = reason
        do { try input.close() }
        catch { issue = [reason, "Could not release the audio session: \(error.localizedDescription)"].compactMap { $0 }.joined(separator: " ") }
        file = nil
    }
}

// Adapted from llfbandit/record (darwin_1.2.2), BSD-3-Clause, Copyright 2022 openapi4j authors.
// https://github.com/llfbandit/record/blob/f52d5fce76f700a6c386a2b79c5b8bfe0ebe5509/record_darwin/ios/Classes/delegate/RecorderFileDelegate.swift#L15-L42
// https://github.com/llfbandit/record/blob/f52d5fce76f700a6c386a2b79c5b8bfe0ebe5509/record_darwin/ios/Classes/RecorderIOS.swift#L46-L113
// License: ThirdParty/record_darwin_license.txt.
// Keep its activate → configure recorder/delegate → prepare → record sequence;
// use one bounded AAC take, restore the session, and discard rather than pause on interruption.
@MainActor final class MicrophoneInput: VoiceInput {
    private var recorder: AVAudioRecorder?
    private var delegate: RecorderEvents?
    private var observers: [NSObjectProtocol] = []
    private var previous: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?
    private var activated = false

    // AAC-LC settings adapted from https://github.com/llfbandit/record/blob/f52d5fce76f700a6c386a2b79c5b8bfe0ebe5509/record_darwin/darwin/Classes/RecorderFormat.swift#L34-L41
    static var outputSettings: [String: Any] { [
        AVFormatIDKey: kAudioFormatMPEG4AAC, AVEncoderBitRateKey: 64_000,
        AVSampleRateKey: 44_100, AVNumberOfChannelsKey: 1, AVEncoderAudioQualityKey: AVAudioQuality.high.rawValue
    ] }

    func permission(_ reply: @escaping @MainActor @Sendable (Bool) -> Void) {
        switch AVAudioApplication.shared.recordPermission {
        case .granted: reply(true)
        case .undetermined:
            AVAudioApplication.requestRecordPermission { @Sendable allowed in Task { @MainActor in reply(allowed) } }
        default: reply(false)
        }
    }

    func start(at url: URL, limit: TimeInterval,
               finished: @escaping @MainActor @Sendable (Result<Void, TransferIssue>) -> Void) throws {
        guard UIApplication.shared.applicationState == .active else { throw TransferIssue("Return to Ferry and tap Record again.") }
        let session = AVAudioSession.sharedInstance()
        let original = (session.category, session.mode, session.categoryOptions)
        let notify: @Sendable (Result<Void, TransferIssue>) -> Void = { result in Task { @MainActor in finished(result) } }
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: session, queue: nil) { @Sendable note in
            guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  AVAudioSession.InterruptionType(rawValue: raw) == .began else { return }
            notify(.failure(TransferIssue("Recording interrupted. The unfinished voice message was discarded.")))
        })
        for event in [AVAudioSession.mediaServicesWereLostNotification, AVAudioSession.mediaServicesWereResetNotification] {
            observers.append(center.addObserver(forName: event, object: nil, queue: nil) { @Sendable _ in
                notify(.failure(TransferIssue("Audio services interrupted. Record the voice message again.")))
            })
        }
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: session, queue: nil) { @Sendable note in
            guard let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  AVAudioSession.RouteChangeReason(rawValue: raw) == .oldDeviceUnavailable else { return }
            notify(.failure(TransferIssue("Audio device disconnected. Record the voice message again.")))
        })
        try session.setCategory(.record, mode: .default)
        previous = original
        try session.setActive(true)
        activated = true
        let recorder = try AVAudioRecorder(url: url, settings: Self.outputSettings)
        let events = RecorderEvents(notify)
        self.recorder = recorder; delegate = events; recorder.delegate = events
        guard recorder.prepareToRecord(), recorder.record(forDuration: limit) else { throw TransferIssue("Microphone unavailable.") }
    }

    func stop() { recorder?.stop() }

    func close() throws {
        for token in observers { NotificationCenter.default.removeObserver(token) }
        observers.removeAll()
        recorder?.delegate = nil
        if recorder?.isRecording == true { recorder?.stop() }
        recorder = nil; delegate = nil
        guard let previous else { return }
        self.previous = nil
        let session = AVAudioSession.sharedInstance()
        // Attempt restoration even when deactivation reports an interruption.
        let deactivate = Result<Void, Error> { if activated { try session.setActive(false, options: .notifyOthersOnDeactivation) } }
        activated = false
        try session.setCategory(previous.0, mode: previous.1, options: previous.2)
        try deactivate.get()
    }
}

// AVFoundation can call either delegate method outside the main actor. The
// callback belongs to this take, not whichever recorder is current at delivery.
private nonisolated final class RecorderEvents: NSObject, AVAudioRecorderDelegate {
    let notify: @Sendable (Result<Void, TransferIssue>) -> Void
    init(_ notify: @escaping @Sendable (Result<Void, TransferIssue>) -> Void) { self.notify = notify }
    func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        notify(flag ? .success(()) : .failure(TransferIssue("Recording failed. No voice message was queued.")))
    }
    func audioRecorderEncodeErrorDidOccur(_ recorder: AVAudioRecorder, error: Error?) {
        notify(.failure(TransferIssue(error?.localizedDescription ?? "Audio encoding failed.")))
    }
}

import AVFoundation
import AudioToolbox
import CryptoKit
import XCTest
@testable import Ferry

extension FerryTests {
    private func connectedVoice() async -> (AppModel, TestMicrophone, ComposerUploadService) {
        let mic = TestMicrophone(), service = ComposerUploadService()
        let model = AppModel(client: service, credentials: MemoryCredentials(), defaults: UserDefaults(suiteName: UUID().uuidString)!,
                             voice: VoiceRecording(input: mic))
        await model.connect()
        return (model, mic, service)
    }

    func testVoiceStopStagesOwnedAACAlongsideDraftsAndOnlySendPublishes() async throws {
        let (model, mic, service) = await connectedVoice()
        defer { model.setActive(false) }
        model.draft = "unsent text"; model.queueTextFile("already queued")
        let first = try XCTUnwrap(model.selectedFile?.name)
        let url = try mic.begin(in: model)
        XCTAssertEqual(model.voice.phase, .recording); XCTAssertEqual(mic.limit, 600)
        await model.send(); XCTAssertTrue(service.uploads.isEmpty, "Send must be disabled even at the model while recording")
        model.voice.stop(); XCTAssertEqual(model.voice.phase, .finishing); XCTAssertEqual(mic.stops, 1)
        XCTAssertEqual(model.files.count, 1)
        mic.finish?(.success(())); mic.finish?(.success(()))
        XCTAssertNil(model.voice.issue); XCTAssertEqual(model.voice.phase, .idle)
        XCTAssertEqual(model.files.map(\.name), [first, url.lastPathComponent]); XCTAssertTrue(service.uploads.isEmpty)
        XCTAssertEqual(model.files.last?.voicePreviewURL, url); XCTAssertEqual(model.files.last?.mediaType, "audio/mp4")
        let audio = try AVAudioFile(forReading: url)
        XCTAssertEqual(audio.fileFormat.channelCount, 1); XCTAssertEqual(audio.fileFormat.streamDescription.pointee.mFormatID, kAudioFormatMPEG4AAC)
        XCTAssertGreaterThan(audio.length, 0); audio.close()
        XCTAssertEqual(url.pathExtension, "m4a"); XCTAssertEqual(model.draft, "unsent text")
        service.rejectVoice = true
        await model.send()
        XCTAssertEqual(model.files.map(\.url), [url]); XCTAssertTrue(FileManager.default.fileExists(atPath: url.path))
        XCTAssertNotNil(model.sendError); XCTAssertEqual(model.draft, "unsent text")
        service.rejectVoice = false
        await model.send()
        XCTAssertEqual(service.uploads, [first, url.lastPathComponent, url.lastPathComponent]); XCTAssertTrue(model.files.isEmpty)
        XCTAssertEqual(model.draft, "unsent text"); XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
    }

    func testVoiceDiscardBackgroundAndStaleFinishCannotStageOrRemoveOtherDrafts() async throws {
        let (model, mic, service) = await connectedVoice()
        defer { model.setActive(false) }
        model.queueTextFile("keep"); let original = model.files
        let url = try mic.begin(in: model), stale = try XCTUnwrap(mic.finish)
        model.voice.cancel(); XCTAssertFalse(mic.isOpen)
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path)); XCTAssertEqual(model.files, original)
        let next = try mic.begin(in: model); stale(.success(()))
        XCTAssertEqual(model.voice.phase, .recording); XCTAssertEqual(model.files, original)
        model.enterBackground(); mic.finish?(.success(())); XCTAssertFalse(mic.isOpen)
        XCTAssertFalse(FileManager.default.fileExists(atPath: next.path)); XCTAssertEqual(model.files, original)
        model.setActive(true)
        let timed = try mic.begin(in: model)
        mic.finish?(.success(())) // AVAudioRecorder reached record(forDuration:) without a Stop tap.
        XCTAssertEqual(model.files.count, 2); XCTAssertEqual(model.files.last?.voicePreviewURL, timed)
        model.removeFile(try XCTUnwrap(model.files.last?.id))
        XCTAssertFalse(FileManager.default.fileExists(atPath: timed.path)); XCTAssertEqual(model.files, original)
        XCTAssertTrue(service.uploads.isEmpty)
    }

    func testVoicePermissionWaitsForActiveButCannotOutliveBackgroundCoverOrReset() async throws {
        let (model, mic, service) = await connectedVoice()
        defer { model.setActive(false) }
        var visible = true
        func ask() { model.voice.begin(in: model) { visible } }
        ask(); let preBackground = try XCTUnwrap(mic.reply)
        model.enterBackground(); model.setActive(true); ask()
        preBackground(true); XCTAssertNil(mic.url); XCTAssertEqual(model.voice.phase, .requesting)
        visible = false; mic.reply?(true); XCTAssertNil(mic.url); XCTAssertFalse(model.voice.busy)
        visible = true; ask(); model.setActive(false); mic.reply?(true)
        XCTAssertNil(mic.url); XCTAssertEqual(model.voice.phase, .authorized)
        model.setActive(true); XCTAssertNotNil(mic.url); XCTAssertEqual(model.voice.phase, .recording)
        let url = try XCTUnwrap(mic.url)
        model.disconnect(); mic.finish?(.success(())); XCTAssertTrue(model.files.isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
        await model.connect(); ask(); let oldSession = try XCTUnwrap(mic.reply)
        model.disconnect(); await model.connect(); oldSession(true)
        XCTAssertEqual(mic.starts, 1); XCTAssertFalse(model.voice.busy); XCTAssertTrue(service.uploads.isEmpty)
    }

    func testVoiceLockPreservesQueuedTakeButRevokesPendingPermission() async throws {
        let (model, mic, service) = await connectedVoice()
        defer { model.setActive(false) }
        try await model.localLock.configure(current: "", replacement: "local")
        let url = try mic.begin(in: model); mic.finish?(.success(())); model.draft = "keep"
        model.voice.begin(in: model) { true }; let late = try XCTUnwrap(mic.reply)
        model.enterBackground(); XCTAssertTrue(model.localLock.locked)
        model.setActive(true); late(true); XCTAssertEqual(mic.starts, 1)
        XCTAssertEqual(model.files.last?.voicePreviewURL, url); XCTAssertEqual(model.draft, "keep"); XCTAssertTrue(service.uploads.isEmpty)
        model.disconnect(); XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
    }

    func testVoiceDenialStartFailureInterruptionAndUnreadableFileNeverQueue() async throws {
        let (model, mic, service) = await connectedVoice()
        defer { model.setActive(false) }
        model.voice.begin(in: model) { true }; mic.reply?(false)
        XCTAssertNil(mic.url); XCTAssertTrue(model.voice.issue?.contains("Settings") == true)
        mic.failStart = true
        let partial = try mic.begin(in: model)
        XCTAssertNotNil(model.voice.issue); XCTAssertFalse(FileManager.default.fileExists(atPath: partial.path))
        mic.failStart = false
        let interrupted = try mic.begin(in: model)
        mic.finish?(.failure(TransferIssue("Interrupted"))); mic.finish?(.success(()))
        XCTAssertEqual(model.voice.issue, "Interrupted"); XCTAssertFalse(FileManager.default.fileExists(atPath: interrupted.path))
        let empty = try mic.begin(in: model); try Data().write(to: empty); mic.finish?(.success(()))
        XCTAssertNotNil(model.voice.issue); XCTAssertFalse(FileManager.default.fileExists(atPath: empty.path))
        XCTAssertTrue(model.files.isEmpty); XCTAssertTrue(service.uploads.isEmpty)
    }

    func testVoiceQueueLimitRejectsWithoutReplacingDraftsOrLeakingTemp() async throws {
        let (model, mic, service) = await connectedVoice()
        defer { model.setActive(false) }
        let url = try mic.begin(in: model)
        for _ in 0..<TransferIO.queueLimit { model.queueTextFile("keep") }
        let original = model.files
        mic.finish?(.success(()))
        XCTAssertEqual(model.files, original); XCTAssertNotNil(model.sendError)
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path)); XCTAssertFalse(mic.isOpen)
        model.voice.begin(in: model) { true }; XCTAssertFalse(model.voice.busy); XCTAssertEqual(mic.starts, 1)
        XCTAssertTrue(service.uploads.isEmpty)
    }

    func testAppBundlesPinnedRecordingLicense() throws {
        let name = "record_darwin_license", bundle = Bundle.main
        let url = try XCTUnwrap(bundle.url(forResource: name, withExtension: "txt", subdirectory: "ThirdParty")
                                ?? bundle.url(forResource: name, withExtension: "txt"))
        let digest = SHA256.hash(data: try Data(contentsOf: url)).map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(digest, "b0cbe4a6717dc8286d44792bd905fdc49f179b80af8d1543e4194e61766803a3")
    }
}

// No device permission prompt or microphone hardware. Produce a short real AAC
// file, and retain the platform callbacks so tests can deliver them out of order.
@MainActor private final class TestMicrophone: VoiceInput {
    var reply: (@MainActor @Sendable (Bool) -> Void)?
    var finish: (@MainActor @Sendable (Result<Void, TransferIssue>) -> Void)?
    var url: URL?, limit: TimeInterval?, starts = 0, stops = 0, failStart = false, isOpen = false
    func begin(in model: AppModel) throws -> URL {
        model.voice.begin(in: model) { true }; reply?(true)
        return try XCTUnwrap(url)
    }
    func permission(_ reply: @escaping @MainActor @Sendable (Bool) -> Void) { self.reply = reply }
    func start(at url: URL, limit: TimeInterval, finished: @escaping @MainActor @Sendable (Result<Void, TransferIssue>) -> Void) throws {
        starts += 1; isOpen = true; self.url = url; self.limit = limit; finish = finished
        let audio = try AVAudioFile(forWriting: url, settings: MicrophoneInput.outputSettings)
        defer { audio.close() }
        if failStart { throw TransferIssue("No input") }
        let samples = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: audio.processingFormat, frameCapacity: 4_410))
        samples.frameLength = samples.frameCapacity
        let channel = try XCTUnwrap(samples.floatChannelData)[0]
        channel.update(repeating: 0, count: Int(samples.frameLength))
        try audio.write(from: samples)
    }
    func stop() { stops += 1 }
    func close() { isOpen = false }
}

@MainActor final class ComposerUploadService: ScriptedServiceAPI {
    let device = Device(id: "ios", name: "Phone", createdAt: "2026-08-30T00:00:00Z")
    var uploads: [String] = [], rejectVoice = false
    func join(endpoint: ServerEndpoint, password: String, name: String) async throws -> AccessClaim { AccessClaim(device: device, token: "session") }
    func currentDevice(endpoint: ServerEndpoint, token: String) async throws -> Device { device }
    func messages(endpoint: ServerEndpoint, token: String, after: Int64, afterRetraction: Int64) async throws -> MessagesPage {
        MessagesPage(messages: [], nextCursor: after)
    }
    func sendText(endpoint: ServerEndpoint, token: String, text: String) async throws -> MessagePayload {
        XCTFail("Unexpected text upload"); throw FerryClient.ClientError.invalidResponse
    }
    func sendFile(endpoint: ServerEndpoint, token: String, file: SelectedFile) async throws -> MessagePayload {
        uploads.append(file.name)
        if let url = file.voicePreviewURL {
            if rejectVoice { throw TransferIssue("Rejected") }
            let envelope = try await FerryClient().multipartBody(file, boundary: "fixture")
            let body = try withExtendedLifetime(envelope) { try Data(contentsOf: envelope.url) }
            let part = Data("Content-Type: audio/mp4\r\n\r\n".utf8) + (try Data(contentsOf: url))
            XCTAssertNotNil(body.range(of: part))
        }
        return try JSONDecoder().decode(MessagePayload.self, from: Data("""
        {"id":"f\(uploads.count)","sequence":\(uploads.count),"kind":"file","sender_name":"Phone","created_at":"2026-08-30T00:00:00Z",
         "file":{"size":\(file.size),"name":"\(file.name)","media_type":"\(file.mediaType)","download_url":"/api/v1/files/file"}}
        """.utf8))
    }
}

import SwiftUI

nonisolated enum ImagePresentation: String, Codable, Sendable {
    case image, file
}

nonisolated enum ImageLimitFormat {
    static let mebibyte: Int64 = 1 << 20
    static let minimum = mebibyte
    static let defaultBytes = 16 * mebibyte
    static let maximum = 64 * mebibyte
    static let rangeMessage = "Choose an image size from 1 to 64 MiB."

    static func valid(_ bytes: Int64) -> Bool { (minimum...maximum).contains(bytes) }
    static func sliderBytes(_ value: Double) -> Int64 {
        Int64(min(64, max(1, value.isFinite ? value.rounded() : 16))) * mebibyte
    }
    static func label(_ bytes: Int64) -> String {
        let value = Double(bytes) / Double(mebibyte)
        return value.formatted(.number.precision(.fractionLength(0...2))) + " MiB"
    }
}

/// Original queue identities survive a partial send; repeated receipts cannot increment its notice twice.
nonisolated struct ImageSendReport {
    private(set) var files: Set<UUID> = []

    mutating func record(original: SelectedFile, receipt: MessagePayload) {
        guard original.mediaType.hasPrefix("image/"), receipt.kind == .file,
              receipt.file?.mediaType.hasPrefix("image/") == true, receipt.file?.presentation == .file else { return }
        files.insert(original.id)
    }

    var summary: String? {
        guard !files.isEmpty else { return nil }
        let count = files.count
        let result = count == 1 ? "1 photo sent as a file." : "\(count) photos sent as files."
        return result + " Increase Maximum image size in Settings → Timeline & sending to keep photos as images."
    }
}

extension FerryClient {
    func imageLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64 {
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/settings/image-limit"), method: "GET", token: token)
        return try imageLimitReply(try await SmallJSON.exchange(request, session: session, expecting: 200))
    }

    func setImageLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64 {
        guard ImageLimitFormat.valid(bytes), ImageLimitFormat.valid(expected) else { throw TransferIssue(ImageLimitFormat.rangeMessage) }
        let body = try JSONSerialization.data(withJSONObject: ["max_image_bytes": bytes, "expected_max_image_bytes": expected])
        let request = SmallJSON.request(endpoint.route(path: "/api/v1/settings/image-limit"), method: "PUT", token: token, body: body)
        let value = try imageLimitReply(try await SmallJSON.exchange(request, session: session, expecting: 200))
        guard value == bytes else { throw ClientError.invalidResponse }
        return value
    }

    private func imageLimitReply(_ data: Data) throws -> Int64 {
        struct Reply: Decodable { let max_image_bytes: Int64 }
        let value = try JSONDecoder().decode(Reply.self, from: data).max_image_bytes
        guard ImageLimitFormat.valid(value) else { throw ClientError.invalidResponse }
        return value
    }

    func attachment(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> Data {
        guard file.canPreview else { throw ClientError.invalidResponse }
        let request = ForegroundHTTP.request(endpoint.route(path: file.downloadURL), token: token)
        let downloaded = try await ForegroundHTTP.fetch(request, session: session, name: "preview",
                                                        limit: Int64(file.previewByteLimit), expected: file.size)
        return try withExtendedLifetime(downloaded) { try Data(contentsOf: downloaded.url) }
    }
}

extension FerryServicing {
    func imageLimit(endpoint: ServerEndpoint, token: String) async throws -> Int64 {
        throw TransferIssue("Update the Ferry server to change maximum image size.")
    }
    func setImageLimit(endpoint: ServerEndpoint, token: String, bytes: Int64, expected: Int64) async throws -> Int64 {
        throw TransferIssue("Update the Ferry server to change maximum image size.")
    }
    func attachment(endpoint: ServerEndpoint, token: String, file: FileInfo) async throws -> Data {
        guard file.canPreview else { throw FerryClient.ClientError.invalidResponse }
        return try await attachment(endpoint: endpoint, token: token, path: file.downloadURL)
    }
}

/// Save is explicit and compares the exact server value last read. A conflict requires fresh review.
struct ImageLimitControls: View {
    let model: AppModel
    let session: UUID
    @Binding var draft: Int64?
    @Environment(\.scenePhase) private var scenePhase
    @State private var ready = false
    @State private var feedback = ""
    @State private var operation: Task<Void, Never>?
    @State private var generation = UUID()

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Current limit: \(ImageLimitFormat.label(model.maxImageBytes)) per photo")
            if ready {
                Slider(value: Binding(get: { Double(draft ?? model.maxImageBytes) / Double(ImageLimitFormat.mebibyte) },
                                      set: { draft = ImageLimitFormat.sliderBytes($0) }), in: 1...64, step: 1)
                    .accessibilityLabel("Maximum image size")
                    .accessibilityValue(ImageLimitFormat.label(draft ?? model.maxImageBytes))
                HStack {
                    Text(ImageLimitFormat.label(draft ?? model.maxImageBytes))
                    Spacer()
                    Button("Save") { if let draft { request(draft) } }
                        .disabled(draft == nil || draft == model.maxImageBytes)
                        .accessibilityIdentifier("save-image-limit")
                }
                Text("1–64 MiB. Only Save changes the server. The example above shows this draft.")
                    .font(.footnote).foregroundStyle(.secondary)
            } else if operation != nil {
                ProgressView("Reading maximum image size…")
            } else {
                Button("Read maximum image size") { request(nil) }
            }
            if !feedback.isEmpty { Text(feedback).font(.footnote).accessibilityAddTraits(.updatesFrequently) }
        }
        .buttonStyle(.borderless)
        .disabled(operation != nil)
        .onAppear { request(nil) }
        .onDisappear { reset() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { reset() }
            else if phase == .active && !ready { request(nil) }
        }
    }

    private func reset() {
        operation?.cancel(); operation = nil; generation = UUID()
        ready = false; draft = nil; feedback = ""
    }

    private func request(_ value: Int64?) {
        guard operation == nil, value == nil || ready else { return }
        let ticket = UUID()
        generation = ticket; feedback = ""
        operation = Task {
            defer { if generation == ticket { operation = nil } }
            do {
                guard session == model.sessionID else { throw CancellationError() }
                let bytes: Int64, note: String
                if let value {
                    do {
                        bytes = try await model.saveImageLimit(value)
                        note = "Saved on server. Existing messages keep their presentation."
                    } catch let error as FerryAPIError where error.code == "image_limit_changed" {
                        bytes = try await model.readImageLimit()
                        note = "Maximum image size changed on another device. Review it and save again."
                    }
                } else { bytes = try await model.readImageLimit(); note = "" }
                guard generation == ticket, session == model.sessionID, !Task.isCancelled else { return }
                ready = true; draft = bytes; feedback = note
            } catch {
                guard generation == ticket, !Task.isCancelled else { return }
                ready = false // An unconfirmed write requires a read before another save.
                feedback = "Maximum image size was not confirmed. \(AppModel.readable(error))"
            }
        }
    }
}

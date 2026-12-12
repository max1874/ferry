import Foundation
import SwiftUI
import UniformTypeIdentifiers

actor ArchiveExport {
    static let shared = ArchiveExport()
    private var running = false

    func run(folder: URL, page: @MainActor @Sendable (Int64, String?) async throws -> ArchivePage,
             fetch: @MainActor @Sendable (String, ArchivePage.File) async throws -> TransferFile,
             progress: @MainActor @Sendable (String) -> Void) async throws -> String {
        guard !running else { throw TransferIssue("Another export is still finishing.") }
        running = true; defer { running = false }
        guard folder.startAccessingSecurityScopedResource() else { throw TransferIssue("Folder access expired. Choose the folder again.") }
        defer { folder.stopAccessingSecurityScopedResource() }
        try Task.checkCancellation()
        var catalog = try await page(0, nil)
        let archive = catalog.archive_id, revision = catalog.revision
        try Task.checkCancellation()
        let destination = try ArchiveDestination.coordinate(folder) { try ArchiveDestination(picked: folder, archive: archive) }
        try destination.recover()
        let transcript = try TransferFile(), output = try transcript.create()
        defer { try? output.close() }
        var saved = 0, skipped = 0, ids = Set<String>()
        while true {
            guard catalog.archive_id == archive, catalog.revision == revision else { throw TransferIssue("The archive changed. Retry the export.") }
            for item in catalog.items {
                try Task.checkCancellation()
                guard ids.insert(item.id).inserted else { throw TransferIssue("Duplicate export item. No transcript published.") }
                if let file = item.file {
                    let leaf = item.id + "-" + ArchivePage.basename(file.name)
                    await progress("\(saved) saved · \(skipped) already saved · Checking \(file.name)")
                    if try destination.alreadySaved(leaf, size: file.size) { skipped += 1 }
                    else {
                        await progress("\(saved) saved · \(skipped) already saved · Saving \(file.name)")
                        let temporary = try await fetch(item.id, file)
                        let work = try destination.prepare(temporary, size: file.size, attachment: leaf)
                        do { try destination.commit(work) }
                        catch { try destination.discardStage(work); throw error }
                        saved += 1
                    }
                }
                try output.write(contentsOf: Data(item.entry.utf8))
            }
            if !catalog.has_more { break }
            catalog = try await page(catalog.next_cursor, revision)
        }
        let length = try output.offset(); try output.close()
        await progress("\(saved) saved · \(skipped) already saved · Checking \(ArchiveDestination.transcriptName)…")
        let work = try destination.prepare(transcript, size: Int64(length), attachment: nil)
        do {
            // Pin even a single-page export. Do this AFTER the slow transcript
            // copy and readback; publishing only needs to recheck file versions.
            let fence = try await page(catalog.next_cursor, revision)
            guard fence.archive_id == archive, fence.revision == revision, fence.items.isEmpty, !fence.has_more else {
                throw TransferIssue("The timeline changed. Retry to update \(ArchiveDestination.transcriptName).")
            }
            try destination.commit(work)
        } catch { try destination.discardStage(work); throw error }
        return "Ferry-\(archive) updated. \(saved) attachment(s) saved, \(skipped) already saved."
    }
}

/// The Export screen's choice, made per export and never stored. The folder export stays the default.
nonisolated enum ExportMethod: CaseIterable, Hashable, Sendable {
    case zip, folder
    static let initial = ExportMethod.folder
    var line: String {
        switch self {
        case .zip: "One ZIP: a single file with the transcript and originals."
        case .folder: "One file at a time: a folder you choose; can resume later."
        }
    }
}

struct ArchiveExportView: View {
    let model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var picking = false
    @State private var folder: URL?
    @State private var pickerSession: UUID?
    @State private var message = ""
    @State private var job: Task<Void, Never>?
    @State private var retry = false
    @State private var method = ExportMethod.initial
    /// One ZIP waiting for the Save to Files picker; releasing it deletes the private file.
    @State private var zip: TransferFile?
    @State private var zipRun: UUID?
    @State private var zipBytes: Int64 = 0
    var body: some View {
        // Dismissing the picker any way releases the private ZIP.
        // The sheet clears this before the picker reports, in the same turn: let a Save land first.
        let saving = Binding(get: { zip }, set: { if $0 == nil { Task { finishZip(saved: false) } } })
        NavigationStack {
            FerryForm {
                Section("Export as") {
                    Picker("Export as", selection: $method) {
                        ForEach(ExportMethod.allCases, id: \.self) { Text($0.line).tag($0) }
                    }
                    .pickerStyle(.inline).labelsHidden().disabled(job != nil || zip != nil)
                }
                if method == .folder {
                    Text("Save the transcript as \(ArchiveDestination.transcriptName) and each attachment as a separate file. A repeat export checks completed files instead of downloading them again. Deleted files already saved are kept.")
                    Section("Destination") {
                        if let folder { Label(folder.lastPathComponent, systemImage: "folder") }
                        Button("Choose folder…") { pickerSession = model.sessionID; picking = true }.disabled(job != nil)
                        Text("Choose a local Files folder that supports exact filenames and atomic replacement. Some third-party providers cannot safely update an archive.").font(.caption)
                    }
                    Section("Foreground export") {
                        if job != nil { ProgressView(); Button("Stop export", role: .destructive) { job?.cancel() } }
                        else { Button(retry ? "Retry export" : "Export to folder") { start() }.disabled(folder == nil || !model.isActive) }
                        if !message.isEmpty { Text(message).font(.callout) }
                    }
                } else {
                    Section("Foreground export") {
                        if job != nil {
                            ProgressView()
                            Button("Stop export", role: .destructive) { job?.cancel() }
                        } else { Button("Download ZIP") { startZip() }.disabled(zip != nil || !model.isActive) }
                        if !message.isEmpty { Text(message).font(.callout) }
                    }
                }
            }
            .navigationTitle("Export chat")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { job?.cancel(); dismiss() } } }
            .fileImporter(isPresented: $picking, allowedContentTypes: [.folder]) { result in
                switch result {
                case .success(let url):
                    guard let pickerSession, pickerSession == model.sessionID, !model.localLock.locked else { return }
                    folder = url; retry = false; message = ""
                    do { try model.rememberExportFolder(url, session: pickerSession) }
                    catch { message = "Could not remember this folder: \(error.localizedDescription)" }
                case .failure(let error): if (error as NSError).code != NSUserCancelledError { message = error.localizedDescription }
                }
            }
            .sheet(item: saving) { file in DocumentSavePicker(file: file, move: true) { saved in finishZip(saved: saved) }.playbackBar(model.playback) }
            .onChange(of: method) { message = "" }
        }
        .onAppear {
            guard folder == nil else { return }
            do { folder = try model.exportFolder() } catch { message = error.localizedDescription }
        }
        .onChange(of: model.sessionID) { job?.cancel(); zip = nil; dismiss() }
        .onChange(of: model.localLock.locked) { _, locked in if locked { job?.cancel(); zip = nil; dismiss() } }
        .onDisappear { job?.cancel(); zip = nil }
    }
    private func start() {
        guard let folder, job == nil else { return }
        message = "Reading manifest…"
        job = Task {
            defer { job = nil }
            do { message = try await model.export(folder: folder) { message = $0 }; retry = false }
            catch {
                retry = true
                if Task.isCancelled || error is CancellationError || (error as? URLError)?.code == .cancelled {
                    message = "Stopped. Retry in this folder to keep confirmed files."
                } else { message = error.localizedDescription }
            }
        }
    }
    /// Streams the ZIP into a private file with byte progress, then hands it to Save to Files. Stop, Close, the
    /// timeline, the lock and the session cancel it; `zipRun` drops a late progress update.
    private func startZip() {
        guard job == nil, zip == nil else { return }
        let run = UUID(), session = model.sessionID
        zipRun = run; zipBytes = 0
        message = "Preparing ZIP…"
        job = Task {
            defer { job = nil; if zipRun == run { zipRun = nil } }
            do {
                let file = try await model.exportZip { bytes in
                    guard zipRun == run, bytes > zipBytes else { return }
                    zipBytes = bytes
                    message = "Downloading ZIP… \(ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file))"
                }
                guard !Task.isCancelled, model.sessionID == session else { throw CancellationError() }
                zip = file
                message = "Choose where to save \(file.url.lastPathComponent)."
            } catch {
                message = Task.isCancelled || AppModel.cancelled(error) ? "ZIP export cancelled. Nothing was saved."
                    : "ZIP export failed. \(AppModel.readable(error))"
            }
        }
    }
    /// The picker's answer is the only completion signal; the private ZIP is released either way.
    private func finishZip(saved: Bool) {
        guard let file = zip else { return }
        zip = nil
        message = saved ? "Saved \(file.url.lastPathComponent)." : "Save cancelled. Nothing was saved."
    }
}

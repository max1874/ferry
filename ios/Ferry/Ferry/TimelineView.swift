import SwiftUI
import UniformTypeIdentifiers

/// The chat's jump-to-latest arrow.
enum JumpToLatest {
    /// The newest rows are well out of view, not merely a few points away.
    nonisolated static func isAway(bottomGap: CGFloat, viewportHeight: CGFloat) -> Bool {
        bottomGap > max(120, viewportHeight / 3)
    }

    /// New messages scroll the chat on first load, for this device's own send, or while the arrow is hidden.
    nonisolated static func follows(previousCount: Int, count: Int, away: Bool, newestIsMine: Bool) -> Bool {
        count > previousCount && (previousCount == 0 || !away || newestIsMine)
    }
}

struct TimelineView: View {
    @Bindable var model: AppModel
    @State private var importingFile = false
    @State private var composerFocused = false
    @State private var awayFromNewest = false
    @State private var confirmingRecall = false

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 22) {
                        if model.messages.isEmpty {
                            ContentUnavailableView("Ready to ferry", systemImage: "shippingbox",
                                                   description: Text("Send text or a file to your other devices."))
                        }
                        ForEach(model.messages) { message in
                            MessageRow(message: message, image: model.images[message.id],
                                       loadImage: { await model.loadImage(for: message) },
                                       loadFile: { await model.fileData(for: message) },
                                       recalling: model.retracting.contains(message.id),
                                       recall: { await model.retract(message) },
                                       selection: model.recallSelection,
                                       toggleSelection: { model.toggleRecallSelection(message.id) })
                                .id(message.id)
                        }
                    }
                    .frame(maxWidth: 760)
                    .padding(.horizontal, 18).padding(.vertical, 20)
                    .frame(maxWidth: .infinity)
                }
                // The message field is multi-line, so Return adds a line instead of
                // closing the keyboard; dragging or tapping the timeline closes it.
                .scrollDismissesKeyboard(.interactively)
                .simultaneousGesture(TapGesture().onEnded { composerFocused = false })
                .onScrollGeometryChange(for: Bool.self) { geometry in
                    JumpToLatest.isAway(bottomGap: geometry.contentSize.height - geometry.visibleRect.maxY,
                                        viewportHeight: geometry.visibleRect.height)
                } action: { _, away in awayFromNewest = away }
                .onChange(of: model.messages.count) { oldCount, newCount in
                    // `awayFromNewest` still describes the reader's place before the new rows.
                    // A message arriving while the user is selecting must not scroll the rows away.
                    guard model.recallSelection == nil,
                          JumpToLatest.follows(previousCount: oldCount, count: newCount, away: awayFromNewest,
                                               newestIsMine: model.messages.last?.isCurrentDevice == true),
                          let id = model.messages.last?.id else { return }
                    // Animate a single arrival; opening the chat or catching up lands on the newest message at once.
                    withAnimation(newCount - oldCount == 1 ? Animation.default : nil) { proxy.scrollTo(id, anchor: .bottom) }
                }
                .safeAreaInset(edge: .bottom) {
                    composer.overlay(alignment: .topTrailing) { jumpArrow(proxy) }
                }
            }
            .navigationTitle("FerryDrop")
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if let selection = model.recallSelection {
                        Button(selection.phase == .stopping ? "Stopping…" : selection.isBusy ? "Stop" : "Cancel") {
                            model.cancelRecallSelection()
                        }
                        .disabled(selection.phase == .stopping).accessibilityIdentifier("cancel-selection")
                    } else {
                        Button("Select messages", systemImage: "checklist") {
                            composerFocused = false
                            model.startRecallSelection()
                        }
                        .disabled(model.messages.isEmpty || !model.retracting.isEmpty)
                        .accessibilityIdentifier("select-messages")
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    if let selection = model.recallSelection {
                        if selection.isBusy {
                            ProgressView()
                        } else {
                            let count = selection.ids.count
                            let title: LocalizedStringKey = selection.attempted == 0 ? "Recall \(count)" : "Retry \(count)"
                            Button(title, role: .destructive) { confirmingRecall = true }
                                .disabled(count == 0).accessibilityIdentifier("recall-selected")
                        }
                    } else {
                        Label(model.currentDevice?.name ?? "Device", systemImage: "iphone")
                            .font(.subheadline.weight(.semibold)).accessibilityIdentifier("current-device")
                    }
                }
            }
            .confirmationDialog(recallQuestion(model.recallSelection?.ids.count ?? 0), isPresented: $confirmingRecall,
                                titleVisibility: .visible) {
                Button("Recall", role: .destructive) { Task { await model.recallSelected() } }
                Button("Cancel", role: .cancel) { }
            } message: {
                Text("Copies, downloads and backups outside Ferry will remain.")
            }
        }
        .fileImporter(isPresented: $importingFile, allowedContentTypes: [.data], allowsMultipleSelection: false) { result in
            switch result {
            case .success(let urls):
                if let url = urls.first { model.selectFile(url) }
            case .failure(let error):
                model.fileImportFailed(error)
            }
        }
    }

    /// Returns to the newest message without sending the draft.
    @ViewBuilder private func jumpArrow(_ proxy: ScrollViewProxy) -> some View {
        if awayFromNewest, let last = model.messages.last {
            Button("Jump to latest message", systemImage: "arrow.down") {
                withAnimation { proxy.scrollTo(last.id, anchor: .bottom) }
            }
            .labelStyle(.iconOnly).buttonStyle(.glass).buttonBorderShape(.circle)
            .padding(.trailing, 16)
            .alignmentGuide(.top) { $0[.bottom] + 8 }
            .accessibilityIdentifier("jump-to-latest")
        }
    }

    private var composer: some View {
        VStack(spacing: 8) {
            if let warning = model.credentialWarning {
                Label(warning, systemImage: "exclamationmark.triangle")
                    .font(.footnote).foregroundStyle(.red)
            }
            if let message = model.statusMessage {
                Label(message, systemImage: model.phase == .offline ? "wifi.exclamationmark" : "exclamationmark.triangle")
                    .font(.footnote).foregroundStyle(model.phase == .offline ? .orange : .red)
            }
            if let error = model.sendError {
                Label(error, systemImage: "arrow.up.circle")
                    .font(.footnote).foregroundStyle(.red)
            }
            if let selection = model.recallSelection, selection.attempted > 0 {
                recallSummary(selection)
            }
            if model.phase == .offline {
                Button("Change Server", systemImage: "network") { model.disconnect() }
                    .buttonStyle(.glass).accessibilityIdentifier("change-server")
            }
            if let file = model.selectedFile {
                HStack {
                    Label(file.name, systemImage: file.mediaType.hasPrefix("image/") ? "photo" : "doc").lineLimit(1)
                    Spacer()
                    Text(ByteCountFormatter.string(fromByteCount: file.size, countStyle: .file)).foregroundStyle(.secondary)
                    Button("Remove", systemImage: "xmark.circle.fill") { model.clearSelectedFile() }.labelStyle(.iconOnly)
                }
                .font(.footnote).padding(.horizontal, 14).padding(.vertical, 9)
                .glassEffect(.regular, in: .capsule).accessibilityIdentifier("selected-file")
            }
            GlassEffectContainer(spacing: 10) {
                HStack(alignment: .bottom, spacing: 10) {
                    Button("Attach file", systemImage: "plus") { importingFile = true }
                        .labelStyle(.iconOnly).buttonStyle(.glass).controlSize(.large)
                        .accessibilityIdentifier("attach-file")
                    MessageInput(text: $model.draft, isFocused: $composerFocused,
                                 isEnabled: model.selectedFile == nil,
                                 onPasteImage: { model.pasteImage($0) })
                    Button("Send", systemImage: "arrow.up") { Task { await model.send() } }
                        .labelStyle(.iconOnly).buttonStyle(.glassProminent).controlSize(.large)
                        .disabled(!model.canSend).accessibilityIdentifier("send-message")
                }
                .padding(10).glassEffect(.regular.interactive(), in: .rect(cornerRadius: 28))
            }
        }
        .frame(maxWidth: 760)
        .padding(.horizontal, 12).padding(.bottom, 6)
        .frame(maxWidth: .infinity)
    }

    private func recallQuestion(_ count: Int) -> String {
        "Recall \(count) selected \(count == 1 ? "message" : "messages") from all devices?"
    }

    /// Counts come from the batch that ran, so a partial result never reads as
    /// complete: what failed and what was never sent stay selected and counted.
    private func recallSummary(_ selection: AppModel.RecallSelection) -> some View {
        let recalled = selection.attempted - selection.ids.count
        let failed = selection.failures.count
        let unattempted = selection.ids.count - failed
        var summary = selection.isBusy
            ? "Recalling… \(recalled) of \(selection.attempted) recalled."
            : "Recalled \(recalled) of \(selection.attempted)."
        if failed > 0 { summary += " \(failed) failed." }
        if selection.phase == .stopping {
            summary += " Stopping after the current request."
        } else if !selection.isBusy, unattempted > 0 {
            summary += " \(unattempted) not attempted."
        }
        return Label(summary, systemImage: failed > 0 ? "exclamationmark.triangle" : "checklist")
            .font(.footnote).foregroundStyle(failed > 0 ? Color.red : Color.secondary)
    }
}

import SwiftUI

/// One review of the open timeline before clearing it. Only the fetched detail can be confirmed.
struct ClearReview: Identifiable {
    let id = UUID()
    var detail: TimelineDetail?
    var clearing = false
    var error: String?
}

struct ClearHistoryView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase
    // The typed phrase lives only while this review shows.
    @State private var phrase = ""

    private var review: ClearReview? { model.clear }
    private var clearing: Bool { review?.clearing == true }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let review {
                    if review.detail == nil && review.error == nil { ProgressView("Reviewing this timeline…") }
                    if let detail = review.detail {
                        Section {
                            Text(verbatim: "“\(detail.name)” — \(AppModel.messageCount(detail.messageCount)). This deletes its entire history, including attachments and favorites, from joined devices. The timeline itself stays.")
                            Text("Copies, downloads and backups outside Ferry remain.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                        }
                        Section {
                            TextField("Type \(TimelineJSON.clearPhrase) exactly to confirm", text: $phrase)
                                .textInputAutocapitalization(.never).autocorrectionDisabled().disabled(review.clearing)
                                .accessibilityIdentifier("clear-history-phrase")
                        } header: { Text(verbatim: "Type \(TimelineJSON.clearPhrase) exactly to confirm") }
                    }
                    if review.clearing { ProgressView("Clearing history…") }
                    if let error = review.error { Text(error).foregroundStyle(FerryTheme.errorText) }
                }
            }
            .navigationTitle("Clear history?")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { phrase = ""; model.closeClearHistory() }.disabled(clearing)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Clear history", role: .destructive) {
                        let typed = phrase
                        phrase = ""
                        model.confirmClearHistory(typed)
                    }
                    .disabled(review?.detail == nil || clearing || phrase != TimelineJSON.clearPhrase)
                }
            }
        }
        .interactiveDismissDisabled(clearing)
        .onChange(of: review?.detail?.revision) { phrase = "" }
        .onChange(of: scenePhase) { _, phase in if phase != .active { phrase = "" } }
        .onDisappear { phrase = "" }
    }
}

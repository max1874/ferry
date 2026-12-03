import Foundation
import SwiftUI

nonisolated struct FavoriteChange: Decodable, Equatable, Sendable {
    let id: String
    let favorite: Bool
    let sequence: Int64
}

/// A removal approves the exact shared star seen in this session, never a newer star.
nonisolated struct FavoriteRemoval: Equatable, Sendable {
    let messageID: String
    let star: Int64
    let session: UUID
    init?(messageID: String, star: FavoriteChange?, session: UUID) {
        guard let star, star.id == messageID, star.favorite else { return nil }
        self.messageID = messageID; self.star = star.sequence; self.session = session
    }
    func applies(star current: FavoriteChange?, listed: Bool, session now: UUID) -> Bool {
        listed && now == session && current?.id == messageID && current?.favorite == true && current?.sequence == star
    }
}

struct FavoriteControl: View {
    let model: AppModel
    let message: MessagePayload
    @State private var removal: FavoriteRemoval?
    private var confirming: Binding<Bool> { Binding(get: { removal != nil }, set: { if !$0 { removal = nil } }) }
    var body: some View {
        Button(model.isFavorite(message.id) ? "Remove favorite" : "Favorite", systemImage: model.isFavorite(message.id) ? "star.fill" : "star") {
            if model.isFavorite(message.id) { removal = model.favoriteRemoval(for: message) }
            else { Task { await model.setFavorite(message, value: true) } }
        }
        .disabled(model.starring.contains(message.id))
        .confirmationDialog("Remove from favorites?", isPresented: confirming, titleVisibility: .visible, presenting: removal) { decision in
            Button("Remove favorite", role: .destructive) { Task { await model.setFavorite(message, value: false, confirmation: decision) } }
            Button("Cancel", role: .cancel) { }
        } message: { _ in Text("The star will be removed for all devices. The message will stay in the timeline.") }
    }
}

struct FavoritesView: View {
    let model: AppModel
    @State private var galleryID: String?
    @Environment(\.dismiss) private var dismiss
    var prefs = LocalPreferences()
    private var rows: [MessagePayload] { model.messages.filter { model.isFavorite($0.id) }.reversed() }
    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(spacing: prefs.timelineSpacing) {
                    if rows.isEmpty { ContentUnavailableView("No favorites", systemImage: "star", description: Text("Favorite a message from its actions.")) }
                    ForEach(rows) { message in
                        MessageRow(model: model, message: message, image: model.images[message.id],
                            senderPhoto: model.senderPhoto(for: message), loadSenderPhoto: { await model.loadSenderPhoto(for: message) },
                            loadImage: { await model.loadImage(for: message) }, loadFile: { await model.fileDownload(for: message) },
                            recalling: model.retracting.contains(message.id), recall: { await model.retract(message) }, edit: nil,
                            selection: nil, toggleSelection: {})
                    }
                }.frame(maxWidth: 760).padding(18).frame(maxWidth: .infinity)
            }
                .environment(\.openGallery, GalleryAction { galleryID = $0 })
                .fullScreenCover(isPresented: Binding(get: { galleryID != nil }, set: { if !$0 { galleryID = nil } })) {
                    ImageGallery(model: model, entries: GalleryIndex.eligible(rows, images: model.images), current: $galleryID)
                }
                .navigationTitle("Favorites").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
    }
}

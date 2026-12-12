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
    var context: MessageActionContext? = nil
    @State private var removal: FavoriteRemoval?
    private var confirming: Binding<Bool> { Binding(get: { removal != nil }, set: { if !$0 { removal = nil } }) }
    var body: some View {
        Button(model.isFavorite(message.id) ? "Remove favorite" : "Favorite", systemImage: model.isFavorite(message.id) ? "star.fill" : "star") {
            guard context?.contains(message, in: model) ?? model.isCurrentHit(message) else { return }
            if model.isFavorite(message.id) { removal = model.favoriteRemoval(for: message) }
            else { Task { await model.setFavorite(message, value: true, in: context) } }
        }
        .disabled(model.starring.contains(message.id))
        .confirmationDialog("Remove from favorites?", isPresented: confirming, titleVisibility: .visible, presenting: removal) { decision in
            Button("Remove favorite", role: .destructive) { Task { await model.setFavorite(message, value: false, confirmation: decision, in: context) } }
            Button("Cancel", role: .cancel) { }
        } message: { _ in Text("The star will be removed for all devices. The message will stay in the timeline.") }
    }
}

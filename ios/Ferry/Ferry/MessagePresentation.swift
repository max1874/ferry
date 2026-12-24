import Foundation
import SwiftUI
import UIKit

/// A message's text. The bubble around it is `MessageBubble`'s, shared by every message surface.
struct ChatText: View {
    let text: AttributedString

    var body: some View { Text(text) }
}

/// Message bodies share a bounded bubble, leading for other senders and trailing for this device.
/// Metadata (origin, time, edit mark, expiry, tags) stays outside it.
struct MessageBubble: ViewModifier {
    let mine: Bool
    /// Off for a bare image, which fills its bubble edge to edge.
    var padded = true

    /// Space kept free on the opposite side, so a bubble never spans the whole row.
    static let inset: CGFloat = 44
    /// A file or quote inside a bubble fills it up to this width; in a wide window the bubble stays its size.
    static let cardWidth: CGFloat = 360

    static func imageSize(pixelWidth: CGFloat, pixelHeight: CGFloat) -> CGSize {
        guard pixelWidth > 0, pixelHeight > 0 else { return .zero }
        let width = min(260, max(120, pixelWidth))
        let aspect = min(2, max(0.75, pixelWidth / pixelHeight))
        return CGSize(width: width, height: width / aspect)
    }

    static func shape(mine: Bool) -> UnevenRoundedRectangle {
        // The corner toward the sender's side is tighter, as on Web.
        UnevenRoundedRectangle(topLeadingRadius: 20, bottomLeadingRadius: mine ? 20 : 6,
                               bottomTrailingRadius: mine ? 6 : 20, topTrailingRadius: 20)
    }

    static func fill(mine: Bool) -> Color { mine ? FerryTheme.outgoing : FerryTheme.panel }

    func body(content: Content) -> some View {
        let shape = Self.shape(mine: mine)
        content
            .padding(.horizontal, padded ? 14 : 0).padding(.vertical, padded ? 9 : 0)
            .background(Self.fill(mine: mine), in: shape)
            .clipShape(shape)
            .overlay { shape.strokeBorder(FerryTheme.divider, lineWidth: 0.5).allowsHitTesting(false) }
            .padding(mine ? .leading : .trailing, Self.inset)
            .frame(maxWidth: .infinity, alignment: mine ? .trailing : .leading)
    }
}

extension View {
    func messageBubble(mine: Bool, padded: Bool = true) -> some View { modifier(MessageBubble(mine: mine, padded: padded)) }
}

struct MessageMetadata: View {
    let message: MessagePayload
    var includeDate = false
    /// A file group's header shows the soonest expiry among the members it lists, once.
    var members: [MessagePayload]? = nil


    private var expiresAt: Date? { (members ?? [message]).compactMap(\.expiresAt).min() }

    private var symbol: String {
        switch message.senderKind {
        case "iphone": "iphone"
        case "ipad": "ipad"
        case "android": "candybarphone"
        case "mac": "laptopcomputer"
        case "windows": "pc"
        case "browser": "globe"
        default: "questionmark.square"
        }
    }
    var body: some View {
        let source = message.senderName.isEmpty ? "Unknown device" : message.senderName
        HStack(spacing: 5) {
            // This device's rows sit on the trailing side: the timer goes on the inner side, before the origin.
            if message.isCurrentDevice, let expiresAt { ExpiryBadge(expiresAt: expiresAt) }
            Image(systemName: symbol).accessibilityLabel(source).help(source)
            if message.kind == .text && message.editSequence > 0 {
                let detail = message.editedBy.flatMap { $0.isEmpty ? nil : "Edited by " + (message.editedByDisplayName.map { "\($0) · " } ?? "") + $0 } ?? "Edited"
                Text("Edited").accessibilityLabel(detail).help(detail)
            }
            MessageTime(message: message, includeDate: includeDate)
            if !message.isCurrentDevice, let expiresAt { ExpiryBadge(expiresAt: expiresAt) }
        }.font(.caption).foregroundStyle(FerryTheme.secondaryText)
    }
}

struct MessageTime: View {
    let message: MessagePayload
    var includeDate = false
    @Environment(\.timeZone) private var timeZone
    @Environment(\.locale) private var locale

    var body: some View {
        Text(verbatim: TimeDisplay.text(message.createdAt, in: timeZone, locale: locale,
                                       date: includeDate ? .abbreviated : .omitted))
    }
}

struct MessageBody: ViewModifier {
    let mine: Bool
    let grouped: Bool
    let padded: Bool
    @ViewBuilder func body(content: Content) -> some View {
        if grouped { content }
        else { content.messageBubble(mine: mine, padded: padded) }
    }
}

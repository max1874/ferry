import Foundation
import SwiftUI
import UIKit

struct ChatText: View {
    let text: AttributedString
    let mine: Bool

    var body: some View {
        if mine {
            Text(text).padding(.horizontal, 14).padding(.vertical, 9)
                .background(Color(.systemGray6), in: .rect(cornerRadius: 20))
                .frame(maxWidth: .infinity, alignment: .trailing)
        } else {
            Text(text).frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

struct MessageMetadata: View {
    let message: MessagePayload
    var includeDate = false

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
            Image(systemName: symbol).accessibilityLabel(source).help(source)
            if message.editSequence > 0 {
                let detail = message.editedBy.flatMap { $0.isEmpty ? nil : "Edited by " + $0 } ?? "Edited"
                Text("Edited").accessibilityLabel(detail).help(detail)
            }
            MessageTime(message: message, includeDate: includeDate)
        }.font(.caption).foregroundStyle(.secondary)
    }
}

struct MessageTime: View {
    let message: MessagePayload
    var includeDate = false
    var body: some View {
        let date = try? Date(message.createdAt.replacing(/\.\d+/, with: ""), strategy: .iso8601)
        Text(date?.formatted(date: includeDate ? .abbreviated : .omitted, time: .shortened) ?? message.createdAt)
    }
}

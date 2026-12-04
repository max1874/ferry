import Foundation

nonisolated struct ArchivePage: Decodable, Sendable {
    let archive_id: String
    let revision: String
    let next_cursor: Int64
    let has_more: Bool
    let items: [Item]
    nonisolated struct Item: Decodable, Sendable {
        let id: String
        let sequence: Int64
        let entry: String
        let file: File?
    }
    nonisolated struct File: Decodable, Sendable {
        let name: String
        let path: String
        let download_url: String
        let size: Int64
    }
    static func validID(_ id: String) -> Bool {
        id.utf8.count == 32 && id.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    // Mirror the server's ASCII component: one substitution per Unicode scalar,
    // not per grapheme/UTF-16 code unit. Never pass the manifest path to open().
    static func basename(_ name: String) -> String {
        var leaf = name.unicodeScalars.map { s -> String in
            let c = s.value
            return (65...90).contains(c) || (97...122).contains(c) || (48...57).contains(c) || [45,46,95].contains(c) ? String(s) : "_"
        }.joined().trimmingCharacters(in: CharacterSet(charactersIn: "."))
        if leaf.count > 120 {
            let suffix = leaf.lastIndex(of: ".").map { String(leaf[$0...]) } ?? ""
            let ext = suffix.count <= 16 ? suffix : ""
            leaf = String(leaf.prefix(120 - ext.count))
            while leaf.last == "." { leaf.removeLast() }
            leaf += ext
        }
        return leaf.isEmpty ? "file" : leaf
    }

    func validate(after: Int64, revision pinned: String?) throws {
        let bad = TransferIssue("Invalid export manifest. No transcript published.")
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._~-")
        guard Self.validID(archive_id), !revision.isEmpty, revision.unicodeScalars.allSatisfy(allowed.contains),
              pinned == nil || pinned == revision, items.count <= 16, !has_more || !items.isEmpty else { throw bad }
        var cursor = after
        for item in items {
            guard Self.validID(item.id), item.sequence > cursor else { throw bad }
            cursor = item.sequence
            if let file = item.file {
                let leaf = item.id + "-" + Self.basename(file.name)
                guard !["", ".", ".."].contains(file.name), !file.name.contains("/"), !file.name.contains("\\"),
                      !file.name.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }),
                      file.path == "files/" + leaf, file.download_url == "/api/v1/files/" + item.id,
                      (0...TransferIO.fileLimit).contains(file.size) else { throw bad }
            }
        }
        guard next_cursor == cursor else { throw bad }
    }
}

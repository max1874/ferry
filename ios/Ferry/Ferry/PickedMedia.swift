import CoreTransferable
import Foundation
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// A photo or video chosen in the system Photos picker. The picker delivers a
/// temporary file that exists only inside the import callback, long before
/// Send, so it is copied there into the same private storage as a dropped file
/// and deleted with its queue entry. The copy enforces the file size limit.
nonisolated struct PickedMedia: Transferable, Sendable {
    let file: SelectedFile

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .data) { received in
            try PickedMedia(file: DropIntake.queued(DroppedFile(copying: received.file, name: nil)))
        }
    }
}

extension AppModel {
    /// Photos and videos join the queue in the order they were selected;
    /// nothing is sent until Send. The picker needs no photo library
    /// permission: Ferry receives only the chosen items.
    func addPhotos(_ items: [PhotosPickerItem]) {
        guard !items.isEmpty else { return }
        _ = prepareFiles(count: items.count) { index in
            guard let media = try await items[index].loadTransferable(type: PickedMedia.self) else {
                throw DropIssue("This photo or video could not be read.")
            }
            return media.file
        }
    }
}

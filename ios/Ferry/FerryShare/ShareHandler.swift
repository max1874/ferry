import Foundation

/// Takes a share without a screen of its own, so the share sheet simply closes. With a view controller, iOS slides an
/// empty sheet in and out around a share that is already done.
@objc(ShareHandler) nonisolated final class ShareHandler: NSObject, NSExtensionRequestHandling {
    /// iOS calls this off the main thread. About 3 seconds later it puts up an empty sheet of its own.
    func beginRequest(with context: NSExtensionContext) {
        nonisolated(unsafe) let context = context
        Task { @MainActor in
            let items = context.inputItems.compactMap { $0 as? NSExtensionItem }
            var providers = items.flatMap { $0.attachments ?? [] }
            if providers.isEmpty, items.count == 1, let text = items.first?.attributedContentText?.string {
                providers = [NSItemProvider(object: text as NSString)]
            }
            do {
                try await ShareIntake().send(providers)
                context.completeRequest(returningItems: nil)
            } catch {
                context.cancelRequest(withError: error)
            }
        }
    }
}

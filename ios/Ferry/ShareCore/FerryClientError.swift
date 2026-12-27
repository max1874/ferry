import Foundation

nonisolated enum FerryClientError: LocalizedError, Equatable {
    case unauthorized
    case rejected(String)
    case invalidResponse
    case plainFeedOnly

    var errorDescription: String? {
        switch self {
        case .unauthorized: "This device is no longer connected."
        case .rejected(let message): message
        case .invalidResponse: "The Ferry Server returned an invalid response."
        case .plainFeedOnly: "Update your Ferry server for paged history and search."
        }
    }
}

nonisolated struct FerryAPIError: LocalizedError, Sendable {
    let status: Int
    let code: String
    let message: String
    var errorDescription: String? { message }
    /// A Ferry-coded 4xx other than 408 proves the server refused the request. Nothing else does.
    var isDefiniteRefusal: Bool { !code.isEmpty && (400..<500).contains(status) && status != 408 }
}

nonisolated struct APIErrorEnvelope: Decodable, Sendable {
    struct Detail: Decodable, Sendable { let code: String; let message: String }
    let error: Detail
}

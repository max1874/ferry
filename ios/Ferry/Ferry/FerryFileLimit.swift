// The same limits as the Server (internal/ferry/model.go) and api/openapi.yaml; change them together.

nonisolated enum FerryFileLimit {
    static let maxBytes: Int64 = 60129542144
    static let defaultBytes: Int64 = 536870912
}

import SwiftUI

// The toolbar's server identity owns the disclosure in every style. The line
// is also tappable at the header edge; neither control borrows the profile link.
struct ServerStorageHeader: ViewModifier {
    let model: AppModel
    let selecting: Bool
    let uncovered: Bool
    let style: StorageIndicatorStyle?
    @State private var showingDetails = false

    private var session: UUID? { uncovered && !selecting && style != nil ? model.storageSession : nil }
    private var sample: ServerStorage? { session != nil ? model.serverStorage : nil }
    private var signal: Color {
        guard let sample else { return .clear }
        let rgb = StorageRGB.signal(percent: sample.used * 100)
        return Color(.sRGB, red: Double(rgb.red) / 255, green: Double(rgb.green) / 255, blue: Double(rgb.blue) / 255)
    }
    private var track: Color { Color(.tertiarySystemFill) }
    private var unknownStroke: StrokeStyle { StrokeStyle(lineWidth: 1, dash: [2, 2]) }

    func body(content: Content) -> some View {
        content
            .toolbar {
                if !selecting {
                    ToolbarItem(placement: .topBarLeading) {
                        if style != nil {
                            Button { showingDetails.toggle() } label: { identity }
                                .buttonStyle(.plain)
                                .accessibilityLabel("Server storage")
                                .accessibilityValue(Text(verbatim: detail))
                                .accessibilityIdentifier("server-storage")
                                .popover(isPresented: $showingDetails) {
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text("Server storage").font(.headline)
                                        Text(verbatim: detail).font(.subheadline)
                                    }.padding().presentationCompactAdaptation(.popover)
                                }
                        } else {
                            identity.accessibilityElement(children: .ignore)
                                .accessibilityLabel("FerryDrop").accessibilityAddTraits(.isHeader)
                        }
                    }.sharedBackgroundVisibility(.hidden)
                }
            }
            .safeAreaInset(edge: .top, spacing: 0) {
                if !selecting, style == .line {
                    Button { showingDetails.toggle() } label: {
                        lane(fraction: sample?.used).frame(height: 4).clipShape(Capsule())
                            .padding(.horizontal, 16).padding(.bottom, 6).contentShape(.rect)
                    }.buttonStyle(.plain).accessibilityHidden(true) // Same action on the large, labeled server button.
                }
            }
            .task(id: session) { [session] in
                guard let session else { return }
                do {
                    while !Task.isCancelled {
                        let next = try await model.refreshServerStorageIfDue(session: session)
                        try await Task.sleep(until: next, clock: .continuous)
                    }
                } catch { /* Header hidden or session ended. */ }
            }
            .onChange(of: session) { showingDetails = false }
            .onDisappear { showingDetails = false }
    }

    private var identity: some View {
        HStack(spacing: 6) {
            Image("ServerIcon").renderingMode(.original).resizable().frame(width: 27, height: 27).clipShape(Circle())
                .frame(width: 36, height: 36)
                .overlay {
                    if style == .ring {
                        if let sample {
                            Circle().strokeBorder(track, lineWidth: 3)
                            if sample.used > 0 {
                                Circle().inset(by: 1.5).trim(from: 0, to: sample.used)
                                    .stroke(signal, style: StrokeStyle(lineWidth: 3, lineCap: .round)).rotationEffect(.degrees(-90))
                            }
                        } else { Circle().strokeBorder(.secondary, style: unknownStroke) }
                    }
                }
            Text("FerryDrop").font(.headline).lineLimit(1)
            if style == .segments {
                HStack(spacing: 2) {
                    ForEach(0..<9) { i in
                        lane(fraction: sample.map { min(1, max(0, $0.used * 9 - Double(i))) })
                            .clipShape(.rect(cornerRadius: 1.5))
                    }
                }.frame(width: 44, height: 10)
            }
        }.frame(minWidth: 44, minHeight: 44).contentShape(.rect)
    }

    @ViewBuilder private func lane(fraction: Double?) -> some View {
        if let fraction {
            GeometryReader { geometry in
                ZStack(alignment: .leading) {
                    track
                    signal.frame(width: geometry.size.width * fraction)
                }
            }
        } else {
            RoundedRectangle(cornerRadius: 2).strokeBorder(.secondary, style: unknownStroke)
        }
    }

    private var detail: String {
        guard let sample else { return "Storage information unavailable." }
        let format = ByteCountFormatter()
        format.countStyle = .decimal
        format.allowsNonnumericFormatting = false
        return "\(format.string(fromByteCount: sample.availableBytes)) free of \(format.string(fromByteCount: sample.totalBytes)) · \(sample.percentUsed)% used"
    }
}

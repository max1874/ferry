import SwiftUI

// Chat top bar, leading side: menu, then the local profile photo with the server storage ring,
// then the profile name over the open timeline. With an indicator, the photo owns the capacity
// disclosure (with a way on to Local profile); the name always opens profile settings. The line
// and segments keep their placement and are tappable too.
struct ServerStorageHeader: ViewModifier {
    let model: AppModel
    let selecting: Bool
    let uncovered: Bool
    let style: StorageIndicatorStyle?
    let name: String
    let timelineName: String
    let openMenu: () -> Void
    let openProfile: () -> Void
    /// The open timeline's auto-cleanup age in seconds; nil when off.
    var autoCleanup: Int? = nil
    var prefs = LocalPreferences()
    @State private var showingDetails = false

    private var subtitle: String { AutoCleanupReview.subtitle(timelineName, autoCleanup) }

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
                        Button("Open menu", systemImage: "line.3.horizontal", action: openMenu)
                            .labelStyle(.iconOnly).accessibilityIdentifier("open-menu")
                    }
                    ToolbarItem(placement: .topBarLeading) {
                        HStack(spacing: 6) {
                            photo
                            Button(action: openProfile) {
                                VStack(alignment: .leading, spacing: 0) {
                                    Text(verbatim: name).font(.subheadline.weight(.semibold)).lineLimit(1)
                                    timelineLine.font(.caption).foregroundStyle(.secondary)
                                }
                                .frame(minHeight: 44).frame(maxWidth: 112, alignment: .leading).contentShape(.rect)
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("Open profile settings").accessibilityValue(Text(verbatim: name))
                            .accessibilityHint(Text(verbatim: subtitle))
                            .accessibilityIdentifier("current-device")
                            if style == .segments {
                                Button { showingDetails.toggle() } label: { segments }
                                    .buttonStyle(.plain).accessibilityHidden(true) // Same action on the labeled photo.
                            }
                        }
                    }.sharedBackgroundVisibility(.hidden)
                }
            }
            .safeAreaInset(edge: .top, spacing: 0) {
                if !selecting, style == .line {
                    Button { showingDetails.toggle() } label: {
                        lane(fraction: sample?.used).frame(height: 4).clipShape(Capsule())
                            .padding(.horizontal, 16).padding(.bottom, 6).contentShape(.rect)
                    }.buttonStyle(.plain).accessibilityHidden(true) // Same action on the large, labeled photo button.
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

    /// "<timeline> · Auto-cleanup 1d" when it fits; otherwise the name gives way to a timer and the duration.
    @ViewBuilder private var timelineLine: some View {
        if let autoCleanup {
            ViewThatFits(in: .horizontal) {
                Text(verbatim: subtitle).lineLimit(1)
                HStack(spacing: 2) {
                    Text(verbatim: timelineName).lineLimit(1)
                    Text(verbatim: "·").fixedSize()
                    Image(systemName: "timer")
                    Text(verbatim: MessageExpiry.compact(autoCleanup)).fixedSize()
                }
            }
        } else {
            Text(verbatim: timelineName).lineLimit(1)
        }
    }

    @ViewBuilder private var photo: some View {
        if style != nil {
            Button { showingDetails.toggle() } label: { ringedPhoto }
                .buttonStyle(.plain)
                .accessibilityLabel("Server storage and profile")
                .accessibilityValue(Text(verbatim: detail))
                .accessibilityIdentifier("server-storage")
                .popover(isPresented: $showingDetails) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Server storage").font(.headline)
                        Text(verbatim: detail).font(.subheadline)
                        Divider()
                        Button("Local profile", systemImage: "person.crop.circle") { showingDetails = false; openProfile() }
                    }.padding().presentationCompactAdaptation(.popover)
                }
        } else {
            Button(action: openProfile) { ringedPhoto }
                .buttonStyle(.plain).accessibilityLabel("Open profile settings")
        }
    }

    private var ringedPhoto: some View {
        LocalProfileAvatar(photo: prefs.photo, size: style == .ring ? 28 : 32)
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
            .frame(minWidth: 44, minHeight: 44).contentShape(.rect)
    }

    private var segments: some View {
        HStack(spacing: 2) {
            ForEach(0..<9) { i in
                lane(fraction: sample.map { min(1, max(0, $0.used * 9 - Double(i))) })
                    .clipShape(.rect(cornerRadius: 1.5))
            }
        }.frame(width: 44, height: 10).frame(minHeight: 44).contentShape(.rect)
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

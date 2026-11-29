import SwiftUI

// Top of the navigation menu, above the timeline selector: the local profile photo with the server
// storage ring, the profile name over the open timeline, and the storage details. The photo and the
// name open profile settings; the line and segments keep their placement. Storage is read only while
// this shows and the session is live.
struct ServerStorageHeader: View {
    let model: AppModel
    let style: StorageIndicatorStyle?
    let name: String
    let timelineName: String
    let openProfile: () -> Void
    /// The open timeline's auto-cleanup age in seconds; nil when off.
    var autoCleanup: Int? = nil
    var prefs = LocalPreferences()

    private var subtitle: String { AutoCleanupReview.subtitle(timelineName, autoCleanup) }

    private var session: UUID? { style != nil ? model.storageSession : nil }
    private var sample: ServerStorage? { session != nil ? model.serverStorage : nil }
    private var signal: Color {
        guard let sample else { return .clear }
        let rgb = StorageRGB.signal(percent: sample.used * 100)
        return Color(.sRGB, red: Double(rgb.red) / 255, green: Double(rgb.green) / 255, blue: Double(rgb.blue) / 255)
    }
    private var track: Color { Color(.tertiarySystemFill) }
    private var unknownStroke: StrokeStyle { StrokeStyle(lineWidth: 1, dash: [2, 2]) }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 10) {
                Button(action: openProfile) {
                    HStack(spacing: 10) {
                        ringedPhoto
                        VStack(alignment: .leading, spacing: 0) {
                            Text(verbatim: name).font(.subheadline.weight(.semibold)).lineLimit(1)
                            timelineLine.font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer(minLength: 0)
                    }.frame(minHeight: 44).contentShape(.rect)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Open profile settings").accessibilityValue(Text(verbatim: name))
                .accessibilityHint(Text(verbatim: subtitle))
                .accessibilityIdentifier("current-device")
                if style == .segments { segments.accessibilityHidden(true) } // Read by the details line below.
            }
            if style == .line { lane(fraction: sample?.used).frame(height: 4).clipShape(Capsule()).accessibilityHidden(true) }
            if style != nil {
                Text(verbatim: detail).font(.caption).foregroundStyle(.secondary)
                    .accessibilityLabel(Text(verbatim: "Server storage: " + detail))
                    .accessibilityIdentifier("server-storage")
            }
        }
        .task(id: session) { [session] in
            guard let session else { return }
            do {
                while !Task.isCancelled {
                    let next = try await model.refreshServerStorageIfDue(session: session)
                    try await Task.sleep(until: next, clock: .continuous)
                }
            } catch { /* Menu closed or session ended. */ }
        }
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
            .frame(minWidth: 44, minHeight: 44)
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

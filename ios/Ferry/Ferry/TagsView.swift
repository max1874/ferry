import SwiftUI
import UIKit

extension TagColor {
    var uiColor: UIColor {
        switch self {
        case .gray: .systemGray
        case .red: .systemRed
        case .orange: .systemOrange
        case .yellow: .systemYellow
        case .green: .systemGreen
        case .teal: .systemTeal
        case .blue: .systemBlue
        case .purple: .systemPurple
        case .pink: .systemPink
        case .slate: Self.adaptive(0x5F7D95, 0x8FA7BA)
        case .coral: Self.adaptive(0xFF7043, 0xFF8A65)
        case .amber: Self.adaptive(0xFFB300, 0xFFC107)
        case .lime: Self.adaptive(0xC0CA33, 0xD4E157)
        case .mint: Self.adaptive(0x4CC9A0, 0x69D9B4)
        case .cyan: Self.adaptive(0x00ACC1, 0x26C6DA)
        case .sky: Self.adaptive(0x4FC3F7, 0x81D4FA)
        case .violet: Self.adaptive(0x7C4DFF, 0x9E7BFF)
        case .rose: Self.adaptive(0xF06292, 0xF48FB1)
        case .brown: Self.adaptive(0x795548, 0xA1887F)
        case .maroon: Self.adaptive(0x8E1B2B, 0xC2404F)
        case .gold: Self.adaptive(0xC9A227, 0xDDB83A)
        case .olive: Self.adaptive(0x827717, 0xAFA530)
        case .tan: Self.adaptive(0xC4A484, 0xD2B896)
        case .navy: Self.adaptive(0x283593, 0x5C6BC0)
        case .indigo: Self.adaptive(0x5C6BC0, 0x7986CB)
        case .lavender: Self.adaptive(0xB39DDB, 0xC5B3E6)
        case .magenta: Self.adaptive(0xD500F9, 0xE040FB)
        }
    }

    /// The newer colors have no system equivalent: a slightly lighter variant keeps them visible on dark backgrounds.
    private static func adaptive(_ light: UInt32, _ dark: UInt32) -> UIColor {
        func rgb(_ hex: UInt32) -> UIColor {
            UIColor(red: CGFloat(hex >> 16 & 0xFF) / 255, green: CGFloat(hex >> 8 & 0xFF) / 255, blue: CGFloat(hex & 0xFF) / 255, alpha: 1)
        }
        let lightColor = rgb(light), darkColor = rgb(dark)
        return UIColor { $0.userInterfaceStyle == .dark ? darkColor : lightColor }
    }

    var tint: Color { Color(uiColor: uiColor) }

    /// Menus draw template images in the label color; this one keeps the tag's color.
    func menuImage(_ symbol: String = "circle.fill") -> Image {
        let base = UIImage(systemName: symbol) ?? UIImage()
        return Image(uiImage: base.withTintColor(uiColor, renderingMode: .alwaysOriginal))
    }
}

struct TagDot: View {
    let color: TagColor
    var size: CGFloat = 10
    var body: some View {
        Circle().fill(color.tint).frame(width: size, height: size).accessibilityHidden(true)
    }
}

/// Compact tag pills for a metadata line: two at most, then `+N`. One accessible label lists every name.
struct TagPills: View {
    let tags: [TagInfo]
    static let maxPills = 2
    static let pillCharacters = 12

    /// At most 12 characters, then an ellipsis. The full name stays in the accessible label.
    static func pillName(_ name: String) -> String {
        name.count <= pillCharacters ? name : String(name.prefix(pillCharacters)) + "…"
    }

    var body: some View {
        if !tags.isEmpty {
            let label = "Tags: " + tags.map(\.name).joined(separator: ", ")
            HStack(spacing: 3) {
                ForEach(tags.prefix(Self.maxPills)) { tag in pill(Self.pillName(tag.name), color: tag.color) }
                if tags.count > Self.maxPills { pill("+\(tags.count - Self.maxPills)", color: nil) }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: label))
            .help(label)
        }
    }

    private func pill(_ text: String, color: TagColor?) -> some View {
        Text(verbatim: text).font(.caption2.weight(.medium)).lineLimit(1).fixedSize()
            .foregroundStyle(.primary)
            .padding(.horizontal, 6).padding(.vertical, 1)
            .background((color?.tint ?? Color.secondary).opacity(0.22), in: .capsule)
    }
}

/// What a message or group menu needs for its `Tags` submenu. nil on a server without tags.
struct TagMenuContext {
    /// Shared tags and the open timeline's own.
    let tags: [TagInfo]
    let marks: [String: TagMark]
    let enabled: Bool
    let pending: Bool
    let failure: String?
    let toggle: @MainActor (TagInfo) -> Void
    let manage: @MainActor () -> Void

    init?(model: AppModel, members: [MessagePayload], key: String, source: MessageActionContext? = nil,
          manage: (@MainActor () -> Void)? = nil) {
        let store = model.tags
        guard store.supported != false, !members.isEmpty else { return nil }
        let available = store.available(in: model.timeline.id)
        var marks: [String: TagMark] = [:]
        for tag in available { marks[tag.id] = store.mark(tag.id, members: members) }
        let pending = members.contains { store.pending.contains($0.id) }
        tags = available
        self.marks = marks
        self.pending = pending
        let session = model.sessionID
        let current: @MainActor () -> Bool = {
            session == model.sessionID && members.allSatisfy {
                source?.contains($0, in: model) ?? model.isCurrentHit($0)
            }
        }
        enabled = store.catalog != nil && !pending && model.isActive && current() && !members.contains { model.retracting.contains($0.id) }
        failure = store.failures[key]
        toggle = { tag in
            guard current() else { return }
            store.toggle(tag, members: members, key: key, model: model, isCurrent: current)
        }
        self.manage = {
            guard source?.isCurrent(in: model) ?? (session == model.sessionID) else { return }
            if let manage { manage() } else { store.open(model: model) }
        }
    }
}

/// `Tags ▸`: a check when every member has the tag, “On some files” when only some do. A tap is one
/// atomic request: a checked tag comes off all members, any other goes on those that lack it.
struct TagsSubmenu: View {
    let context: TagMenuContext

    var body: some View {
        Menu {
            if context.tags.isEmpty { Text("No tags for this timeline") }
            ForEach(context.tags) { tag in
                let mark = context.marks[tag.id] ?? .absent
                Toggle(isOn: Binding(get: { mark == .all }, set: { _ in context.toggle(tag) })) {
                    Label {
                        Text(verbatim: tag.name)
                        if mark == .partial { Text("On some files") }
                    } icon: { tag.color.menuImage() }
                }
                .disabled(!context.enabled)
            }
            Divider()
            Button("Manage tags…", systemImage: "tag") { context.manage() }
        } label: {
            Label("Tags", systemImage: "tag")
        }
        .accessibilityIdentifier("message-tags")
    }
}

// ---- Tags screen ---------------------------------------------------------------------------------

/// The open timeline's tags: those shared with all timelines and its own, with Add, Edit, Delete and Copy tags….
struct TagsView: View {
    let model: AppModel
    @Environment(\.scenePhase) private var scenePhase

    private var store: TagStore { model.tags }
    private var busy: Bool { store.panel?.busy == true }
    // Buttons change the model's state themselves; these bindings never cancel what they did not see.
    private var editing: Binding<TagEditor?> {
        Binding(get: { store.panel?.editor }, set: { if $0 == nil { store.closeEditor() } })
    }
    private var copying: Binding<TagCopy?> {
        Binding(get: { store.panel?.copy }, set: { if $0 == nil { store.closeCopy() } })
    }
    private var deleting: Binding<Bool> {
        Binding(get: { store.panel?.confirm?.isDelete == true && store.panel?.editor == nil }, set: { _ in })
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let panel = store.panel { content(panel) }
            }
            .navigationTitle("Tags")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .principal) { title }
                ToolbarItem(placement: .cancellationAction) { Button("Close") { store.closePanel() }.disabled(busy) }
            }
        }
        .interactiveDismissDisabled(busy)
        .sheet(item: editing) { _ in TagEditorView(model: model) }
        .sheet(item: copying) { _ in TagCopyView(model: model) }
        .alert(Text(verbatim: store.panel?.confirm?.title ?? ""), isPresented: deleting, presenting: store.panel?.confirm) { _ in
            Button("Delete tag", role: .destructive) { store.confirm(model: model) }
            Button("Cancel", role: .cancel) { store.cancelConfirm() }
        } message: { confirm in Text(verbatim: confirm.message) }
        // Every return to the screen reads the catalog again.
        .onChange(of: scenePhase) { _, phase in if phase == .active { store.refresh(model: model) } }
    }

    private var title: some View {
        VStack(spacing: 0) {
            Text("Tags").font(.headline)
            Text(verbatim: "In “\(store.panel?.timeline.name ?? model.timeline.name)”").font(.caption).foregroundStyle(FerryTheme.secondaryText).lineLimit(1)
        }
        .accessibilityElement(children: .combine).accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private func content(_ panel: TagsPanel) -> some View {
        let catalog = store.catalog
        let shared = catalog?.tags.filter(\.shared) ?? []
        let own = catalog?.tags.filter { $0.timelineID == panel.timeline.id } ?? []
        Section {
            if store.supported == false {
                Text("Tags are not available on this server. Check for a Ferry server update.")
            } else if catalog == nil && store.loading {
                ProgressView("Loading tags…")
            } else if catalog != nil && shared.isEmpty && own.isEmpty {
                Text("No tags yet. Add one to label messages and file groups.")
            }
            if let notice = panel.notice { Text(notice).accessibilityAddTraits(.updatesFrequently) }
            if let error = panel.error { Text(error).foregroundStyle(FerryTheme.errorText) }
            if let error = store.error {
                Text(error).foregroundStyle(FerryTheme.errorText)
                Button("Retry") { store.refresh(model: model) }.disabled(store.loading)
            }
            Text("Up to 64 tags; names use at most 32 characters.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
            Button("Add tag", systemImage: "plus") { store.openEditor(nil) }
                .disabled(catalog == nil || panel.busy)
            Button("Copy tags…", systemImage: "doc.on.doc") { store.openCopy(model: model) }
                .disabled(catalog == nil || own.isEmpty || panel.busy)
            if catalog != nil && own.isEmpty {
                Text("This timeline has no tags of its own.").font(.footnote).foregroundStyle(FerryTheme.secondaryText)
            }
        }
        if catalog != nil && !(shared.isEmpty && own.isEmpty) {
            Section { rows(shared, panel: panel) } header: { Text("Shared with all timelines") }
            Section { rows(own, panel: panel) } header: { Text(verbatim: "Only in “\(panel.timeline.name)”") }
        }
    }

    @ViewBuilder private func rows(_ tags: [TagInfo], panel: TagsPanel) -> some View {
        if tags.isEmpty { Text("None").foregroundStyle(FerryTheme.secondaryText) }
        ForEach(tags) { tag in
            HStack(spacing: 12) {
                TagDot(color: tag.color, size: 14)
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: tag.name).lineLimit(2)
                    Text(verbatim: TagJSON.messages(tag.count)).font(.footnote).foregroundStyle(FerryTheme.secondaryText)
                }
                Spacer(minLength: 8)
                Button("Edit") { store.openEditor(tag) }.disabled(panel.busy)
                    .accessibilityLabel(Text(verbatim: "Edit \(tag.name)"))
                Button("Delete", role: .destructive) { store.requestDelete(tag, model: model) }.disabled(panel.busy)
                    .accessibilityLabel(Text(verbatim: "Delete \(tag.name)"))
            }
            .buttonStyle(.borderless)
            .accessibilityElement(children: .contain)
        }
    }
}

/// Add or Edit one tag: name, one of 27 named colors and whether all timelines share it.
struct TagEditorView: View {
    let model: AppModel

    private var store: TagStore { model.tags }
    private var editor: TagEditor? { store.panel?.editor }
    private var busy: Bool { store.panel?.busy == true }
    private var keeping: Binding<Bool> {
        Binding(get: { store.panel?.confirm.map { !$0.isDelete } == true }, set: { _ in })
    }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let editor {
                    Section {
                        TextField("Name", text: Binding(get: { editor.name }, set: { value in store.updateEditor { $0.name = value } }))
                            .autocorrectionDisabled().submitLabel(.done).disabled(busy)
                            .onSubmit { store.saveEditor(model: model) }
                            .accessibilityIdentifier("tag-name")
                        if !editor.name.isEmpty, let problem = TagJSON.nameProblem(editor.name) {
                            Text(problem).font(.footnote).foregroundStyle(FerryTheme.errorText)
                        }
                    } header: { Text("Name") }
                    Section { swatches(editor) } header: { Text("Color") }
                    Section {
                        Toggle("Share with all timelines", isOn: Binding(get: { editor.shared }, set: { value in store.updateEditor { $0.shared = value } }))
                            .disabled(busy)
                    }
                    if busy { Section { ProgressView() } }
                    if let error = editor.error { Section { Text(error).foregroundStyle(FerryTheme.errorText) } }
                }
            }
            .navigationTitle(editor?.target == nil ? "Add tag" : "Edit tag")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { store.closeEditor() }.disabled(busy) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { store.saveEditor(model: model) }
                        .disabled(busy || editor.map { TagJSON.nameProblem($0.name) != nil } ?? true)
                }
            }
        }
        .interactiveDismissDisabled(busy)
        .alert(Text(verbatim: store.panel?.confirm?.title ?? ""), isPresented: keeping, presenting: store.panel?.confirm) { _ in
            Button("Keep only here", role: .destructive) { store.confirm(model: model) }
            Button("Cancel", role: .cancel) { store.cancelConfirm() }
        } message: { confirm in Text(verbatim: confirm.message) }
    }

    private func swatches(_ editor: TagEditor) -> some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 56), spacing: 8)], spacing: 10) {
            ForEach(TagColor.allCases) { color in
                let selected = editor.color == color
                Button {
                    store.updateEditor { $0.color = color }
                } label: {
                    VStack(spacing: 4) {
                        Circle().fill(color.tint).frame(width: 28, height: 28)
                            .overlay {
                                if selected { Image(systemName: "checkmark").font(.caption.weight(.bold)).foregroundStyle(.white) }
                            }
                            .padding(3)
                            .overlay { Circle().strokeBorder(selected ? Color.primary : Color.clear, lineWidth: 2) }
                        Text(verbatim: color.label).font(.caption2).foregroundStyle(FerryTheme.secondaryText)
                    }
                    .frame(maxWidth: .infinity).contentShape(.rect)
                }
                .buttonStyle(.plain).disabled(busy)
                .accessibilityLabel(Text(verbatim: color.label))
                .accessibilityAddTraits(selected ? .isSelected : [])
            }
        }
        .padding(.vertical, 4)
    }
}

/// `Copy tags…`: this timeline's own tags into another timeline as its own tags. Assignments stay.
struct TagCopyView: View {
    let model: AppModel

    private var store: TagStore { model.tags }
    private var busy: Bool { store.panel?.busy == true }

    var body: some View {
        NavigationStack {
            FerryForm {
                if let panel = store.panel, let copy = panel.copy { content(panel, copy) }
            }
            .navigationTitle("Copy tags")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { store.closeCopy() }.disabled(busy) }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Copy") { store.confirmCopy(model: model) }.disabled(busy || !ready)
                }
            }
        }
        .interactiveDismissDisabled(busy)
    }

    private var ready: Bool {
        guard let panel = store.panel, let copy = panel.copy, let target = copy.target, target != panel.timeline.id,
              model.timelines.contains(where: { $0.id == target }) else { return false }
        return store.catalog?.tags.contains(where: { $0.timelineID == panel.timeline.id && copy.selected.contains($0.id) }) == true
    }

    @ViewBuilder private func content(_ panel: TagsPanel, _ copy: TagCopy) -> some View {
        let own = store.catalog?.tags.filter { $0.timelineID == panel.timeline.id } ?? []
        let targets = model.timelines.filter { $0.id != panel.timeline.id }
        Section {
            Text("Copy this timeline’s own tags to another timeline. Messages keep their tags; only the tag names and colors are copied.")
        }
        Section {
            if targets.isEmpty {
                Text("There is no other timeline to copy to.").foregroundStyle(FerryTheme.secondaryText)
            } else {
                Picker("Copy to", selection: Binding(get: { copy.target }, set: { store.chooseCopyTarget($0) })) {
                    ForEach(targets) { timeline in Text(verbatim: timeline.name).tag(Optional(timeline.id)) }
                }
                .disabled(busy)
            }
        }
        Section {
            ForEach(own) { tag in
                Toggle(isOn: Binding(get: { copy.selected.contains(tag.id) }, set: { _ in store.toggleCopy(tag.id) })) {
                    Label { Text(verbatim: tag.name) } icon: { TagDot(color: tag.color) }
                }
                .disabled(busy)
            }
        } header: { Text("Tags") } footer: { Text("Shared tags are already available in every timeline.") }
        if busy { Section { ProgressView() } }
        if let error = copy.error { Section { Text(error).foregroundStyle(FerryTheme.errorText) } }
    }
}

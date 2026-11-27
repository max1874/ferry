import SwiftUI

@main
struct FerryApp: App {
    @State private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
                .onChange(of: scenePhase, initial: true) { _, phase in
                    if phase == .background { model.enterBackground() }
                    else { model.setActive(phase == .active) }
                }
                .onChange(of: model.localLock.locked) { _, locked in
                    if !locked && scenePhase == .active { model.setActive(true) }
                }
        }
    }
}

import SwiftUI
import WireKit

// The Watch tab's Setup (as on Android, Bundled.kt SetupSection): what this watch still needs for CMFX, in order —
// the patched firmware, the App Loader bundled with CMFX, the bundled apps, their updates — each with its button.
// Shown while a step is left; gone once all are done.

@MainActor enum Setup {
    struct Left {
        var stock: Bool
        var noLoader: Bool
        var loaderOld: Bool
        var missing: [BundledApps.App]
        var older: [BundledApps.App]
        var count: Int { [stock, noLoader, loaderOld, !missing.isEmpty, !older.isEmpty].filter { $0 }.count }
    }

    /// nil before the watch is read (nothing to say yet).
    static func left(_ watch: WatchModel) -> Left? {
        guard case .checked(let state) = watch.phase else { return nil }
        let b = BundledApps.shared
        let hasLoader = state?.loader != nil
        return Left(stock: state == nil,
                    noLoader: state != nil && state?.loader == nil,
                    loaderOld: hasLoader && FirmwareModel.shared.loaderUpdate(state),
                    missing: hasLoader ? b.all.filter { b.state($0, state) == .missing } : b.all,
                    older: hasLoader ? b.all.filter { b.state($0, state) == .older } : [])
    }
}

struct SetupSection: View {
    @Environment(WatchModel.self) private var watch
    private var fw = FirmwareModel.shared
    private var bundled = BundledApps.shared
    let openFirmware: () -> Void

    init(openFirmware: @escaping () -> Void) { self.openFirmware = openFirmware }

    var body: some View {
        if let l = Setup.left(watch), l.count > 0 {
            let busy = fw.flash != nil || fw.progress != nil || bundled.installingAll || !bundled.progress.isEmpty
            let ready = !l.stock && !l.noLoader
            Section {
                step(1, "Patched firmware", l.stock ? "The stock firmware has no App Loader" : nil, done: !l.stock,
                     action: l.stock ? "Install" : nil, enabled: !busy) { openFirmware() }
                if let f = fw.flash {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(f.step).font(.footnote).foregroundStyle(.secondary)
                        ProgressView(value: Double(f.percent ?? 0), total: 100)
                    }
                }
                step(2, "App Loader", BundledLoader.label, done: ready && !l.loaderOld,
                     action: l.noLoader ? "Install" : l.loaderOld ? "Update" : nil,
                     enabled: !busy && !l.stock && BundledLoader.package != nil) {
                    Task { await fw.updateLoader(watch) }
                }
                if let p = fw.progress { ProgressView(value: p) }
                step(3, "Install apps", l.missing.isEmpty ? nil : l.missing.map(\.name).joined(separator: ", "),
                     done: ready && l.missing.isEmpty,
                     action: l.missing.isEmpty ? nil : String(localized: "Install \(l.missing.count)"), enabled: !busy && ready) {
                    Task { await bundled.installAll(watch, only: l.missing) }
                }
                step(4, "Update apps", l.older.isEmpty ? nil : l.older.map(\.name).joined(separator: ", "),
                     done: ready && l.older.isEmpty,
                     action: l.older.isEmpty ? nil : String(localized: "Update \(l.older.count)"), enabled: !busy && ready) {
                    Task { await bundled.installAll(watch, only: l.older) }
                }
                if let e = bundled.progress.first {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Installing \(e.key)…").font(.footnote).foregroundStyle(.secondary)
                        ProgressView(value: e.value)
                    }
                }
                if let e = fw.error ?? bundled.error { Text(e).font(.footnote).foregroundStyle(.red) }
            } header: {
                Text("Setup")
            } footer: {
                Text("What this watch still needs for CMFX, in order. Keep the watch on its watch face while apps install.")
            }
        }
    }

    private func step(_ n: Int, _ title: LocalizedStringKey, _ detail: String?, done: Bool, action: String?, enabled: Bool,
                      _ go: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            if done {
                Image(systemName: "checkmark.circle.fill").font(.title3).foregroundStyle(TDColor.good).frame(width: 24)
            } else {
                Text("\(n)").font(.headline).foregroundStyle(.secondary).frame(width: 24)
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(.semibold))
                if let detail { Text(detail).font(.caption).foregroundStyle(.secondary).lineLimit(2) }
            }
            Spacer()
            // no button while an earlier step comes first
            if let action {
                Button(action, action: go)
                    .buttonStyle(.borderedProminent).buttonBorderShape(.capsule).controlSize(.small)
                    .disabled(!enabled)
            }
        }
    }
}

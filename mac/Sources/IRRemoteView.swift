import SwiftUI

@MainActor
final class IRRemoteModel: ObservableObject {
    static let shared = IRRemoteModel()
    private var library: IRLibrary?
    @Published var profiles: [IRProfile] = []
    @Published var categories: [String] = []
    @Published var selected = IRProfile.epson
    @Published var keys = IRLibrary.epsonPad
    @Published var query = "" { didSet { filter() } }
    @Published var category = "" { didSet { filter() } }
    @Published var matches: [IRProfile] = []
    @Published var favorites = Set(UserDefaults.standard.stringArray(forKey: "irFavorites") ?? [])
    @Published var busy = false
    @Published var connected = false
    @Published var status = ""
    @Published var feedback = ""
    @Published var phone: IRPhone?
    @Published var buttonFilter = ""
    private var loading = false

    func load() async {
        guard !loading, library == nil, let folder = Bundle.main.resourceURL else { return }
        loading = true
        defer { loading = false }
        do {
            let lib = try await Task.detached { try IRLibrary(folder: folder) }.value
            library = lib
            profiles = lib.profiles
            categories = Set(profiles.map(\.category)).sorted()
            filter()
            if let id = UserDefaults.standard.string(forKey: "irLast"),
               let p = profiles.first(where: { $0.id == id }) { select(p) }
        } catch { feedback = error.localizedDescription }
    }

    private func filter() {
        let term = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        matches = profiles.filter {
            (category.isEmpty || $0.category == category) &&
            (term.isEmpty || $0.name.lowercased().contains(term))
        }
    }

    func select(_ p: IRProfile) {
        guard let library else { return }
        do {
            keys = try library.buttons(p)
            selected = p
            buttonFilter = ""
            feedback = ""
            UserDefaults.standard.set(p.id, forKey: "irLast")
        } catch { feedback = error.localizedDescription }
    }

    func favorite() {
        if !favorites.insert(selected.id).inserted { favorites.remove(selected.id) }
        UserDefaults.standard.set(Array(favorites), forKey: "irFavorites")
    }

    func connect(to target: IRPhone?) {
        guard !busy else { return }
        busy = true
        connected = false
        phone = target
        status = tr("Connecting…")
        feedback = ""
        Task {
            defer { busy = false }
            do {
                status = try await IRConnection.shared.connect(target)
                connected = true
            } catch { status = error.localizedDescription }
        }
    }

    func send(_ key: IRButton) {
        guard connected, !busy else { return }
        busy = true
        let profile = selected.id
        feedback = key.name + " …"
        Task {
            defer { busy = false }
            do {
                let message = try await IRConnection.shared.send(key, profile: profile, phone: phone)
                if selected.id == profile { feedback = key.name + " · " + message }
            } catch {
                connected = false
                status = error.localizedDescription
                feedback = ""
            }
        }
    }
}

struct IRRemoteView: View {
    @ObservedObject private var model = IRRemoteModel.shared
    @State private var showPhone = false
    @State private var link = ""
    @State private var invalid = ""

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Menu {
                    Button("Mac USB") { model.connect(to: nil) }
                    Button("Android phone…") { showPhone = true }
                } label: {
                    Label(model.phone == nil ? tr("Mac USB") : tr("Android phone"),
                          systemImage: model.phone == nil ? "cable.connector" : "iphone")
                }.fixedSize().disabled(model.busy)
                Circle().fill(model.connected ? Color.green : .secondary).frame(width: 8, height: 8)
                Text(model.status).font(.callout).lineLimit(2).help(model.status)
                Spacer()
                Button("Reconnect") { model.connect(to: model.phone) }.disabled(model.busy)
            }.padding(14)
            Divider()
            GeometryReader { geo in
                HStack(spacing: 0) {
                    browser.frame(width: min(300, max(195, geo.size.width * 0.37)))
                    Divider()
                    controller
                }
            }
        }
        .task {
            await model.load()
            if !model.connected { model.connect(to: model.phone) }
        }
        .sheet(isPresented: $showPhone, onDismiss: { link = ""; invalid = "" }) {
            VStack(alignment: .leading, spacing: 14) {
                Text("Android phone").font(.title2.bold())
                Text("Connect both devices to Tailscale. On Android, open IR remote → Tailscale, start sharing and copy the private link.")
                SecureField("Private IR link", text: $link)
                if !invalid.isEmpty { Text(invalid).foregroundStyle(.red) }
                HStack {
                    Spacer()
                    Button("Cancel") { showPhone = false }.keyboardShortcut(.cancelAction)
                    Button("Connect") {
                        do {
                            let host = try IRPhone(link)
                            showPhone = false
                            model.connect(to: host)
                        } catch { invalid = error.localizedDescription }
                    }.keyboardShortcut(.defaultAction)
                }
            }.padding(22).frame(width: 400)
        }
    }

    private func row(_ profile: IRProfile) -> some View {
        Button { model.select(profile) } label: {
            VStack(alignment: .leading, spacing: 3) {
                Text(profile.name).fontWeight(.medium).lineLimit(2)
                Text(profile.category).foregroundStyle(.secondary).font(.caption)
            }
            .padding(9).frame(maxWidth: .infinity, alignment: .leading)
            .background(model.selected.id == profile.id ? Color.accentColor.opacity(0.16) : .clear,
                        in: RoundedRectangle(cornerRadius: 8))
            .contentShape(Rectangle())
        }.buttonStyle(.plain)
    }

    private var browser: some View {
        VStack(spacing: 10) {
            TextField("Search brand or model", text: $model.query).textFieldStyle(.roundedBorder)
            Picker("Device type", selection: $model.category) {
                Text("All devices").tag("")
                ForEach(model.categories, id: \.self) { Text($0).tag($0) }
            }.labelsHidden().frame(maxWidth: .infinity)
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 3) {
                    if model.query.isEmpty && model.category.isEmpty {
                        Text("My remotes").font(.headline).padding(.vertical, 5)
                        row(.epson)
                        ForEach(model.profiles.filter { model.favorites.contains($0.id) }) { row($0) }
                    }
                    Divider().padding(.vertical, 4)
                    HStack {
                        Text("Library").font(.headline)
                        Spacer()
                        Text(model.matches.count.formatted()).foregroundStyle(.secondary)
                    }.padding(.vertical, 4)
                    if model.matches.isEmpty { Text("No matching profiles").foregroundStyle(.secondary) }
                    ForEach(model.matches) { row($0) }
                }
            }.id(model.category + "/" + model.query)
        }.padding(12)
    }

    private var controller: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(model.selected.name).font(.title2.bold()).lineLimit(2)
                Spacer()
                if model.selected.id != "epson" {
                    Button { model.favorite() } label: {
                        Image(systemName: model.favorites.contains(model.selected.id) ? "star.fill" : "star")
                    }.help(tr("Save or remove remote"))
                }
            }
            if model.keys.count > 16 {
                TextField("Filter buttons", text: $model.buttonFilter).textFieldStyle(.roundedBorder)
            }
            ScrollView {
                if model.selected.id == "epson" {
                    pad(Array(model.keys.prefix(12)), columns: 3)
                    Divider().padding(.vertical, 6)
                    pad(Array(model.keys.suffix(4)), columns: 2)
                } else {
                    pad(model.keys.filter { model.buttonFilter.isEmpty || $0.name.localizedCaseInsensitiveContains(model.buttonFilter) })
                }
            }.id(model.selected.id + "/" + model.buttonFilter)
            Text(model.feedback.isEmpty ? tr("Aim the blaster at the device.") : model.feedback)
                .font(.callout).foregroundStyle(.secondary)
        }.padding(18).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
    }

    private func pad(_ keys: [IRButton], columns: Int? = nil) -> some View {
        let layout = columns.map { Array(repeating: GridItem(.flexible(), spacing: 8), count: $0) }
            ?? [GridItem(.adaptive(minimum: 94), spacing: 8)]
        return LazyVGrid(columns: layout, spacing: 8) {
            ForEach(keys) { key in
                Button { model.send(key) } label: {
                    Text(key.name).font(.system(size: 14, weight: .medium)).lineLimit(2)
                        .minimumScaleFactor(0.8).frame(maxWidth: .infinity, minHeight: 40)
                        .background(Color.primary.opacity(0.065), in: RoundedRectangle(cornerRadius: 9))
                        .contentShape(Rectangle())
                }.buttonStyle(.plain).help(key.name)
                .foregroundStyle(key.id == "power" ? Color.red : Color.primary)
            }
        }.disabled(!model.connected || model.busy)
    }
}

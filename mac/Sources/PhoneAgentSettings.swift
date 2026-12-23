import SwiftUI

/// Settings: AI agents may ask to use the phone (PhoneAgentBridge.swift), off by default.
struct PhoneAgentSection: View {
    @State private var on = PhoneAgentBridge.enabled
    var body: some View {
        Section("AI agents on the phone") {
            Toggle("Let AI agents on this Mac ask to use the phone", isOn: Binding(get: { on }, set: { on = $0; PhoneAgentBridge.enabled = $0 }))
            Text("The phone asks you each time, and Stop on the phone ends it at once. Sending, buying and deleting ask again; banking, password and settings apps stay closed to it. This only limits agents that use Pockdoor's tool: another program on this Mac could still use the phone through the mirror.")
                .font(.caption).foregroundStyle(.secondary)
        }
    }
}

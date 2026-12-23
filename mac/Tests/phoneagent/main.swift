// The real PhoneAgentBridge with a pretend phone behind it, driven by tools/phone-agent/test_phonecast_mcp.py:
//   swiftc -swift-version 5 Sources/PhoneAgentBridge.swift Tests/phoneagent/main.swift -o /tmp/pabridge
//   PHONECAST_BRIDGE=/tmp/pabridge python3 ../tools/phone-agent/test_phonecast_mcp.py
// Prints every request that would reach the phone. A tap on "slow" stays open like an unanswered question.
import Foundation
setvbuf(stdout, nil, _IOLBF, 0)
var session: Int?   // like the phone: one session at a time, and a Stop ends only what its own start or an earlier one began
let idle = CommandLine.arguments.count > 2 ? Double(CommandLine.arguments[2])! : 30
let bridge = PhoneAgentBridge(path: CommandLine.arguments[1], idle: idle) { m, p, _, done in
    let gen = p["gen"] as? Int ?? 0
    let d = (try? JSONSerialization.data(withJSONObject: p, options: .sortedKeys)) ?? Data()
    print(m, String(decoding: d, as: UTF8.self))
    switch m {
    case "agent.start" where p["reason"] as? String == "slow": break
    case "agent.start" where p["reason"] as? String == "late":   // allowed just after the client is gone
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.5) { print("allowed"); if session == nil { session = gen }; done(.success(["seconds": 600])) }
    case "agent.scroll": done(.failure(.init(message: "No active phone session. Start one first; it needs a yes on the phone.")))
    case "agent.start" where session != nil: done(.failure(.init(message: "A phone session is already running.")))
    case "agent.start": session = gen; done(.success(["seconds": 600]))
    case "agent.stop":
        let mine = session.map { $0 <= gen } ?? false
        if mine { session = nil }
        done(.success(["stopped": mine]))
    case "agent.key" where session == nil: done(.failure(.init(message: "No active phone session. Start one first; it needs a yes on the phone.")))
    case "agent.tap" where p["ref"] as? String == "slow": break
    case "agent.tap": done(.failure(.init(message: "The screen changed since you read it, so nothing was pressed. Read the screen again.")))
    case "agent.open": done(.failure(.init(message: "unknown request agent.open")))
    default: done(.success(["done": true]))
    }
}
guard bridge.start() else { print("refused"); exit(1) }
print("ready")
while let l = readLine() { if l == "off" { bridge.close(); print("off") } else if l == "on" { print(bridge.start() ? "on" : "refused") } }

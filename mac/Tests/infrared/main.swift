// From repo root: swiftc -O mac/Sources/IRLibrary.swift mac/Tests/infrared/main.swift -lz -o /tmp/irtest && /tmp/irtest
import Foundation

let folder = URL(fileURLWithPath: CommandLine.arguments.dropFirst().first ?? "android/app/src/main/assets")
let library = try IRLibrary(folder: folder)
precondition(library.profiles.count >= 8888)
var total = 0
for profile in library.profiles + [.epson] {
    let keys = try library.buttons(profile)
    precondition(keys.count == profile.count)
    total += keys.count
    for key in keys {
        for signal in key.variants {
            let timings = try signal.durations()
            precondition(!timings.isEmpty && timings.count % 2 == 0 && timings.count <= 4000)
        }
    }
}
func packet(_ signal: IRSignal, _ d226: Bool) -> String {
    signal.frames(d226: d226).flatMap { $0 }.map { String(format: "%02x", $0) }.joined()
}
let samsung = try library.buttons(library.profiles.first { $0.id == "0fb3b3db985a" }!)[0].variants[0]
precondition(packet(samsung, false) == "ffffffffd6ef09ff0b22672222ffffff94239423010101000000000001010100000000000001000000000000010001010101010122b0e702")
precondition(packet(samsung, true) == "ffffffffd6ef09fff3000a00001201000e020001220004230002670001940002b00001e70001ff000302ed7bb3337edfaa0540404aaaeff4f8")
precondition(packet(IRLibrary.epsonPad[0].variants[0], true) == "ffffffffd6ef09ff33000b00001101000f0200012300054600016a0001940001a80001b80001c00001ff000300fcfff777ae71f40a49022aa53f2ef8")
print("Checked \(total) buttons including the Epson pad, plus D552 and D226 packet fixtures")

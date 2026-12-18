import Foundation
import zlib

enum IRFailure: LocalizedError {
    case message(String)
    var errorDescription: String? { if case let .message(text) = self { return text }; return nil }
}

struct IRProfile: Identifiable {
    let id, category, name: String
    let count, offset, length: Int
    static let epson = IRProfile(id: "epson", category: "Projectors", name: "Epson projector",
                                 count: 16, offset: 0, length: 0)
}

struct IRButton: Identifiable {
    let id, name: String
    let variants: [IRSignal]
}

struct IRSignal {
    let hz: Int
    let pulses: [UInt8]

    // Convert the shared ElkSmart pulse dictionary to raw timings for the
    // local USB service. Only multi-byte intervals are in microseconds.
    func durations() throws -> [Int] {
        var i = 0
        func interval() throws -> Int {
            var n = 0, shift = 0
            while i < pulses.count && shift <= 21 {
                let b = Int(pulses[i])
                i += 1
                n |= (b & 127) << shift
                if b < 128 { return shift == 0 ? n * 16 : n }
                shift += 7
            }
            throw IRFailure.message("Invalid IR interval")
        }
        let long = try [interval(), interval()]
        let short = try [interval(), interval()]
        guard pulses.dropFirst(i).starts(with: [255,255,255]) else { throw IRFailure.message("Invalid IR dictionary") }
        i += 3
        var output = [Int]()
        while i < pulses.count {
            switch pulses[i] {
            case 0: output += short; i += 1
            case 1: output += long; i += 1
            default: output += try [interval(), interval()]
            }
        }
        return output
    }

    func frames(d226: Bool) -> [[UInt8]] {
        let data = d226 ? huffman() : pulses
        func field(_ n: Int) -> UInt8 {
            var value: UInt8 = 0
            for shift in 0..<8 { value = (value << 1) | UInt8((n >> shift) & 1) }
            return ~value
        }
        let f = hz + 0x7ffff
        let header: [UInt8] = [255,255,255,255,field(f >> 8),field(f >> 16),field(f),field(data.count >> 8),field(data.count)]
        let message = header + data
        return stride(from: 0, to: message.count, by: 62).map { start in
            var frame = Array(message[start..<min(start + 62, message.count)])
            if frame.count == 62 {
                let sum = frame.reduce(0) { $0 + Int($1) }
                frame.append(field((sum & 240) | ((sum >> 8) & 15)))
            }
            return frame
        }
    }

    private func huffman() -> [UInt8] {
        // Match the Java priority queue's tie ordering used by D226 firmware.
        typealias Node = (weight: Int, symbols: [Int])
        var heap = [Node]()
        func push(_ node: Node) {
            var i = heap.count
            heap.append(node)
            while i > 0 && node.weight < heap[(i-1)/2].weight {
                heap[i] = heap[(i-1)/2]
                i = (i-1)/2
            }
            heap[i] = node
        }
        func pop() -> Node {
            let item = heap[0]
            let last = heap.removeLast()
            guard !heap.isEmpty else { return item }
            var i = 0
            while i*2+1 < heap.count {
                var j = i*2+1
                if j+1 < heap.count && heap[j+1].weight < heap[j].weight { j += 1 }
                if last.weight <= heap[j].weight { break }
                heap[i] = heap[j]
                i = j
            }
            heap[i] = last
            return item
        }
        var counts = Array(repeating: 0, count: 256)
        for b in pulses { counts[Int(b)] += 1 }
        var table = [UInt8]()
        for (symbol, weight) in counts.enumerated() where weight > 0 {
            push((weight, [symbol]))
            table += [UInt8(symbol), UInt8(weight >> 8), UInt8(weight & 255)]
        }
        let size = heap.count
        var codes = Array(repeating: [UInt8](), count: 256)
        while heap.count > 1 {
            let a = pop(), b = pop()
            for s in a.symbols { codes[s].insert(0, at: 0) }
            for s in b.symbols { codes[s].insert(1, at: 0) }
            push((a.weight + b.weight, a.symbols + b.symbols))
        }
        var bits = [UInt8](), used = 0
        for symbol in pulses {
            for bit in codes[Int(symbol)] {
                if used % 8 == 0 { bits.append(0) }
                bits[used/8] |= bit << (7 - used % 8)
                used += 1
            }
        }
        return [UInt8(size >> 8), UInt8(size & 255)] + table + [UInt8((8-used%8)%8)] + bits
    }
}

struct IRLibrary {
    let profiles: [IRProfile]
    private let pack: Data
    init(folder: URL) throws {
        pack = try Data(contentsOf: folder.appendingPathComponent("library.irpack"), options: .mappedIfSafe)
        let text = try String(contentsOf: folder.appendingPathComponent("library.tsv"), encoding: .utf8)
        profiles = try text.split(separator: "\n").map { line in
            let f = line.split(separator: "\t")
            guard f.count == 6, let count = Int(f[3]), let offset = Int(f[4]), let length = Int(f[5])
                else { throw IRFailure.message("Invalid IR library") }
            return IRProfile(id: String(f[0]), category: String(f[1]), name: String(f[2]),
                             count: count, offset: offset, length: length)
        }
    }

    func buttons(_ profile: IRProfile) throws -> [IRButton] {
        if profile.id == "epson" { return Self.epsonPad }
        let invalid = IRFailure.message("Invalid IR profile")
        guard profile.offset >= 0, profile.length > 0, profile.offset <= pack.count - profile.length else { throw invalid }
        var size = uLong(4096)
        var buffer = [UInt8]()
        while true {
            let capacity = size
            buffer = [UInt8](repeating: 0, count: Int(size))
            let result = pack.withUnsafeBytes { bytes in
                uncompress(&buffer, &size, bytes.bindMemory(to: UInt8.self).baseAddress! + profile.offset, uLong(profile.length))
            }
            if result == Z_OK { break }
            guard result == Z_BUF_ERROR && capacity < 8_388_608 else { throw invalid }
            size = capacity * 2
        }
        var cursor = 0
        func read(_ n: Int) throws -> ArraySlice<UInt8> {
            guard cursor + n <= Int(size) else { throw invalid }
            defer { cursor += n }
            return buffer[cursor..<(cursor+n)]
        }
        func word() throws -> Int { try read(2).reduce(0) { $0 * 256 + Int($1) } }
        return try (0..<profile.count).map { index in
            let name = String(decoding: try read(word()), as: UTF8.self)
            let count = Int(try read(1).first!)
            guard count == 1 || count == 2 else { throw invalid }
            let variants = try (0..<count).map { _ in
                try IRSignal(hz: word(), pulses: Array(read(word())))
            }
            return IRButton(id: "\(profile.id)/\(index)", name: name, variants: variants)
        }
    }

    static let epsonPad: [IRButton] = {
        let keys: [(String,String,UInt8)] = [
            ("power","Power",0x90), ("source","Source",0x8c), ("hdmi","HDMI",0x70),
            ("menu","Menu",0x9a), ("up","↑",0xb0), ("esc","Esc",0x84),
            ("left","←",0xb3), ("ok","OK",0x85), ("right","→",0xb1),
            ("freeze","Freeze",0x92), ("down","↓",0xb2), ("mute","A/V mute",0x93),
            ("volDown","Volume −",0x99), ("volUp","Volume +",0x98),
            ("zoomOut","Zoom −",0x89), ("zoomIn","Zoom +",0x88)]
        return keys.map { id, name, cmd in
            var pulses: [UInt8] = [35,106,35,35,255,255,255,168,70,148,35]
            for byte: UInt8 in [0x83,0x55,cmd,~cmd] {
                for bit in 0..<8 { pulses.append((byte >> bit) & 1) }
            }
            pulses += [35,192,184,2]
            return IRButton(id: id, name: name, variants: [IRSignal(hz: 38000, pulses: pulses)])
        }
    }()
}

# Agents tests (Mac)

Command-line checks for the Agents code; build each with `swiftc -import-objc-header Tests/disco/shim.h`
plus the `Sources/Agent*.swift` files it needs (see the first line of each `main.swift`).

- `screentest/` – the terminal screen parser against real Claude Code / Codex captures in `screens/`
  (`expected.json` holds the results of the original parser). Run: `screentest Tests/screens`.
- `disco/` – live discovery of the chats on this Mac, with timings.
- `ctl/` – starts a throwaway Claude chat (haiku) in a scratch folder: trust question, send, and with a
  second argument an interrupting send while it works. Uses a few tokens.
- `hub/` – drives AgentHub with the same JSON the phone sends and prints what the phone would receive.

## File transfer, lid awake, photo cache (offline, no phone needed)

Built from `mac/` with plain `swiftc`; each takes a scratch folder (it cleans up after itself) and exits 1 on a failure.

- `transfer/` – `Sources/Transfer.swift`: an incoming file is only kept with exactly the announced size and a clean
  close (regression: 3 of 100 bytes used to count as received), write/close errors, extra bytes, the 60 s idle limit,
  the outgoing chunk loop (read error vs. end of file, size changed), FILE_STOP/FILE_RESULT waiting, per-transfer zip
  folders and their launch cleanup.

      swiftc -swift-version 5 Sources/Transfer.swift Tests/transfer/main.swift -o /tmp/transfertest && /tmp/transfertest /tmp

- `lidawake/` – `Sources/LidAwake.swift` against a fake pmset and fake watchdog (never touches this Mac's sleep
  setting): a failed restore keeps ownership + watchdog and is retried by check(), dead watchdogs are restarted,
  startup leftovers, quit failure. Also runs the real watchdog shell script against a fake `sudo`/`pmset` in the
  scratch folder (retries until `pmset -g` reads SleepDisabled 0, bounded).

      swiftc -swift-version 5 -framework AppKit -framework IOKit Sources/LidAwake.swift Sources/L10n.swift Tests/lidawake/main.swift -o /tmp/lidawaketest && /tmp/lidawaketest /tmp

- `photocache/` – `Sources/DiskLRU.swift` (the photo cache's disk limit): launch cleanup of orphaned/partial files,
  least-recently-used eviction, files pinned while dragged out, late downloads discarded.

      swiftc -swift-version 5 Sources/DiskLRU.swift Sources/Transfer.swift Tests/photocache/main.swift -o /tmp/photocachetest && /tmp/photocachetest /tmp

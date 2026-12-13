# mcGlobalProxy

**Minecraft 1.20.1 Forge mod + Go single-binary relay server for proxying Minecraft traffic through a SOCKS5 tunnel.**

Zero xray configuration on either end; deploy the relay with a single command.

[中文文档 / Chinese Documentation](README.zh-CN.md)

---

## Contents

- [How it works](#how-it-works)
- [Features](#features)
- [Quick start](#quick-start)
- [Configuration](#configuration)
- [Build from source](#build-from-source)
- [Continuous integration](#continuous-integration)
- [Project layout](#project-layout)
- [Known limitations](#known-limitations)
- [License](#license)

---

## How it works

Minecraft's client connects to the relay server, which dials the real server on your behalf. A local SOCKS5 client (v2rayN, clash, etc.) carries that hop over your existing proxy link, so you do not need to configure outbound rules on either machine.

```
Local PC                                          Relay server (mcproxy-relay)
┌──────────────────────────────┐                  ┌──────────────────────────────┐
│ Minecraft + mod              │                  │ mcproxy-relay:25580          │
│  └ SOCKS5 client 127.0.0.1   │ ── MCPX v2 ───▶  │  └ dials the real server     │
│    :7890                     │    over tunnel   │                              │
└──────────────────────────────┘                  └──────────────┬───────────────┘
                                                                 ▼
                                                    ┌──────────────────────────────┐
                                                    │ Real Minecraft server        │
                                                    └──────────────────────────────┘
```

Two hops, one tunnel: the mod hands traffic to your local SOCKS5 client, the tunnel carries it to the relay, and the relay terminates the connection to the actual server.

## Features

| Feature | Status |
|---|---|
| SOCKS5 client integration (default `127.0.0.1:7890`) | Implemented |
| MCPX v2 framed multiplexing with chunking | Implemented |
| UDP forwarding | Implemented |
| Adaptive heartbeat with RTT measurement | Implemented |
| Token authentication | Implemented |
| DEFLATE compression (`compress/flate`, best compression) | Implemented, disabled by default on the wire |
| KCP / QUIC transports | **Not implemented** — passing `-kcp` / `-quic` exits with an error (fail-fast) |
| Differential (XOR) encoding | **Not active** — see [Known limitations](#known-limitations) |

> Honest framing matters here. Earlier revisions of this README advertised "TCP/KCP/QUIC multi-transport concurrency" and "zstd level 22". Neither is true in the current code: KCP/QUIC are unimplemented stubs, and compression uses DEFLATE, not zstd. The table above reflects what the code actually does.

## Quick start

### 1. Run the relay server

```bash
# Linux amd64
./mcproxy-relay-linux-amd64 -p 25580 -t "your-strong-token"

# Windows amd64
mcproxy-relay-windows-amd64.exe -p 25580 -t "your-strong-token"
```

On first run with no `-t`, the relay generates a random token and prints it. Use the same token in the mod.

> `-kcp` and `-quic` are boolean flags. They are accepted but currently do nothing beyond printing "enabled" in the banner. Do **not** write `-kcp :12345` — a bare value after a boolean flag makes Go's `flag` parser stop, silently dropping every later flag.

### 2. Enable a local SOCKS5 proxy

Point the mod at a running SOCKS5 endpoint (`127.0.0.1:7890` for v2rayN's default). The mod does not manage the tunnel for you.

### 3. Configure the mod

Edit `.minecraft/config/mcglobalproxy.json` (or use the in-game screen if your build has one):

```json
{
  "globalEnabled": true,
  "socksHost": "127.0.0.1",
  "socksPort": 7890,
  "relayAuthToken": "your-strong-token",
  "multiPathEnabled": true
}
```

## Configuration

Key `mcglobalproxy.json` fields:

| Key | Default | Meaning |
|---|---|---|
| `globalEnabled` | `true` | Master switch for proxying |
| `socksHost` / `socksPort` | `127.0.0.1` / `7890` | Local SOCKS5 endpoint |
| `relayAuthToken` | `""` | Must match the relay's `-t` value |
| `multiPathEnabled` | `false` | Multi-transport preference |
| `serverBypass` | `{}` | Per-server opt-out map |

## Build from source

### Mod (Forge 1.20.1)

Requires JDK 17. `gradle-wrapper.jar` is intentionally not committed (`.gitignore` excludes it).

```bash
cd mod
gradle build -x runClient
# Output: build/libs/mc-global-proxy-*.jar
```

CI does not rely on a committed wrapper either — it uses `gradle/actions/setup-gradle` with an explicit Gradle 8.5, which sidesteps the missing wrapper jar entirely.

### Relay server (Go 1.22+)

Pure standard library, no third-party dependencies, `CGO_ENABLED=0` friendly.

```bash
cd relay
go build -trimpath -ldflags "-s -w" -o dist/mcproxy-relay ./cmd/mcproxy-relay

# Cross-compile
GOOS=linux   GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o dist/mcproxy-relay-linux-arm64 ./cmd/mcproxy-relay
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o dist/mcproxy-relay-windows-amd64.exe ./cmd/mcproxy-relay
```

`-tags kcp,quic` currently produces a binary byte-identical in behaviour to the default build, because no `//go:build` constrained files exist yet.

## Continuous integration

`.github/workflows/build-all.yml` builds three artifacts and, when a version is supplied, publishes them:

| Job | Output |
|---|---|
| `build-mod` | `mod-jar` → `mc-global-proxy-*.jar` |
| `build-relay` | `relay-<os>-<arch>` → `mcproxy-relay-<os>-<arch>[.exe]` |
| `release` | GitHub Release with all binaries + `SHA256SUMS.txt` |

Trigger it manually (**Actions → Build & Release → Run workflow**) and supply a version, or push to `main`/`master` to build without releasing.

## Project layout

```
mcGlobalProxy/
├── .github/workflows/build-all.yml   # CI: mod + relay + release
├── mod/                              # Forge 1.20.1 mod
│   ├── src/main/java/com/mcglobalproxy/
│   │   ├── capture/                  # packet capture + traffic accounting
│   │   ├── config/                   # ProxyConfig persistence
│   │   ├── gui/                      # in-game configuration screens
│   │   ├── mixin/                    # Connection hooks
│   │   └── proxy/                    # SOCKS5 + MCPX framing + pipeline
│   └── relay/RelayServer.java        # legacy MCPX v1 server, not built or shipped
└── relay/                            # Go relay server
    ├── cmd/mcproxy-relay/main.go     # entrypoint, flags, session handling
    └── internal/mcpx/mcpx.go         # MCPX frame codec + handshake
```

## Known limitations

These are tracked, not hidden:

- **KCP/QUIC exit with an error.** `startKCPListener`/`startQUICListener` were removed; the flags now `log.Fatalf` instead of pretending to work. No third-party libraries are imported.
- **Compression is DEFLATE, not zstd.** Go uses `compress/flate` while the Java side uses `java.util.zip` (zlib-wrapped), so the two are not wire-compatible. Leave compression off until the container format is unified.
- **Differential encoding was removed.** `deltaEncode` always emitted `len+1` bytes while the selection condition required `< len`, so the branch was mathematically dead; its decoder also had no baseline (`lastRecv` was never updated), so enabling it would have produced garbage. The code is gone; incoming DELTA frames are dropped with a warning.
- **`mod/relay/RelayServer.java` is legacy.** It speaks MCPX v1 (10-byte header, version 1) while the mod speaks v2 (11-byte header, version 2). It is outside `src/main/java`, so it is neither compiled nor packaged. Retained for reference only.
- **No automated tests** in `relay/`. The frame codec and handshake layout deserve unit tests before either side is refactored.

## License

See the repository for license terms.

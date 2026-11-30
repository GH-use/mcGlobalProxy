# mcGlobalProxy v2.1

**Minecraft 1.20.1 Global Network Proxy Mod + Go Single-Binary Relay Server**

Zero xray configuration on both ends, single-command deployment. MCPX v2.1 protocol implements **TCP/KCP/QUIC multi-transport concurrency, automatic RTT measurement and dynamic switching, zstd maximum compression, differential encoding enabled by default, full UDP support, adaptive heartbeat**.

[中文文档 / Chinese Documentation](README_zh.md)

---

## Architecture Overview

```
Local PC (Minecraft + v2rayN/clash)              Relay Server (single process mcproxy-relay)
┌─────────────────────────────────┐                ┌─────────────────────────────┐
│ Mod v2.1                        │                │  mcproxy-relay:25580        │
│  SOCKS5 Client                  │──SOCKS5 (7890)─▶│  MCPX v2.1 Protocol:        │
│  socksHost=127.0.0.1            │                │  • TCP/KCP/QUIC multi-transport│
│  socksPort=7890                 │                │  • Auto RTT measurement & switch│
│  relayAuthToken="xxx"           │                │  • zstd max compression (streaming)│
│  multiPathEnabled=true          │                │  • Differential encoding (XOR) │
│                                 │                │  • UDP forwarding (broadcast/NAT)│
│                                 │                │  • Adaptive heartbeat RTT    │
└─────────────────────────────────┘                │      │                      │
                                                     │      ▼                      │
                                                     │  Real MC Server           │
                                                     └─────────────────────────────┘
```

---

## Core Features

| Feature | Description |
|---------|-------------|
| **Multi-Transport Concurrency** | TCP/KCP/QUIC run simultaneously, sharing the same port and session state |
| **Auto RTT Dynamic Switching** | 5-second probe interval, switch when score improves 20%, hot standby fallback |
| **zstd Maximum Compression** | BEST_COMPRESSION level, chunked streaming, 256B threshold |
| **Differential Encoding Enabled** | XOR differential, automatically enabled for non-first packets, significantly reduces bandwidth |
| **Full UDP Support** | Broadcast packets, NAT traversal, voice data forwarding |
| **Adaptive Heartbeat** | Reduce frequency when idle, increase when active, real-time RTT measurement |
| **Zero Configuration Files** | Server runs with single command: `./mcproxy-relay -p 25580 --kcp --quic` |
| **Auto Token Generation** | Leave `-t` empty to auto-generate 32-bit random string |

---

## Quick Start

### 1. Relay Server (Linux/Windows/ARM64)

```bash
# Linux amd64 (most common)
./mcproxy-relay-linux-amd64 -p 25580 -t "your-strong-random-token" --kcp --quic

# Windows amd64
./mcproxy-relay-windows-amd64.exe -p 25580 -t "your-strong-random-token" --kcp --quic
```

**Parameter Description**:
- `-p`: Listening port (TCP/KCP/QUIC share the same port, default 25580)
- `-t`: Authentication token (leave empty to auto-generate 32-bit random string, **must be copied to mod config**)
- `--kcp`: Enable KCP (requires `-tags kcp` compilation)
- `--quic`: Enable QUIC (requires `-tags quic` compilation)

**systemd Service**:
```ini
[Unit]
Description=MC Global Proxy Relay v2.1
After=network.target

[Service]
Type=simple
ExecStart=/opt/mcproxy/mcproxy-relay-linux-amd64 -p 25580 -t "your-strong-random-token" --kcp --quic -v
Restart=always
RestartSec=5
User=nobody
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
```

### 2. Local Client: Only Enable SOCKS5 Proxy

**v2rayN**: Settings → Parameter Settings → Local Listening Port **7890** (default), SOCKS5 inbound

**clash/mihomo**: `mixed-port: 7890`, configure outbound proxy node

**No additional configuration needed**: No dokodemo-door, no local xray, no routing rules required.

### 3. Mod Configuration (`.minecraft/config/mcglobalproxy.json`)

Auto-generated on first launch, only core values need modification:

```json
{
  "globalEnabled": true,
  "socksHost": "127.0.0.1",
  "socksPort": 7890,
  "socksUsername": "",
  "socksPassword": "",
  "relayAuthToken": "Token exactly matching server -t",
  "chunkSizeBytes": 32768,
  "heartbeatIntervalSeconds": 15,
  "udpEnabled": true,
  "compressionEnabled": true,
  "transportPreference": 0,
  "multiPathEnabled": true,
  "lowBandwidthMode": false,
  "captureVerboseLog": false,
  "statsIntervalSeconds": 30,
  "excludeHosts": ["localhost"],
  "serverBypass": {}
}
```

**Must Modify**:
- `relayAuthToken`: Must exactly match server `-t` (if server left empty auto-generated, copy generated token here)
- `socksHost` / `socksPort`: Point to your SOCKS5 inbound (v2rayN default `127.0.0.1:7890`)

---

## Project Structure

```
mcGlobalProxy/
├── mod/                    # Forge Mod (1.20.1)
│   ├── src/main/java/com/mcglobalproxy/
│   │   ├── config/ProxyConfig.java          # Minimal config
│   │   ├── proxy/ProxyPipelineInstaller.java# Unified SOCKS5 relay access
│   │   ├── proxy/RelayClientHandler.java    # MCPX v2.1 client implementation
│   │   ├── proxy/Socks5ConnectHandler.java  # SOCKS5 client handshake
│   │   ├── gui/ProxyConfigScreen.java       # Multiplayer menu GUI settings
│   │   └── gui/ServerBypassScreen.java      # Per-server bypass management
│   ├── build.gradle
│   ├── gradle.properties
│   ├── settings.gradle
│   └── .github/workflows/build-mod.yml
│
├── relay/                  # Go Relay Server (single binary, zero-configuration)
│   ├── cmd/mcproxy-relay/main.go           # Entry point, CLI args are config
│   ├── internal/mcpx/mcpx.go               # MCPX v2.1 protocol stack
│   ├── go.mod
│   └── .github/workflows/build-relay.yml
│
└── DEPLOYMENT_GUIDE.md       # Full deployment guide
```

---

## Build from Source

### Mod
```bash
cd mod
./gradlew build -x runClient --no-daemon --parallel
# Output: build/libs/mc-global-proxy-*.jar
```

### Relay Server
```bash
cd relay

# Standard build (TCP only, standard library, zero third-party dependencies)
go build -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay

# Enable KCP
go build -tags kcp -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay

# Enable QUIC
go build -tags quic -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay

# Enable both (recommended: multi-transport concurrency)
go build -tags "kcp,quic" -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
```

---

## GitHub Actions Auto-Build

This project uses **two independent workflows** with **caching** for efficient builds:

| Workflow | Location | Artifact | Caching |
|----------|----------|----------|---------|
| `build-mod.yml` | `mod/.github/workflows/` | `mc-global-proxy-*.jar` | Gradle dependencies cached |
| `build-relay.yml` | `relay/.github/workflows/` | `mcproxy-relay-*` | Go modules cached |

**Usage**:
1. Go to GitHub repository → Actions
2. Select workflow → Run workflow
3. Fill in version number (e.g., `1.0.1`), optionally select Java/Go version
4. Click Run workflow, download from Releases after completion

**Caching Benefits**:
- Mod build: Gradle dependencies cached, only recompiles Java code
- Relay build: Go modules cached, only recompiles Go code
- Independent builds: Update mod without recompiling relay, or vice versa

---

## License

MIT License - See source file headers in subdirectories.

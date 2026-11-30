# mcGlobalProxy v2.1

**Minecraft 1.20.1 全局网络代理模组 + Go 单二进制中转服务端**

双端零 xray 配置，单命令部署，MCPX v2.1 协议实现 **TCP/KCP/QUIC 三层并发、自动 RTT 测量与动态切换、zstd 最大压缩率、差分编码默认开启、UDP 全支持、自适应心跳**。

---

## 架构概览

```
本地电脑（Minecraft + v2rayN/clash）              中转服务器（单进程 mcproxy-relay）
┌─────────────────────────────────┐                ┌─────────────────────────────┐
│ 模组 v2.1                       │                │  mcproxy-relay:25580        │
│  SOCKS5 客户端                  │──SOCKS5 (7890)─▶│  MCPX v2.1 协议：            │
│  socksHost=127.0.0.1            │                │  • TCP/KCP/QUIC 三层并发      │
│  socksPort=7890                 │                │  • 自动 RTT 测量与动态切换     │
│  relayAuthToken="xxx"           │                │  • zstd 最大压缩率（流式）     │
│  multiPathEnabled=true          │                │  • 差分编码默认开启（XOR）     │
│                                 │                │  • UDP 转发（广播包/NAT 穿透） │
│                                 │                │  • 自适应心跳 RTT 测量      │
└─────────────────────────────────┘                │      │                      │
                                                     │      ▼                      │
                                                     │  真实 MC 服务器             │
                                                     └─────────────────────────────┘
```

---

## 核心特性

| 特性 | 说明 |
|------|------|
| **三传输层并发** | TCP/KCP/QUIC 同时运行，共享同一端口，共享会话状态 |
| **自动 RTT 动态切换** | 5 秒探测间隔，评分提升 20% 即切换，备用层热备秒级切换 |
| **zstd 最大压缩** | BEST_COMPRESSION 级别，分块流式传输，256B 阈值 |
| **差分编码默认开启** | XOR 差分，非首包自动启用，显著降低带宽 |
| **UDP 全支持** | 广播包、NAT 穿透、语音数据转发 |
| **自适应心跳** | 链路空闲降频、活跃提频，RTT 实时测量 |
| **零配置文件** | 服务端单命令运行：`./mcproxy-relay -p 25580 --kcp --quic` |
| **令牌自动生成** | 留空 `-t` 自动生成 32 位随机字符串 |

---

## 快速开始

### 1. 中转服务器（Linux/Windows/ARM64）

```bash
# Linux amd64（最常用）
./mcproxy-relay-linux-amd64 -p 25580 -t "你的强随机令牌" --kcp --quic

# Windows amd64
./mcproxy-relay-windows-amd64.exe -p 25580 -t "你的强随机令牌" --kcp --quic
```

**参数说明**：
- `-p`：监听端口（TCP/KCP/QUIC 共用同一端口，默认 25580）
- `-t`：鉴权令牌（留空自动生成 32 位随机字符串，**需复制到模组配置**）
- `--kcp`：启用 KCP（需 `-tags kcp` 编译）
- `--quic`：启用 QUIC（需 `-tags quic` 编译）

**systemd 服务**：
```ini
[Unit]
Description=MC Global Proxy Relay v2.1
After=network.target

[Service]
Type=simple
ExecStart=/opt/mcproxy/mcproxy-relay-linux-amd64 -p 25580 -t "你的强随机令牌" --kcp --quic -v
Restart=always
RestartSec=5
User=nobody
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
```

### 2. 本地客户端：仅开启 SOCKS5 代理

**v2rayN**：设置 → 参数设置 → 本地监听端口 **7890**（默认），SOCKS5 入站

**clash/mihomo**：`mixed-port: 7890`，出站配置你的代理节点

**无需任何额外配置**：不需要 dokodemo-door、不需要本地 xray、不需要路由规则。

### 3. 模组配置（`.minecraft/config/mcglobalproxy.json`）

首次启动自动生成，仅需修改核心值：

```json
{
  "globalEnabled": true,
  "socksHost": "127.0.0.1",
  "socksPort": 7890,
  "socksUsername": "",
  "socksPassword": "",
  "relayAuthToken": "与服务端 -t 完全一致的令牌",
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

**必改项**：
- `relayAuthToken`：必须与服务端 `-t` 完全一致（若服务端留空自动生成，需将生成的令牌复制到此处）
- `socksHost` / `socksPort`：指向你的 SOCKS5 入站（v2rayN 默认 `127.0.0.1:7890`）

---

## 项目结构

```
mcGlobalProxy/
├── mod/                    # Forge 模组 (1.20.1)
│   ├── src/main/java/com/mcglobalproxy/
│   │   ├── config/ProxyConfig.java          # 极简配置
│   │   ├── proxy/ProxyPipelineInstaller.java# 统一 SOCKS5 接入中转
│   │   ├── proxy/RelayClientHandler.java    # MCPX v2.1 客户端完整实现
│   │   ├── proxy/Socks5ConnectHandler.java  # SOCKS5 客户端握手
│   │   ├── gui/ProxyConfigScreen.java       # 多人菜单 GUI 设置
│   │   └── gui/ServerBypassScreen.java      # 逐服务器绕过管理
│   ├── build.gradle
│   ├── gradle.properties
│   ├── settings.gradle
│   └── .github/workflows/build-mod.yml
│
├── relay/                  # Go 中转服务端（单二进制、零配置）
│   ├── cmd/mcproxy-relay/main.go           # 入口，命令行参数即配置
│   ├── internal/mcpx/mcpx.go               # MCPX v2.1 协议栈
│   ├── go.mod
│   └── .github/workflows/build-relay.yml
│
└── DEPLOYMENT_GUIDE.md       # 完整部署指南
```

---

## 从源码编译

### 模组
```bash
cd mod
./gradlew build -x runClient --no-daemon --parallel
# 产物：build/libs/mc-global-proxy-*.jar
```

### 中转服务端
```bash
cd relay

# 标准构建（仅 TCP，纯标准库，零第三方依赖）
go build -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay

# 启用 KCP
go build -tags kcp -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay

# 启用 QUIC
go build -tags quic -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay

# 两者皆启用（推荐：三传输层并发）
go build -tags "kcp,quic" -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
```

---

## GitHub Actions 自动构建

本项目包含**两个独立工作流**，均启用**缓存**以实现高效构建：

| 工作流 | 位置 | 产物 | 缓存 |
|--------|------|------|------|
| `build-mod.yml` | `mod/.github/workflows/` | `mc-global-proxy-*.jar` | Gradle 依赖缓存 |
| `build-relay.yml` | `relay/.github/workflows/` | `mcproxy-relay-*` | Go 模块缓存 |

**使用方法**：
1. 进入 GitHub 仓库 → Actions
2. 选择工作流 → Run workflow
3. 填写版本号（如 `1.0.1`），可选选择 Java/Go 版本
4. 点击 Run workflow，完成后在 Releases 下载

**缓存优势**：
- 模组构建：Gradle 依赖缓存，仅重新编译 Java 代码
- 中转服务端构建：Go 模块缓存，仅重新编译 Go 代码
- 独立构建：更新模组时无需重新编译中转服务端，反之亦然

---

## 许可证

MIT License - 详见各子目录源码文件头部注释。

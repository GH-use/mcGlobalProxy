# mcGlobalProxy

**Minecraft 1.20.1 Forge 模组 + Go 单二进制中转服务端，通过 SOCKS5 隧道转发 Minecraft 流量。**

两端都不需要配置 xray，中转服务端单条命令即可部署。

[English Documentation](README.md)

---

## 目录

- [工作原理](#工作原理)
- [功能状态](#功能状态)
- [快速开始](#快速开始)
- [配置说明](#配置说明)
- [从源码编译](#从源码编译)
- [持续集成](#持续集成)
- [项目结构](#项目结构)
- [已知限制](#已知限制)
- [许可证](#许可证)

---

## 工作原理

Minecraft 客户端连接到中转服务端，由服务端代为连接真实服务器。本地 SOCKS5 客户端（v2rayN、clash 等）承载这一跳，因此两端都不需要额外出站配置。

```
本地电脑                                          中转服务端（mcproxy-relay）
┌──────────────────────────────┐                  ┌──────────────────────────────┐
│ Minecraft + 模组             │                  │ mcproxy-relay:25580          │
│  └ SOCKS5 客户端 127.0.0.1   │ ── MCPX v2 ───▶  │  └ 连接真实服务器            │
│    :7890                     │    经隧道传输     │                              │
└──────────────────────────────┘                  └──────────────┬───────────────┘
                                                                 ▼
                                                    ┌──────────────────────────────┐
                                                    │ 真实 Minecraft 服务器        │
                                                    └──────────────────────────────┘
```

两跳、一条隧道：模组把流量交给本地 SOCKS5 客户端，隧道送到中转服务端，服务端再与真实服务器建立连接。

## 功能状态

| 功能 | 状态 |
|---|---|
| SOCKS5 客户端接入（默认 `127.0.0.1:7890`） | 已实现 |
| MCPX v2 分帧复用与分片 | 已实现 |
| UDP 转发 | 已实现 |
| 自适应心跳与 RTT 测量 | 已实现 |
| 令牌鉴权 | 已实现 |
| DEFLATE 压缩（`compress/flate`，最高压缩率） | 已实现，默认不在链路上启用 |
| KCP / QUIC 传输层 | **未实现** — 仅有 flag 存根（`-kcp`、`-quic`） |
| 差分（XOR）编码 | **未生效** — 见[已知限制](#已知限制) |

> 这里的坦白很重要。本 README 的早期版本宣称「TCP/KCP/QUIC 三传输层并发」和「zstd level 22」，两者都不成立：KCP/QUIC 是未实现的存根，压缩用的是 DEFLATE 而非 zstd。上表反映代码的真实行为。

## 快速开始

### 1. 启动中转服务端

```bash
# Linux amd64
./mcproxy-relay-linux-amd64 -p 25580 -t "你的强令牌"

# Windows amd64
mcproxy-relay-windows-amd64.exe -p 25580 -t "你的强令牌"
```

首次运行若不带 `-t`，服务端会自动生成随机令牌并打印出来，模组端填入同一个令牌即可。

> `-kcp` 与 `-quic` 是布尔 flag。它们会被接受，但目前除了在横幅里打印「开启」之外没有任何作用。**不要**写成 `-kcp :12345` —— 布尔 flag 后面的裸值会让 Go 的 `flag` 解析器停止，之后所有 flag 都被静默丢弃。

### 2. 启用本地 SOCKS5 代理

让模组指向一个正在运行的 SOCKS5 端点（v2rayN 默认是 `127.0.0.1:7890`）。模组不负责替你建立隧道。

### 3. 配置模组

编辑 `.minecraft/config/mcglobalproxy.json`（如果你的构建带有游戏内设置界面，也可以在那里改）：

```json
{
  "globalEnabled": true,
  "socksHost": "127.0.0.1",
  "socksPort": 7890,
  "relayAuthToken": "你的强令牌",
  "multiPathEnabled": true
}
```

## 配置说明

`mcglobalproxy.json` 主要字段：

| 字段 | 默认值 | 说明 |
|---|---|---|
| `globalEnabled` | `true` | 代理总开关 |
| `socksHost` / `socksPort` | `127.0.0.1` / `7890` | 本地 SOCKS5 端点 |
| `relayAuthToken` | `""` | 必须与服务端 `-t` 一致 |
| `multiPathEnabled` | `false` | 多传输层偏好 |
| `serverBypass` | `{}` | 按服务器粒度的绕过表 |

## 从源码编译

### 模组（Forge 1.20.1）

需要 JDK 17。`gradle-wrapper.jar` 有意不入库（`.gitignore` 已排除）。

```bash
cd mod
gradle build -x runClient
# 产物：build/libs/mc-global-proxy-*.jar
```

CI 同样不依赖已提交的 wrapper —— 它使用 `gradle/actions/setup-gradle` 并显式指定 Gradle 8.5，从根本上绕开了缺失的 wrapper jar。

### 中转服务端（Go 1.22+）

纯标准库、零第三方依赖，对 `CGO_ENABLED=0` 友好。

```bash
cd relay
go build -trimpath -ldflags "-s -w" -o dist/mcproxy-relay ./cmd/mcproxy-relay

# 交叉编译
GOOS=linux   GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o dist/mcproxy-relay-linux-arm64 ./cmd/mcproxy-relay
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o dist/mcproxy-relay-windows-amd64.exe ./cmd/mcproxy-relay
```

`-tags kcp,quic` 目前产生的二进制与默认构建行为完全一致，因为尚无 `//go:build` 约束文件。

## 持续集成

`.github/workflows/build-all.yml` 构建三份产物，并在提供版本号时发布：

| 作业 | 产物 |
|---|---|
| `build-mod` | `mod-jar` → `mc-global-proxy-*.jar` |
| `build-relay` | `relay-<os>-<arch>` → `mcproxy-relay-<os>-<arch>[.exe]` |
| `release` | GitHub Release，含全部二进制与 `SHA256SUMS.txt` |

手动触发（**Actions → Build & Release → Run workflow**）并填写版本号即可发布；推送到 `main`/`master` 则只构建不发布。

## 项目结构

```
mcGlobalProxy/
├── .github/workflows/build-all.yml   # CI：模组 + 中转端 + 发布
├── mod/                              # Forge 1.20.1 模组
│   ├── src/main/java/com/mcglobalproxy/
│   │   ├── capture/                  # 抓包与流量统计
│   │   ├── config/                   # ProxyConfig 持久化
│   │   ├── gui/                      # 游戏内配置界面
│   │   ├── mixin/                    # Connection 注入
│   │   └── proxy/                    # SOCKS5 + MCPX 分帧 + pipeline
│   └── relay/RelayServer.java        # 遗留 MCPX v1 服务端，不编译不发布
└── relay/                            # Go 中转服务端
    ├── cmd/mcproxy-relay/main.go     # 入口、flag、会话处理
    └── internal/mcpx/mcpx.go         # MCPX 帧编解码与握手
```

## 已知限制

以下问题均已记录在案，不做隐瞒：

- **KCP/QUIC 是存根。** `startKCPListener`/`startQUICListener` 直接返回 `nil`，也没有引入任何第三方库。
- **压缩是 DEFLATE 而非 zstd。** Go 侧用 `compress/flate`，Java 侧用 `java.util.zip`（zlib 封装），两者在链路上不兼容。在统一容器格式之前请保持压缩关闭。
- **差分编码永不生效。** `deltaEncode` 恒输出 `len+1` 字节，而启用条件要求 `< len`，因此该分支是死代码；即便真的跑起来，1 字节长度字段也会把超过 255 的长度截断。
- **`mod/relay/RelayServer.java` 是遗留代码。** 它说 MCPX v1（10 字节帧头、版本 1），而模组说 v2（11 字节帧头、版本 2）。它位于 `src/main/java` 之外，既不参与编译也不参与打包，仅作参考保留。
- **`relay/` 下没有任何自动化测试。** 在重构任一端之前，帧编解码与握手布局值得先补单元测试。

## 许可证

参见仓库中的许可条款。

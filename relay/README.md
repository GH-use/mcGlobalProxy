# MC 全局网络代理 v2.1 —— 中转服务端（Go 单二进制、零配置文件）

本目录是 Forge 模组（`mc-global-proxy-mod`）的配套中转服务端，用 **Go 语言重写**，
编译产物为**单二进制文件**（Linux / Windows / ARM64 各一个，约 2-3MB），
**纯标准库、零配置文件、命令行参数即配置**。

> **实现状态说明（请先读这段）**：本服务端当前**仅实现 TCP 传输层**。
> - `-kcp` / `-quic` 是**未实现**的参数，传入会**直接报错退出**（fail-fast），不会假装成功。
> - 压缩使用标准库 `compress/flate`（**raw DEFLATE，不是 zstd**），已与 Java 端 `Deflater(nowrap=true)` 对齐。
> - 差分编码**已移除**（原实现有双重缺陷），`-delta` 参数保留但强制关闭。
> - 详见[已知限制](../README.md#known-limitations)。

---

## 一、整体架构 v2.1

```
本地电脑（Minecraft + v2rayN/clash）              中转服务器（单进程 mcproxy-relay）
┌─────────────────────────────────┐                ┌─────────────────────────────┐
│ 模组 v2.1                       │                │  mcproxy-relay:25580        │
│  SOCKS5 客户端                  │──SOCKS5 (7890)─▶│  MCPX v2 协议：              │
│  socksHost=127.0.0.1            │                │  • TCP 传输（仅此一种）       │
│  socksPort=7890                 │                │  • 自适应心跳 RTT 测量         │
│  relayHost/relayPort            │                │  • raw DEFLATE 压缩（非 zstd）│
│  relayAuthToken="xxx"           │                │  • UDP 转发（广播包/NAT穿透） │
│                                 │                │                              │
└─────────────────────────────────┘                │      │                      │
                                                   │      ▼                      │
                                                   │  真实 MC 服务器             │
                                                   └─────────────────────────────┘
```

**要点**：
- **无 xray 配置**：客户端只开 SOCKS5（v2rayN / clash 默认 7890），中转端只跑 `mcproxy-relay`
- **自动协商**：分片大小、心跳间隔、压缩开关、UDP 支持在 MCPX 握手阶段一次协商完成
- **单命令部署**：服务端 `./mcproxy-relay -p 25580 -t 令牌` 即可运行，无配置文件
- **未实现的能力一律不宣称**：KCP/QUIC/差分编码都不会出现"看起来有、实际没有"的中间态

---

## 二、快速部署

### 1. 中转服务器（Linux / Windows / ARM64）

```bash
# Linux amd64（最常用，默认构建）
./mcproxy-relay-linux-amd64 -p 25580 -t "强随机令牌" 

# Windows amd64（需手动启用构建）
./mcproxy-relay-windows-amd64.exe -p 25580 -t "强随机令牌" 

# Linux arm64（需手动启用构建）
./mcproxy-relay-linux-arm64 -p 25580 -t "强随机令牌" 
```

**全部参数（均有合理默认值，`-t` 留空自动生成 32 位随机令牌）**：

| 参数 | 默认值 | 说明 |
|------|--------|------|
| `-p` | 25580 | 监听端口（**仅 TCP**） |
| `-t` | *(自动生成)* | **鉴权令牌（留空自动生成 32 位随机字符串），必须与模组端 relayAuthToken 一致** |
| `-d` | 10 | 连接目标 MC 服务器超时（秒） |
| `-kcp` | false | **未实现**。传入即报错退出（不假装成功） |
| `-quic` | false | **未实现**。传入即报错退出（不假装成功） |
| `-quic-cert` | "" | 保留参数，QUIC 实现后才有效 |
| `-quic-key` | "" | 保留参数，QUIC 实现后才有效 |
| `-max-sessions` | 10000 | 最大并发会话数 |
| `-heartbeat` | 15 | 默认心跳间隔（秒） |
| `-chunk` | 32768 | 默认分片大小（字节） |
| `-compress` | true | 启用 raw DEFLATE 压缩（**非 zstd**，已与 Java 端 `nowrap=true` 对齐） |
| `-udp` | true | 启用 UDP 转发 |
| `-delta` | false | **已废弃**：差分编码实现有双重缺陷，已移除；参数仅为兼容旧脚本保留 |
| `-low-bw` | false | 低带宽模式（全局默认） |
| `-v` | false | 详细日志 |
| `-version` | false | 显示版本并退出（无副作用，不会生成令牌） |

**systemd 服务示例**（`/etc/systemd/system/mcproxy-relay.service`）：

```ini
[Unit]
Description=MC Global Proxy Relay v2.1
After=network.target

[Service]
Type=simple
ExecStart=/opt/mcproxy/mcproxy-relay-linux-amd64 -p 25580 -t "你的强随机令牌"  -v
Restart=always
RestartSec=5
User=nobody
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
```

```bash
systemctl daemon-reload
systemctl enable --now mcproxy-relay
journalctl -u mcproxy-relay -f
```

---

### 2. 本地客户端：仅开启 SOCKS5 代理

**v2rayN（Windows 最常用）**：
- 设置 → 参数设置 → 本地监听端口：**7890**（默认）
- 协议：SOCKS5（入站）
- 出站：配置你的机场/自建节点（vless/tls/trojan 等）

**clash / clash-verge / mihomo**：
- `mixed-port: 7890`（同时支持 HTTP/SOCKS5）
- `allow-lan: true`（如需局域网其他设备用）
- 出站配置你的代理节点

**无需任何额外配置**：
- 不需要 dokodemo-door
- 不需要本地 xray
- 不需要路由规则指定目标地址
- 模组直接连 `127.0.0.1:7890` 发起 SOCKS5 CONNECT，v2rayN/clash 自动按出站规则转发到中转服务器的 25580 端口

---

### 3. 模组端配置（`.minecraft/config/mcglobalproxy.json`）

配置文件会在首次启动时自动生成，仅需修改核心值：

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

| 字段 | 说明 |
|------|------|
| `relayAuthToken` | **必须与服务端启动参数 `-t` 完全一致**（若服务端留空自动生成，需将生成的令牌复制到此处），否则握手被拒 |
| `socksHost` / `socksPort` | 指向你的 SOCKS5 入站（v2rayN 默认 `127.0.0.1:7890`） |

---

## 三、从源码编译

### 标准构建（仅 TCP，纯标准库，零第三方依赖）

```bash
cd mc-proxy-go
go build -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
```

### 交叉编译（GitHub Actions 自动完成）

```bash
# Linux amd64
GOOS=linux GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o mcproxy-relay-linux-amd64 ./cmd/mcproxy-relay

# Linux arm64
GOOS=linux GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o mcproxy-relay-linux-arm64 ./cmd/mcproxy-relay

# Windows amd64
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o mcproxy-relay-windows-amd64.exe ./cmd/mcproxy-relay
```

> **版本注入**：`-ldflags "-X main.version=x.y.z"` 可覆盖默认版本。`version` / `buildTime` 是包级变量，注入才生效。
> **GitHub Actions**：`.github/workflows/build-all.yml` 支持 `workflow_dispatch` 手动触发并传入 `version`，
> 一次构建三平台二进制 + mod jar，且 Tag / jar 文件名 / relay 版本三者同源。

---

## 四、MCPX v2 协议核心特性（服务端实际实现）

> 以下只列**代码里真实存在**的能力。未实现的一律标注，不做「看起来有」的描述。

### 1. 传输层：仅 TCP
- 握手时服务端回复 `transportMask = 0x01`，明确告知只支持 TCP
- 客户端若请求 KCP/QUIC，服务端**打印降级日志**并仍按 TCP 服务，不会假装协商成功
- `-kcp` / `-quic` 参数传入会**直接报错退出**（fail-fast），避免用户误以为有兜底

### 2. 压缩：raw DEFLATE（非 zstd）
- 两端统一 raw DEFLATE：Go 用 `compress/flate`，Java 用 `Deflater(level, nowrap=true)`
- ≥256B 载荷自动尝试压缩，**压缩后更小才发送**（无收益则原样发）
- 解压端用 `io.ReadAll` 读完整流（旧实现单次 `Read` 会截断大 payload）
- 分块流式：大包分片时逐片压缩/解压，内存占用恒定

### 3. 差分编码：已移除
原实现存在双重缺陷，已彻底删除：
1. `deltaEncode` 恒输出 `minLen+1` 字节，而启用条件要求 `< len` —— **数学上永不成立**；
2. 解码端依赖 `lastRecv`，但服务端**从不更新它**，即便真启用也会用空基准 XOR 出乱码。

`-delta` 参数保留（默认 false）仅用于兼容旧启动脚本；传入会打印「已废弃」提示。
收到对端发来的 DELTA 帧时**直接丢弃并告警**，而不是用错误基准解出乱码写进目标服务器。

### 4. UDP 转发（广播包、NAT 穿透）
- `UDP_BIND` / `UDP_BIND_OK` / `UDP_DATA` 三帧完成 UDP 通道建立
- 服务端分配随机 UDP 端口并回传，客户端发广播包自动封装转发
- **会话结束时会关闭 `udpConn`**（旧实现泄漏端口，4 个会话残留 4 个端口）
- 适用于局域网服务器发现、简单语音、NAT 穿透辅助

### 5. 自适应心跳 + RTT 测量
- PING 携带客户端时间戳 + 传输层类型，PONG 回显双时间戳 + RTT + 路径评分
- 链路空闲自动降频、活跃自动提频，低带宽模式间隔翻倍
- 连续 3 倍间隔未收到 PONG 判定链路中断
- 注意：RTT 数据目前**只用于展示与日志**，不驱动传输层切换（因为只有 TCP）

### 6. 并发安全（重要）
多个 goroutine 会并发写同一个 `net.Conn`：
- `pumpClientToTarget` 写 PONG / UDPBindOK / TransportProbe
- `pumpTargetToClient` 写 DATA
- `startUDPListener` 写 UDPData
- `transportManager` 写 TransportSwitch

`mcpx.WriteFrame` 是「先算总长、再一次性写」，**并发调用会让两帧字节交错**，导致对端帧边界错位。
因此所有写操作统一经 `Session.writeFrame()`，由 `writeMu` 串行化。**新增写路径必须走这里，不得直连 `s.conn.Write`。**

### 7. 优雅关闭与序列号
- `CLOSE` 帧半关支持，`DATA_END` 标记分片结束
- 序列号检测乱序/丢包，强制同步策略

---

## 五、生产环境建议

| 维度 | 建议 |
|------|------|
| 硬件 | 2C2G 足够（纯用户态 TCP 转发，无加密运算） |
| 网络 | 建议部署在低延迟、高带宽、低丢包的机房（BGP/软银/移动骨干等） |
| 监控 | 开启 `-v` 日志，关注 `RTT`、`目标已打通`、`会话结束` 关键字 |
| 安全 | 令牌使用 32+ 字符随机串，防火墙**只需放行 TCP 25580** |
| 系统 | `ulimit -n 65535`，开启 BBR：`echo net.ipv4.tcp_congestion_control=bbr >> /etc/sysctl.conf` |

---

## 六、常见问题排查

| 现象 | 排查方向 |
|------|----------|
| 握手失败「鉴权令牌错误」 | 检查模组 `relayAuthToken` 与服务端 `-t` 是否**完全一致**（含大小写、空格）。注意：Java 端握手是 10 字节固定头，历史版本 Go 端偏移写错会导致 token 解析为空——本版本已修复并有单测兜底 |
| 连接超时 / 握手无响应 | 1. 确认 v2rayN/clash SOCKS5 入站端口 7890 开启<br>2. 确认服务端 25580 端口防火墙放行<br>3. 检查服务端日志是否有 `TCP 监听` 启动信息 |
| 握手后立刻断开 | 检查服务端日志是否有 `HANDSHAKE_OK 帧过短`。客户端必须实现完整状态机 `HANDSHAKE → HANDSHAKE_OK → OPEN → OPEN_OK`；历史版本把 `OPEN` 当握手确认会导致死锁 |
| 数据损坏 / 客户端断开 | 若开启了压缩，确认两端都是 raw DEFLATE（Java `nowrap=true`）。不确定时先 `-compress=false` 关掉压缩做二分 |
| 进服后延迟高 / 丢包 | 1. 服务端加 `-v` 看 `目标已打通` 后的读写是否报错<br>2. 尝试 `-low-bw` 降低心跳频率<br>3. 检查中转机到目标 MC 服务器的质量（这一段才是瓶颈） |
| UDP 不通（语音/广播不工作） | 1. 确认模组 `udpEnabled=true`、服务端 `-udp=true`<br>2. 检查服务端 UDP 端口是否被防火墙拦截<br>3. NAT 严格时可能需要 STUN/TURN 辅助（暂不支持） |
| 启动报错 `-kcp 未实现` | **预期行为**。本二进制不含 KCP/QUIC 传输层，移除 `-kcp`/`-quic` 参数即可 |

---

## 七、测试

```bash
cd relay
go test ./... -v -count=1
```

`internal/mcpx/mcpx_test.go` 含 17 个互操作测试，覆盖：握手布局往返、**真实 Java 字节布局解析**、
短帧/截断/超长 payload 防御、帧读写往返、粘包、半包、魔数错、版本错、PING/PONG/OPEN/UDP 字段偏移。

这些测试是「两端各自自洽、合起来错位」类缺陷的唯一长期防线（历史 bug B5/B8/B10 都属于这一类）。

---

## 八、致谢与许可

- 标准库依赖：`net` / `compress/flate` / `crypto/rand` / `sync/atomic`
- 无第三方运行时依赖
- 所有贡献者

**License: MIT** — 随意使用、修改、分发。请保留版权声明。

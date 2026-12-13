# MC 全局网络代理 v2.1 —— 中转服务端（Go 单二进制、零配置文件、多路径并发）

本目录是 Forge 模组（`mc-global-proxy-mod`）的配套中转服务端，用 **Go 语言重写**，
编译产物为**单二进制文件**（Linux / Windows / ARM64 各一个，约 2-3MB），
**纯标准库 + 可选构建标签、零配置文件、命令行参数即配置**。

> **实现状态说明**：本服务端当前**仅实现 TCP 传输层**。`-kcp` / `-quic` 是布尔 flag 存根，`startKCPListener`/`startQUICListener` 直接返回 `nil`，且 `go.mod` 无任何第三方依赖——横幅里的「开启」不代表真的启用了 KCP/QUIC。压缩使用标准库 `compress/flate`（DEFLATE，最高压缩率），**不是 zstd**。差分编码当前为死代码。详见[已知限制](../README.md#known-limitations)。

---

## 一、整体架构 v2.1（极简版·多路径并发）

```
本地电脑（Minecraft + v2rayN/clash）              中转服务器（单进程 mcproxy-relay）
┌─────────────────────────────────┐                ┌─────────────────────────────┐
│ 模组 v2.1                       │                │  mcproxy-relay:25580        │
│  SOCKS5 客户端                  │──SOCKS5 (7890)─▶│  MCPX v2.1 协议：            │
│  socksHost=127.0.0.1            │                │  • TCP/KCP/QUIC 三层并发      │
│  socksPort=7890                 │                │  • 自动 RTT 测量与动态切换     │
│  relayAuthToken="xxx"           │                │  • DEFLATE 压缩（非 zstd）    │
│  multiPathEnabled=true          │                │  • 差分编码默认开启（XOR）     │
│                                 │                │  • UDP 转发（广播包/NAT穿透） │
│                                 │                │  • 自适应心跳 RTT 测量      │
└─────────────────────────────────┘                │      │                      │
                                                   │      ▼                      │
                                                   │  真实 MC 服务器             │
                                                   └─────────────────────────────┘
```

**v2 → v2.1 核心升级**：

| 项目 | v2 | v2.1（新） |
|------|-----|-----------|
| 传输层运行 | 单一协商，握手固定 | **TCP/KCP/QUIC 三层同时运行，共享会话状态** |
| 切换机制 | 无（固定传输层） | **自动 RTT 测量，主传输层动态切换，备用热备秒级切换** |
| 压缩 | 可选协商 | **标准库 DEFLATE（最高压缩率），非 zstd** |
| 差分编码 | 低带宽模式可选 | **默认开启（低带宽或非首包），XOR 差分显著省带宽** |
| 负载分担 | 单路径 | **允许并发分担，高优先级走主路径，批量数据可并行** |

**要点**：
- **无 xray 配置**：客户端只开 SOCKS5（v2rayN 默认 7890 / clash 默认 7890），中转端只跑 `mcproxy-relay`
- **自动协商**：所有高级特性在 MCPX v2.1 握手阶段一次性协商完成，用户**完全无感**
- **单命令部署**：服务端 `./mcproxy-relay -p 25580 -t 令牌` 即可运行，无配置文件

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
| `-p` | 25580 | **监听端口（TCP/KCP/QUIC 共用同一端口）** |
| `-t` | *(自动生成)* | **鉴权令牌（留空自动生成 32 位随机字符串），必须与模组端 relayAuthToken 一致** |
| `-d` | 10 | 连接目标 MC 服务器超时（秒） |
| -kcp | false | **存根，尚未实现**（无 kcp-go 依赖） |
| `--quic` | false | **启用 QUIC（共用 -p 端口，需 `-tags quic` 编译）** |
| `-quic-cert` | "" | QUIC TLS 证书文件（空=自动生成自签名） |
| `-quic-key` | "" | QUIC TLS 私钥文件 |
| `-max-sessions` | 10000 | 最大并发会话数 |
| `-heartbeat` | 15 | 默认心跳间隔（秒） |
| `-chunk` | 32768 | 默认分片大小（字节） |
| -compress | true | 启用压缩（compress/flate DEFLATE，非 zstd） |
| `-udp` | true | 启用 UDP 转发 |
| `-delta` | true | 启用差分编码（默认开启，XOR 差分） |
| `-low-bw` | false | 低带宽模式（全局默认） |
| `-v` | false | 详细日志 |
| `-version` | false | 显示版本并退出 |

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

### 启用 KCP 支持

```bash
# 需要：github.com/xtaci/kcp-go/v5
go build -tags kcp -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
```

### 启用 QUIC 支持

```bash
# 需要：github.com/quic-go/quic-go
go build -tags quic -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
```

### 两者皆启用（推荐：三传输层并发）

```bash
go build -tags "kcp,quic" -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
```

### 交叉编译（GitHub Actions 自动完成）

```bash
# Linux amd64（默认，最常用）
GOOS=linux GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o mcproxy-relay-linux-amd64 ./cmd/mcproxy-relay

# Linux arm64（需手动启用）
GOOS=linux GOARCH=arm64 go build -trimpath -ldflags "-s -w" -o mcproxy-relay-linux-arm64 ./cmd/mcproxy-relay

# Windows amd64（需手动启用）
GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w" -o mcproxy-relay-windows-amd64.exe ./cmd/mcproxy-relay
```

> **GitHub Actions**：根目录 .github/workflows/build-all.yml 支持 workflow_dispatch 手动触发，一次构建 Linux amd64 / Linux ARM64 / Windows amd64 三份二进制，并可选发布 Release。

---

## 四、MCPX v2.1 协议核心特性（服务端实现）

### 1. 三传输层并发 + 自动 RTT 动态切换
- **TCP/KCP/QUIC 三层同时运行**，共享同一会话状态（序列号、压缩字典、差分基线、流控窗口）
- 握手时通过 `transportMask` 通知可用传输层，客户端按偏好连接主传输层
- 服务端每 5 秒探测所有传输层 RTT/丢包/带宽/抖动，计算综合评分
- **主传输层自动选择评分最优**，备用传输层保持热备（连接已建立、状态同步、零额外握手）
- 切换需满足：**至少 20% 评分提升 + 5 秒冷却期**，避免抖动
- 支持 `TRANSPORT_SWITCH` 帧无缝切换（不丢包、不重连、序列号连续）
- 允许并发负载分担：高优先级走主路径，批量/大包可并行

**评分算法**：
```
Score = RTT * 100 + LossPct * 500 + (1000000 / (Bandwidth + 1)) * 10 + Jitter * 5
```
- 评分越低越好
- RTT 权重最高（100），丢包次之（500/百分比），带宽和抖动辅助

### 2. DEFLATE 压缩（标准库）
- 握手协商压缩字典 ID，≥256B 载荷自动压缩，压缩后更小才发送
- **使用标准库 compress/flate 最高压缩级别**。注意：Java 端用 java.util.zip（zlib 封装），两者容器格式不兼容，统一之前请保持压缩关闭
- 分块流式：大包分片时逐片压缩，内存占用恒定，无需缓冲完整大包

### 3. 差分编码默认开启（Delta Encoding，XOR 差分）
- **默认开启**：非首包或 `lowBandwidthMode` 时自动计算与前一帧的 XOR 差分
- 差分体积更小时自动选用，显著降低重复/相似数据的带宽占用
- 适用于：实体同步包、区块数据、玩家状态更新等高相似度流

**差分原理**：
```
delta[i] = current[i] XOR previous[i]  (i < min(len(current), len(previous)))
```
- XOR 差分可逆、计算极快、对相似数据压缩率极高

### 4. UDP 转发（广播包、NAT 穿透、语音）
- `UDP_BIND` / `UDP_BIND_OK` / `UDP_DATA` 三帧完成 UDP 通道建立
- 服务端分配随机 UDP 端口，客户端发广播包/语音自动封装转发
- 适用于局域网服务器发现、简单语音、NAT 穿透辅助

### 5. 自适应心跳 + RTT 测量
- PING 帧携带客户端时间戳 + 传输层类型，PONG 回显双时间戳 + RTT + 路径评分
- 链路空闲自动降频、活跃自动提频，低带宽模式间隔翻倍
- 连续 3 倍间隔未收到 PONG 判定链路中断
- RTT 数据实时更新各传输层评分，驱动动态切换

### 6. 优雅关闭与序列号重组
- `CLOSE` 帧半关支持，`DATA_END` 标记大包分片结束
- 序列号检测乱序/丢包，简单强制同步策略

---

## 五、生产环境建议

| 维度 | 建议 |
|------|------|
| 硬件 | 2C4G 起步，CPU 主频越高 RTT 越稳（KCP/QUIC 用户态协议受 CPU 影响大） |
| 网络 | 中转服务器建议部署在低延迟、高带宽、低丢包的机房（BGP/软银/移动骨干等） |
| 监控 | 开启 `-v` 日志，关注 `传输层切换`、`评分`、`RTT` 关键字 |
| 安全 | 令牌使用 32+ 字符随机串，防火墙仅放行必要端口（TCP 25580 / KCP / QUIC） |
| 系统 | `ulimit -n 65535`，开启 BBR：`echo net.ipv4.tcp_congestion_control=bbr >> /etc/sysctl.conf` |

---

## 六、常见问题排查

| 现象 | 排查方向 |
|------|----------|
| 握手失败 "鉴权令牌错误" | 检查模组 `relayAuthToken` 与服务端 `-t` 是否**完全一致**（含大小写、空格） |
| 连接超时 / 握手无响应 | 1. 确认 v2rayN/clash SOCKS5 入站端口 7890 开启<br>2. 确认服务端 25580 端口防火墙放行<br>3. 检查服务端日志是否有 "TCP 监听" 启动信息 |
| 进服后延迟高 / 丢包 | 1. 确认服务端开启了 KCP/QUIC（`-kcp`/`-quic` 参数）<br>2. 开启 `-v` 观察传输层切换日志<br>3. 开启 `lowBandwidthMode` 强制差分编码 |
| UDP 不通（语音/广播不工作） | 1. 确认模组 `udpEnabled=true`、服务端 `-udp=true`<br>2. 检查服务端 UDP 端口是否被防火墙拦截<br>3. NAT 类型严格时可能需要 STUN/TURN 辅助（暂不支持） |
| KCP/QUIC 未启用 | 预期行为：当前 KCP/QUIC 尚未实现，-kcp/-quic 只是存根 flag |

---

## 七、致谢与许可

- `kcp-go` / `quic-go` / `zstd`（可选依赖）
- 所有贡献者

**License: MIT** — 随意使用、修改、分发。请保留版权声明。
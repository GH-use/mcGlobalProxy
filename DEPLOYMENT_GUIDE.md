# MC 全局网络代理 v2.1 —— 完整部署指南

> **核心结论**：双端**零 xray 配置**。客户端仅需接入 SOCKS5（v2rayN/clash 等），中转端直接运行单命令 `mcproxy-relay`。MCPX v2.1 协议在 SOCKS5 隧道内实现 **TCP/KCP/QUIC 三层并发、自动 RTT 测量与动态切换、zstd 最大压缩率、差分编码默认开启、UDP 全支持、自适应心跳**。

---

## 📦 文件清单

```
mc-mod/                          # Forge 模组源码 (1.20.1)
├── build.gradle / settings.gradle / gradle.properties
├── src/main/java/com/mcglobalproxy/...
│   ├── config/ProxyConfig.java          # 极简配置：仅 SOCKS5 + 令牌 + 分片/心跳 + 高级开关
│   ├── proxy/ProxyPipelineInstaller.java# 统一 SOCKS5 接入中转模式
│   ├── proxy/RelayClientHandler.java    # MCPX v2.1 客户端完整实现
│   ├── proxy/Socks5ConnectHandler.java  # SOCKS5 客户端握手
│   ├── gui/ProxyConfigScreen.java       # 多人菜单 GUI 设置
│   └── gui/ServerBypassScreen.java      # 逐服务器绕过管理
├── README.md                      # 已更新完整部署说明
└── .github/workflows/build-mod.yml

go-relay/                        # Go 版中转服务端（推荐，纯标准库 + 可选构建标签）
├── cmd/mcproxy-relay/main.go     # 单二进制、零配置文件、命令行参数即配置
├── internal/mcpx/mcpx.go         # MCPX v2.1 协议栈（Java 端严格对齐）
├── README.md                     # 已更新完整部署说明
└── .github/workflows/build-relay.yml
```

---

## 🔧 关键架构 v2.1（极简版·多路径并发）

```
本地电脑（Minecraft + v2rayN/clash）              中转服务器（单进程 mcproxy-relay）
┌─────────────────────────────────┐                ┌─────────────────────────────┐
│ 模组 v2.1                       │                │  mcproxy-relay:25580        │
│  SOCKS5 客户端                  │──SOCKS5 (7890)─▶│  MCPX v2.1 协议：            │
│  socksHost=127.0.0.1            │                │  • TCP/KCP/QUIC 三层并发      │
│  socksPort=7890                 │                │  • 自动 RTT 测量与动态切换     │
│  relayAuthToken="xxx"           │                │  • zstd 最大压缩率（流式）     │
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
| 压缩 | zstd 自动协商 | **zstd 最大压缩率 + 分块流式传输** |
| 差分编码 | 低带宽模式可选 | **默认开启（低带宽或非首包），XOR 差分显著省带宽** |
| 负载分担 | 单路径 | **允许并发分担，高优先级走主路径，批量数据可并行** |

**要点**：
- **无 xray 配置**：客户端只开 SOCKS5（v2rayN 默认 7890 / clash 默认 7890），中转端只跑 `mcproxy-relay`
- **自动协商**：所有高级特性在 MCPX v2.1 握手阶段一次性协商完成，用户**完全无感**
- **单命令部署**：服务端 `./mcproxy-relay -p 25580 -t 令牌 --kcp --quic` 即可运行，无配置文件
- **TCP/KCP/QUIC 共用同一端口**：无需为不同传输层配置不同端口
- **令牌自动生成**：留空 `-t` 自动生成 32 位随机字符串，需复制到模组配置

---

## 🚀 部署步骤

### 1. 中转服务器（Linux 推荐，Windows 同理）

```bash
# 上传二进制（或用 GitHub Actions 构建的 Release）
scp mcproxy-relay-linux-amd64 user@relay-server:/opt/mcproxy/

# 运行（单命令，无配置文件，推荐启用 KCP/QUIC）
cd /opt/mcproxy
./mcproxy-relay-linux-amd64 -p 25580 -t "强随机令牌" --kcp --quic
```

**常用参数**（全部可选，有合理默认值）：

| 参数 | 默认值 | 说明 |
|------|--------|------|
| `-p` | 25580 | **监听端口（TCP/KCP/QUIC 共用同一端口）** |
| `-t` | *(自动生成)* | **鉴权令牌（留空自动生成 32 位随机字符串），必须与模组端 relayAuthToken 一致** |
| `-d` | 10 | 连接目标服务器超时（秒） |
| `--kcp` | false | **启用 KCP（共用 -p 端口，需 `-tags kcp` 编译）** |
| `--quic` | false | **启用 QUIC（共用 -p 端口，需 `-tags quic` 编译）** |
| `-quic-cert` | "" | QUIC TLS 证书文件（空=自动生成自签名） |
| `-quic-key` | "" | QUIC TLS 私钥文件 |
| `-max-sessions` | 10000 | 最大并发会话数 |
| `-heartbeat` | 15 | 默认心跳间隔（秒） |
| `-chunk` | 32768 | 默认分片大小（字节） |
| `-compress` | true | 启用压缩（自动协商，zstd 最大压缩率） |
| `-udp` | true | 启用 UDP 转发 |
| `-delta` | true | 启用差分编码（默认开启，XOR 差分） |
| `-low-bw` | false | 低带宽模式（全局默认） |
| `-v` | false | 详细日志 |

**systemd 服务示例**（`/etc/systemd/system/mcproxy-relay.service`）：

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

```bash
systemctl daemon-reload
systemctl enable --now mcproxy-relay
# 查看日志（关注 "传输层切换"、"评分"、"RTT" 关键字）
journalctl -u mcproxy-relay -f
```

---

### 2. 本地电脑（客户端）

**只需：开启 SOCKS5 代理**（v2rayN / clash / Netch 等任意支持 SOCKS5 入站的客户端）

#### v2rayN（Windows 最常用）
1. 设置 → 参数设置 → 本地监听端口：**7890**（默认即是）
2. 协议：SOCKS5（入站）
3. 路由规则：默认即可（所有流量走出站）
4. 出站：配置你的机场/自建节点（vless/tls/trojan 等）

#### clash / clash-verge / mihomo
1. `mixed-port: 7890`（同时支持 HTTP/SOCKS5）
2. `allow-lan: true`（如需局域网其他设备用）
3. 出站配置你的代理节点

#### 无需任何额外配置
- 不需要 dokodemo-door
- 不需要本地 xray
- 不需要路由规则指定目标地址
- 模组直接连 `127.0.0.1:7890` 发起 SOCKS5 CONNECT，v2rayN/clash 自动按出站规则转发到中转服务器的 25580 端口

---

### 3. 模组配置（`.minecraft/config/mcglobalproxy.json`）

**配置文件会在首次启动时自动生成**，仅需修改核心值：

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

**高级特性开关**（通常无需动，默认全开）：

| 字段 | 说明 |
|------|------|
| `udpEnabled` | 开启 UDP 转发（语音、广播包、NAT 穿透辅助） |
| `compressionEnabled` | 开启 zstd 压缩（自动协商，≥256B 才压缩，最大压缩率） |
| `lowBandwidthMode` | 弱网环境开启：降频心跳、强制差分编码、选择性丢弃 |
| `transportPreference` | 传输层偏好（0=TCP/1=KCP/2=QUIC，**握手协商最终生效**） |
| `multiPathEnabled` | 多路径并发（TCP/KCP/QUIC 三层并发，自动 RTT 切换，**默认开启**） |

---

### 4. 逐服务器绕过代理（可选）

- **GUI 方式**（推荐）：多人游戏菜单点 "代理设置" → "逐服务器绕过代理管理"
  - 绿色 `[走代理]` = 默认走代理
  - 红色 `[绕过代理]` = 该服务器直连
- **配置文件方式**：`serverBypass` 字段，键为服务器地址，值为 `true` 表示绕过

---

### 5. 验证连接

启动游戏，连接任意服务器，日志应显示：

```
[MC全局代理] SOCKS5 接入中转模式：SOCKS5 127.0.0.1:7890 -> 中转服务器 -> 目标 mc.example.com:25565（分片 32768 字节，心跳 15 秒，UDP=true, 压缩=true, 传输偏好=0, 多路径=true, 低带宽=false）
[MC全局代理/SOCKS5] SOCKS5 握手开始：代理 127.0.0.1:7890 -> 中转服务器 -> 目标 mc.example.com:25565
[MC全局代理/SOCKS5] SOCKS5 隧道建立成功，MCPX 协议将在隧道内传输至 mc.example.com:25565
[MC全局代理/中继] MCPX v2.1 握手已发送：传输偏好=0, 分片=32768, 压缩=true, UDP=true, 低带宽=false, 多路径=true
[MC全局代理/中继] MCPX 握手成功：sessionId=12345, 传输层=KCP, 分片=32768, 心跳=15s, 压缩字典=1, UDP=true, 低带宽=false, 可用传输层掩码=0x07
[MC全局代理/中继] 目标服务器 mc.example.com:25565 已通过中继打通，开始代理传输 (sessionId=12345)
[MC全局代理/中继] 传输层切换：TCP -> KCP (RTT优化: 45ms -> 32ms, 评分 4500 -> 3200)
```

---

## 🔐 安全建议

| 项目 | 建议 |
|------|------|
| 令牌 | 使用 32+ 字符随机串（`openssl rand -hex 32`），**绝不泄露到公开仓库** |
| 端口 | 防火墙仅放行必要端口（TCP 25580 / KCP / QUIC） |
| 系统 | `ulimit -n 65535`，开启 BBR：`echo net.ipv4.tcp_congestion_control=bbr >> /etc/sysctl.conf` |
| 监控 | 开启 `-v` 日志，关注 `传输层切换`、`评分`、`RTT` 关键字 |
| 更新 | 定期重新构建二进制（Go 版本更新、依赖安全补丁） |

---

## 🐛 常见问题排查

| 现象 | 排查方向 |
|------|----------|
| 握手失败 "鉴权令牌错误" | 检查模组 `relayAuthToken` 与服务端 `-t` 是否**完全一致**（含大小写、空格） |
| 连接超时 / 握手无响应 | 1. 确认 v2rayN/clash SOCKS5 入站端口 7890 开启<br>2. 确认服务端 25580 端口防火墙放行<br>3. 检查服务端日志是否有 "TCP 监听" 启动信息 |
| 进服后延迟高 / 丢包 | 1. 确认服务端开启了 KCP/QUIC（`-kcp`/`-quic` 参数）<br>2. 开启 `-v` 观察传输层切换日志<br>3. 开启 `lowBandwidthMode` 强制差分编码 |
| UDP 不通（语音/广播不工作） | 1. 确认模组 `udpEnabled=true`、服务端 `-udp=true`<br>2. 检查服务端 UDP 端口是否被防火墙拦截<br>3. NAT 类型严格时可能需要 STUN/TURN 辅助（暂不支持） |
| KCP/QUIC 未启用 | 确认编译时加了 `-tags kcp,quic`，且运行时传了 `-kcp :端口` / `-quic :端口` |
| 游戏崩溃 / 模组报错 | 1. 查看 `.minecraft/logs/latest.log` 完整堆栈<br>2. 确认 Forge 版本 47.3.0、Minecraft 1.20.1<br>3. 尝试删除配置文件重新生成 |

---

## 📚 进阶阅读

- `mc-mod/README.md`：模组端完整架构、协议细节、原理深度解析
- `go-relay/README.md`：服务端实现细节、评分算法、生产环境建议
- `.github/workflows/build-mod.yml` / `build-relay.yml`：CI/CD 自动化构建

---

## 🎯 一句话总结

> **Minecraft → SOCKS5 (7890) → v2rayN/clash → 中转服务器 mcproxy-relay:25580 (MCPX v2.1 三传输层并发/自动切换/最大压缩/差分编码) → 真实 MC 服务器**
>
> **双端零 xray 配置，单命令部署，三传输层并发运行，自动 RTT 动态切换，开箱即用。**
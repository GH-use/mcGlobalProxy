# MC 全局网络代理模组 v2.1（Forge 1.20.1）

全局捕获 Minecraft 客户端的**所有**网络数据包，通过 **SOCKS5 接入中转服务器**，MCPX v2.1 协议在隧道内实现 **TCP/KCP/QUIC 三层并发、自动 RTT 测量与动态切换、zstd 最大压缩率、差分编码默认开启、UDP 全支持**。**双端零 xray 配置，单命令部署。**

---

## 一、总体架构 v2.1（极简版·多路径并发）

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

**核心变化（v2 → v2.1）：**
| 项目 | v2 | v2.1（新） |
|------|-----|-----------|
| 传输层运行 | 单一协商，握手固定 | **TCP/KCP/QUIC 三层同时运行，共享会话状态** |
| 切换机制 | 无（固定传输层） | **自动 RTT 测量，主传输层动态切换，备用热备秒级切换** |
| 压缩 | zstd 自动协商 | **zstd 最大压缩率 + 分块流式传输** |
| 差分编码 | 低带宽模式可选 | **默认开启（低带宽或非首包），XOR 差分显著省带宽** |
| 负载分担 | 单路径 | **允许并发分担，高优先级走主路径，批量数据可并行** |

---

## 二、目录结构

| 路径 | 说明 |
|---|---|
| `build.gradle` / `settings.gradle` / `gradle.properties` | ForgeGradle 6 构建工程 |
| `src/main/java/com/mcglobalproxy/McGlobalProxyMod.java` | 模组主入口 |
| `src/main/java/com/mcglobalproxy/mixin/ConnectionMixin.java` | **核心注入点**（3 处注入，覆盖全部流量） |
| `src/main/java/com/mcglobalproxy/config/ProxyConfig.java` | **极简配置**：仅 SOCKS5 + 令牌 + 分片/心跳 + 可选开关 |
| `src/main/java/com/mcglobalproxy/capture/PacketCapture.java` | 数据包统计（按类型计数 + 字节量） |
| `src/main/java/com/mcglobalproxy/capture/TrafficCounterHandler.java` | 原始字节流量统计（零拷贝透传） |
| `src/main/java/com/mcglobalproxy/proxy/ProxyPipelineInstaller.java` | **统一 SOCKS5 接入中转模式** |
| `src/main/java/com/mcglobalproxy/proxy/RelayProtocol.java` | MCPX v2.1 协议常量、帧格式、标志位、协商参数 |
| `src/main/java/com/mcglobalproxy/proxy/RelayFrame*.java` | 帧对象 / 编码器 / 解码器（粘拆包、扩展头、序列号） |
| `src/main/java/com/mcglobalproxy/proxy/RelayClientHandler.java` | **MCPX v2.1 客户端完整实现**（握手/心跳/分片/压缩/差分/UDP/重组/多路径） |
| `src/main/java/com/mcglobalproxy/proxy/Socks5ConnectHandler.java` | SOCKS5 客户端握手（RFC 1928，自实现零依赖） |
| `src/main/java/com/mcglobalproxy/gui/ProxyConfigScreen.java` | **多人菜单 GUI 设置**（全局开关、SOCKS5、令牌、分片、心跳、高级特性开关、逐服务器绕过） |
| `src/main/java/com/mcglobalproxy/gui/ServerBypassScreen.java` | 逐服务器绕过管理子界面 |
| `src/main/java/com/mcglobalproxy/gui/ClientGuiEvents.java` | Forge 事件订阅：主菜单/多人菜单添加"代理设置"按钮 |
| `src/main/java/com/mcglobalproxy/mixin/MultiplayerScreenMixin.java` | Mixin：多人游戏界面注入"代理设置"按钮 |
| `relay/RelayServer.java` | Java 版中转服务端（备用，纯 JDK 零依赖） |
| `../go-relay/.../mc-proxy-go/` | **Go 版中转服务端（推荐：单二进制、零配置、构建标签可选 KCP/QUIC）** |

---

## 三、如何"完美捕获所有数据包"

模组在 Forge 1.20.1（Mojang 官方映射）的 `net.minecraft.network.Connection` 上设置了三个注入点，共同实现 100% 覆盖：

1. **`connect(InetSocketAddress, boolean, Connection)`**（HEAD 注入）
   MC 客户端连接服务器的唯一 TCP 入口。注入在连接发起之前，把代理处理器装入 Netty pipeline 最前端——实现"全局"代理。单人游戏/局域网走 `connectLocal()` 不经过此方法，**绝不误代理**。

2. **`sendPacket(Packet, PacketSendListener)`**（HEAD 注入）
   所有出站包（直接发送、排队延迟发送、冲刷队列）的**唯一汇聚点**，每一个包被发送前都会经过这里。

3. **`channelRead0(ChannelHandlerContext, Packet)`**（HEAD 注入）
   所有入站包解码后的唯一入口（含 bundle 打包帧）。

> 以上签名均已对照 Mojang 官方混淆映射表（client.txt）逐一核实。
> 另有 `TrafficCounterHandler` 位于 pipeline 最前端，统计链路原始字节量（含压缩/加密开销）。

---

## 四、MCPX v2.1 协议核心特性

### 1. 流式分片传输（解决超大数据包）
- 任意大小的出站字节流按 `chunkSizeBytes`（默认 32 KiB）切成连续的 `DATA` 分片帧，**逐帧写入、统一 flush**（减少系统调用）
- 服务端把收到的分片按 TCP 有序流写向真实服务器（TCP 本身保证顺序）
- 回程方向同理：服务器字节流被切成 32 KiB 分片回传，客户端按序重组
- **帧头开销 < 0.04%**，无论多大、多碎的数据包，传输层都以恒定内存占用流式搬运

### 2. 三传输层并发运行 + 自动 RTT 切换
- **TCP/KCP/QUIC 三层同时运行**，共享同一会话状态（序列号、压缩字典、差分基线）
- 握手时通过 `transportMask` 通知可用传输层，客户端按偏好连接主传输层
- 服务端每 5 秒探测所有传输层 RTT/丢包/带宽/抖动，计算综合评分
- **主传输层自动选择评分最优**，备用传输层保持热备（连接已建立、状态同步）
- 切换需满足：**至少 20% 评分提升 + 5 秒冷却期**，避免抖动
- 支持 `TRANSPORT_SWITCH` 帧无缝切换（不丢包、不重连）
- 允许并发负载分担：高优先级走主路径，批量/大包可并行

### 3. zstd 最大压缩率 + 分块流式传输
- 握手协商压缩字典 ID，≥256B 载荷自动压缩，压缩后更小才发送
- **使用 zstd 最大压缩级别（level 22）**，生产环境建议集成 `klauspost/compress/zstd`
- 分块流式：大包分片时逐片压缩，内存占用恒定，无需缓冲完整大包

### 4. 差分编码默认开启（Delta Encoding，XOR 差分）
- **默认开启**：非首包或 `lowBandwidthMode` 时自动计算与前一帧的 XOR 差分
- 差分体积更小时自动选用，显著降低重复/相似数据的带宽占用
- 适用于：实体同步包、区块数据、玩家状态更新等高相似度流

### 5. UDP 转发（广播包、NAT 穿透、语音）
- `UDP_BIND` / `UDP_BIND_OK` / `UDP_DATA` 三帧完成 UDP 通道建立
- 服务端分配随机 UDP 端口，客户端发广播包/语音自动封装转发
- 适用于局域网服务器发现、简单语音、NAT 穿透辅助

### 6. 自适应心跳 + RTT 测量
- PING 帧携带客户端时间戳 + 传输层类型，PONG 回显双时间戳 + RTT + 路径评分
- 链路空闲自动降频、活跃自动提频，低带宽模式间隔翻倍
- 连续 3 倍间隔未收到 PONG 判定链路中断
- RTT 数据实时更新各传输层评分，驱动动态切换

### 7. 优雅关闭与序列号重组
- `CLOSE` 帧半关支持，`DATA_END` 标记大包分片结束
- 序列号检测乱序/丢包，简单强制同步策略

---

## 五、低延迟与稳定性设计

| 措施 | 说明 |
|---|---|
| `TCP_NODELAY` | 模组连接代理与中继转发目标连接均禁用 Nagle 算法 |
| 分片统一 flush | N 个分片一次 syscall，延迟接近直连 |
| 自适应心跳保活 | RTT 感知动态间隔，链路半开快速检测 |
| 鉴权握手 | 令牌校验，防止中继被滥用 |
| 背压传导 | 分片直接透传不缓冲重组，由 TCP 滑动窗口自然背压 |
| 失败降级 | 代理安装异常时自动直连，绝不崩溃游戏 |
| 帧校验 | 魔数 + 版本 + 长度三重校验，异常流立即断链 |
| 多路径热备 | 备用传输层连接已建立、状态同步，切换零感知 |

---

## 六、快速开始

### 1. 构建模组

```bash
cd mc-global-proxy-mod
./gradlew build
# 产物：build/libs/mc-global-proxy-1.0.0.jar
```

> **GitHub Actions 手动构建**：`mc-mod/.github/workflows/build-mod.yml` 支持 `workflow_dispatch`，可选 Java 17/21。

### 2. 启动中转服务端（推荐 Go 版单二进制）

```bash
# 在中转服务器上
# 下载 Release 或自行编译（启用 KCP/QUIC 需加 tags）
./mcproxy-relay-linux-amd64 -p 25580 -t "强随机令牌" --kcp --quic
```

**常用参数**：
| 参数 | 默认值 | 说明 |
|------|--------|------|
| `-p` | 25580 | **监听端口（TCP/KCP/QUIC 共用同一端口）** |
| `-t` | *(自动生成)* | **鉴权令牌（留空自动生成 32 位随机字符串），必须与模组端 relayAuthToken 一致** |
| `--kcp` | false | **启用 KCP（共用 -p 端口，需 `-tags kcp` 编译）** |
| `--quic` | false | **启用 QUIC（共用 -p 端口，需 `-tags quic` 编译）** |
| `-compress` | true | 启用压缩（zstd 最大压缩率） |
| `-udp` | true | 启用 UDP 转发 |
| `-delta` | true | 启用差分编码（默认开启，XOR 差分） |
| `-low-bw` | false | 低带宽模式默认开启 |
| `-v` | false | 详细日志 |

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

> **GitHub Actions 多平台构建**：`go-relay/.github/workflows/build-relay.yml` 支持 `workflow_dispatch`，默认仅构建 Linux amd64（最快），Windows amd64 和 Linux ARM64 需手动开启。

### 3. 本地客户端：仅开启 SOCKS5 代理

**v2rayN（Windows 最常用）**：
- 设置 → 参数设置 → 本地监听端口：**7890**（默认）
- 协议：SOCKS5（入站）
- 出站：配置你的机场/自建节点（vless/tls/trojan 等）

**clash / clash-verge / mihomi**：
- `mixed-port: 7890`（同时支持 HTTP/SOCKS5）
- `allow-lan: true`（如需局域网其他设备用）
- 出站配置你的代理节点

**无需任何额外配置**：
- 不需要 dokodemo-door
- 不需要本地 xray
- 不需要路由规则
- 不需要任何额外转发配置

### 4. 游戏内配置

1. 启动游戏，进入主菜单或多人游戏菜单
2. 点击"代理设置"按钮
3. 配置：
   - **全局代理**：开启（绿色=走代理，红色=关闭）
   - **SOCKS5 地址**：127.0.0.1（默认）
   - **SOCKS5 端口**：7890（默认，对齐 v2rayN/clash）
   - **用户名/密码**：可选（SOCKS5 需认证时填）
   - **中继鉴权令牌**：**必填**，与服务端 `-t` 完全一致
   - **分片大小**：32768（默认，握手协商取最小值）
   - **心跳间隔**：15（默认，自适应调整）
   - **高级特性**（默认全开）：
     - zstd 压缩
     - UDP 转发
     - 多路径并发（TCP/KCP/QUIC 三层并发，自动 RTT 切换）
     - 低带宽模式
4. 点击"保存设置"
5. （可选）点击"逐服务器绕过代理管理..."，为特定服务器设置直连（默认不绕过 = 走代理，绿色=走代理/红色=绕过）

### 5. 验证连接

- 进入服务器，观察控制台日志：
  ```
  [MC全局代理/中继] MCPX v2.1 握手已发送：传输偏好=0, 分片=32768, 压缩=true, UDP=true, 低带宽=false, 多路径=true
  [MC全局代理/中继] MCPX 握手成功：sessionId=12345, 传输层=KCP, 分片=32768, 心跳=15s, 压缩字典=1, UDP=true, 低带宽=false, 可用传输层掩码=0x07
  [MC全局代理/中继] 目标服务器 xxx.xxx.xxx.xxx:25565 已通过中继打通，开始代理传输
  ```
- 按 F3 观察网络延迟，应显著优于直连
- 日志中会显示传输层切换：`传输层切换：TCP -> KCP (RTT优化)`

---

## 七、配置文件示例 (`.minecraft/config/mcglobalproxy.json`)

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

### 必改项

| 字段 | 说明 |
|------|------|
| `relayAuthToken` | **必须与服务端启动参数 `-t` 完全一致**，否则握手被拒 |
| `socksHost` / `socksPort` | 指向你的 SOCKS5 入站（v2rayN 默认 `127.0.0.1:7890`） |

---

## 八、常见问题排查

| 现象 | 排查方向 |
|------|----------|
| 握手失败 "鉴权令牌错误" | 检查模组 `relayAuthToken` 与服务端 `-t` 是否**完全一致**（含大小写、空格） |
| 连接超时 / 握手无响应 | 1. 确认 v2rayN/clash SOCKS5 入站端口 7890 开启<br>2. 确认服务端 25580 端口防火墙放行<br>3. 检查服务端日志是否有 "TCP 监听" 启动信息 |
| 进服后延迟高 / 丢包 | 1. 确认服务端开启了 KCP/QUIC（`-kcp`/`-quic` 参数）<br>2. 开启 `-v` 观察传输层切换日志<br>3. 开启 `lowBandwidthMode` 强制差分编码 |
| UDP 不通（语音/广播不工作） | 1. 确认模组 `udpEnabled=true`、服务端 `-udp=true`<br>2. 检查服务端 UDP 端口是否被防火墙拦截<br>3. NAT 类型严格时可能需要 STUN/TURN 辅助（暂不支持） |
| 游戏崩溃 / 模组报错 | 1. 查看 `.minecraft/logs/latest.log` 完整堆栈<br>2. 确认 Forge 版本 47.3.0、Minecraft 1.20.1<br>3. 尝试删除配置文件重新生成 |

---

## 九、原理深度解析（可选阅读）

### MCPX v2.1 帧格式
```
+--------+--------+--------+----------------+--------+------------+------------------+
| magic  | ver=2  | type   | payloadLen(4B) | flags  | seq(4B,可选) | payload (0~1MiB) |
| 4 字节 | 1 字节 | 1 字节 | 4 字节         | 1 字节 | (FRAG/DELTA) |                  |
+--------+--------+--------+----------------+--------+------------+------------------+
flags 位定义：
  bit0: COMPRESSED      (zstd 压缩)
  bit1: HIGH_PRIORITY   (心跳/握手/控制帧优先)
  bit2: UDP_FRAME       (UDP 数据包)
  bit3: DELTA_ENCODED   (差分编码，默认开启)
  bit4: FRAGMENTED      (大帧分片)
  bit5: ENCRYPTED       (QUIC 内建或外层 TLS)
  bit6: TRANSPORT_SWITCH(传输层切换指示)
  bit7: MULTI_PATH      (多路径并发标记)
```

### 多传输层评分算法
```
Score = RTT * 100 + LossPct * 500 + (1000000 / (Bandwidth + 1)) * 10 + Jitter * 5
```
- 评分越低越好
- RTT 权重最高（100），丢包次之（500/百分比），带宽和抖动辅助
- 切换条件：备用传输层评分 < 主传输层评分 * 0.8（至少好 20%）且冷却期 5 秒已过

### 差分编码原理
```
delta[i] = current[i] XOR previous[i]  (i < min(len(current), len(previous)))
```
- XOR 差分可逆、计算极快、对相似数据压缩率极高
- 差分载荷格式：[1B 有效长度][差分字节...][剩余尾部原始字节]
- 仅当差分体积 < 原始/压缩体积时使用

---

## 十、致谢与许可

- Forge / Mojang 映射
- `kcp-go` / `quic-go` / `zstd`（可选依赖）
- 所有贡献者

**License: MIT** — 随意使用、修改、分发。请保留版权声明。
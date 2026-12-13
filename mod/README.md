# MC 全局网络代理模组（Forge 1.20.1）

把 Minecraft 客户端的**所有**网络流量经由 **SOCKS5 → mcproxy-relay → 真实服务器** 中转，
用于绕过直连不佳的网络路径。

> **实现状态（请先读这段，避免预期错位）**
>
> | 能力 | 状态 |
> |---|---|
> | 全局代理（所有 `Connection.connect` 走 SOCKS5） | ✅ 已实现 |
> | 多人游戏界面「代理设置」按钮 | ✅ 已实现（事件注入，非 Mixin） |
> | 逐服务器绕过 / 排除名单 | ✅ 已实现 |
> | MCPX v2 握手 / 心跳 / 分片 / OPEN | ✅ 已实现 |
> | raw DEFLATE 压缩 | ✅ 已实现（**不是 zstd**） |
> | UDP 转发 | ⚠️ 协议与代码就位，实际链路未做端到端验证 |
> | KCP / QUIC 传输层 | ❌ **未实现**。服务端传 `-kcp/-quic` 会直接报错退出 |
> | 差分编码 | ❌ **已移除**（原实现数学上永不生效，且解码端无基准） |
> | 多路径并发 / RTT 动态切换 | ❌ **未实现**（只有 TCP 一种传输层，无路径可切） |
>
> 历史版本的文档曾宣称「TCP/KCP/QUIC 三层并发」「zstd level 22」「差分编码默认开启」，
> 这些**在代码里都不存在**。本版本按实际实现描述。

---

## 一、总体架构

```
MC 客户端（本模组）
   │
   │  Connection.connect 被改道
   ▼
SOCKS5 代理（v2rayN / clash，默认 127.0.0.1:7890）
   │
   │  SOCKS5 CONNECT relayHost:relayPort
   ▼
mcproxy-relay（默认 :25580，MCPX v2 协议）
   │
   │  MCPX OPEN 帧携带真实目标地址
   ▼
真实 MC 服务器
```

**关键点**：真实 MC 服务器地址通过 MCPX `OPEN` 帧在隧道内传递，
所以 SOCKS5 的 `CONNECT` 目标是**中转服务器**，不是 MC 服务器本身。

---

## 二、配置

首次启动会在 `.minecraft/config/mcglobalproxy.json` 生成默认配置：

| 字段 | 默认值 | 说明 |
|---|---|---|
| `globalEnabled` | `true` | 全局开关。关掉后所有连接直连，只做流量统计 |
| `socksHost` | `127.0.0.1` | SOCKS5 代理地址 |
| `socksPort` | `7890` | SOCKS5 代理端口（v2rayN / clash 默认） |
| `socksUsername` | `""` | SOCKS5 用户名（空=匿名） |
| `socksPassword` | `""` | SOCKS5 密码 |
| `relayHost` | `127.0.0.1` | **中转服务器地址**（SOCKS5 CONNECT 的目标） |
| `relayPort` | `25580` | 中转服务器端口（对应 relay 的 `-p`） |
| `relayAuthToken` | `change-me` | 鉴权令牌，**必须与服务端 `-t` 完全一致** |
| `chunkSizeBytes` | `32768` | 分片大小（握手时取两端最小值） |
| `heartbeatIntervalSeconds` | `15` | 心跳间隔（秒） |
| `compressionEnabled` | `true` | 压缩开关（raw DEFLATE） |
| `udpEnabled` | `true` | UDP 转发开关 |
| `lowBandwidthMode` | `false` | 低带宽模式（心跳间隔翻倍） |
| `serverBypass` | `{}` | 逐服务器绕过（GUI 勾选） |
| `excludeHosts` | `[]` | 排除名单（这些主机直连） |

> `multiPathEnabled` / `transportPreference` 字段仍在配置里，但**当前无实际效果**——
> 只有 TCP 一种传输层。保留是为了将来实现时不必改配置格式。

---

## 三、GUI

多人游戏界面左下角会出现「代理设置 [已开启/已关闭]」按钮，点击打开设置页。

入口由 `gui/ClientGuiEvents.java` 通过 Forge 的 `ScreenEvent.Init.Post` 事件注入，
**不使用 Mixin**——这样零版本映射风险。

---

## 四、代码结构

| 文件 | 职责 |
|---|---|
| `mixin/ConnectionMixin.java` | 三个注入点：装配 pipeline（`configureSerialization` RETURN）、捕获出站/入站包 |
| `proxy/ProxyPipelineInstaller.java` | 按正确顺序装配 Netty pipeline |
| `proxy/Socks5ConnectHandler.java` | SOCKS5 握手状态机；`connect()` 里回填真实目标并改写为连代理 |
| `proxy/RelayClientHandler.java` | MCPX v2 客户端：握手状态机、心跳、分片、压缩、UDP |
| `proxy/RelayFrameDecoder/Encoder.java` | MCPX 帧编解码（11/15 字节头） |
| `proxy/RelayProtocol.java` | 协议常量（版本、帧类型、标志位） |
| `gui/ClientGuiEvents.java` | 事件注入「代理设置」入口按钮 |
| `gui/ProxyConfigScreen.java` | 设置界面 |
| `gui/ServerBypassScreen.java` | 逐服务器绕过管理 |
| `config/ProxyConfig.java` | 配置读写与校验 |
| `capture/PacketCapture.java` | 数据包统计（不改变数据） |
| `capture/TrafficCounterHandler.java` | 字节级流量统计 |

---

## 五、MCPX v2 协议（模组侧实现）

### 帧格式

```
magic(4) "MCPX" | ver(1)=2 | type(1) | payloadLen(4) | flags(1) [| seq(4)] | payload
```

`seq` 仅在 `flags` 含 `FRAGMENTED(0x10)` 或 `DELTA_ENCODED(0x08)` 时存在。
基础头 11 字节，带 seq 时 15 字节。

### 握手状态机

```
客户端                                   服务端
  │ ── HANDSHAKE(1) ─────────────────────▶ │   payload 固定 10 字节头 + token
  │ ◀──────────────────── HANDSHAKE_OK(2) ─│   payload 固定 21 字节
  │ ── OPEN(10) ─────────────────────────▶ │   携带真实目标 host:port
  │ ◀────────────────────── OPEN_OK(11) ── │
  │ ── DATA(20) ... ─────────────────────▶ │  隧道就绪
```

**这是最容易写错的地方**：历史版本漏了 `HANDSHAKE_OK` 分支，还把 `OPEN` 当作握手确认，
导致握手永久卡死。任何改动都必须保持这个顺序。

### 握手 payload 布局（10 字节固定头）

```
[0]   ver = 2
[1]   transportPref
[2..5] chunkSize (4B, Big-Endian)
[6]   features   bit0=压缩 bit1=UDP bit2=低带宽 bit3=多路径
[7]   reserved = 0
[8..9] tokenLen (2B, Big-Endian)
[10..] token
```

### HANDSHAKE_OK payload 布局（21 字节）

```
[0..7]   sessionId (8B)
[8]      transportType
[9..12]  chunkSize (4B)
[13..16] heartbeat (4B)
[17]     flags   bit0=压缩可用 bit1=UDP可用
[18..19] dictId (2B, 本版本恒 0)
[20]     transportMask (bit0=TCP)
```

### 压缩

两端统一 **raw DEFLATE**（无 zlib 头）：

- Java: `new Deflater(level, /* nowrap = */ true)` / `new Inflater(/* nowrap = */ true)`
- Go: `compress/flate`

若任一端用默认 `Deflater`（带 `78 9C` 头）则**互不兼容**。改动压缩实现必须同时改两端。

---

## 六、构建

```bash
cd mod
gradle build            # 需要 JDK 17
```

产物：`mod/build/libs/mc-global-proxy-<version>.jar`

> 仓库**不提交** `gradle/wrapper/gradle-wrapper.jar`。CI 用 `gradle/actions/setup-gradle`
> 直接提供 Gradle，本地构建请自备 gradle 命令。

指定版本号：

```bash
gradle build -Pmod_version=2.1.4
```

---

## 七、注入点说明（修改前必读）

`ConnectionMixin` 有三个注入点，每一个的**时机**都经过刻意选择：

### 1. `configureSerialization(ChannelPipeline, PacketFlow)` @ RETURN

装配代理 pipeline。

- **为什么不是 `Connection.connect` 的 HEAD**：那里 `connection.channel` 必然为 `null`
  （channel 正是 `connect` 内部由 `Bootstrap` 赋值的），代理永远不会安装。
- **为什么不是 HEAD 而是 RETURN**：`splitter` 等 MC 原生 handler 是在该方法**方法体内**
  添加的，HEAD 处 pipeline 为空，`addBefore("splitter")` 会抛 `NoSuchElementException`。
- **为什么不用 ThreadLocal 传 target**：`initChannel` 在 Netty event loop 线程执行，
  而 `connect()` 在调用方线程，ThreadLocal **跨线程读不到值**。
  真实目标地址由 `Socks5ConnectHandler.connect(remoteAddress)` 直接拿到。

### 2. `sendPacket(Packet, PacketSendListener)` @ HEAD

捕获全部出站包。1.20.1 该方法**就是 2 参数**；3 参数的 `boolean flush` 重载是 1.20.2 才有的。

### 3. `channelRead0(ChannelHandlerContext, Packet)` @ HEAD

捕获全部入站包（含 bundle）。

---

## 八、pipeline 装配顺序

Netty 方向约定：**head 靠 Socket，tail 靠 MC 业务**。

目标顺序（从 Socket 到 MC）：

```
head → TrafficCounterHandler → Socks5ConnectHandler
     → RelayFrameDecoder → RelayFrameEncoder → RelayClientHandler
     → splitter → (MC 原生 handlers) → tail
```

装配用 `addBefore("splitter")` **正序**插入；找不到 `splitter` 时回退**逆序** `addFirst`。
两者都得到上述顺序。

> 历史 bug：原实现连续 5 次 `addFirst` 按正序书写，结果 pipeline 完全颠倒，
> SOCKS5 握手帧被当成 MCPX 数据帧封装，隧道永远建不起来。

---

## 九、日志对照

正常连接时你会看到（这是**修复后**的真实格式）：

```
[MC全局代理/SOCKS5] SOCKS5 握手开始：代理 127.0.0.1:7890 -> 中转服务器 1.2.3.4:25580 -> 目标 mc.example.com:25565
[MC全局代理/SOCKS5] SOCKS5 隧道建立成功，MCPX 协议将在隧道内传输至 mc.example.com:25565
[MC 全局代理/中继] MCPX v2.1 握手已发送：传输偏好=0, 分片=32768, 压缩=true, UDP=true, 低带宽=false, 多路径=true
[MC 全局代理/中继] MCPX 握手成功：sessionId=12345, 传输层=TCP, 分片=32768, 心跳=15s, 压缩=true, UDP=true, 传输掩码=0x1
[MC 全局代理/中继] 已发送 OPEN：目标 203.0.113.10:25565
[MC 全局代理/中继] 目标已打通，MCPX 隧道就绪 (sessionId=12345)
```

若看到 `未找到 'splitter' handler，回退为逆序 addFirst 装配`，说明有其它模组改了 pipeline，
功能仍可用但建议反馈。

---

## 十、常见问题

| 现象 | 排查 |
|---|---|
| 客户端启动即崩 | 检查 `mcglobalproxy.mixins.json` 里的类是否都存在。历史版本声明了不存在的 `MultiplayerScreenMixin`，`required:true` 下必崩 |
| 设置界面只有背景没有控件 | `ProxyConfigScreen.render()` 必须调 `super.render(...)`，否则子控件不绘制 |
| 勾选框点了没反应 | `Checkbox.onPress()` 重写里必须调 `super.onPress()`，否则 `selected` 不翻转 |
| 握手卡住不往下走 | 确认客户端实现了 `HANDSHAKE_OK` 分支；把 `OPEN` 当握手确认会死锁 |
| 鉴权失败令牌对不上 | 两端握手 payload 偏移必须一致（见第五节）。历史 Go 端三处偏移全错，导致 token 恒为空 |
| 连上了但数据损坏 | 先关压缩（`compressionEnabled=false` + 服务端 `-compress=false`）二分定位 |
| 完全没走代理 | 看日志有无「SOCKS5 握手开始」。没有说明 pipeline 没装上，检查注入点 1 |

---

## 十一、已知限制

- **只有 TCP 传输层**。KCP/QUIC 未实现，服务端传对应参数会 fail-fast。
- **压缩是 DEFLATE 不是 zstd**。对外文档已更正。
- **差分编码已移除**，不要期待省带宽效果。
- **多路径并发未实现**，`multiPathEnabled` 字段当前无效果。
- **UDP 转发未经端到端验证**，协议与代码就位但未在真实场景跑通。
- **无单元测试**。模组侧缺少可离线运行的测试环境，验证依赖 CI 编译 + 真机启动。

---

## 十二、许可

MIT

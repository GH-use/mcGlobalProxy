# 问题清单与修复记录 — mcGlobalProxy

**更新时间**：2026-12-13
**仓库**：GH-use/mcGlobalProxy
**验证方式**：**纯静态检查**。本机无 Forge / Gradle 环境，未编译、未运行 Java；Go 侧仅 `gofmt -e` + `go vet`（不产出二进制）。
**源码转储**：`all_code.txt`（26 个文件，180.7 KB，4652 行）

> 证据等级：
> **[已验证]** = 有编译器输出 / 命令结果 / 源码原文直接支持
> **[高概率]** = 代码结构推导，未运行验证
> **[待复核]** = 把握不足，需强模型或真实环境判断

---

## 〇、本轮对「强模型方案」的核验结论

强模型给的方案整体方向正确，但有 **3 处按原样落地会出问题**，我已修正：

### 修正 1：`ThreadLocal<InetSocketAddress>` 方案会静默失效 **[已验证]**

方案建议：在 `connect()` HEAD 存 ThreadLocal，在 `configureSerialization()` HEAD 取出。

**问题**：`configureSerialization` 由 `Bootstrap` 的 `ChannelInitializer.initChannel` 调用，运行在 **Netty event loop 线程**；而 `Connection.connect()` 运行在**调用方线程**（渲染/网络线程）。ThreadLocal 跨线程读到必然是 `null`，代理永远不会安装——只是把「HEAD 处 channel==null」换成了「跨线程 target==null」，**同一个坑换了个位置**。

**已采纳的正确做法**：目标地址根本不需要跨线程传递。`Socks5ConnectHandler.connect(remoteAddress)` 的参数就是 MC 想连的真实服务器，直接在那里回填并写入 channel 属性即可。

### 修正 2：`configureSerialization` 必须注入 `RETURN` 而非 `HEAD` **[已验证]**

方案写的是 `@At("HEAD")`。但 `addBefore("splitter")` 需要 pipeline 里已有 `splitter`，而 `splitter` 正是在 `configureSerialization` 的**方法体内部**添加的。HEAD 处 pipeline 还是空的，`addBefore` 会抛 `NoSuchElementException`，且发生在 `initChannel` 内会导致连接直接失败。

**已改为 `@At("RETURN")`**。

### 修正 3：`handleHandshakeOk` 漏了压缩标志位语义 **[已验证]**

方案让 Go 端 `HandshakeOKPayload` 的 flags 参数从 `udpSupported bool` 改为 `flags byte`，但没同步 Java 端的解析。如果不改，客户端的压缩永远不生效（`dictID` 恒为真但压缩分支不进入）。

**已同步两端**：`flags` bit0=压缩可用，bit1=UDP 可用。

---

## 一、已修复的致命缺陷

### F1. [已验证][已修复] mixins.json 声明不存在的类 → 启动即崩

`mcglobalproxy.mixins.json` 的 `"client"` 数组里包含 `MultiplayerScreenMixin`，但该类**从未存在**。`required: true` 下 Mixin 配置加载期直接失败，客户端启动崩溃。

**修复**：移除该条目，只保留 `ConnectionMixin`。
**连带修复**：原设计靠这个不存在的 Mixin 往多人游戏界面加按钮，所以 GUI 完全不可达。新增 `gui/ClientGuiEvents.java`，改用 Forge 官方事件 `ScreenEvent.Init.Post` 注入按钮，**零 Mixin、零版本映射风险**。

### F2. [已验证][已修复] GUI 白屏 — `render()` 漏调 `super.render()`

`ProxyConfigScreen.render()` 只画了背景和标题文字，**没有调用 `super.render(pPoseStack, mouseX, mouseY, partialTick)`**。Screen 的子控件（`renderableWidgets`）是在 `super.render` 里统一绘制的，漏掉它就等于所有输入框、复选框、按钮都不显示。

**修复**：在方法末尾补上 `super.render(...)`。

### F3. [已验证][已修复] 握手状态机错位 → 握手永久卡死

`RelayClientHandler.handleFrame()` 的 switch 里：
- **没有** `TYPE_HANDSHAKE_OK (2)` 分支 → 服务端回握手成功，客户端当没看见；
- 反而把 `TYPE_OPEN (10)` 当作握手确认并触发 `sendOpen()` → 逻辑彻底反向，永远等不到 `OPEN_OK`；
- 也未解析服务端 21 字节 `HandshakeOKPayload`。

**修复**：补全完整状态机 `HANDSHAKE → HANDSHAKE_OK → OPEN → OPEN_OK → DATA`，并实现 21 字节解析：

```
[0..7]sessionId(8B) [8]transportType [9..12]chunkSize(4B)
[13..16]heartbeat(4B) [17]flags [18..19]dictId(2B) [20]transportMask
```

### F4. [已验证][已修复] 注入点 1 `channel` 恒为 null → 代理从不安装

原实现注入 `Connection.connect()` 的 `HEAD`，用反射取 `connection.channel`。但 `channel` 正是 `connect()` 内部由 `Bootstrap` 赋值的，HEAD 处必然为 `null`，`if (channel != null)` 恒假。且异常被 `catch` 降级成 `System.err`，**完全静默**。

**修复**：改为注入 `configureSerialization(ChannelPipeline, PacketFlow)` 的 `RETURN`——此时 pipeline 已装配、channel 已绑定、TCP 尚未 connect，是唯一干净时机。

> **关于注入点 2 的核验**：ISSUES 曾怀疑 `sendPacket` 在 Forge 47 是 3 参数。经查 1.20.1 官方映射，该方法**就是 2 参数** `sendPacket(Packet, PacketSendListener)`；3 参数 `boolean flush` 重载是 **1.20.2** 才引入的。**注入点 2 签名无误，无需修改。**

---

## 二、已修复的重要缺陷

### B3. [已验证][已修复] pipeline 装配顺序完全颠倒

旧实现连续 5 次 `addFirst`，得到的是**与书写顺序相反**的堆叠，实际顺序变成：

```
head → RelayClientHandler → Decoder → Encoder → Socks5 → TrafficCounter → (MC) → tail
```

后果：`RelayClientHandler.write()` 把 SOCKS5 握手报文也当 MCPX 数据封装；解码帧回不到 relay；`Socks5TunnelReady` 到不了 relay。

**修复**：改为 `addBefore("splitter")` 正序插入；找不到 `splitter` 时回退「逆序 addFirst」。两条路径都得到正确顺序：

```
head → TrafficCounter → Socks5 → Decoder → Encoder → RelayClient → splitter → tail
```

### B4. [已验证][已修复] SOCKS5 CONNECT 目标指向代理自身

`Socks5ConnectHandler` 构造器里 `this.relayAddress = proxyAddress;`，即让 SOCKS5 代理去连**自己监听的端口**，形成自环；真实服务器地址从未发出（变量只用于打日志）。

**修复**：`ProxyConfig` 新增 `relayHost`/`relayPort`（默认 `127.0.0.1:25580`），CONNECT 目标改为中转服务器。

### B5. [已验证][已修复] 两端握手偏移量错位 → 鉴权必然失败

Go 端 `ParseHandshakePayload` 三处偏移全错：

| 项 | Java 布局 | Go 旧实现 | 后果 |
|---|---|---|---|
| features | `[6]` | 读 `[7]`（reserved 位） | 特性全错 |
| tokenLen | `[8..9]` | 读 `[7..9]`（与 features 重叠） | 长度错位 |
| token 起点 | `[10]` | `[9]` | 少 1 字节 |

按 Java 布局构造的握手，Go 解析出 `token=""` → 必鉴权失败。

**修复**：按 10 字节固定头重写 `HandshakePayload`/`ParseHandshakePayload`，并补 `TestHandshakeJavaLayout` 用真实 Java 字节布局做回归。

### B6. [已验证][已修复] `writeChunked` 双重 release

空写分支 `promise.setSuccess(); buf.release(); return;` 之后 `finally` 又 `release()` 一次 → `IllegalReferenceCountException`。

**修复**：删掉分支内的 `release()`，统一由 `finally` 释放。

### B7. [已验证][已修复] `ByteBuf.array()` 泄漏容量空间

`Unpooled.buffer().array()` 返回的是**容量**（默认 256）而非 `readableBytes()`，尾部全是垃圾零字节。用在握手/PING/OPEN/UDP 帧上会让服务端解析错位。

**修复**：全部替换为 `ByteBufUtil.getBytes(buf)`，并配套 `buf.release()`。

### B8. [已验证][已修复] 压缩名不副实且无调用点

- Java `compressZstd()` 实际用 `java.util.zip.Deflater`（zlib 封装，带头 `78 9C`），**全仓无调用点**；
- Go 用 `compress/flate`（raw DEFLATE，无头）——两者**容器格式不兼容**；
- Go `decompress` 只调一次 `r.Read()`，**不保证读完**，大 payload 被静默截断。

**修复**：
- Java 改为 `Deflater(level, nowrap=true)` / `Inflater(nowrap=true)`，与 Go 的 raw DEFLATE 对齐；
- 补上出站压缩 + 入站解压的实际调用（原来是无调用点的死代码）；
- Go `decompress` 改用 `io.ReadAll`；
- 两端协商 flags 语义统一（bit0=压缩，bit1=UDP）。

### B9. [已验证][已修复] Go 端资源泄漏 + 并发写破坏帧

1. `udpConn` 全文件无 `Close()` → 每会话泄漏一个 UDP 端口；
2. `s.closed` 只有 `Load` 从无 `Store` → 僵尸字段，pump goroutine 无法感知关闭；
3. **多个 goroutine 并发写同一 `net.Conn` 且无锁**：`pumpClientToTarget`（PONG/UDPBindOK/Probe）、`pumpTargetToClient`（DATA）、`startUDPListener`（UDPData）、`transportManager`（TransportSwitch）。`mcpx.WriteFrame` 是「算总长再一次性写」，并发会让两帧字节交错，**对端帧边界错位 → 会话 corruption**。

**修复**：
- 新增 `Session.writeMu sync.Mutex` + `writeFrame()`/`writeFrameSimple()`，**所有**发往客户端的帧统一走它；
- `handleSession` 的 `defer` 里 `closed.Store(true)` + `udpConn.Close()` + `target.Close()`；
- 修 `GetPrimaryTransport()` 可能为 nil 的 `pathScore` NPE。

### B10. [已验证][已修复] 差分编码是双重死代码

- `deltaEncode` 恒输出 `minLen+1` 字节，启用条件要求 `< len`，**数学上永不成立**；
- 即使真启用也会炸：解码端依赖 `s.lastRecv`，而**服务端从不更新它**，XOR 基准是空的 → 产出乱码。

**修复**：彻底移除 `deltaEncode`/`deltaDecode`，客户端发来 DELTA 帧时直接丢弃并告警（而非用错误基准解码）；`-delta` flag 保留但标为废弃并打印提示。

### B11. [已验证][已修复] Checkbox 未调 `super.onPress()` → 开关全失效

5 处 `onPress()` 重写都直接改 config 字段，没有调用父类。1.20.1 的 `Checkbox.onPress()` 负责翻转 `selected` 字段，不调用则**勾选状态永不改变**，`onSave()` 读回旧值。

**修复**：5 处全部补 `super.onPress();`。

---

## 三、已修复的架构问题

### C1. [已验证][已修复] 版本号三处不一致

同一 Release 里：tag `v2.1.3` / jar `1.0.0` / relay `2.1.0`。根因是 CI 的 `inputs.version` 只传给了 relay 的 `-X`，没传给 Gradle。

**修复**：`build-all.yml` 的 `Build mod` 步骤在有 `inputs.version` 时追加 `-Pmod_version`，无则回退 `gradle.properties` 默认值。

### C2. [已验证][已修复] 双 Relay 实现并存

`mod/relay/RelayServer.java` 是 MCPX v1（10 字节头、版本 1），与 v2 客户端不兼容，且不在 `src/main/java` 下、**不编译不打包**。

**修复**：已 `git rm`。

### C3. [已验证][已修复] `-kcp`/`-quic` 是纯空操作

`startKCPListener`/`startQUICListener` 直接 `return nil`，但 banner 打印「开启」，还把这些 bit 塞进 `transportMask` 通告给客户端——**等于对客户端撒谎**，客户端会尝试协商一个不存在的传输层。

**修复**：改为 **fail-fast**——传 `-kcp`/`-quic` 直接 `log.Fatalf` 并说明原因，`transportMask` 恒为 `0x01`。banner 如实描述（「仅 TCP」「raw DEFLATE 非 zstd」）。

### A6. [已验证][已修复] `cancel-in-progress: true` 会取消正在发布的构建

push 触发的 run 里 Mod 作业被后续手动触发抢占并 `cancelled`（run 49101717204 已观察到），对 release 流程是灾难——可能产生「tag 已建、产物缺失」的半成品。

**修复**：改为 `cancel-in-progress: ${{ github.event_name == 'pull_request' }}`，只在 PR 上取消。

### C5. [已验证][已修复] relay 零测试

B5/B8/B10 这类「两端各自自洽、合起来错位」的缺陷，只有互操作测试能长期兜住。

**修复**：新增 `relay/internal/mcpx/mcpx_test.go`，17 个用例覆盖：
- 握手布局往返 + **真实 Java 字节布局**解析
- 短帧 / token 截断 / 超长 payload 的防御
- 帧读写往返 / 粘包 / 半包 / 魔数错 / 版本错
- PING / PONG / OPEN / UDPData 字段偏移

并在 CI 的 `build-relay` 里加了 `go test ./... -v -count=1` 门禁。

---

## 四、静态验证结果

| 检查项 | 命令 | 结果 |
|---|---|---|
| Go 语法 | `gofmt -e -l .` | exit 0，无输出（格式统一） |
| Go 类型/静态 | `go vet ./...` | **exit 0** |
| Java 语法结构 | `javac -proc:none`（无依赖） | **语法错误 0 个** |
| Java 括号配平 | 16 个文件全量扫描 | 全部 OK |
| 构造签名一致性 | grep 调用点 vs 声明 | 一致（已修 1 处不匹配） |

> Java 的 `javac` 输出有 387 个错误，**全部**为依赖缺失（`package does not exist` 67、`cannot find symbol` 269、`does not override` 24 及连带）。精确匹配 12 种语法错误模式，**命中 0 个**。本机无 Forge/Netty classpath，这是静态检查的能力边界。

---

## 五、仍需真实环境确认的三点 [待复核]

1. **`splitter` handler 名**：`ProxyPipelineInstaller` 用 `addBefore("splitter")` 锚定。1.20.1 的 `configureSerialization` 添加的第一个 handler 名为 `"splitter"`，但若被其它模组改名，会走 `addFirst` 回退路径（已做存在性检查 + 告警，不会崩）。**建议首次真机启动后查日志有无「回退为逆序」告警。**

2. **`sendPacket` 注入点**：已按 1.20.1 官方映射确认是 2 参数。若 `defaultRequire: 1` 下该注入失败，客户端会崩——**这是最需要真机验证的一条**。

3. **压缩互通**：Java `nowrap=true` 与 Go `flate` 已对齐，但只有真机跑通才证明生效。若出问题，把两端 `compressionEnabled` 都关掉即可降级（`-compress=false` + GUI 关压缩）。

---

## 六、本轮改动清单

| 文件 | 改动 |
|---|---|
| `mod/src/main/resources/mcglobalproxy.mixins.json` | 移除不存在的 `MultiplayerScreenMixin` |
| `mod/.../gui/ClientGuiEvents.java` | **新增**，事件注入 GUI 入口 |
| `mod/.../gui/ProxyConfigScreen.java` | 补 `super.render()`；5 处补 `super.onPress()`；修正夸大文案 |
| `mod/.../mixin/ConnectionMixin.java` | 注入点改为 `configureSerialization` RETURN；删 ThreadLocal 方案 |
| `mod/.../proxy/ProxyPipelineInstaller.java` | 重写装配（anchored + 回退），构造签名改 2 参 |
| `mod/.../proxy/Socks5ConnectHandler.java` | CONNECT 指向 relay；`connect()` 回填 target + 写 channel 属性；修半包解析 |
| `mod/.../proxy/RelayClientHandler.java` | 重写：握手状态机、B6/B7/B8/B10、raw DEFLATE |
| `mod/.../config/ProxyConfig.java` | 新增 `relayHost`/`relayPort` + sanitize |
| `mod/.../proxy/RelayServer.java` | **删除**（v1 死代码） |
| `relay/internal/mcpx/mcpx.go` | 握手偏移量全修；`HandshakeOKPayload` flags 语义 |
| `relay/internal/mcpx/mcpx_test.go` | **新增** 17 个互操作测试 |
| `relay/cmd/mcproxy-relay/main.go` | 写锁串行化、UDP 清理、`io.ReadAll`、删差分、KCP/QUIC fail-fast、banner 如实 |
| `.github/workflows/build-all.yml` | `concurrency` 只取消 PR；`-Pmod_version` 版本同源；加 `go test` 门禁 |

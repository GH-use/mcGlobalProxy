# 问题清单 — 供强模型复核

**生成时间**：2026-12-13
**仓库**：GH-use/mcGlobalProxy
**基线提交**：7086a74（`fix(ci): repair build pipeline and correct misleading docs`）
**验证运行**：Actions run [49101773409](https://github.com/GH-use/mcGlobalProxy/actions/runs/49101773409) — 全绿，已发布 Release v2.1.3
**源码转储**：`all_code.txt`（32 个文件，223 KB，已排除构建产物与 .git）

> 本清单区分三种证据等级：
> **[已验证]** = 有运行日志 / 命令输出 / 代码原文直接支持；
> **[高概率]** = 代码结构推导，未运行验证；
> **[待复核]** = 把握不足，请强模型重点判断。

---

## 第一部分：GitHub Actions 问题

### A1. [已验证][已修复] 失败真因是工作目录，不是源码

连续 6 次失败的根因：

```
10506ce / fac68ff 把 `cd mod && ./gradlew build`
改成了根目录执行 `./mod/gradlew build`
```

Gradle 8.5 启动后立即报：

```
Directory '/home/runner/work/mcGlobalProxy/mcGlobalProxy' does not contain a Gradle build.
```

**反证**（这条最重要）：`0a7359d` 的 mod 作业是 **success**，而

```
git diff 0a7359d..HEAD -- mod/src   →  空
```

即源码一字未改。**「Mod 代码编译不过」这个前提是错的**，来自二手推断而非日志。

修复：`defaults.run.working-directory: mod`。

> **给强模型的提示**：如果后续收到「某个 Java 编译错误」的报告，请先确认它是否真的出现在 CI 日志里。本项目历史上出现过「凭映射表推断 API 不存在」而实际能编译的情况（见 A5）。

### A2. [已验证][已修复] release 作业的 artifact 路径错位

`upload-artifact` 会剥掉路径的**最小公共祖先**。旧配置上传根目录下的 `mod/build/libs/x.jar`，下载后结构是 `artifacts/mod-jar/build/libs/x.jar`，但发布步骤写的是 `artifacts/mod/build/libs/*.jar`，必然 `no matches found`。

修复：显式做布局归一化（`Normalize layout` 步骤 + `find`），并加 `fail_on_unmatched_files: true` 让路径错时立刻失败而不是静默成功。

### A3. [已验证][已修复] JAR 名硬编码 + `${{ env.JAR }}` 时机错误

旧配置：

```yaml
echo "JAR=mod/build/libs/mc-global-proxy-1.0.0.jar" >> $GITHUB_ENV
echo "Found JAR: ${{ env.JAR }}"     # 此时 env.JAR 还没有值
```

两个问题：① 版本号硬编码，`mod_version` 一改就断；② `${{ }}` 在步骤开始前求值，写进 `$GITHUB_ENV` 的值**同一步骤内不可用**，日志永远打印空。

修复：改用 `id: jar` + `$GITHUB_OUTPUT`，运行时用 glob 探测并排除 `-sources/-javadoc/-dev`。

### A4. [已验证][已修复] `-X main.version` 静默失效

CI 传了 `-ldflags "-X main.version=${{ inputs.version }}"`，但 `version` 是 `main()` **内部**的局部变量：

```go
func main() {
    var (
        version = flag.Bool("version", false, ...)   // 局部
    )
```

`-X` 只能作用于包级符号。指向不存在的符号时**链接器不报错**，于是发布出来的二进制永远打印硬编码的 `v2.1.0`。

修复：包级 `var version = "2.1.0"` / `var buildTime = "unknown"`，局部 flag 改名 `showVersion` 消除遮蔽，横幅也改用变量。

> **残留问题见 C1**：虽然注入通道修好了，但 CI 传入的版本号仍然没有真正到达 jar 文件名。

### A5. [已验证][已修复] `gradle-wrapper.jar` 缺失是真实隐患，但不是本次失败主因

仓库只有 `gradle-wrapper.properties`，`.gitignore` 明确排除 `gradle/wrapper/gradle-wrapper.jar`。旧配置用 `curl` 从 `raw.githubusercontent.com` 拉 jar —— 这有两个问题：

- 该 URL 指向的是 **gradle 仓库自身的 wrapper**，不是发行版产物，可靠性无保证；
- 一旦 404 或版本与 `gradle-wrapper.properties`（8.5）不匹配，直接 `CouldNotFindGradleWrapperMain`。

修复：改用 `gradle/actions/setup-gradle@v4` + `gradle-version: '8.5'`，彻底不依赖 wrapper jar。仓库不提交 jar 的做法保持不变（这是正确的）。

### A6. [高概率][已修复] `concurrency.cancel-in-progress` 会取消自己的构建

我加的分组策略导致 push 触发的 run 里 Mod 作业被杀（`cancelled`），因为随后的手动触发抢占了同一 group。

已观察到后果：run 49101717204 的 `Build Mod => cancelled`。

**待强模型决策**：对 release 流程，`cancel-in-progress: true` 并不合适（会杀掉正在发布的构建）。建议改为只在 PR 上取消，或去掉这一项。我保留了现状**未再改动**，按你的要求停止修复。

### A7. [待复核] 三平台 relay 产物偏大

`relay-windows-amd64` 约 2.3 MB（已 `-s -w -trimpath`）。纯标准库二进制通常 1.5–2 MB，此处偏大但可能有合理原因（大量字符串/日志文本）。非缺陷，仅记录。

---

## 第二部分：代码缺陷（**未修复，需强模型处理**）

> 以下全部是**静态阅读**结论。本机无 Forge/Gradle 环境，未编译、未运行任何 Java 代码。
> 按你的要求，我只做静态检查，请勿把我的判断当作已验证事实。

### B1. [已验证-代码原文] mixins.json 声明了不存在的类 → 游戏启动崩溃

`mod/src/main/resources/mcglobalproxy.mixins.json`：

```json
"required": true,
"injectors": { "defaultRequire": 1 },
"client": [ "ConnectionMixin", "MultiplayerScreenMixin" ]
```

`com.mcglobalproxy.mixin` 包下**只有 `ConnectionMixin.java`**，`MultiplayerScreenMixin` 不存在。

**注意**：这不影响编译（注解处理器不校验类是否存在于配置中），但 `required: true` 下 Mixin 在配置加载期就会失败，**客户端启动即崩**。

同时这也解释了另一个问题：全仓库无任何代码 `new ProxyConfigScreen(...)`，原设计显然由这个缺失的 Mixin 往多人游戏界面加按钮 → **GUI 完全不可达**。

### B2. [高概率] `ConnectionMixin` 三个注入点全部可疑

`mod/src/main/java/com/mcglobalproxy/mixin/ConnectionMixin.java`

**注入点 1（L49-52）静态 `connect`**：在 `@At("HEAD")` 用反射读 `channel` 字段。但 `Connection.channel` 正是在 `connect` 内部由 `Bootstrap` 的 `ChannelInitializer` 赋值的——**HEAD 处必然为 null**，`if (channel != null)` 恒假，代理从不安装。且异常被 `catch` 降级为 `System.err`，**完全静默**。

**注入点 2（L75-78）`sendPacket(Packet, PacketSendListener)`**：Forge 47 把该方法补丁成了**三参数** `sendPacket(Packet, PacketSendListener, boolean)`，另有 `doSendPacket(...)`。若为真，则此描述符在 Forge 编译产物中不存在 → refmap 生成失败 / 运行期注入失败，`defaultRequire: 1` 下直接崩。

**注入点 3（L88-91）`channelRead0`**：此签名在 1.20.1 存在，**看起来是对的**。

> **请强模型务必用真实 Forge 47.3.0 反编译字节码核实注入点 2**。这是本项目最关键的未决问题之一：它决定 mod 能否加载。

### B3. [已验证-代码原文] pipeline 装配顺序完全颠倒

`mod/src/main/java/com/mcglobalproxy/proxy/ProxyPipelineInstaller.java`，连续 5 次 `addFirst`：

```
L87: addFirst(Socks5ConnectHandler)
L91: addFirst(RelayFrameEncoder)
L92: addFirst(RelayFrameDecoder)
L95: addFirst(RelayClientHandler)
```

`addFirst` 是从头部插入，多次调用形成**与书写顺序相反**的堆叠。实际结果：

```
head → RelayClientHandler → RelayFrameDecoder → RelayFrameEncoder
     → Socks5ConnectHandler → TrafficCounterHandler → (MC handlers) → tail
```

派生后果（高概率）：`RelayClientHandler.write()` 会把 SOCKS5 握手报文也当成 MCPX 数据封装；解码后的帧朝 tail 走，回不到 relay；`Socks5TunnelReady` 事件到不了 relay。

修复方向：改 `addLast` 顺序装配，或用 `addBefore`/`addAfter` 相对锚点插入。

### B4. [已验证-代码原文] SOCKS5 CONNECT 目标是代理自己

`mod/src/main/java/com/mcglobalproxy/proxy/Socks5ConnectHandler.java`

```java
// L79: 简化：CONNECT 目标就是 proxyAddress（让 v2rayN 路由决定去向）
// L80: this.relayAddress = proxyAddress;
```

即让 SOCKS5 代理去连**代理监听端口本身**，真实 MC 服务器地址从未被发出（该变量只用于打日志）。注释自认是「简化」，但这是功能性问题而非简化。

### B5. [已验证-代码原文] 两端协议不兼容（最严重）

| 项 | Java 客户端 `RelayProtocol.java` | Go 服务端 `mcpx.go` |
|---|---|---|
| 版本 | 2 | 解析 `payload[0]` |
| 帧头 | 11 字节（含 flags） | 10 字节 |
| 握手 features 位置 | `[6]` | 读 `payload[7]` |
| tokenLen 位置 | `[8..9]` | 读 `payload[7..9]` |
| token 起点 | `[10]` | `[9]` |

专家报告实测：按 Java 布局构造的握手，Go 解析出 `token=""` → 必鉴权失败。

**另一套遗留**：`mod/relay/RelayServer.java` 是 MCPX **v1**（10 字节头、版本 1），与 v2 客户端不兼容；它位于 `src/main/java` 之外，**不参与编译也不打包**，属死代码。

> 这三方（v2 客户端 / Go v2 / Java v1）需要统一成一个 codec。这是重构级工作，不适合小补丁。

### B6. [高概率] `writeChunked` 双重 release

`RelayClientHandler.java` 空写分支 `buf.release()` 后 `finally` 又 `release()` 一次 → `IllegalReferenceCountException`。

### B7. [高概率] `ByteBuf.array()` 泄漏整个底层数组

握手/OPEN/UDP 帧用 `Unpooled.buffer().array()` 作为 payload，返回的是**容量（默认 256）**而非 `readableBytes()`，尾部带垃圾零字节 → 服务端解析错位。

### B8. [高概率] 压缩实现名不副实

- Java 侧 `compressZstd()` 用的是 `java.util.zip.Deflater`（zlib 封装），**全仓无调用点**；
- Go 侧用 `compress/flate`（raw DEFLATE），两者容器格式**不兼容**；
- 客户端 `handleFrame` 没有 `TYPE_HANDSHAKE_OK` 分支，`compressionDictId` 恒为 0，压缩分支永不进入。

**结论：`compressionEnabled` 这个功能实际不存在。** 文档已改为如实描述。

### B9. [高概率] Go 端资源泄漏与会话悬挂

- `startUDPListener` 的 `udpConn` 全文件**无 Close**（专家实测 4 会话残留 4 个 UDP 端口）；
- 无 `SetDeadline`，目标断开后不向客户端发 `TypeClose`，会话悬挂；
- `s.closed` 只有 `Load` 没有 `Store`，是僵尸字段；
- `maxSessions` 检查与自增之间存在 TOCTOU；
- 多个 goroutine 并发写同一 `net.Conn`，无锁。

### B10. [高概率] 差分编码是死代码

`deltaEncode` 恒输出 `len+1` 字节，启用条件要求 `< len`，**数学上永不成立**。且长度字段只有 1 字节，若真启用会截断 >255 的长度。

### B11. [待复核] GUI Checkbox 未调 `super.onPress()`

若 5 处 `onPress()` 重写都没有 `super.onPress()`，则 `selected` 状态永不翻转，`onSave()` 读回旧值 → 开关区整体失效。**请强模型确认 1.20.1 的 `Checkbox.onPress()` 实际语义**。

---

## 第三部分：需要强模型拍板的架构级问题

### C1. [已验证] 版本号三处不一致

- Git tag：`v2.1.3`
- jar 文件名 / `gradle.properties`：`mod_version=1.0.0` → 产出 `mc-global-proxy-1.0.0.jar`
- relay 默认版本：`version = "2.1.0"`

**同一个 Release 里装着三个不同版本号**。根因：CI 的 `inputs.version` 只传给了 relay 的 `-X`，没有传给 Gradle。

建议：CI 里用 `-Pmod_version=${{ inputs.version }}` 覆盖，并让 tag / jar / relay 三者同源。

### C2. [已验证] 双 Relay 实现并存

Go `relay/`（在用）与 Java `mod/relay/RelayServer.java`（v1 死代码，不编译不打包）。

建议：`git rm` 后者，或移到 `docs/legacy/` 并标注不兼容。我已确认它不在打包路径内，删除安全。

### C3. [已验证] `-tags kcp,quic` 是纯空操作

全仓库**没有任何生效的 `//go:build` 约束行**（`main.go` 里那两行是注释掉的片段）。实测带 tag 与不带 tag 的二进制**字节数完全相同**。

`-kcp`/`-quic` 只是把横幅里的「关闭」改成「开启」，实际 `startKCPListener` 返回 `nil`。

建议二选一：真正实现（拆 build-tag 文件 + 加 require + 加 go.sum），或彻底删掉这四个 flag。**不要停在「假装有」的中间态**——用户会以为有兜底。

### C4. [已验证] 文档曾系统性虚假宣传（已修）

旧文档宣称「TCP/KCP/QUIC 三传输层并发」「zstd level 22」「差分编码默认开启」，全部不实。且示例命令 `-kcp :12345` 是**错误语法**——`-kcp` 是 bool flag，后面的裸值让 Go 的 `flag` 解析器停止，**其后所有 flag 被静默丢弃**（实测 `-quic` 因此失效）。

已改写两个 README + 部署指南，改为按实际实现描述。

### C5. [已验证] `relay/` 下零测试

`*_test.go` 数量为 0。B5/B10/B8 这类「两端各自自洽、合起来错位」的缺陷，**只有互操作测试能长期兜住**。

建议最低限度补三个单测：握手字节布局、压缩往返、`ReadFrame`/`WriteFrame` 粘包半包。

---

## 附：本次已做的改动

| 文件 | 改动 |
|---|---|
| `.github/workflows/build-all.yml` | 重写：工作目录修复、artifact 布局归一化、runtime jar 探测、三平台 relay、SHA256SUMS、去 GOCACHE 覆盖 |
| `relay/cmd/mcproxy-relay/main.go` | 包级 version/buildTime；局部 flag 改名；删死 import；横幅用变量；gofmt |
| `relay/internal/mcpx/mcpx.go` | 仅 gofmt（`-w` 忽略空白后零改动） |
| `README.md` | 改为英文默认 |
| `README.zh-CN.md` | 中文版（替代旧 `README_zh.md`） |
| `docs/DEPLOYMENT.zh-CN.md` | 替代旧 `DEPLOYMENT_GUIDE.md` |
| `mod/README.md` / `relay/README.md` | 修正失效路径与虚假宣传 |
| `.gitignore` | 补 `.go-cache/`、`all_code.txt` |

**未做的事**（按要求停止）：未修 B1–B11 任何代码缺陷，未重构协议，未改 `mod_version`。

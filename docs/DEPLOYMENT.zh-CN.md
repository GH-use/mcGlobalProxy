# 部署指南

> 本文档面向实际部署场景，补充 README 中未展开的排障与安全细节。
>
> **实现状态（必读）**：当前服务端**仅实现 TCP 传输层**。`-kcp` / `-quic` 为布尔 flag 存根，`startKCPListener`/`startQUICListener` 直接返回 `nil`，`go.mod` 无第三方依赖。压缩使用标准库 `compress/flate`（DEFLATE），**不是 zstd**。差分编码为死代码。请以此为部署前提。

---

## 文件清单

| 文件 | 说明 |
|---|---|
| `mcproxy-relay-linux-amd64` | 中转服务端，Linux x86_64 |
| `mcproxy-relay-linux-arm64` | 中转服务端，Linux ARM64 |
| `mcproxy-relay-windows-amd64.exe` | 中转服务端，Windows x86_64 |
| `mc-global-proxy-*.jar` | Minecraft Forge 1.20.1 模组 |
| `SHA256SUMS.txt` | 产物校验和 |

## 架构

```
本地电脑                                          中转服务器
┌──────────────────────────────┐                  ┌──────────────────────────────┐
│ Minecraft + 模组             │                  │ mcproxy-relay:25580          │
│  └ SOCKS5 客户端 127.0.0.1   │ ── MCPX v2 ───▶  │  └ 连接真实服务器            │
│    :7890（v2rayN/clash）      │    经隧道传输     │                              │
└──────────────────────────────┘                  └──────────────┬───────────────┘
                                                                 ▼
                                                    ┌──────────────────────────────┐
                                                    │ 真实 Minecraft 服务器        │
                                                    └──────────────────────────────┘
```

两端都不需要配置 xray。客户端只需要一个可用的本地 SOCKS5 端点。

## 部署步骤

### 1. 中转服务器

```bash
# 上传二进制（或直接使用 GitHub Release 产物）
scp mcproxy-relay-linux-amd64 user@server:/opt/mcproxy/
ssh user@server
chmod +x /opt/mcproxy/mcproxy-relay-linux-amd64

# 运行
/opt/mcproxy/mcproxy-relay-linux-amd64 -p 25580 -t "你的强随机令牌"
```

首次运行若不带 `-t`，会自动生成 32 位随机令牌并打印，模组端填入同一个值。

> `-kcp` 与 `-quic` 是布尔 flag，且目前未实现。**不要**写成 `-kcp :12345` —— 布尔 flag 后的裸值会让 Go 的 `flag` 解析器停止，其后所有 flag 被静默丢弃。

### 2. 本地客户端

启动 v2rayN / clash 等 SOCKS5 客户端，确认监听 `127.0.0.1:7890`（v2rayN 默认端口）。模组只负责把流量交给它，不负责建立隧道。

### 3. 模组配置

编辑 `.minecraft/config/mcglobalproxy.json`：

```json
{
  "globalEnabled": true,
  "socksHost": "127.0.0.1",
  "socksPort": 7890,
  "relayAuthToken": "你的强随机令牌"
}
```

### 4. 逐服务器绕过（可选）

`serverBypass` 允许对特定服务器关闭代理：

```json
{
  "serverBypass": {
    "localhost:25565": true,
    "192.168.1.10:25565": true
  }
}
```

### 5. 验证连接

1. 服务端加 `-v` 启动，观察握手日志；
2. 客户端进入服务器，服务端应打印会话建立信息；
3. 若连接失败，先确认 SOCKS5 客户端本身可用（`curl --socks5 127.0.0.1:7890 https://example.com`）。

## 服务化（systemd）

```ini
[Unit]
Description=mcGlobalProxy Relay
After=network.target

[Service]
Type=simple
ExecStart=/opt/mcproxy/mcproxy-relay-linux-amd64 -p 25580 -t "你的强随机令牌" -v
Restart=always
RestartSec=5
User=nobody
NoNewPrivileges=true

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now mcproxy-relay
sudo journalctl -u mcproxy-relay -f
```

## 安全建议

| 项 | 建议 |
|---|---|
| 令牌 | 使用 32+ 字符随机串，不要使用弱口令；`-t` 留空时服务端会自动生成 |
| 防火墙 | 仅放行实际使用的 TCP 端口（默认 25580） |
| 运行用户 | 用非特权用户运行，配合 `NoNewPrivileges=true` |
| 传输加密 | 明文协议本身不加密，机密性依赖外层隧道（xray/TLS）；不要在公网裸奔 |
| 日志 | `-v` 会打印令牌前 4 位，注意日志访问权限 |

## 常见问题排查

| 现象 | 排查方向 |
|---|---|
| 进服卡在「正在连接」 | 1. 确认 SOCKS5 客户端在跑；2. 确认服务端可达；3. 服务端 `-v` 看是否收到握手 |
| 握手失败 / 鉴权失败 | 模组 `relayAuthToken` 与服务端 `-t` 必须完全一致 |
| 进服后延迟高 / 丢包 | 当前只有 TCP 可用，不存在传输层切换兜底；检查隧道质量与 MTU |
| 服务端启动即退出 | 端口被占用（`ss -lntp \| grep 25580`），或令牌校验参数错误 |
| 编译报找不到 wrapper | `gradle-wrapper.jar` 有意不入库，用 `gradle wrapper` 或在 CI 中由 setup-gradle 提供 |
| 压缩开启后数据损坏 | 已知问题：Go 用 raw DEFLATE，Java 用 zlib 封装，两者不兼容。请关闭 `compressionEnabled` |

## 进阶阅读

- [项目 README](../README.md) —— 架构、构建、CI
- [模组说明](../mod/README.md)
- [中转端说明](../relay/README.md)

## 一句话总结

客户端跑 SOCKS5，服务端跑一条命令；令牌两端对齐，其余交给隧道。

// ============================================================
// MC 全局网络代理 —— 独立中继服务端（MCPX 协议）
// ------------------------------------------------------------
// 部署在中转服务器上（纯 JDK 实现，零第三方依赖）：
//   编译：javac -encoding UTF-8 RelayServer.java
//   运行：java -Xms64m -Xmx256m RelayServer <监听端口> <鉴权令牌>
//   示例：java RelayServer 25580 my-secret-token
//
// 工作流程：
//   1. 接收模组客户端的 MCPX 连接，校验握手（版本 + 鉴权令牌）
//   2. 收到 OPEN 帧后，连接真实的 Minecraft 服务器
//   3. 双向转发 DATA 分片（按 TCP 有序流重组，完整还原字节流）
//   4. 应答 PING/PONG 心跳，支持 CLOSE 优雅关闭
//
// 性能特性：
//   - 每个客户端会话一个线程 + 每个目标连接一个线程（阻塞式，简单可靠）
//   - 分片直接透传不缓冲重组（背压由 TCP 滑动窗口自然处理，内存占用极低）
//   - TCP_NODELAY 降低转发延迟
// ============================================================

import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public class RelayServer {

    // ---------------- 协议常量（与模组端 RelayProtocol 保持一致） ----------------
    static final int MAGIC = 0x4D435058;   // "MCPX"
    static final byte VERSION = 1;
    static final int HEADER_LENGTH = 10;   // 4B magic + 1B ver + 1B type + 4B len
    static final int MAX_PAYLOAD = 1024 * 1024;

    static final byte TYPE_HANDSHAKE = 1;
    static final byte TYPE_HANDSHAKE_OK = 2;
    static final byte TYPE_HANDSHAKE_FAIL = 3;
    static final byte TYPE_OPEN = 10;
    static final byte TYPE_OPEN_OK = 11;
    static final byte TYPE_OPEN_FAIL = 12;
    static final byte TYPE_DATA = 20;
    static final byte TYPE_PING = 30;
    static final byte TYPE_PONG = 31;
    static final byte TYPE_CLOSE = 40;

    /** 启动参数指定的鉴权令牌 */
    static String authToken = "change-me";

    public static void main(String[] args) throws Exception {
        // 参数 1：监听端口；参数 2：鉴权令牌（均提供默认值）
        int port = args.length >= 1 ? Integer.parseInt(args[0]) : 25580;
        if (args.length >= 2) {
            authToken = args[1];
        }

        log("中继服务端启动，监听端口 " + port + "，鉴权令牌长度 " + authToken.length());
        try (ServerSocket server = new ServerSocket(port, 128, InetAddress.getByName("0.0.0.0"))) {
            server.setReuseAddress(true);
            // 主循环：接受模组客户端连接，每个连接一个会话线程
            while (true) {
                Socket client = server.accept();
                client.setTcpNoDelay(true); // 低延迟：禁用 Nagle
                new Thread(() -> handleClient(client), "mcpx-session-" + client.getRemoteSocketAddress()).start();
            }
        }
    }

    // ============================================================
    // 单个模组客户端会话：握手 -> OPEN -> 双向转发
    // ============================================================
    static void handleClient(Socket client) {
        Socket target = null;
        try {
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            // ---- 步骤 1：握手 ----
            Frame hs = readFrame(in);
            if (hs == null || hs.type != TYPE_HANDSHAKE) {
                log("客户端未发送握手帧，断开");
                client.close();
                return;
            }
            int ver = hs.payload[0] & 0xFF;
            int clientChunkSize = ((hs.payload[1] & 0xFF) << 24) | ((hs.payload[2] & 0xFF) << 16)
                    | ((hs.payload[3] & 0xFF) << 8) | (hs.payload[4] & 0xFF);
            int tokenLen = ((hs.payload[5] & 0xFF) << 8) | (hs.payload[6] & 0xFF);
            String token = new String(hs.payload, 7, tokenLen, StandardCharsets.UTF_8);

            if (ver != VERSION) {
                writeFrame(out, TYPE_HANDSHAKE_FAIL, "协议版本不符：客户端 " + ver + "，服务端 " + VERSION);
                client.close();
                return;
            }
            if (!authToken.isEmpty() && !authToken.equals(token)) {
                log("鉴权失败（令牌不匹配）");
                writeFrame(out, TYPE_HANDSHAKE_FAIL, "鉴权令牌错误");
                client.close();
                return;
            }
            writeFrame(out, TYPE_HANDSHAKE_OK, new byte[0]);
            log("握手成功（客户端分片 " + clientChunkSize + " 字节）");

            // ---- 步骤 2：打开目标 ----
            Frame open = readFrame(in);
            if (open == null || open.type != TYPE_OPEN) {
                log("客户端未发送 OPEN 帧，断开");
                client.close();
                return;
            }
            int hostLen = open.payload[0] & 0xFF;
            String host = new String(open.payload, 1, hostLen, StandardCharsets.UTF_8);
            int targetPort = ((open.payload[1 + hostLen] & 0xFF) << 8)
                    | (open.payload[2 + hostLen] & 0xFF);

            target = new Socket();
            target.setTcpNoDelay(true); // 低延迟转发
            try {
                target.connect(new InetSocketAddress(host, targetPort), 10000); // 10 秒连接超时
            } catch (Exception e) {
                writeFrame(out, TYPE_OPEN_FAIL, "无法连接目标 " + host + ":" + targetPort + " -> " + e.getMessage());
                client.close();
                return;
            }
            writeFrame(out, TYPE_OPEN_OK, new byte[0]);
            log("目标已打通：" + host + ":" + targetPort + "，开始双向转发");

            // ---- 步骤 3：双向转发 ----
            // lambda 中要求 effectively final，这里固化引用
            final Socket targetSocket = target;
            // 线程 A：客户端(模组) -> 目标(MC 服务器)
            Thread toTarget = new Thread(() -> pumpClientToTarget(client, targetSocket),
                    "relay-c2s-" + host + ":" + targetPort);
            // 线程 B：目标(MC 服务器) -> 客户端(模组)：DATA 帧封装在写循环里
            Thread toClient = new Thread(() -> pumpTargetToClient(targetSocket, client),
                    "relay-s2c-" + host + ":" + targetPort);
            toTarget.start();
            toClient.start();
            toTarget.join();
            // 客户端方向结束后，向目标发 FIN，促使另一方向也结束
            target.shutdownOutput();
            toClient.join(3000);

        } catch (Exception e) {
            log("会话异常：" + e.getClass().getSimpleName() + " " + e.getMessage());
        } finally {
            closeQuietly(client);
            closeQuietly(target);
            log("会话结束");
        }
    }

    // ============================================================
    // 方向 1：模组客户端 -> 目标服务器
    //   处理 DATA（payload 直接写给目标）、PING、CLOSE；其他帧忽略
    // ============================================================
    static void pumpClientToTarget(Socket client, Socket target) {
        try {
            InputStream in = client.getInputStream();
            OutputStream out = target.getOutputStream();
            Frame frame;
            while ((frame = readFrame(in)) != null) {
                switch (frame.type) {
                    case TYPE_DATA -> out.write(frame.payload); // 分片按 TCP 有序写入 = 完整还原字节流
                    case TYPE_PING -> writeFrame(client.getOutputStream(), TYPE_PONG, new byte[0]);
                    case TYPE_CLOSE -> {
                        target.shutdownOutput(); // 优雅关闭
                        return;
                    }
                    default -> { /* 其他控制帧忽略 */ }
                }
            }
        } catch (EOFException ignored) {
            // 客户端正常断开
        } catch (Exception e) {
            log("客户端->目标 转发异常：" + e.getMessage());
        } finally {
            closeQuietly(target);
        }
    }

    // ============================================================
    // 方向 2：目标服务器 -> 模组客户端
    //   读取目标字节流，切成不超过 MAX_PAYLOAD 的 DATA 分片帧回传。
    //   这里就是服务端侧的「分片」实现：无论 MC 服务器发出多大的
    //   TCP 段序列，都会被切为安全分片、按序封装，客户端按序重组。
    // ============================================================
    static void pumpTargetToClient(Socket target, Socket client) {
        try {
            InputStream in = target.getInputStream();
            OutputStream out = client.getOutputStream();
            byte[] buffer = new byte[32768]; // 服务端固定分片大小 32KiB
            int n;
            while ((n = in.read(buffer)) > 0) {
                byte[] piece = new byte[n];
                System.arraycopy(buffer, 0, piece, 0, n);
                writeFrame(out, TYPE_DATA, piece);
            }
        } catch (Exception e) {
            log("目标->客户端 转发结束：" + e.getMessage());
        } finally {
            closeQuietly(client);
        }
    }

    // ============================================================
    // MCPX 帧读取：从流中读取一个完整帧（阻塞直到收齐）
    // ============================================================
    static Frame readFrame(InputStream in) throws Exception {
        byte[] header = new byte[HEADER_LENGTH];
        readFully(in, header); // 读帧头（可能分多次到达）

        int magic = ((header[0] & 0xFF) << 24) | ((header[1] & 0xFF) << 16)
                | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
        if (magic != MAGIC) {
            throw new IllegalStateException("魔数校验失败，流已错位");
        }
        byte ver = header[4];
        byte type = header[5];
        int len = ((header[6] & 0xFF) << 24) | ((header[7] & 0xFF) << 16)
                | ((header[8] & 0xFF) << 8) | (header[9] & 0xFF);
        if (ver != VERSION || len < 0 || len > MAX_PAYLOAD) {
            throw new IllegalStateException("非法帧：ver=" + ver + " len=" + len);
        }

        byte[] payload = new byte[len];
        readFully(in, payload); // 读 payload（分片可能跨多个 TCP 段）
        return new Frame(type, payload);
    }

    /** 循环读满一个缓冲区（read 可能提前返回） */
    static void readFully(InputStream in, byte[] buf) throws Exception {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                throw new EOFException("对端关闭连接");
            }
            off += n;
        }
    }

    /** 写一个完整帧并立即冲刷（低延迟：控制帧与数据帧都即时发出） */
    static void writeFrame(OutputStream out, byte type, byte[] payload) throws Exception {
        byte[] header = new byte[HEADER_LENGTH];
        header[0] = (byte) (MAGIC >>> 24);
        header[1] = (byte) (MAGIC >>> 16);
        header[2] = (byte) (MAGIC >>> 8);
        header[3] = (byte) MAGIC;
        header[4] = VERSION;
        header[5] = type;
        int len = payload == null ? 0 : payload.length;
        header[6] = (byte) (len >>> 24);
        header[7] = (byte) (len >>> 16);
        header[8] = (byte) (len >>> 8);
        header[9] = (byte) len;
        out.write(header);
        if (len > 0) {
            out.write(payload);
        }
        out.flush();
    }

    /** 便捷重载：把字符串（如错误信息）按 UTF-8 编码后发送 */
    static void writeFrame(OutputStream out, byte type, String text) throws Exception {
        writeFrame(out, type, text.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------- 帧对象与工具 ----------------
    record Frame(byte type, byte[] payload) {
    }

    static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    static void log(String msg) {
        System.out.println("[RelayServer] " + msg);
    }
}

package mcpx

// ============================================================
// MCPX v2 协议互操作测试
// ------------------------------------------------------------
// 这些测试是「两端各自自洽、合起来错位」类缺陷的唯一长期防线。
// 历史上 Go 端 ParseHandshakePayload 的三处偏移量全错（features 读 reserved 位、
// tokenLen 与 features 重叠、token 起点提前 1 字节），单看任何一端都能自圆其说，
// 只有用「按 Java 布局构造的字节」去喂解析器才会暴露。
// ============================================================

import (
	"bytes"
	"encoding/binary"
	"io"
	"testing"
)

// TestHandshakeRoundTrip 握手布局往返
func TestHandshakeRoundTrip(t *testing.T) {
	token := "my-secret-token"
	p := HandshakePayload(TransportTCP, 32768, true, true, false, true, token)

	// 固定头 10 字节 + token
	if want := 10 + len(token); len(p) != want {
		t.Fatalf("payload 长度 = %d, 期望 %d", len(p), want)
	}
	if p[0] != Version {
		t.Fatalf("ver = %d, 期望 %d", p[0], Version)
	}
	if p[6] != 0x01|0x02|0x08 { // 压缩+UDP+多路径
		t.Fatalf("features = %#x, 期望 %#x", p[6], 0x01|0x02|0x08)
	}
	if p[7] != 0 {
		t.Fatalf("reserved = %d, 期望 0", p[7])
	}
	if got := binary.BigEndian.Uint16(p[8:10]); got != uint16(len(token)) {
		t.Fatalf("tokenLen = %d, 期望 %d", got, len(token))
	}

	ver, pref, chunk, comp, udp, lowBW, mp, gotToken, err := ParseHandshakePayload(p)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if ver != Version {
		t.Errorf("ver = %d", ver)
	}
	if pref != TransportTCP {
		t.Errorf("transportPref = %d", pref)
	}
	if chunk != 32768 {
		t.Errorf("chunkSize = %d", chunk)
	}
	if !comp || !udp || lowBW || !mp {
		t.Errorf("features 解析错误: comp=%v udp=%v lowBW=%v mp=%v", comp, udp, lowBW, mp)
	}
	if gotToken != token {
		t.Errorf("token = %q, 期望 %q", gotToken, token)
	}
}

// TestHandshakeJavaLayout 用「Java 端真实字节布局」验证解析器
// Java: [0]ver [1]pref [2..5]chunk [6]features [7]reserved [8..9]tokenLen [10..]token
func TestHandshakeJavaLayout(t *testing.T) {
	raw := []byte{2}     // ver
	raw = append(raw, 0) // transportPref=TCP
	chunk := make([]byte, 4)
	binary.BigEndian.PutUint32(chunk, 16384)
	raw = append(raw, chunk...) // chunkSize
	raw = append(raw, 0x03)     // features: 压缩+UDP
	raw = append(raw, 0x00)     // reserved
	tokenBytes := []byte("abc")
	tl := make([]byte, 2)
	binary.BigEndian.PutUint16(tl, uint16(len(tokenBytes)))
	raw = append(raw, tl...)         // tokenLen
	raw = append(raw, tokenBytes...) // token

	_, _, gotChunk, comp, udp, _, _, gotToken, err := ParseHandshakePayload(raw)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if gotChunk != 16384 {
		t.Errorf("chunkSize = %d, 期望 16384", gotChunk)
	}
	if !comp || !udp {
		t.Errorf("features 解析错误: comp=%v udp=%v", comp, udp)
	}
	if gotToken != "abc" {
		t.Errorf("token = %q, 期望 \"abc\"（偏移量错了就会读到空或乱码）", gotToken)
	}
}

// TestHandshakeTooShort 短帧必须报错而不是越界 panic
func TestHandshakeTooShort(t *testing.T) {
	if _, _, _, _, _, _, _, _, err := ParseHandshakePayload([]byte{2, 0, 0, 0}); err == nil {
		t.Fatal("期望报错，实际返回 nil")
	}
}

// TestHandshakeTokenTruncated tokenLen 声称的长度超过实际数据时必须报错
func TestHandshakeTokenTruncated(t *testing.T) {
	p := make([]byte, 10)
	p[0] = Version
	binary.BigEndian.PutUint16(p[8:10], 100) // 声称 100 字节 token，实际 0
	if _, _, _, _, _, _, _, _, err := ParseHandshakePayload(p); err == nil {
		t.Fatal("期望报错，实际返回 nil")
	}
}

// TestHandshakeOKRoundTrip 握手成功帧往返（21 字节固定布局）
func TestHandshakeOKRoundTrip(t *testing.T) {
	p := HandshakeOKPayload(0xDEADBEEFCAFEBABE, TransportTCP, 32768, 15, 0x03, 0, 0x01)
	if len(p) != 21 {
		t.Fatalf("payload 长度 = %d, 期望 21", len(p))
	}
	sid, tt, chunk, hb, comp, udp, dict, mask, err := ParseHandshakeOKPayload(p)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if sid != 0xDEADBEEFCAFEBABE {
		t.Errorf("sessionId = %#x", sid)
	}
	if tt != TransportTCP {
		t.Errorf("transportType = %d", tt)
	}
	if chunk != 32768 || hb != 15 {
		t.Errorf("chunk=%d hb=%d", chunk, hb)
	}
	if !comp || !udp {
		t.Errorf("flags 解析错误: comp=%v udp=%v", comp, udp)
	}
	if dict != 0 {
		t.Errorf("dictId = %d, 期望 0（本版本无字典）", dict)
	}
	if mask != 0x01 {
		t.Errorf("transportMask = %#x", mask)
	}
}

// TestOpenPayloadRoundTrip OPEN 帧往返
func TestOpenPayloadRoundTrip(t *testing.T) {
	p := OpenPayload("mc.example.com", 25565)
	host, port, err := ParseOpenPayload(p)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if host != "mc.example.com" || port != 25565 {
		t.Errorf("host=%q port=%d", host, port)
	}
}

// TestOpenPayloadTruncated 地址不完整必须报错
func TestOpenPayloadTruncated(t *testing.T) {
	p := []byte{20, 'a', 'b'} // 声称 20 字节 host，实际只有 2
	if _, _, err := ParseOpenPayload(p); err == nil {
		t.Fatal("期望报错，实际返回 nil")
	}
}

// TestFrameRoundTrip 完整帧读写往返（含 sequenceId）
func TestFrameRoundTrip(t *testing.T) {
	payload := []byte("hello mcpx")
	seq := uint32(42)

	var buf bytes.Buffer
	// FlagFragmented 触发 sequenceId
	if err := WriteFrame(&buf, TypeData, FlagFragmented, seq, payload); err != nil {
		t.Fatalf("写入失败: %v", err)
	}

	frame, err := ReadFrame(&buf)
	if err != nil {
		t.Fatalf("读取失败: %v", err)
	}
	if frame.Type != TypeData {
		t.Errorf("type = %d", frame.Type)
	}
	if !frame.HasFlag(FlagFragmented) {
		t.Error("Fragmented 标志丢失")
	}
	if frame.SequenceID != seq {
		t.Errorf("seq = %d, 期望 %d", frame.SequenceID, seq)
	}
	if !bytes.Equal(frame.Payload, payload) {
		t.Errorf("payload = %q", frame.Payload)
	}
}

// TestFrameNoSeq 不带 sequenceId 的帧（11 字节头）
func TestFrameNoSeq(t *testing.T) {
	payload := []byte("x")
	var buf bytes.Buffer
	if err := WriteFrameSimple(&buf, TypePing, FlagHighPriority, payload); err != nil {
		t.Fatalf("写入失败: %v", err)
	}
	if buf.Len() != ExtHeaderLen+len(payload) {
		t.Fatalf("帧长度 = %d, 期望 %d", buf.Len(), ExtHeaderLen+len(payload))
	}
	frame, err := ReadFrame(&buf)
	if err != nil {
		t.Fatalf("读取失败: %v", err)
	}
	if frame.SequenceID != 0 {
		t.Errorf("seq 应为 0，实际 %d", frame.SequenceID)
	}
	if !bytes.Equal(frame.Payload, payload) {
		t.Errorf("payload = %q", frame.Payload)
	}
}

// TestFrameStickySplit 粘包：两帧连写，必须能逐个读出
func TestFrameStickySplit(t *testing.T) {
	var buf bytes.Buffer
	WriteFrameSimple(&buf, TypeData, 0, []byte("AAA"))
	WriteFrameSimple(&buf, TypeData, 0, []byte("BBB"))

	f1, err := ReadFrame(&buf)
	if err != nil {
		t.Fatalf("第一帧读取失败: %v", err)
	}
	if string(f1.Payload) != "AAA" {
		t.Errorf("第一帧 = %q", f1.Payload)
	}
	f2, err := ReadFrame(&buf)
	if err != nil {
		t.Fatalf("第二帧读取失败: %v", err)
	}
	if string(f2.Payload) != "BBB" {
		t.Errorf("第二帧 = %q", f2.Payload)
	}
}

// TestFrameHalfPacket 半包：数据只给一半，应返回 io.ErrUnexpectedEOF 而非读出错数据
func TestFrameHalfPacket(t *testing.T) {
	var buf bytes.Buffer
	WriteFrameSimple(&buf, TypeData, 0, []byte("0123456789"))

	full := buf.Bytes()
	half := bytes.NewReader(full[:len(full)/2])

	if _, err := ReadFrame(half); err == nil {
		t.Fatal("半包时应返回错误（等待更多数据），实际成功")
	} else if err != io.ErrUnexpectedEOF && err != io.EOF {
		// 允许两种 EOF 语义，但不允许「成功返回截断数据」
		t.Logf("半包错误类型（可接受）: %v", err)
	}
}

// TestFrameBadMagic 魔数错误必须拒绝
func TestFrameBadMagic(t *testing.T) {
	buf := make([]byte, ExtHeaderLen)
	binary.BigEndian.PutUint32(buf[0:4], 0xDEADBEEF)
	if _, err := ReadFrame(bytes.NewReader(buf)); err == nil {
		t.Fatal("魔数错误时应报错")
	}
}

// TestFrameBadVersion 版本错误必须拒绝
func TestFrameBadVersion(t *testing.T) {
	var buf bytes.Buffer
	WriteFrameSimple(&buf, TypeData, 0, nil)
	b := buf.Bytes()
	b[4] = 99 // 篡改版本
	if _, err := ReadFrame(bytes.NewReader(b)); err == nil {
		t.Fatal("版本错误时应报错")
	}
}

// TestFrameOversizePayload 超过 1MiB 的长度必须拒绝（防内存炸弹）
func TestFrameOversizePayload(t *testing.T) {
	buf := make([]byte, ExtHeaderLen)
	binary.BigEndian.PutUint32(buf[0:4], Magic)
	buf[4] = Version
	buf[5] = TypeData
	binary.BigEndian.PutUint32(buf[6:10], uint32(MaxPayload+1))
	if _, err := ReadFrame(bytes.NewReader(buf)); err == nil {
		t.Fatal("超长 payload 时应报错")
	}
}

// TestPongPayloadLayout PONG 布局（Java 端按 [0..7]serverTime [8..15]clientTime ... 解析）
func TestPongPayloadLayout(t *testing.T) {
	p := PongPayload(1000, 900, 100, 0, TransportTCP, 42)
	if len(p) != 24 {
		t.Fatalf("PONG 长度 = %d, 期望 24", len(p))
	}
	st, ct, rtt, _, tt, score, err := ParsePongPayload(p)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if st != 1000 || ct != 900 || rtt != 100 || tt != TransportTCP || score != 42 {
		t.Errorf("字段错位: st=%d ct=%d rtt=%d tt=%d score=%d", st, ct, rtt, tt, score)
	}
}

// TestPingPayloadLayout PING 布局（Java 端发 11 字节：[8B ts][2B sessionIdHi][1B transport]）
func TestPingPayloadLayout(t *testing.T) {
	p := PingPayload(1234567890, 0xBEEF, TransportTCP)
	if len(p) != 11 {
		t.Fatalf("PING 长度 = %d, 期望 11", len(p))
	}
	ts, hi, tt, err := ParsePingPayload(p)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if ts != 1234567890 || hi != 0xBEEF || tt != TransportTCP {
		t.Errorf("字段错位: ts=%d hi=%#x tt=%d", ts, hi, tt)
	}
}

// TestUDPDataPayloadRoundTrip UDP 数据帧往返
func TestUDPDataPayloadRoundTrip(t *testing.T) {
	p := UDPDataPayload("1.2.3.4", 19132, []byte("bedrock"))
	addr, port, data, err := ParseUDPDataPayload(p)
	if err != nil {
		t.Fatalf("解析失败: %v", err)
	}
	if addr != "1.2.3.4" || port != 19132 || string(data) != "bedrock" {
		t.Errorf("addr=%q port=%d data=%q", addr, port, data)
	}
}

// TestTransportAttachRoundTrip 副传输层附着帧往返（Java 端按同一布局构造）
func TestTransportAttachRoundTrip(t *testing.T) {
	p := TransportAttachPayload(0x1122334455667788, TransportQUIC, "secret")
	if len(p) != 11+len("secret") {
		t.Fatalf("ATTACH 长度 = %d, 期望 %d", len(p), 11+len("secret"))
	}
	sid, tt, tok, err := ParseTransportAttachPayload(p)
	if err != nil || sid != 0x1122334455667788 || tt != TransportQUIC || tok != "secret" {
		t.Fatalf("ATTACH 解析异常: sid=%#x tt=%d tok=%q err=%v", sid, tt, tok, err)
	}
}

// TestTransportAttachTruncated 截断的 ATTACH 帧必须报错而不是返回半截 token
func TestTransportAttachTruncated(t *testing.T) {
	p := TransportAttachPayload(1, TransportKCP, "abcdef")
	if _, _, _, err := ParseTransportAttachPayload(p[:len(p)-1]); err == nil {
		t.Fatal("token 不完整时应报错")
	}
	if _, _, _, err := ParseTransportAttachPayload(p[:10]); err == nil {
		t.Fatal("帧过短时应报错")
	}
}

// TestCompressPayloadRoundTrip 压缩往返：无效压缩时 CompressPayload 返回 nil（调用方据此回退明文）
func TestCompressPayloadRoundTrip(t *testing.T) {
	src := bytes.Repeat([]byte("MinecraftChunkSectionBlockStateData1234567890"), 128)
	for _, codec := range []uint16{CodecZstd, CodecDeflate} {
		comp := CompressPayload(codec, src)
		if comp == nil || len(comp) >= len(src) {
			t.Fatalf("codec=%d 未产生有效压缩", codec)
		}
		got, err := DecompressPayload(codec, comp)
		if err != nil {
			t.Fatalf("codec=%d 解压失败: %v", codec, err)
		}
		if !bytes.Equal(got, src) {
			t.Fatalf("codec=%d 还原不一致", codec)
		}
	}
}

// TestDeltaEncodeDecodeEffective 高相似帧的差分编码既要更小，又要能无损还原
func TestDeltaEncodeDecodeEffective(t *testing.T) {
	prev := make([]byte, 4096)
	for i := range prev {
		prev[i] = byte((i * 37) ^ (i >> 3))
	}
	cur := append([]byte(nil), prev...)
	cur[100] ^= 0x55
	cur[2000] ^= 0xAA
	cur[3999] ^= 0x0F

	plainComp := CompressPayload(CodecZstd, cur)
	maxTarget := len(cur)
	if plainComp != nil && len(plainComp) < maxTarget {
		maxTarget = len(plainComp)
	}
	delta, ok := DeltaEncodePayload(CodecZstd, cur, prev, maxTarget)
	if !ok || len(delta) >= maxTarget {
		t.Fatalf("高相似帧应当触发有效差分编码 (ok=%v len=%d max=%d)", ok, len(delta), maxTarget)
	}
	got, err := DeltaDecodePayload(CodecZstd, delta, prev, true)
	if err != nil || !bytes.Equal(got, cur) {
		t.Fatalf("差分解码还原失败: err=%v", err)
	}
}

// TestDeltaEncodeRejectsLowSimilarity 内容不可压缩时不应产出差分（应返回 false 让调用方走明文）
// 注意：不能只看「不相似」——不相似但周期性强的内容，XOR 后依然可压缩，
// 此时差分是有效的，返回 true 才是对的。这里用伪随机字节确保压缩无收益。
func TestDeltaEncodeRejectsLowSimilarity(t *testing.T) {
	prev := bytes.Repeat([]byte{0x00}, 4096)
	cur := make([]byte, 4096)
	state := uint32(0x9E3779B9)
	for i := range cur {
		state ^= state << 13
		state ^= state >> 17
		state ^= state << 5
		cur[i] = byte(state)
	}
	if _, ok := DeltaEncodePayload(CodecZstd, cur, prev, len(cur)); ok {
		t.Fatal("不可压缩内容不应触发差分编码（差分本身也要能变小才有意义）")
	}
}

// TestReorderBufferOutOfOrder 乱序到达必须按序列号重排后连续吐出
func TestReorderBufferOutOfOrder(t *testing.T) {
	rb := NewReorderBuffer(64)
	f2 := &Frame{Type: TypeData, Flags: FlagFragmented, SequenceID: 2, Payload: []byte("C")}
	f0 := &Frame{Type: TypeData, Flags: FlagFragmented, SequenceID: 0, Payload: []byte("A")}
	f1 := &Frame{Type: TypeData, Flags: FlagFragmented, SequenceID: 1, Payload: []byte("B")}

	if ready := rb.Push(f2); len(ready) != 0 {
		t.Fatalf("seq=2 先到不应吐出，实际 %d 个", len(ready))
	}
	if ready := rb.Push(f0); len(ready) != 1 || string(ready[0].Payload) != "A" {
		t.Fatalf("seq=0 应吐出 A，实际 %d 个", len(ready))
	}
	ready := rb.Push(f1)
	if len(ready) != 2 || string(ready[0].Payload) != "B" || string(ready[1].Payload) != "C" {
		t.Fatalf("seq=1 到达后应连续吐出 B, C，实际 %d 个", len(ready))
	}
}

// TestReorderBufferPassthrough 无需序列号的帧必须原样透传，不参与重排
func TestReorderBufferPassthrough(t *testing.T) {
	rb := NewReorderBuffer(8)
	f := &Frame{Type: TypePing, Flags: 0, Payload: []byte("x")}
	if ready := rb.Push(f); len(ready) != 1 || ready[0] != f {
		t.Fatalf("无序列号帧应原样透传")
	}
}

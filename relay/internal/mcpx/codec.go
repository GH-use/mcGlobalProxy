package mcpx

import (
	"bytes"
	"compress/flate"
	"encoding/binary"
	"errors"
	"io"
	"sync"

	"github.com/klauspost/compress/zstd"
)

const (
	CodecNone    uint16 = 0
	CodecZstd    uint16 = 1
	CodecDeflate uint16 = 2
)

var (
	zstdEncOnce sync.Once
	zstdDecOnce sync.Once
	zstdEnc     *zstd.Encoder
	zstdDec     *zstd.Decoder
)

func getZstdEncoder() *zstd.Encoder {
	zstdEncOnce.Do(func() {
		enc, err := zstd.NewWriter(nil, zstd.WithEncoderLevel(zstd.SpeedBetterCompression))
		if err == nil {
			zstdEnc = enc
		}
	})
	return zstdEnc
}

func getZstdDecoder() *zstd.Decoder {
	zstdDecOnce.Do(func() {
		dec, err := zstd.NewReader(nil, zstd.WithDecoderMaxMemory(uint64(MaxPayload*2)))
		if err == nil {
			zstdDec = dec
		}
	})
	return zstdDec
}

func CompressPayload(codecID uint16, src []byte) []byte {
	if len(src) == 0 {
		return nil
	}
	switch codecID {
	case CodecZstd:
		enc := getZstdEncoder()
		if enc == nil {
			return nil
		}
		out := enc.EncodeAll(src, make([]byte, 0, len(src)))
		if len(out) < len(src) {
			return out
		}
		return nil
	case CodecDeflate:
		var buf bytes.Buffer
		w, err := flate.NewWriter(&buf, flate.BestCompression)
		if err != nil {
			return nil
		}
		if _, err := w.Write(src); err != nil {
			return nil
		}
		if err := w.Close(); err != nil {
			return nil
		}
		if buf.Len() < len(src) {
			return buf.Bytes()
		}
		return nil
	default:
		return nil
	}
}

func DecompressPayload(codecID uint16, src []byte) ([]byte, error) {
	if len(src) == 0 {
		return []byte{}, nil
	}
	switch codecID {
	case CodecZstd:
		dec := getZstdDecoder()
		if dec == nil {
			return nil, errors.New("mcpx: zstd decoder unavailable")
		}
		out, err := dec.DecodeAll(src, nil)
		if err != nil {
			return nil, err
		}
		if len(out) > MaxPayload {
			return nil, errors.New("mcpx: decompressed payload exceeds limit")
		}
		return out, nil
	case CodecDeflate:
		r := flate.NewReader(bytes.NewReader(src))
		defer r.Close()
		out, err := io.ReadAll(io.LimitReader(r, int64(MaxPayload)+1))
		if err != nil {
			return nil, err
		}
		if len(out) > MaxPayload {
			return nil, errors.New("mcpx: decompressed payload exceeds limit")
		}
		return out, nil
	default:
		return nil, errors.New("mcpx: unknown compression codec")
	}
}

func DeltaEncodePayload(codecID uint16, cur, prev []byte, maxTargetLen int) ([]byte, bool) {
	if len(cur) == 0 || len(prev) == 0 || codecID == CodecNone {
		return nil, false
	}
	xorBuf := make([]byte, len(cur))
	minLen := len(cur)
	if len(prev) < minLen {
		minLen = len(prev)
	}
	for i := 0; i < minLen; i++ {
		xorBuf[i] = cur[i] ^ prev[i]
	}
	if len(cur) > minLen {
		copy(xorBuf[minLen:], cur[minLen:])
	}
	compressedXor := CompressPayload(codecID, xorBuf)
	if compressedXor == nil {
		return nil, false
	}
	if 4+len(compressedXor) >= maxTargetLen {
		return nil, false
	}
	out := make([]byte, 4+len(compressedXor))
	binary.BigEndian.PutUint32(out[0:4], uint32(len(cur)))
	copy(out[4:], compressedXor)
	return out, true
}

func DeltaDecodePayload(codecID uint16, delta, prev []byte, compressed bool) ([]byte, error) {
	if len(delta) < 4 {
		return nil, errors.New("mcpx: delta payload too short")
	}
	origLen := int(binary.BigEndian.Uint32(delta[0:4]))
	if origLen < 0 || origLen > MaxPayload {
		return nil, errors.New("mcpx: invalid delta origLen")
	}
	body := delta[4:]
	var xorBuf []byte
	var err error
	if compressed {
		xorBuf, err = DecompressPayload(codecID, body)
		if err != nil {
			return nil, err
		}
	} else {
		xorBuf = body
	}
	if len(xorBuf) != origLen {
		return nil, errors.New("mcpx: delta xor length mismatch")
	}
	plain := make([]byte, origLen)
	minLen := origLen
	if len(prev) < minLen {
		minLen = len(prev)
	}
	for i := 0; i < minLen; i++ {
		plain[i] = xorBuf[i] ^ prev[i]
	}
	if origLen > minLen {
		copy(plain[minLen:], xorBuf[minLen:])
	}
	return plain, nil
}

type ReorderBuffer struct {
	mu      sync.Mutex
	nextSeq uint32
	pending map[uint32]*Frame
	maxBuf  int
}

func NewReorderBuffer(maxBuf int) *ReorderBuffer {
	if maxBuf <= 0 {
		maxBuf = 256
	}
	return &ReorderBuffer{
		pending: make(map[uint32]*Frame),
		maxBuf:  maxBuf,
	}
}

func (rb *ReorderBuffer) Push(f *Frame) []*Frame {
	rb.mu.Lock()
	defer rb.mu.Unlock()

	if !f.NeedSeq() {
		return []*Frame{f}
	}
	if f.SequenceID < rb.nextSeq {
		return nil
	}
	rb.pending[f.SequenceID] = f

	if len(rb.pending) > rb.maxBuf {
		minSeq := f.SequenceID
		for k := range rb.pending {
			if k < minSeq {
				minSeq = k
			}
		}
		rb.nextSeq = minSeq
	}

	var ready []*Frame
	for {
		next, ok := rb.pending[rb.nextSeq]
		if !ok {
			break
		}
		delete(rb.pending, rb.nextSeq)
		rb.nextSeq++
		ready = append(ready, next)
	}
	return ready
}

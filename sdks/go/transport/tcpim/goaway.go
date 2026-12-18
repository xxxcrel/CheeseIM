package tcpim

import (
	"fmt"
	"math/rand/v2"
	"time"

	"google.golang.org/protobuf/encoding/protowire"
)

const (
	GoawayReasonNodeDraining  int32 = 1
	GoawayReasonLoadRebalance int32 = 2
)

// ServerGoawayNotify 对应 message_protocol.proto 中的 ProtoServerGoawayNotify。
type ServerGoawayNotify struct {
	Reason              int32
	ReconnectDelayMinMs int32
	ReconnectDelayMaxMs int32
	DeadlineInMs        int64
	EndpointHints       []string
}

// DecodeServerGoawayNotify 按 Protobuf wire 格式解码服务端排空迁移通知。
func DecodeServerGoawayNotify(raw []byte) (*ServerGoawayNotify, error) {
	out := &ServerGoawayNotify{}
	b := raw
	for len(b) > 0 {
		num, typ, n := protowire.ConsumeTag(b)
		if n < 0 {
			return nil, fmt.Errorf("tcpim: decode goaway tag: %w", protowire.ParseError(n))
		}
		b = b[n:]
		switch num {
		case 1:
			v, m := protowire.ConsumeVarint(b)
			if m < 0 {
				return nil, fmt.Errorf("tcpim: decode goaway reason: %w", protowire.ParseError(m))
			}
			out.Reason = int32(v)
			b = b[m:]
		case 2:
			v, m := protowire.ConsumeVarint(b)
			if m < 0 {
				return nil, fmt.Errorf("tcpim: decode goaway min delay: %w", protowire.ParseError(m))
			}
			out.ReconnectDelayMinMs = int32(v)
			b = b[m:]
		case 3:
			v, m := protowire.ConsumeVarint(b)
			if m < 0 {
				return nil, fmt.Errorf("tcpim: decode goaway max delay: %w", protowire.ParseError(m))
			}
			out.ReconnectDelayMaxMs = int32(v)
			b = b[m:]
		case 4:
			v, m := protowire.ConsumeVarint(b)
			if m < 0 {
				return nil, fmt.Errorf("tcpim: decode goaway deadline: %w", protowire.ParseError(m))
			}
			out.DeadlineInMs = int64(v)
			b = b[m:]
		case 5:
			s, m := protowire.ConsumeString(b)
			if m < 0 {
				return nil, fmt.Errorf("tcpim: decode goaway endpoint hint: %w", protowire.ParseError(m))
			}
			out.EndpointHints = append(out.EndpointHints, s)
			b = b[m:]
		default:
			m := protowire.ConsumeFieldValue(num, typ, b)
			if m < 0 {
				return nil, fmt.Errorf("tcpim: skip unknown goaway field %d: %w", num, protowire.ParseError(m))
			}
			b = b[m:]
		}
	}
	return out, nil
}

// EncodeServerGoawayNotify 将 ServerGoawayNotify 编码为 Protobuf wire 字节流。
func EncodeServerGoawayNotify(n *ServerGoawayNotify) []byte {
	if n == nil {
		return nil
	}
	var b []byte
	if n.Reason != 0 {
		b = protowire.AppendTag(b, 1, protowire.VarintType)
		b = protowire.AppendVarint(b, uint64(n.Reason))
	}
	if n.ReconnectDelayMinMs != 0 {
		b = protowire.AppendTag(b, 2, protowire.VarintType)
		b = protowire.AppendVarint(b, uint64(n.ReconnectDelayMinMs))
	}
	if n.ReconnectDelayMaxMs != 0 {
		b = protowire.AppendTag(b, 3, protowire.VarintType)
		b = protowire.AppendVarint(b, uint64(n.ReconnectDelayMaxMs))
	}
	if n.DeadlineInMs != 0 {
		b = protowire.AppendTag(b, 4, protowire.VarintType)
		b = protowire.AppendVarint(b, uint64(n.DeadlineInMs))
	}
	for _, hint := range n.EndpointHints {
		if hint == "" {
			continue
		}
		b = protowire.AppendTag(b, 5, protowire.BytesType)
		b = protowire.AppendString(b, hint)
	}
	return b
}

// ComputeGoawayDelay 在 [min, min(max, deadlineInMs - 2000)] 内计算均匀随机迁移延迟。
func ComputeGoawayDelay(n *ServerGoawayNotify, randFn func(int64) int64) time.Duration {
	if n == nil {
		return 0
	}
	minMs := max(int64(0), int64(n.ReconnectDelayMinMs))
	rawMaxMs := max(minMs, int64(n.ReconnectDelayMaxMs))
	effectiveMaxMs := rawMaxMs
	if n.DeadlineInMs > 0 {
		deadlineCap := max(int64(0), n.DeadlineInMs-2000)
		if deadlineCap < effectiveMaxMs {
			effectiveMaxMs = deadlineCap
		}
	}
	effectiveMinMs := min(minMs, effectiveMaxMs)
	span := effectiveMaxMs - effectiveMinMs
	if span <= 0 {
		return time.Duration(effectiveMinMs) * time.Millisecond
	}
	if randFn == nil {
		randFn = func(limit int64) int64 { return rand.Int64N(limit) }
	}
	offset := randFn(span + 1)
	if offset < 0 {
		offset = 0
	}
	if offset > span {
		offset = span
	}
	return time.Duration(effectiveMinMs+offset) * time.Millisecond
}

package main

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
	"time"
)

func TestTCPFrameRoundTrip(t *testing.T) {
	payload := EncodeAuthRequest("tok-123")
	raw, err := EncodeTCPFrame(MsgAuthReq, "r000000000000001", 1700000000000, payload)
	if err != nil {
		t.Fatalf("EncodeTCPFrame failed: %v", err)
	}
	if len(raw) != TCPHeaderLength+len(payload) {
		t.Fatalf("unexpected frame len: %d", len(raw))
	}

	frame, err := ReadTCPFrame(bytes.NewReader(raw))
	if err != nil {
		t.Fatalf("ReadTCPFrame failed: %v", err)
	}
	if frame.MsgType != MsgAuthReq || frame.RequestID != "r000000000000001" || frame.Timestamp != 1700000000000 {
		t.Fatalf("unexpected decoded frame header: %+v", frame)
	}
	if !bytes.Equal(frame.Payload, payload) {
		t.Fatalf("payload mismatch")
	}
}

func TestTCPFrameRejectsLongRequestID(t *testing.T) {
	if _, err := EncodeTCPFrame(MsgHeartbeatReq, "12345678901234567", 1, nil); err == nil {
		t.Fatal("expected error for requestID longer than 16 bytes")
	}
}

func TestIssueIMTokenHS256(t *testing.T) {
	secret := "cheeseim-perf-1w-tcp-token-secret-32bytes"
	now := time.Unix(1700000000, 500_000_000)
	tok, err := IssueIMToken(TokenConfig{
		Secret:     secret,
		Issuer:     "cheeseim",
		TTLSeconds: 3600,
	}, "perf_u000001", "d000001", 1, "jti-1", now)
	if err != nil {
		t.Fatalf("IssueIMToken failed: %v", err)
	}
	parts := strings.Split(tok, ".")
	if len(parts) != 3 {
		t.Fatalf("expected 3 JWT parts, got %d", len(parts))
	}

	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(parts[0] + "." + parts[1]))
	expectedSig := base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
	if parts[2] != expectedSig {
		t.Fatalf("signature mismatch: got %s want %s", parts[2], expectedSig)
	}

	claimsRaw, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatalf("decode claims: %v", err)
	}
	var claims jwtClaims
	if err := json.Unmarshal(claimsRaw, &claims); err != nil {
		t.Fatalf("unmarshal claims: %v", err)
	}
	if claims.Sub != "perf_u000001" || claims.Did != "d000001" || claims.Pid != 1 || claims.Iss != "cheeseim" {
		t.Fatalf("unexpected claims: %+v", claims)
	}
	if claims.IatMs != now.UnixMilli() || claims.Exp != now.Unix()+3600 {
		t.Fatalf("unexpected timestamps: %+v", claims)
	}
}

func TestProtoChatMessageAndAckDecode(t *testing.T) {
	msgBytes := EncodeSingleChatMessage("perf-r1-1", "u2", []byte("hello"), 1700000000123)
	// 追加服务端填充字段：server_msg_id(2), sender_id(3), seq(17)
	msgBytes = appendStringField(msgBytes, 2, "srv-99")
	msgBytes = appendStringField(msgBytes, 3, "u1")
	msgBytes = appendInt64Field(msgBytes, 17, 42)

	decoded, err := DecodeRecvMessage(msgBytes)
	if err != nil {
		t.Fatalf("DecodeRecvMessage failed: %v", err)
	}
	if decoded.ServerMsgID != "srv-99" || decoded.SenderID != "u1" || decoded.Seq != 42 || string(decoded.Content) != "hello" {
		t.Fatalf("unexpected decoded message: %+v", decoded)
	}

	var ackBytes []byte
	ackBytes = appendStringField(ackBytes, 1, "srv-99")
	ackBytes = appendStringField(ackBytes, 2, "perf-r1-1")
	ackBytes = appendInt64Field(ackBytes, 5, 1)
	ack, err := DecodeChatSendAck(ackBytes)
	if err != nil {
		t.Fatalf("DecodeChatSendAck failed: %v", err)
	}
	if ack.ServerMsgID != "srv-99" || ack.ClientMsgID != "perf-r1-1" || ack.AcceptedState != 1 {
		t.Fatalf("unexpected ack: %+v", ack)
	}
}

func TestLatencyHistogramAndRateStages(t *testing.T) {
	h := NewLatencyHistogram()
	for i := 1; i <= 100; i++ {
		h.RecordNs(int64(i) * int64(time.Millisecond))
	}
	snap := h.Snapshot()
	if snap.Count != 100 || snap.MinMs != 1 || snap.MaxMs != 100 {
		t.Fatalf("unexpected snapshot: %+v", snap)
	}
	if snap.P50Ms < 49 || snap.P50Ms > 51 || snap.P99Ms < 98 || snap.P99Ms > 100 {
		t.Fatalf("unexpected percentiles: %+v", snap)
	}

	stages, err := ParseRateStages("500:2m,1000:90s")
	if err != nil || len(stages) != 2 || stages[0].RatePerSec != 500 || stages[1].Duration != 90*time.Second {
		t.Fatalf("unexpected stages: %+v err=%v", stages, err)
	}
}

func TestPrivateConversationIDCanonical(t *testing.T) {
	if got := PrivateConversationID("u2", "u1"); got != "s:u1:u2" {
		t.Fatalf("unexpected convId: %s", got)
	}
	if got := PrivateConversationID("u1", "u2"); got != "s:u1:u2" {
		t.Fatalf("unexpected convId: %s", got)
	}
	if got := GroupConversationID("g100"); got != "g:g100" {
		t.Fatalf("unexpected group convId: %s", got)
	}
}

func TestGroupChatMessageAndSeqNudgeDecode(t *testing.T) {
	groupBytes := EncodeGroupChatMessage("perf-g1-1", "grp-50", []byte("group-hi"), 1700000000123)
	groupBytes = appendStringField(groupBytes, 2, "srv-g-1")
	groupBytes = appendStringField(groupBytes, 3, "u1")
	groupBytes = appendInt64Field(groupBytes, 17, 7)

	decoded, err := DecodeRecvMessage(groupBytes)
	if err != nil {
		t.Fatalf("DecodeRecvMessage(group) failed: %v", err)
	}
	if decoded.GroupID != "grp-50" || decoded.ChatType != ChatTypeGroup ||
		decoded.ContentType != ContentTypeText || decoded.Seq != 7 {
		t.Fatalf("unexpected decoded group message: %+v", decoded)
	}

	var nudgeBytes []byte
	nudgeBytes = appendStringField(nudgeBytes, 2, "nudge:g:mega:55")
	nudgeBytes = appendStringField(nudgeBytes, 5, "mega")
	nudgeBytes = appendInt64Field(nudgeBytes, 7, ContentTypeSeqNudge)
	nudgeBytes = appendInt64Field(nudgeBytes, 8, ChatTypeGroup)
	nudgeBytes = appendInt64Field(nudgeBytes, 17, 55)
	nudge, err := DecodeRecvMessage(nudgeBytes)
	if err != nil {
		t.Fatalf("DecodeRecvMessage(nudge) failed: %v", err)
	}
	if nudge.ContentType != ContentTypeSeqNudge || nudge.GroupID != "mega" || nudge.Seq != 55 {
		t.Fatalf("unexpected decoded nudge: %+v", nudge)
	}
}

package main

import (
	"encoding/binary"
	"net"
	"testing"
	"time"
)

func testRunner(t *testing.T) *Runner {
	t.Helper()
	r, err := NewRunner(RunConfig{
		RunID: "test", Connections: 2, Addrs: []string{"unused"},
		RatePerSec: 1, SendDeliveryAck: true,
		Token: TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60},
	})
	if err != nil {
		t.Fatal(err)
	}
	return r
}

func recvPayload(clientID, serverID, sender, receiver string, seq int64, now int64) []byte {
	payload := appendStringField(nil, 1, clientID)
	payload = appendStringField(payload, 2, serverID)
	payload = appendStringField(payload, 3, sender)
	payload = appendStringField(payload, 4, receiver)
	content := binary.BigEndian.AppendUint64(nil, uint64(now-1000))
	payload = appendBytesField(payload, 6, content)
	return appendInt64Field(payload, 17, seq)
}

func TestDeliveryProgressPerConversation(t *testing.T) {
	r := testRunner(t)
	c := r.clients[0]
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()
	c.conn = client
	frames := make(chan TCPFrame, 2)
	go func() {
		for i := 0; i < 2; i++ {
			frame, err := ReadTCPFrame(server)
			if err != nil {
				return
			}
			frames <- frame
		}
	}()
	now := time.Now().UnixNano()
	r.handleRecvMessage(c, recvPayload("a", "id-a", c.peerID, c.userID, 100, now), now)
	r.handleRecvMessage(c, recvPayload("b", "id-b", "other", c.userID, 1, now), now)
	r.handleRecvMessage(c, recvPayload("c", "id-c", c.peerID, c.userID, 99, now), now)
	if r.metrics.ReceivedUnique.Load() != 3 || r.metrics.ReceivedOutOfOrder.Load() != 1 ||
		r.metrics.DeliveryAckSent.Load() != 2 || r.metrics.DeliveryAckProcessed.Load() != 0 {
		t.Fatal("received/ACK progress mismatch")
	}
	for i := 0; i < 2; i++ {
		select {
		case frame := <-frames:
			if frame.MsgType != MsgDeliveryAckReq {
				t.Fatalf("unexpected frame %v", frame.MsgType)
			}
			req := c.pendingDelivery[frame.RequestID]
			notify := appendStringField(nil, 1, req.conversationID)
			notify = appendStringField(notify, 2, c.userID)
			notify = appendStringField(notify, 3, c.deviceID)
			notify = appendInt64Field(notify, 4, req.seq)
			response := TCPFrame{MsgType: MsgDeliveryNotify, RequestID: frame.RequestID, Payload: notify}
			r.handleFrame(c, response)
			if c.conversations[req.conversationID].maxAckProcessedSeq != req.seq {
				t.Fatal("processed watermark mismatch")
			}
			r.handleFrame(c, response)
		case <-time.After(time.Second):
			t.Fatal("ACK not sent")
		}
	}
	if r.metrics.DeliveryAckProcessed.Load() != 2 || r.metrics.ProtocolErrors.Load() != 2 {
		t.Fatal("duplicate ACK response must not count as processed")
	}
}

func TestReconciliationRequiresExactIdentity(t *testing.T) {
	r := testRunner(t)
	r.cfg.SendDeliveryAck = false
	sender, recipient := r.clients[0], r.clients[1]
	r.metrics.AuthOk.Store(2)
	r.metrics.ChatSent.Store(1)
	now := time.Now()
	reqID := "req"
	sender.pending[reqID] = pendingSend{"client", now.UnixNano() - 1000}
	ack := appendStringField(nil, 1, "server")
	ack = appendStringField(ack, 2, "client")
	ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
	r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: reqID, Payload: ack})
	r.handleRecvMessage(recipient, recvPayload("client", "server", sender.userID, recipient.userID, 7, now.UnixNano()), now.UnixNano())
	summary := r.buildSummary(now, now, nil)
	if !summary.Passed {
		t.Fatalf("valid delivery failed: %+v", summary.FailureReasons)
	}
	// 已发回执全部处理，仍有未发送回执的更高位点。
	r.cfg.SendDeliveryAck = true
	progress := recipient.conversations[recipient.convID]
	progress.maxAckSentSeq = 6
	progress.maxAckProcessedSeq = 6
	r.metrics.DeliveryAckSent.Store(1)
	r.metrics.DeliveryAckProcessed.Store(1)
	if summary := r.buildSummary(now, now, nil); summary.Passed {
		t.Fatal("incomplete conversation watermark passed")
	}
	r.cfg.SendDeliveryAck = false
	// 总数相等，但实际收到另一个 ID。
	delete(recipient.received, "server")
	recipient.received["wrong"] = receivedIdentity{"client", sender.userID, recipient.userID}
	summary = r.buildSummary(now, now, nil)
	if summary.Passed || summary.ReceivedMissing != 1 || summary.ReceivedUnexpected != 1 {
		t.Fatalf("reconciliation should fail: %+v", summary)
	}
}

func TestEmptyMessageLoadFails(t *testing.T) {
	r := testRunner(t)
	r.metrics.AuthOk.Store(2)
	now := time.Now()
	if summary := r.buildSummary(now, now, nil); summary.Passed {
		t.Fatal("empty message load passed")
	}
	r.cfg.RatePerSec = 0
	if summary := r.buildSummary(now, now, nil); !summary.Passed {
		t.Fatalf("connection-only load failed: %+v", summary.FailureReasons)
	}
}

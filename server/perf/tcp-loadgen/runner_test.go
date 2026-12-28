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

func groupRecvPayload(clientID, serverID, sender, groupID string, seq int64, now int64) []byte {
	payload := appendStringField(nil, 1, clientID)
	payload = appendStringField(payload, 2, serverID)
	payload = appendStringField(payload, 3, sender)
	payload = appendStringField(payload, 5, groupID)
	content := binary.BigEndian.AppendUint64(nil, uint64(now-2000))
	payload = appendBytesField(payload, 6, content)
	payload = appendInt64Field(payload, 7, ContentTypeText)
	payload = appendInt64Field(payload, 8, ChatTypeGroup)
	return appendInt64Field(payload, 17, seq)
}

func TestHotspotSeparatesHotAndColdLatencyMetrics(t *testing.T) {
	r, err := NewRunner(RunConfig{
		RunID: "hot", Scenario: ScenarioDirect, Connections: 4, Addrs: []string{"unused"},
		RatePerSec: 10, SendDeliveryAck: false, HotRatio: 0.5, HotPairs: 1,
		Token: TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60},
	})
	if err != nil {
		t.Fatal(err)
	}
	if !r.clients[0].isHot || !r.clients[1].isHot || r.clients[2].isHot || r.clients[3].isHot {
		t.Fatal("hot/cold client partition mismatch")
	}
	r.metrics.AuthOk.Store(4)
	r.metrics.ChatSent.Store(2)
	r.metrics.HotChatSent.Store(1)
	r.metrics.ColdChatSent.Store(1)

	now := time.Now()
	nowNs := now.UnixNano()
	for _, pair := range [][2]int{{0, 1}, {2, 3}} {
		sender, recv := r.clients[pair[0]], r.clients[pair[1]]
		reqID := "r-" + sender.userID
		srvID := "srv-" + sender.userID
		cliID := "cli-" + sender.userID
		sender.pending[reqID] = pendingSend{cliID, nowNs - int64(5*time.Millisecond)}
		ack := appendStringField(nil, 1, srvID)
		ack = appendStringField(ack, 2, cliID)
		ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
		r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: reqID, Payload: ack})
		r.handleRecvMessage(recv, recvPayload(cliID, srvID, sender.userID, recv.userID, 1, nowNs), nowNs)
	}

	summary := r.buildSummary(now, now, nil)
	if !summary.Passed || summary.Hotspot == nil {
		t.Fatalf("expected hotspot summary pass, got passed=%v reasons=%+v", summary.Passed, summary.FailureReasons)
	}
	if summary.Hotspot.HotReceived != 1 || summary.Hotspot.ColdReceived != 1 ||
		summary.Hotspot.HotAckLatency.Count != 1 || summary.Hotspot.ColdAckLatency.Count != 1 ||
		summary.Hotspot.HotE2ELatency.Count != 1 || summary.Hotspot.ColdE2ELatency.Count != 1 {
		t.Fatalf("unexpected hotspot metrics: %+v", summary.Hotspot)
	}
}

func TestNormalGroupReconciliationAccountsExactFanout(t *testing.T) {
	r, err := NewRunner(RunConfig{
		RunID: "ng", Scenario: ScenarioNormalGroup, Connections: 3, GroupSize: 3, GroupID: "grp-3",
		Addrs: []string{"unused"}, RatePerSec: 1, SendDeliveryAck: false,
		Token: TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60},
	})
	if err != nil {
		t.Fatal(err)
	}
	r.metrics.AuthOk.Store(3)
	r.metrics.ChatSent.Store(1)
	now := time.Now()
	nowNs := now.UnixNano()

	sender := r.clients[0]
	sender.pending["req-1"] = pendingSend{"cli-1", nowNs - 1000}
	ack := appendStringField(nil, 1, "srv-g1")
	ack = appendStringField(ack, 2, "cli-1")
	ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
	r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: "req-1", Payload: ack})

	// 仅成员 1 收到，成员 2 漏收 -> 必须核账失败（ExpectedDeliveries=2, Missing=1）
	r.handleRecvMessage(r.clients[1], groupRecvPayload("cli-1", "srv-g1", sender.userID, "grp-3", 1, nowNs), nowNs)
	partial := r.buildSummary(now, now, nil)
	if partial.Passed || partial.ExpectedDeliveries != 2 || partial.ReceivedMissing != 1 {
		t.Fatalf("partial fanout should fail: %+v", partial)
	}

	// 成员 2 收到后，2/2 应收完整 -> 通过
	r.handleRecvMessage(r.clients[2], groupRecvPayload("cli-1", "srv-g1", sender.userID, "grp-3", 1, nowNs), nowNs)
	full := r.buildSummary(now, now, nil)
	if !full.Passed || full.Group == nil || full.Group.FanoutFactor != 2 || full.DeliveryReceiveRate != 1 {
		t.Fatalf("full normal-group fanout failed: %+v reasons=%+v", full.Group, full.FailureReasons)
	}
}

func TestSuperGroupNudgeTrackingAndSampleSelection(t *testing.T) {
	r, err := NewRunner(RunConfig{
		RunID: "sg", Scenario: ScenarioSuperGroup, Connections: 5, GroupSize: 5, GroupID: "mega-5",
		Addrs: []string{"unused"}, RatePerSec: 1, SendDeliveryAck: false,
		Token: TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60},
	})
	if err != nil {
		t.Fatal(err)
	}
	r.metrics.AuthOk.Store(5)
	r.metrics.ChatSent.Store(1)
	now := time.Now()
	nowNs := now.UnixNano()

	sender := r.clients[0]
	sender.pending["req-1"] = pendingSend{"cli-1", nowNs - 1000}
	ack := appendStringField(nil, 1, "srv-sg1")
	ack = appendStringField(ack, 2, "cli-1")
	ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
	r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: "req-1", Payload: ack})

	nudge := appendStringField(nil, 2, "nudge:g:mega-5:1")
	nudge = appendStringField(nudge, 5, "mega-5")
	nudge = appendInt64Field(nudge, 7, ContentTypeSeqNudge)
	nudge = appendInt64Field(nudge, 8, ChatTypeGroup)
	nudge = appendInt64Field(nudge, 17, 1)
	for i := 1; i < 5; i++ {
		r.handleRecvMessage(r.clients[i], nudge, nowNs)
	}
	r.superPull = &superGroupPullOutcome{sampled: 3, converged: 3}

	summary := r.buildSummary(now, now, nil)
	if !summary.Passed || summary.SuperGroup == nil {
		t.Fatalf("super-group summary failed: %+v reasons=%+v", summary.SuperGroup, summary.FailureReasons)
	}
	if summary.SuperGroup.NudgesReceived != 4 || summary.SuperGroup.NudgeDistinctRecipients != 4 ||
		summary.SuperGroup.NudgeMaxSeqObserved != 1 || summary.ReceivedUnique != 0 {
		t.Fatalf("unexpected super-group stats: %+v", summary.SuperGroup)
	}

	indices := selectSuperGroupSampleIndices(1000, 10)
	if len(indices) != 10 || indices[0] != 0 || indices[1] != 999 || indices[2] != 500 {
		t.Fatalf("sample indices must include head/tail/mid: %+v", indices)
	}
}

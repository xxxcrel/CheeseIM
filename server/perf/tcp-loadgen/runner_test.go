package main

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"math"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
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

func TestDeliveryAckErrorResponseAccounting(t *testing.T) {
	r := testRunner(t)
	c := r.clients[0]
	c.authenticated.Store(true)
	c.pendingDelivery["d000000000000001"] = deliveryRequest{"conv", 7}
	c.pendingDelivery["d000000000000002"] = deliveryRequest{"conv", 8}
	r.pendingCount.Store(2)
	r.metrics.DeliveryAckSent.Store(2)
	errorPayload := appendInt64Field(nil, 1, 1902)

	r.handleFrame(c, TCPFrame{MsgType: MsgErrorResp, RequestID: "d000000000000001", Payload: errorPayload})
	if r.metrics.DeliveryAckRejected.Load() != 1 || r.pendingCount.Load() != 1 {
		t.Fatal("matching delivery ACK error must be rejected and released")
	}
	if _, exists := c.pendingDelivery["d000000000000001"]; exists {
		t.Fatal("rejected delivery ACK must leave the pending map")
	}

	// 重复响应和无关请求只能增加总错误数，不能重复释放在途回执。
	r.handleFrame(c, TCPFrame{MsgType: MsgErrorResp, RequestID: "d000000000000001", Payload: errorPayload})
	r.handleFrame(c, TCPFrame{MsgType: MsgErrorResp, RequestID: "unrelated", Payload: errorPayload})
	if r.metrics.DeliveryAckRejected.Load() != 1 || r.pendingCount.Load() != 1 {
		t.Fatal("unmatched error responses must not change delivery ACK accounting")
	}

	summary := r.buildSummary(time.Now(), time.Now(), nil)
	if summary.DeliveryAckRejected != 1 || summary.DeliveryAckPending != 1 || summary.ServerErrors != 3 {
		t.Fatalf("rejected, pending, and total error counts should remain distinct: %+v", summary)
	}
	if summary.Passed || !strings.Contains(strings.Join(summary.FailureReasons, " "), "rejected=1 pending=1") {
		t.Fatalf("rejected or pending delivery ACKs must keep the run failed: %+v", summary.FailureReasons)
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
	r.ledger = deliveryLedger{seed: r.ledger.seed}
	r.ledger.add(ledgerEvent{Device: sender.idx, Accepted: true, ServerID: "server", ClientID: "client"})
	r.ledger.add(ledgerEvent{Device: recipient.idx, ServerID: "wrong", ClientID: "client", Sender: sender.userID, Target: recipient.userID})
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

func TestReconnectStormSummaryAccounting(t *testing.T) {
	r, err := NewRunner(RunConfig{
		RunID: "reconn", Scenario: ScenarioReconnectStorm, Connections: 10,
		Addrs: []string{"unused"}, ReconnectRounds: 2, ReconnectStormRamp: 2 * time.Second,
		Token: TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60},
	})
	if err != nil {
		t.Fatal(err)
	}
	r.metrics.AuthOk.Store(10)
	r.reconnectStats = &reconnectStormState{totalStormSec: 4.0}
	r.reconnectStats.connected.Store(20)
	r.reconnectStats.authOk.Store(20)
	r.reconnectStats.httpAttempted.Store(10)
	r.reconnectStats.httpOk.Store(10)
	now := time.Now()
	summary := r.buildSummary(now, now, nil)
	if !summary.Passed || summary.ReconnectStorm == nil {
		t.Fatalf("expected reconnect-storm summary pass, got %+v reasons=%+v", summary.ReconnectStorm, summary.FailureReasons)
	}
	if summary.ReconnectStorm.EffectiveReconnectRatePerSec != 5 || summary.ReconnectStorm.ReconnectAuthSuccessRate != 1 {
		t.Fatalf("unexpected reconnect storm stats: %+v", summary.ReconnectStorm)
	}
}

func TestIntervalSnapshotDeltaWindowAccounting(t *testing.T) {
	r, err := NewRunner(RunConfig{
		RunID: "t4", Scenario: ScenarioDirect, Connections: 2, Addrs: []string{"unused"},
		RatePerSec: 10, SendDeliveryAck: false, ProgressInterval: 30 * time.Second,
		Token: TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60},
	})
	if err != nil {
		t.Fatal(err)
	}

	t0 := time.Now()
	st := &intervalSamplerState{sendStart: t0, lastTick: t0}

	// 窗口 1：100 条快延迟样本（ack=2ms, e2e=4ms）
	r.metrics.ChatSent.Add(100)
	r.metrics.BrokerAccepted.Add(100)
	r.metrics.ReceivedUnique.Add(100)
	r.metrics.ActiveConnections.Store(2)
	for i := 0; i < 100; i++ {
		r.metrics.RecordIntervalAckNs(int64(2 * time.Millisecond))
		r.metrics.RecordIntervalE2ENs(int64(4 * time.Millisecond))
	}
	snap1 := r.captureIntervalSnapshot(st, t0.Add(30*time.Second))
	if snap1.Index != 1 || snap1.ElapsedSec != 30 || snap1.Sent != 100 || snap1.SentDelta != 100 ||
		snap1.Acked != 100 || snap1.Delivered != 100 || snap1.SendErrors != 0 || snap1.Disconnects != 0 {
		t.Fatalf("unexpected interval 1 snapshot: %+v", snap1)
	}
	if snap1.AckP99Ms < 1.5 || snap1.AckP99Ms > 3.0 || snap1.E2EP99Ms < 3.5 || snap1.E2EP99Ms > 5.0 {
		t.Fatalf("interval 1 latency out of expected window: ackP99=%.2f e2eP99=%.2f", snap1.AckP99Ms, snap1.E2EP99Ms)
	}
	if snap1.Goroutines <= 0 || snap1.HeapAllocMB <= 0 {
		t.Fatalf("runtime metrics not populated: goroutines=%d heap=%.2f", snap1.Goroutines, snap1.HeapAllocMB)
	}

	// 窗口 2：50 条慢延迟样本（ack=45ms, e2e=80ms）+ 1 次错误与断连，确认窗口直方图已重置不受窗口 1 稀释
	r.metrics.ChatSent.Add(50)
	r.metrics.BrokerAccepted.Add(49)
	r.metrics.ReceivedUnique.Add(49)
	r.metrics.ChatSendFailed.Add(1)
	r.metrics.UnexpectedDisconnects.Add(1)
	for i := 0; i < 49; i++ {
		r.metrics.RecordIntervalAckNs(int64(45 * time.Millisecond))
		r.metrics.RecordIntervalE2ENs(int64(80 * time.Millisecond))
	}
	snap2 := r.captureIntervalSnapshot(st, t0.Add(60*time.Second))
	if snap2.Index != 2 || snap2.ElapsedSec != 60 || snap2.Sent != 150 || snap2.SentDelta != 50 ||
		snap2.AckedDelta != 49 || snap2.DeliveredDelta != 49 || snap2.SendErrors != 1 || snap2.Disconnects != 1 {
		t.Fatalf("unexpected interval 2 snapshot: %+v", snap2)
	}
	if snap2.AckP99Ms < 40 || snap2.E2EP99Ms < 75 {
		t.Fatalf("interval 2 latency should reflect delta-window drift, got ackP99=%.2f e2eP99=%.2f", snap2.AckP99Ms, snap2.E2EP99Ms)
	}

	r.intervals = append(r.intervals, snap1, snap2)
	summary := r.buildSummary(t0, t0.Add(60*time.Second), nil)
	if len(summary.Intervals) != 2 || summary.Intervals[1].AckP99Ms != snap2.AckP99Ms {
		t.Fatalf("summary intervals missing or mismatched: %+v", summary.Intervals)
	}
}

func TestMixedCohortPartitioningAndScaling(t *testing.T) {
	baseToken := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}

	// 1) 标准 10000 连接配比
	pFull, err := planMixedCohorts(RunConfig{
		Scenario:              ScenarioMixed,
		Connections:           10000,
		MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize:  200,
		MixedSuperGroupSize:   1000,
		MixedReadRatio:        1.0,
	})
	if err != nil {
		t.Fatalf("full mixed plan failed: %v", err)
	}
	if pFull.singleConns != 5800 || pFull.multiConns != 3000 || pFull.normalConns != 200 || pFull.superConns != 1000 {
		t.Fatalf("unexpected full mixed plan: %+v", pFull)
	}

	// 2) 小规模 20 连接自动平滑缩放（默认群规模 200/1000 超过连接总数）
	pSmall, err := planMixedCohorts(RunConfig{
		Scenario:              ScenarioMixed,
		Connections:           20,
		MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize:  200,
		MixedSuperGroupSize:   1000,
		MixedReadRatio:        1.0,
	})
	if err != nil {
		t.Fatalf("small mixed plan failed: %v", err)
	}
	if pSmall.singleConns+pSmall.multiConns+pSmall.normalConns+pSmall.superConns != 20 ||
		pSmall.singleConns < 2 || pSmall.singleConns%2 != 0 ||
		pSmall.multiConns < 4 || pSmall.multiConns%4 != 0 ||
		pSmall.normalConns < 2 || pSmall.superConns < 2 {
		t.Fatalf("invalid scaled mixed plan for 20 conns: %+v", pSmall)
	}

	// 3) 最小 10 连接四队列边界（2 + 4 + 2 + 2）
	pMin, err := planMixedCohorts(RunConfig{
		Scenario:              ScenarioMixed,
		Connections:           10,
		MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize:  200,
		MixedSuperGroupSize:   1000,
		MixedReadRatio:        1.0,
	})
	if err != nil {
		t.Fatalf("min mixed plan failed: %v", err)
	}
	if pMin.singleConns != 2 || pMin.multiConns != 4 || pMin.normalConns != 2 || pMin.superConns != 2 {
		t.Fatalf("unexpected min mixed plan: %+v", pMin)
	}

	// 4) 连接数不足时清晰报错
	if _, err := planMixedCohorts(RunConfig{
		Scenario:              ScenarioMixed,
		Connections:           8,
		MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize:  200,
		MixedSuperGroupSize:   1000,
	}); err == nil {
		t.Fatal("expected error for connections=8 with all 4 cohorts requested")
	}

	// 5) 速率分配：充足速率保持群目标速率；小速率平滑缩放不饿死直聊
	r, err := NewRunner(RunConfig{
		RunID: "mixrate", Scenario: ScenarioMixed, Connections: 10000, Addrs: []string{"unused"},
		RatePerSec: 500, MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize: 200, MixedNormalGroupRate: 10,
		MixedSuperGroupSize: 1000, MixedSuperGroupRate: 5,
		MixedReadRatio: 1.0, Token: baseToken,
	})
	if err != nil {
		t.Fatal(err)
	}
	sr, mr, nr, sgr := r.computeMixedStageRates(500)
	if nr != 10 || sgr != 5 || sr+mr+nr+sgr != 500 || sr <= 0 || mr <= 0 {
		t.Fatalf("unexpected 500/s mixed rates: single=%d multi=%d normal=%d super=%d", sr, mr, nr, sgr)
	}
	sr2, mr2, nr2, sgr2 := r.computeMixedStageRates(8)
	if sr2+mr2+nr2+sgr2 != 8 || sr2 < 1 || mr2 < 1 || nr2 < 1 || sgr2 < 1 {
		t.Fatalf("unexpected 8/s scaled mixed rates: single=%d multi=%d normal=%d super=%d", sr2, mr2, nr2, sgr2)
	}
}

func decodeJWTClaimsForTest(t *testing.T, tok string) jwtClaims {
	t.Helper()
	parts := strings.Split(tok, ".")
	if len(parts) != 3 {
		t.Fatalf("invalid jwt token parts: %d", len(parts))
	}
	raw, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatalf("decode jwt payload: %v", err)
	}
	var claims jwtClaims
	if err := json.Unmarshal(raw, &claims); err != nil {
		t.Fatalf("unmarshal jwt claims: %v", err)
	}
	return claims
}

func TestMixedMultiDeviceDualPlatformTokens(t *testing.T) {
	tokCfg := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}
	r, err := NewRunner(RunConfig{
		RunID: "mdev", Scenario: ScenarioMixed, Connections: 10, Addrs: []string{"unused"},
		PlatformID: PlatformIOS, MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize: 2, MixedSuperGroupSize: 2, MixedReadRatio: 1.0,
		Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	base := r.mixedPlan.multiStart
	a1, a2 := r.clients[base], r.clients[base+1]
	b1, b2 := r.clients[base+2], r.clients[base+3]
	if a1.userID != a2.userID || b1.userID != b2.userID || a1.userID == b1.userID {
		t.Fatalf("multi-device pair userIDs invalid: a1=%s a2=%s b1=%s b2=%s", a1.userID, a2.userID, b1.userID, b2.userID)
	}
	if a1.deviceID == a2.deviceID {
		t.Fatalf("multi-device devices must differ: %s", a1.deviceID)
	}
	cA1 := decodeJWTClaimsForTest(t, a1.token)
	cA2 := decodeJWTClaimsForTest(t, a2.token)
	if cA1.Sub != cA2.Sub || cA1.Did == cA2.Did || cA1.Pid != PlatformIOS || cA2.Pid != PlatformWeb {
		t.Fatalf("dual-platform JWT claims mismatch: cA1=%+v cA2=%+v", cA1, cA2)
	}

	// 当主平台为 WEB(5) 时，副平台自动切至 IOS(1)，避免同大类互踢。
	rWeb, err := NewRunner(RunConfig{
		RunID: "mdev-web", Scenario: ScenarioMixed, Connections: 10, Addrs: []string{"unused"},
		PlatformID: PlatformWeb, MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize: 2, MixedSuperGroupSize: 2, MixedReadRatio: 1.0,
		Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	if rWeb.mixedPlatforms != [2]int{PlatformWeb, PlatformIOS} {
		t.Fatalf("expected [WEB, IOS], got %+v", rWeb.mixedPlatforms)
	}
}

func TestMixedReportReconciliationAndPassCriteria(t *testing.T) {
	tokCfg := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}
	r, err := NewRunner(RunConfig{
		RunID: "mixok", Scenario: ScenarioMixed, Connections: 12, Addrs: []string{"unused"},
		RatePerSec: 20, SendDeliveryAck: false,
		MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize:  3, MixedNormalGroupRate: 5,
		MixedSuperGroupSize: 3, MixedSuperGroupRate: 2,
		MixedReadRatio: 1.0, Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	p := r.mixedPlan
	if p.singleConns != 2 || p.multiConns != 4 || p.normalConns != 3 || p.superConns != 3 {
		t.Fatalf("unexpected 12-conn mixed plan: %+v", p)
	}

	// 给需要发 CHAT_READ 的收件人挂接内存管道并丢弃对端数据，验证真实发出 MsgReadMsgReq 帧。
	attachPipe := func(c *clientConn) chan TCPFrame {
		cli, srv := net.Pipe()
		c.conn = cli
		t.Cleanup(func() {
			_ = cli.Close()
			_ = srv.Close()
		})
		ch := make(chan TCPFrame, 8)
		go func() {
			for {
				f, err := ReadTCPFrame(srv)
				if err != nil {
					return
				}
				ch <- f
			}
		}()
		return ch
	}

	singleSender, singleRecv := r.clients[p.singleStart], r.clients[p.singleStart+1]
	singleReadCh := attachPipe(singleRecv)

	mBase := p.multiStart
	a1, a2, b1, b2 := r.clients[mBase], r.clients[mBase+1], r.clients[mBase+2], r.clients[mBase+3]

	ng0, ng1, ng2 := r.clients[p.normalStart], r.clients[p.normalStart+1], r.clients[p.normalStart+2]
	ng1ReadCh := attachPipe(ng1)
	ng2ReadCh := attachPipe(ng2)

	sg0, sg1, sg2 := r.clients[p.superStart], r.clients[p.superStart+1], r.clients[p.superStart+2]

	r.metrics.AuthOk.Store(12)
	now := time.Now()
	nowNs := now.UnixNano()

	acceptMsg := func(sender *clientConn, reqID, cliID, srvID string) {
		r.metrics.ChatSent.Add(1)
		switch sender.cohort {
		case cohortDirectSingle:
			r.metrics.MixedSingleSent.Add(1)
		case cohortDirectMulti:
			r.metrics.MixedMultiSent.Add(1)
		case cohortNormalGroup:
			r.metrics.MixedNormalGroupSent.Add(1)
		case cohortSuperGroup:
			r.metrics.MixedSuperGroupSent.Add(1)
		}
		sender.pending[reqID] = pendingSend{cliID, nowNs - int64(2*time.Millisecond)}
		ack := appendStringField(nil, 1, srvID)
		ack = appendStringField(ack, 2, cliID)
		ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
		r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: reqID, Payload: ack})
	}

	// 1) 单端 1v1 发送并送达 + CHAT_READ
	acceptMsg(singleSender, "req-s1", "cli-s1", "srv-s1")
	r.handleRecvMessage(singleRecv, recvPayload("cli-s1", "srv-s1", singleSender.userID, singleRecv.userID, 1, nowNs), nowNs)
	select {
	case f := <-singleReadCh:
		if f.MsgType != MsgReadMsgReq {
			t.Fatalf("expected MsgReadMsgReq from single direct recv, got %d", f.MsgType)
		}
	case <-time.After(time.Second):
		t.Fatal("single direct recipient did not send CHAT_READ")
	}

	// 2) 多端 1v1：A@dev1 -> B；先只投递给 B@dev1（漏掉 B@dev2），另模拟 A@dev1 与 A@dev2 均收到自同步回显
	acceptMsg(a1, "req-m1", "cli-m1", "srv-m1")
	multiPayload := recvPayload("cli-m1", "srv-m1", a1.userID, b1.userID, 1, nowNs)
	r.handleRecvMessage(b1, multiPayload, nowNs)
	r.handleRecvMessage(a1, multiPayload, nowNs) // 源设备回显（不应计入 SelfEchoReceived）
	r.handleRecvMessage(a2, multiPayload, nowNs) // 对端设备回显（计入 SelfEchoReceived=1）

	// 3) 普通群：ng0 发送，ng1 与 ng2 均收到并触发节流 CHAT_READ
	acceptMsg(ng0, "req-ng1", "cli-ng1", "srv-ng1")
	ngPayload := groupRecvPayload("cli-ng1", "srv-ng1", ng0.userID, r.mixedNormalGroupID, 1, nowNs)
	r.handleRecvMessage(ng1, ngPayload, nowNs)
	r.handleRecvMessage(ng2, ngPayload, nowNs)
	// 紧接第二条消息在 500ms 节流窗口内，不应重复刷 CHAT_READ
	acceptMsg(ng0, "req-ng2", "cli-ng2", "srv-ng2")
	ngPayload2 := groupRecvPayload("cli-ng2", "srv-ng2", ng0.userID, r.mixedNormalGroupID, 2, nowNs+int64(10*time.Millisecond))
	r.handleRecvMessage(ng1, ngPayload2, nowNs+int64(10*time.Millisecond))
	r.handleRecvMessage(ng2, ngPayload2, nowNs+int64(10*time.Millisecond))
	for _, ch := range []chan TCPFrame{ng1ReadCh, ng2ReadCh} {
		select {
		case f := <-ch:
			if f.MsgType != MsgReadMsgReq {
				t.Fatalf("expected MsgReadMsgReq from normal group member, got %d", f.MsgType)
			}
		case <-time.After(time.Second):
			t.Fatal("normal group member did not send initial CHAT_READ")
		}
		select {
		case extra := <-ch:
			t.Fatalf("expected throttled normal-group CHAT_READ, got extra frame %d", extra.MsgType)
		case <-time.After(30 * time.Millisecond):
		}
	}

	// 4) 超级群：sg0 发送，sg1/sg2 收到 SEQ_NUDGE，排空 HTTP 拉取校验收敛
	acceptMsg(sg0, "req-sg1", "cli-sg1", "srv-sg1")
	nudge := appendStringField(nil, 2, "nudge:g:"+r.mixedSuperGroupID+":1")
	nudge = appendStringField(nudge, 5, r.mixedSuperGroupID)
	nudge = appendInt64Field(nudge, 7, ContentTypeSeqNudge)
	nudge = appendInt64Field(nudge, 8, ChatTypeGroup)
	nudge = appendInt64Field(nudge, 17, 1)
	r.handleRecvMessage(sg1, nudge, nowNs)
	r.handleRecvMessage(sg2, nudge, nowNs)
	r.superPull = &superGroupPullOutcome{sampled: 2, converged: 2}

	// 此时 B@dev2 漏收 -> 必须判失败！
	partial := r.buildSummary(now, now, nil)
	if partial.Passed || partial.ReceivedMissing != 1 || partial.Mixed == nil ||
		partial.Mixed.DirectMultiDevice.RecipientDevicesExpected != 2 ||
		partial.Mixed.DirectMultiDevice.RecipientDevicesReceived != 1 ||
		partial.Mixed.DirectMultiDevice.SelfEchoReceived != 1 {
		t.Fatalf("partial multi-device fanout should fail cleanly: passed=%v missing=%d mixed=%+v",
			partial.Passed, partial.ReceivedMissing, partial.Mixed)
	}

	// 补齐 B@dev2 投递 -> 四队列全通过！
	r.handleRecvMessage(b2, multiPayload, nowNs)
	full := r.buildSummary(now, now, nil)
	if !full.Passed || full.Mixed == nil {
		t.Fatalf("full mixed summary should pass, got reasons=%+v mixed=%+v", full.FailureReasons, full.Mixed)
	}
	m := full.Mixed
	if m.DirectSingleDevice.Connections != 2 || m.DirectSingleDevice.Sent != 1 ||
		m.DirectSingleDevice.Delivered != 1 || m.DirectSingleDevice.ReadAcksSent != 1 {
		t.Fatalf("unexpected directSingleDevice report: %+v", m.DirectSingleDevice)
	}
	if m.DirectMultiDevice.Users != 2 || m.DirectMultiDevice.Connections != 4 ||
		m.DirectMultiDevice.RecipientDevicesExpected != 2 ||
		m.DirectMultiDevice.RecipientDevicesReceived != 2 ||
		m.DirectMultiDevice.SelfEchoReceived != 1 {
		t.Fatalf("unexpected directMultiDevice report: %+v", m.DirectMultiDevice)
	}
	if m.NormalGroup.Members != 3 || m.NormalGroup.Sent != 2 ||
		m.NormalGroup.ExpectedDeliveries != 4 || m.NormalGroup.ReceivedDeliveries != 4 ||
		m.NormalGroup.ReadAcksSent != 2 {
		t.Fatalf("unexpected normalGroup report: %+v", m.NormalGroup)
	}
	if m.SuperGroup.Members != 3 || m.SuperGroup.Sent != 1 ||
		m.SuperGroup.NudgeReceived != 2 || m.SuperGroup.MembersNudged != 2 ||
		m.SuperGroup.PullSampleOK != 2 || m.SuperGroup.PullSampleTotal != 2 {
		t.Fatalf("unexpected superGroup report: %+v", m.SuperGroup)
	}

	// 若出现多端互踢（ForceLogouts > 0），mixed 场景必须判失败。
	r.metrics.ForceLogouts.Store(1)
	kicked := r.buildSummary(now, now, nil)
	if kicked.Passed {
		t.Fatal("mixed summary must fail when ForceLogouts > 0")
	}
}

func readNotifyPayload(convID, readerID string, readSeq int64) []byte {
	payload := appendStringField(nil, 1, convID)
	payload = appendStringField(payload, 2, readerID)
	payload = appendInt64Field(payload, 3, readSeq)
	return appendInt64Field(payload, 4, time.Now().UnixMilli())
}

func TestGroupDeliveryAckDisabledAndZeroAttemptInvariant(t *testing.T) {
	tokCfg := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}

	// 1) normal-group 开启 --send-delivery-ack=true 时，实时收包、周期刷新、排空强制刷新均不得发送 CHAT_DELIVERY。
	ng, err := NewRunner(RunConfig{
		RunID: "ng-no-deliv", Scenario: ScenarioNormalGroup, Connections: 3, GroupSize: 3, GroupID: "grp-nodeliv",
		Addrs: []string{"unused"}, RatePerSec: 1, SendDeliveryAck: true, DeliveryAckInterval: 100 * time.Millisecond,
		Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	ng.metrics.AuthOk.Store(3)
	ng.metrics.ChatSent.Store(1)
	for _, c := range ng.clients {
		c.authenticated.Store(true)
	}
	now := time.Now()
	nowNs := now.UnixNano()
	sender := ng.clients[0]
	sender.pending["req-1"] = pendingSend{"cli-1", nowNs - 1000}
	ack := appendStringField(nil, 1, "srv-g1")
	ack = appendStringField(ack, 2, "cli-1")
	ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
	ng.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: "req-1", Payload: ack})

	ng.handleRecvMessage(ng.clients[1], groupRecvPayload("cli-1", "srv-g1", sender.userID, "grp-nodeliv", 1, nowNs), nowNs)
	ng.handleRecvMessage(ng.clients[2], groupRecvPayload("cli-1", "srv-g1", sender.userID, "grp-nodeliv", 1, nowNs), nowNs)
	ng.flushPendingAcks(ng.clients[1], nowNs+int64(time.Second))
	ng.flushAllPendingAcks(nowNs+int64(2*time.Second), true)

	summary := ng.buildSummary(now, now, nil)
	if !summary.Passed || summary.DeliveryAckSent != 0 || summary.GroupDeliveryAckAttempted != 0 {
		t.Fatalf("normal-group with send-delivery-ack=true must send 0 delivery ACKs and pass: passed=%v deliv=%d groupAttempts=%d reasons=%+v",
			summary.Passed, summary.DeliveryAckSent, summary.GroupDeliveryAckAttempted, summary.FailureReasons)
	}

	// 2) super-group 开启 --send-delivery-ack=true 时，同样保持 0 送达回执与 0 尝试。
	sg, err := NewRunner(RunConfig{
		RunID: "sg-no-deliv", Scenario: ScenarioSuperGroup, Connections: 3, GroupSize: 3, GroupID: "sg-nodeliv",
		Addrs: []string{"unused"}, RatePerSec: 1, SendDeliveryAck: true,
		Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	sg.metrics.AuthOk.Store(3)
	sg.metrics.ChatSent.Store(1)
	sg.clients[0].pending["req-1"] = pendingSend{"cli-sg", nowNs - 1000}
	sgAck := appendStringField(nil, 1, "srv-sg")
	sgAck = appendStringField(sgAck, 2, "cli-sg")
	sgAck = appendInt64Field(sgAck, 5, ChatSendBrokerAccepted)
	sg.handleFrame(sg.clients[0], TCPFrame{MsgType: MsgSendMsgResp, RequestID: "req-1", Payload: sgAck})
	nudge := appendStringField(nil, 2, "nudge:g:sg-nodeliv:1")
	nudge = appendStringField(nudge, 5, "sg-nodeliv")
	nudge = appendInt64Field(nudge, 7, ContentTypeSeqNudge)
	nudge = appendInt64Field(nudge, 8, ChatTypeGroup)
	nudge = appendInt64Field(nudge, 17, 1)
	sg.handleRecvMessage(sg.clients[1], nudge, nowNs)
	sg.handleRecvMessage(sg.clients[2], nudge, nowNs)
	sg.flushAllPendingAcks(nowNs+int64(time.Second), true)
	sgSummary := sg.buildSummary(now, now, nil)
	if !sgSummary.Passed || sgSummary.DeliveryAckSent != 0 || sgSummary.GroupDeliveryAckAttempted != 0 {
		t.Fatalf("super-group must keep 0 delivery ACKs: passed=%v deliv=%d groupAttempts=%d reasons=%+v",
			sgSummary.Passed, sgSummary.DeliveryAckSent, sgSummary.GroupDeliveryAckAttempted, sgSummary.FailureReasons)
	}

	// 3) 若任何代码路径尝试对非单聊会话发送 CHAT_DELIVERY，必须拦截、计入 groupDeliveryAckAttempted 并判运行失败。
	for _, convID := range []string{"g:grp-nodeliv", "n:system", "ng:grp-nodeliv"} {
		ng.sendDeliveryAck(ng.clients[1], convID, &conversationProgress{maxReceivedSeq: 1}, nowNs)
	}
	failed := ng.buildSummary(now, now, nil)
	if failed.Passed || failed.GroupDeliveryAckAttempted != 3 || failed.DeliveryAckSent != 0 ||
		!strings.Contains(strings.Join(failed.FailureReasons, " "), "groupDeliveryAckAttempted=3") {
		t.Fatalf("group delivery ACK attempts must fail the run: passed=%v attempts=%d reasons=%+v",
			failed.Passed, failed.GroupDeliveryAckAttempted, failed.FailureReasons)
	}
}

func TestMixedDeliveryAckSingleChatOnlyAndWatermarkVerified(t *testing.T) {
	tokCfg := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}
	r, err := NewRunner(RunConfig{
		RunID: "mixdeliv", Scenario: ScenarioMixed, Connections: 12, Addrs: []string{"unused"},
		RatePerSec: 20, SendDeliveryAck: true,
		MixedMultiDeviceRatio: 0.30,
		MixedNormalGroupSize:  3, MixedNormalGroupRate: 5,
		MixedSuperGroupSize: 3, MixedSuperGroupRate: 2,
		MixedReadRatio: 0, Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	p := r.mixedPlan

	attachPipe := func(c *clientConn) chan TCPFrame {
		cli, srv := net.Pipe()
		c.conn = cli
		t.Cleanup(func() {
			_ = cli.Close()
			_ = srv.Close()
		})
		ch := make(chan TCPFrame, 8)
		go func() {
			for {
				f, err := ReadTCPFrame(srv)
				if err != nil {
					return
				}
				ch <- f
			}
		}()
		return ch
	}

	singleSender, singleRecv := r.clients[p.singleStart], r.clients[p.singleStart+1]
	singleCh := attachPipe(singleRecv)
	mBase := p.multiStart
	a1, b1, b2 := r.clients[mBase], r.clients[mBase+2], r.clients[mBase+3]
	b1Ch := attachPipe(b1)
	b2Ch := attachPipe(b2)
	ng0, ng1, ng2 := r.clients[p.normalStart], r.clients[p.normalStart+1], r.clients[p.normalStart+2]
	ng1Ch := attachPipe(ng1)
	ng2Ch := attachPipe(ng2)

	r.metrics.AuthOk.Store(12)
	now := time.Now()
	nowNs := now.UnixNano()

	acceptMsg := func(sender *clientConn, reqID, cliID, srvID string) {
		r.metrics.ChatSent.Add(1)
		switch sender.cohort {
		case cohortDirectSingle:
			r.metrics.MixedSingleSent.Add(1)
		case cohortDirectMulti:
			r.metrics.MixedMultiSent.Add(1)
		case cohortNormalGroup:
			r.metrics.MixedNormalGroupSent.Add(1)
		}
		sender.pending[reqID] = pendingSend{cliID, nowNs - int64(time.Millisecond)}
		ack := appendStringField(nil, 1, srvID)
		ack = appendStringField(ack, 2, cliID)
		ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
		r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: reqID, Payload: ack})
	}

	acceptMsg(singleSender, "req-s", "cli-s", "srv-s")
	r.handleRecvMessage(singleRecv, recvPayload("cli-s", "srv-s", singleSender.userID, singleRecv.userID, 10, nowNs), nowNs)

	acceptMsg(a1, "req-m", "cli-m", "srv-m")
	multiPayload := recvPayload("cli-m", "srv-m", a1.userID, b1.userID, 20, nowNs)
	r.handleRecvMessage(b1, multiPayload, nowNs)
	r.handleRecvMessage(b2, multiPayload, nowNs)

	acceptMsg(ng0, "req-ng", "cli-ng", "srv-ng")
	ngPayload := groupRecvPayload("cli-ng", "srv-ng", ng0.userID, r.mixedNormalGroupID, 1, nowNs)
	r.handleRecvMessage(ng1, ngPayload, nowNs)
	r.handleRecvMessage(ng2, ngPayload, nowNs)

	// 群成员不得发出 CHAT_DELIVERY
	for _, ch := range []chan TCPFrame{ng1Ch, ng2Ch} {
		select {
		case f := <-ch:
			t.Fatalf("normal group in mixed must not send frame, got %d", f.MsgType)
		case <-time.After(30 * time.Millisecond):
		}
	}

	// 单端与双端收件人发出 CHAT_DELIVERY；先仅回执 singleRecv 和 b1，留 b2 未完成 -> 必须失败。
	respondDelivery := func(c *clientConn, ch chan TCPFrame) {
		select {
		case f := <-ch:
			if f.MsgType != MsgDeliveryAckReq {
				t.Fatalf("expected MsgDeliveryAckReq, got %d", f.MsgType)
			}
			req := c.pendingDelivery[f.RequestID]
			notify := appendStringField(nil, 1, req.conversationID)
			notify = appendStringField(notify, 2, c.userID)
			notify = appendStringField(notify, 3, c.deviceID)
			notify = appendInt64Field(notify, 4, req.seq)
			r.handleFrame(c, TCPFrame{MsgType: MsgDeliveryNotify, RequestID: f.RequestID, Payload: notify})
		case <-time.After(time.Second):
			t.Fatal("expected single-chat CHAT_DELIVERY")
		}
	}
	respondDelivery(singleRecv, singleCh)
	respondDelivery(b1, b1Ch)

	incompleteSummary := r.buildSummary(now, now, nil)
	if incompleteSummary.Passed {
		t.Fatal("mixed summary must fail while single-chat device b2 delivery ACK is pending")
	}

	respondDelivery(b2, b2Ch)
	fullSummary := r.buildSummary(now, now, nil)
	if !fullSummary.Passed {
		t.Fatalf("mixed summary failed after all single-chat delivery ACKs processed: %+v", fullSummary.FailureReasons)
	}
	if fullSummary.DeliveryAckSent != 3 || fullSummary.DeliveryAckProcessed != 3 || fullSummary.GroupDeliveryAckAttempted != 0 {
		t.Fatalf("unexpected delivery ACK counters: sent=%d proc=%d groupAttempts=%d",
			fullSummary.DeliveryAckSent, fullSummary.DeliveryAckProcessed, fullSummary.GroupDeliveryAckAttempted)
	}
}

func TestGroupReadFlagsValidationAndDeterministicCoalescing(t *testing.T) {
	tokCfg := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}

	// 1) 参数校验
	invalidConfigs := []RunConfig{
		{RunID: "bad1", Scenario: ScenarioNormalGroup, Connections: 4, GroupSize: 4, Addrs: []string{"unused"}, GroupReadRatio: -0.1, Token: tokCfg},
		{RunID: "bad2", Scenario: ScenarioNormalGroup, Connections: 4, GroupSize: 4, Addrs: []string{"unused"}, GroupReadRatio: 1.1, Token: tokCfg},
		{RunID: "bad3", Scenario: ScenarioNormalGroup, Connections: 4, GroupSize: 4, Addrs: []string{"unused"}, GroupReadRatio: math.NaN(), Token: tokCfg},
		{RunID: "bad4", Scenario: ScenarioNormalGroup, Connections: 4, GroupSize: 4, Addrs: []string{"unused"}, GroupReadAckInterval: -time.Millisecond, Token: tokCfg},
		{RunID: "bad5", Scenario: ScenarioNormalGroup, Connections: 4, GroupSize: 4, Addrs: []string{"unused"}, SendReadAck: true, GroupReadRatio: 0.5, GroupReadAckInterval: 0, Token: tokCfg},
	}
	for _, cfg := range invalidConfigs {
		if _, err := NewRunner(cfg); err == nil {
			t.Fatalf("expected validation error for config %s", cfg.RunID)
		}
	}

	// 2) 确定性活跃读者子集（5 成员 * 0.4 = 2 名活跃读者：clients[0], clients[1]）
	r, err := NewRunner(RunConfig{
		RunID: "ng-read", Scenario: ScenarioNormalGroup, Connections: 5, GroupSize: 5, GroupID: "grp-read",
		Addrs: []string{"unused"}, RatePerSec: 1, SendDeliveryAck: true,
		SendReadAck: true, GroupReadRatio: 0.4, GroupReadAckInterval: 250 * time.Millisecond,
		Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}
	if !r.clients[0].groupReadActive || !r.clients[1].groupReadActive ||
		r.clients[2].groupReadActive || r.clients[3].groupReadActive || r.clients[4].groupReadActive {
		t.Fatal("expected deterministic first 2 members as active group readers")
	}

	attachPipe := func(c *clientConn) chan TCPFrame {
		cli, srv := net.Pipe()
		c.conn = cli
		c.authenticated.Store(true)
		t.Cleanup(func() {
			_ = cli.Close()
			_ = srv.Close()
		})
		ch := make(chan TCPFrame, 16)
		go func() {
			for {
				f, err := ReadTCPFrame(srv)
				if err != nil {
					return
				}
				ch <- f
			}
		}()
		return ch
	}

	r0Ch := attachPipe(r.clients[0])
	r1Ch := attachPipe(r.clients[1])
	r2Ch := attachPipe(r.clients[2])
	r3Ch := attachPipe(r.clients[3])
	r4Ch := attachPipe(r.clients[4])

	r.metrics.AuthOk.Store(5)
	now := time.Now()
	baseNs := now.UnixNano()

	// 由成员 2 发送 4 条消息，确保活跃读者 0 与 1 均收到全部 4 条消息。
	sender := r.clients[2]
	sendAndFanout := func(idx int, seq int64, recvNs int64) {
		reqID := "req-" + string(rune('a'+idx))
		cliID := "cli-" + string(rune('a'+idx))
		srvID := "srv-" + string(rune('a'+idx))
		r.metrics.ChatSent.Add(1)
		sender.pending[reqID] = pendingSend{cliID, recvNs - 1000}
		ack := appendStringField(nil, 1, srvID)
		ack = appendStringField(ack, 2, cliID)
		ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
		r.handleFrame(sender, TCPFrame{MsgType: MsgSendMsgResp, RequestID: reqID, Payload: ack})
		p := groupRecvPayload(cliID, srvID, sender.userID, "grp-read", seq, recvNs)
		for _, m := range r.clients {
			if m == sender {
				continue
			}
			r.handleRecvMessage(m, p, recvNs)
		}
	}

	// seq=1 (t=0): 首次收到 -> 立即发出 seq=1 已读回执
	sendAndFanout(0, 1, baseNs)
	// seq=2 (t=50ms), seq=3 (t=100ms): 在 250ms 合并窗口内 -> 节流不发
	sendAndFanout(1, 2, baseNs+int64(50*time.Millisecond))
	sendAndFanout(2, 3, baseNs+int64(100*time.Millisecond))

	// 非活跃读者 3/4 不得发送任何帧（既无 delivery 也无 read）
	for _, ch := range []chan TCPFrame{r2Ch, r3Ch, r4Ch} {
		select {
		case f := <-ch:
			t.Fatalf("inactive reader must not send frame, got %d", f.MsgType)
		case <-time.After(25 * time.Millisecond):
		}
	}

	// 停发快照：排空刷新前记录停发期快照
	r.stopSend = r.captureStopSendSnapshot(now)

	// t=260ms：周期刷新应合并发送 seq=3
	r.flushPendingAcks(r.clients[0], baseNs+int64(260*time.Millisecond))
	r.flushPendingAcks(r.clients[1], baseNs+int64(260*time.Millisecond))

	// seq=4 (t=300ms)：间隔未满 250ms 再次节流，随后由排空末次强制刷新发出 seq=4
	sendAndFanout(3, 4, baseNs+int64(300*time.Millisecond))
	r.flushAllPendingAcks(baseNs+int64(310*time.Millisecond), true)

	convID := GroupConversationID("grp-read")
	checkReaderFrames := func(c *clientConn, ch chan TCPFrame, wantSeqs []int64) {
		for _, wantSeq := range wantSeqs {
			select {
			case f := <-ch:
				if f.MsgType != MsgReadMsgReq {
					t.Fatalf("expected MsgReadMsgReq, got %d", f.MsgType)
				}
				req := c.pendingRead[f.RequestID]
				if req.conversationID != convID || req.seq != wantSeq {
					t.Fatalf("unexpected read request %+v, want seq=%d", req, wantSeq)
				}
				r.handleFrame(c, TCPFrame{
					MsgType:   MsgReadNotify,
					RequestID: f.RequestID,
					Payload:   readNotifyPayload(convID, c.userID, req.seq),
				})
			case <-time.After(time.Second):
				t.Fatalf("timed out waiting for MsgReadMsgReq seq=%d on %s", wantSeq, c.userID)
			}
		}
		select {
		case extra := <-ch:
			t.Fatalf("unexpected extra frame %d for %s", extra.MsgType, c.userID)
		case <-time.After(20 * time.Millisecond):
		}
	}

	checkReaderFrames(r.clients[0], r0Ch, []int64{1, 3, 4})
	checkReaderFrames(r.clients[1], r1Ch, []int64{1, 3, 4})

	summary := r.buildSummary(now, now.Add(time.Second), nil)
	if !summary.Passed {
		t.Fatalf("normal-group read coalescing summary failed: %+v", summary.FailureReasons)
	}
	if summary.GroupDeliveryAckAttempted != 0 || summary.DeliveryAckSent != 0 ||
		summary.ReadAckSent != 6 || summary.ReadAckProcessed != 6 ||
		summary.ReadAckRejected != 0 || summary.ReadAckPending != 0 ||
		summary.GroupReadActiveReaders != 2 {
		t.Fatalf("unexpected read accounting: %+v", summary)
	}
	if summary.Group == nil || summary.Group.GroupReadActiveReaders != 2 ||
		summary.Group.ReadAckMatchedReaders != 2 ||
		summary.Group.ReadVisibleMinSeq != 4 || summary.Group.ReadVisibleMaxSeq != 4 ||
		summary.Group.ReadSentMinSeq != 4 || summary.Group.ReadSentMaxSeq != 4 ||
		summary.Group.ReadProcessedMinSeq != 4 || summary.Group.ReadProcessedMaxSeq != 4 {
		t.Fatalf("unexpected group read watermark summary: %+v", summary.Group)
	}
	if summary.StopSend == nil || summary.StopSend.BrokerAccepted != 3 || summary.BrokerAccepted != 4 {
		t.Fatalf("expected distinct stopSend vs post-drain counts: stopSend=%+v finalAccepted=%d", summary.StopSend, summary.BrokerAccepted)
	}

	// 重复 MsgReadNotify 不得重复计入 processed，需计入 ProtocolErrors
	r.handleFrame(r.clients[0], TCPFrame{
		MsgType:   MsgReadNotify,
		RequestID: "a000000000000001",
		Payload:   readNotifyPayload(convID, r.clients[0].userID, 1),
	})
	if r.metrics.ReadAckProcessed.Load() != 6 || r.metrics.ProtocolErrors.Load() != 1 {
		t.Fatalf("duplicate read notify accounting mismatch: proc=%d protoErr=%d",
			r.metrics.ReadAckProcessed.Load(), r.metrics.ProtocolErrors.Load())
	}

	// Error response 对在途 read request 计入 ReadAckRejected 并释放 pending
	r.clients[0].pendingRead["a000000000000099"] = readRequest{convID, 5}
	r.pendingCount.Store(1)
	r.handleFrame(r.clients[0], TCPFrame{
		MsgType:   MsgErrorResp,
		RequestID: "a000000000000099",
		Payload:   appendInt64Field(nil, 1, 1902),
	})
	if r.metrics.ReadAckRejected.Load() != 1 || r.pendingCount.Load() != 0 {
		t.Fatalf("read ACK error response not released properly: rej=%d pending=%d",
			r.metrics.ReadAckRejected.Load(), r.pendingCount.Load())
	}
	errSummary := r.buildSummary(now, now, nil)
	if errSummary.Passed || !strings.Contains(strings.Join(errSummary.FailureReasons, " "), "readAckRejected=1") {
		t.Fatalf("rejected read ACK must fail run: %+v", errSummary.FailureReasons)
	}
}

func TestSuperGroupReadOnlyAfterAuthorizedPull(t *testing.T) {
	tokCfg := TokenConfig{Secret: "01234567890123456789012345678901", Issuer: "test", TTLSeconds: 60}

	var allowPull bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		switch req.URL.Path {
		case "/api/im/conversations/max-seqs":
			_ = json.NewEncoder(w).Encode([]maxSeqItem{{ConversationID: "g:sg-auth", MaxSeq: 5}})
		case "/api/im/conversations/sync/pull":
			if !allowPull {
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			_ = json.NewEncoder(w).Encode(map[string]any{
				"conversations": []map[string]any{
					{
						"conversationId": "g:sg-auth",
						"endSeq":         5,
						"completed":      true,
						"messages": []map[string]any{
							{"seq": 5, "serverMsgId": "srv-5"},
						},
					},
				},
			})
		default:
			http.NotFound(w, req)
		}
	}))
	defer srv.Close()

	r, err := NewRunner(RunConfig{
		RunID: "sg-read", Scenario: ScenarioSuperGroup, Connections: 2, GroupSize: 2, GroupID: "sg-auth",
		Addrs: []string{"unused"}, RatePerSec: 1, SendDeliveryAck: true, SendReadAck: true,
		APIBase: srv.URL, SuperGroupPullSample: 1,
		Token: tokCfg,
	})
	if err != nil {
		t.Fatal(err)
	}

	cli, peer := net.Pipe()
	defer cli.Close()
	defer peer.Close()
	reader := r.clients[1]
	reader.conn = cli
	reader.authenticated.Store(true)
	readCh := make(chan TCPFrame, 4)
	go func() {
		for {
			f, err := ReadTCPFrame(peer)
			if err != nil {
				return
			}
			readCh <- f
		}
	}()

	r.metrics.AuthOk.Store(2)
	r.metrics.ChatSent.Store(5)
	now := time.Now()
	nowNs := now.UnixNano()
	r.clients[0].pending["req-5"] = pendingSend{"cli-5", nowNs - 1000}
	ack := appendStringField(nil, 1, "srv-5")
	ack = appendStringField(ack, 2, "cli-5")
	ack = appendInt64Field(ack, 5, ChatSendBrokerAccepted)
	r.handleFrame(r.clients[0], TCPFrame{MsgType: MsgSendMsgResp, RequestID: "req-5", Payload: ack})

	// 1) 仅收到 SEQ_NUDGE 时不得发送 CHAT_READ
	nudge := appendStringField(nil, 2, "nudge:g:sg-auth:5")
	nudge = appendStringField(nudge, 5, "sg-auth")
	nudge = appendInt64Field(nudge, 7, ContentTypeSeqNudge)
	nudge = appendInt64Field(nudge, 8, ChatTypeGroup)
	nudge = appendInt64Field(nudge, 17, 5)
	r.handleRecvMessage(reader, nudge, nowNs)
	r.flushAllPendingAcks(nowNs+int64(time.Second), true)
	if r.metrics.ReadAckSent.Load() != 0 {
		t.Fatalf("super-group SEQ_NUDGE must not trigger CHAT_READ, got %d", r.metrics.ReadAckSent.Load())
	}

	// 2) 授权补拉失败时同样不得发送 CHAT_READ
	allowPull = false
	failedPull := r.runSuperGroupPullVerification(context.Background(), "sg-auth", []*clientConn{reader}, 5)
	if failedPull.converged != 0 || r.metrics.ReadAckSent.Load() != 0 {
		t.Fatalf("failed super-group pull must not send CHAT_READ: converged=%d readSent=%d",
			failedPull.converged, r.metrics.ReadAckSent.Load())
	}

	// 3) 授权补拉成功且消息实际可见后，允许发送 CHAT_READ(seq=5)
	allowPull = true
	r.superPull = r.runSuperGroupPullVerification(context.Background(), "sg-auth", []*clientConn{reader}, 5)
	if r.superPull.converged != 1 || r.metrics.ReadAckSent.Load() != 1 {
		t.Fatalf("authorized super-group pull should send 1 CHAT_READ: converged=%d readSent=%d errs=%v",
			r.superPull.converged, r.metrics.ReadAckSent.Load(), r.superPull.errors)
	}
	select {
	case f := <-readCh:
		if f.MsgType != MsgReadMsgReq {
			t.Fatalf("expected MsgReadMsgReq, got %d", f.MsgType)
		}
		req := reader.pendingRead[f.RequestID]
		if req.seq != 5 || req.conversationID != "g:sg-auth" {
			t.Fatalf("unexpected super-group read request: %+v", req)
		}
		r.handleFrame(reader, TCPFrame{
			MsgType:   MsgReadNotify,
			RequestID: f.RequestID,
			Payload:   readNotifyPayload("g:sg-auth", reader.userID, 5),
		})
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for super-group CHAT_READ after pull")
	}
	if r.metrics.ReadAckProcessed.Load() != 1 || r.metrics.GroupDeliveryAckAttempted.Load() != 0 {
		t.Fatalf("unexpected super-group read/delivery counters: readProc=%d groupDeliv=%d",
			r.metrics.ReadAckProcessed.Load(), r.metrics.GroupDeliveryAckAttempted.Load())
	}
}

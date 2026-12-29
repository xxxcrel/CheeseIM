package main

import (
	"fmt"
	"hash/maphash"
	"math"
	"os"
	"strings"
	"testing"
	"time"
)

func TestLedgerSpillMatchesLateEventsAndDetectsDuplicate(t *testing.T) {
	r := testRunner(t)
	dir := t.TempDir()
	t.Setenv("TMPDIR", dir)
	// 同一分片内先到达全部投递，跨两次落盘后才收到受理 ACK。
	var ids []string
	for i := 0; len(ids) < ledgerBatch; i++ {
		id := fmt.Sprintf("id-%d", i)
		if maphash.String(r.ledger.seed, id)%ledgerPartitions == 0 {
			ids = append(ids, id)
			r.ledger.add(ledgerEvent{Device: 1, ServerID: id, ClientID: id, Sender: r.clients[0].userID, Target: r.clients[1].userID})
		}
	}
	for _, id := range ids {
		r.ledger.add(ledgerEvent{Device: 0, ServerID: id, ClientID: id, Accepted: true})
	}
	r.ledger.add(ledgerEvent{Device: 1, ServerID: ids[0], ClientID: ids[0], Sender: r.clients[0].userID, Target: r.clients[1].userID})
	if p := &r.ledger.parts[0]; p.file == nil || len(p.batch) != 1 {
		t.Fatal("expected bounded tail after two flushed batches")
	}
	got, err := r.reconcile()
	if err != nil || got != (ledgerResult{matched: ledgerBatch, duplicates: 1}) {
		t.Fatalf("reconciliation %+v, %v", got, err)
	}
	if err := r.ledger.parts[0].file.Truncate(1); err != nil {
		t.Fatal(err)
	}
	if _, err := r.reconcile(); err == nil {
		t.Fatal("truncated ledger passed")
	}
	if err := r.ledger.close(); err != nil {
		t.Fatal(err)
	}
	if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
		t.Fatalf("ledger cleanup: %v %v", entries, err)
	}
}

func TestLedgerIOFailureFailsSummary(t *testing.T) {
	r := testRunner(t)
	t.Setenv("TMPDIR", t.TempDir()+"/missing")
	r.cfg.RatePerSec = 0
	r.metrics.AuthOk.Store(2)
	for i := 0; i < ledgerBatch; i++ {
		r.ledger.add(ledgerEvent{Device: 0, ServerID: "same", Accepted: true})
	}
	s := r.buildSummary(time.Now(), time.Now(), nil)
	if s.Passed || !strings.Contains(strings.Join(s.FailureReasons, ","), "ledger partition") {
		t.Fatalf("ledger failure not visible: %v", s.FailureReasons)
	}
}

func TestStageGatesSeparateSlowAndUnderloadedWindows(t *testing.T) {
	r := testRunner(t)
	r.stageSamples = make([]stageSample, 2)
	r.stageSamples[0].start.Store(100)
	r.stageSamples[1].start.Store(200)
	if r.stageFor(150) != &r.stageSamples[0] || r.stageFor(200) != &r.stageSamples[1] || r.stageFor(99) != nil {
		t.Fatal("late sample assigned to wrong stage")
	}
	s := RunSummary{Stages: []StageReport{
		{Index: 1, TargetRate: 100, RateRatio: 0.99, AckLatency: LatencySnapshot{P99Ms: 200}, E2ELatency: LatencySnapshot{P99Ms: 500}},
		{Index: 2, TargetRate: 0},
	}}
	if reasons := r.checkGates(&s); len(reasons) != 0 {
		t.Fatal(reasons)
	}
	s.Stages[0].RateRatio = 0.98999
	s.Stages[0].AckLatency.P99Ms = 201
	s.Stages[0].E2ELatency.P99Ms = 501
	if reasons := r.checkGates(&s); len(reasons) != 3 {
		t.Fatal(reasons)
	}
	r.cfg.MinRateRatio = math.NaN()
	if r.cfg.configureGates() == nil {
		t.Fatal("NaN disabled rate gate")
	}
}

func TestLedgerCapacityAndPendingLimitFailClosed(t *testing.T) {
	r := testRunner(t)
	const id = "one"
	p := &r.ledger.parts[maphash.String(r.ledger.seed, id)%ledgerPartitions]
	p.count = maxPartitionRecords
	r.ledger.add(ledgerEvent{Device: 0, ServerID: id, Accepted: true})
	if _, err := r.reconcile(); err == nil || !strings.Contains(err.Error(), "capacity exceeded") {
		t.Fatalf("partition overflow was not reported: %v", err)
	}

	r.pendingCount.Store(maxPendingRequests)
	c := r.clients[0]
	c.authenticated.Store(true)
	r.sendOneMessage(c, make([]byte, 16))
	r.sendDeliveryAck(c, c.convID, &conversationProgress{maxReceivedSeq: 1}, time.Now().UnixNano())
	r.sendReadAck(c, c.convID, &conversationProgress{maxReceivedSeq: 1}, time.Now().UnixNano())
	if r.pendingCount.Load() != maxPendingRequests || len(c.pending)+len(c.pendingDelivery)+len(c.pendingRead) != 0 ||
		r.metrics.ChatSendFailed.Load() != 1 || r.metrics.ProtocolErrors.Load() != 2 {
		t.Fatal("pending limit must prevent new writes and fail the run")
	}
}

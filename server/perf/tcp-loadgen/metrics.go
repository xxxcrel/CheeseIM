package main

import (
	"math"
	"sync"
	"sync/atomic"
)

// 分段高精度延迟直方图（全原子无锁记录，单实例约 18 KiB）：
// - [0, 10ms)       步长 0.1ms  (100 桶)
// - [10ms, 200ms)   步长 1ms    (190 桶)
// - [200ms, 2000ms) 步长 5ms    (360 桶)
// - [2000ms, 60s)   步长 50ms   (1160 桶)
// - >= 60s          溢出桶      (1 桶)
const (
	hSeg1Count = 100
	hSeg2Count = 190
	hSeg3Count = 360
	hSeg4Count = 1160
	hTotalBins = hSeg1Count + hSeg2Count + hSeg3Count + hSeg4Count + 1
)

type LatencyHistogram struct {
	bins  [hTotalBins]atomic.Int64
	count atomic.Int64
	sumNs atomic.Int64
	minNs atomic.Int64
	maxNs atomic.Int64
}

func NewLatencyHistogram() *LatencyHistogram {
	h := &LatencyHistogram{}
	h.minNs.Store(math.MaxInt64)
	return h
}

func (h *LatencyHistogram) RecordNs(ns int64) {
	if ns < 0 {
		ns = 0
	}
	h.bins[latencyBinIndex(ns)].Add(1)
	h.count.Add(1)
	h.sumNs.Add(ns)

	for {
		cur := h.minNs.Load()
		if ns >= cur || h.minNs.CompareAndSwap(cur, ns) {
			break
		}
	}
	for {
		cur := h.maxNs.Load()
		if ns <= cur || h.maxNs.CompareAndSwap(cur, ns) {
			break
		}
	}
}

func latencyBinIndex(ns int64) int {
	us := ns / 1000
	if us < 10_000 { // < 10ms, 100us step
		return int(us / 100)
	}
	ms := ns / 1_000_000
	if ms < 200 { // [10ms, 200ms), 1ms step
		return hSeg1Count + int(ms-10)
	}
	if ms < 2000 { // [200ms, 2000ms), 5ms step
		return hSeg1Count + hSeg2Count + int((ms-200)/5)
	}
	if ms < 60_000 { // [2s, 60s), 50ms step
		return hSeg1Count + hSeg2Count + hSeg3Count + int((ms-2000)/50)
	}
	return hTotalBins - 1
}

func binUpperMs(idx int) float64 {
	if idx < hSeg1Count {
		return float64(idx+1) * 0.1
	}
	idx -= hSeg1Count
	if idx < hSeg2Count {
		return float64(10 + idx + 1)
	}
	idx -= hSeg2Count
	if idx < hSeg3Count {
		return float64(200 + (idx+1)*5)
	}
	idx -= hSeg3Count
	if idx < hSeg4Count {
		return float64(2000 + (idx+1)*50)
	}
	return 60000
}

type LatencySnapshot struct {
	Count int64   `json:"count"`
	MinMs float64 `json:"minMs"`
	AvgMs float64 `json:"avgMs"`
	P50Ms float64 `json:"p50Ms"`
	P95Ms float64 `json:"p95Ms"`
	P99Ms float64 `json:"p99Ms"`
	MaxMs float64 `json:"maxMs"`
}

func (h *LatencyHistogram) Snapshot() LatencySnapshot {
	total := h.count.Load()
	if total == 0 {
		return LatencySnapshot{}
	}
	var counts [hTotalBins]int64
	for i := range counts {
		counts[i] = h.bins[i].Load()
	}
	minNs := h.minNs.Load()
	if minNs == math.MaxInt64 {
		minNs = 0
	}
	maxNs := h.maxNs.Load()
	sumNs := h.sumNs.Load()

	percentile := func(p float64) float64 {
		target := int64(math.Ceil(float64(total) * p))
		if target < 1 {
			target = 1
		}
		var acc int64
		for i, c := range counts {
			acc += c
			if acc >= target {
				upper := binUpperMs(i)
				maxMs := float64(maxNs) / 1e6
				if upper > maxMs && maxMs > 0 {
					return round2(maxMs)
				}
				return round2(upper)
			}
		}
		return round2(float64(maxNs) / 1e6)
	}

	return LatencySnapshot{
		Count: total,
		MinMs: round2(float64(minNs) / 1e6),
		AvgMs: round2(float64(sumNs) / float64(total) / 1e6),
		P50Ms: percentile(0.50),
		P95Ms: percentile(0.95),
		P99Ms: percentile(0.99),
		MaxMs: round2(float64(maxNs) / 1e6),
	}
}

func round2(v float64) float64 {
	return math.Round(v*100) / 100
}

// Metrics 聚合压测全生命周期指标。
type Metrics struct {
	ConnectAttempted      atomic.Int64
	Connected             atomic.Int64
	ConnectFailed         atomic.Int64
	AuthOk                atomic.Int64
	AuthFailed            atomic.Int64
	ActiveConnections     atomic.Int64
	UnexpectedDisconnects atomic.Int64

	HeartbeatsSent atomic.Int64
	HeartbeatsRecv atomic.Int64

	ChatSent             atomic.Int64
	ChatSendFailed       atomic.Int64
	BrokerAccepted       atomic.Int64
	ReceivedUnique       atomic.Int64
	ReceivedSelfSync     atomic.Int64
	ReceivedDuplicate    atomic.Int64
	ReceivedOutOfOrder   atomic.Int64
	NudgesReceived       atomic.Int64
	HotChatSent          atomic.Int64
	ColdChatSent         atomic.Int64
	HotReceivedUnique    atomic.Int64
	ColdReceivedUnique   atomic.Int64
	DeliveryAckSent           atomic.Int64
	DeliveryAckProcessed      atomic.Int64
	DeliveryAckRejected       atomic.Int64
	GroupDeliveryAckAttempted atomic.Int64
	ReadAckSent               atomic.Int64
	ReadAckProcessed          atomic.Int64
	ReadAckRejected           atomic.Int64
	ProtocolErrors       atomic.Int64
	ServerErrors         atomic.Int64
	ForceLogouts         atomic.Int64

	MixedSingleSent          atomic.Int64
	MixedSingleAcked         atomic.Int64
	MixedSingleDelivered     atomic.Int64
	MixedSingleReadAckSent   atomic.Int64
	MixedMultiSent           atomic.Int64
	MixedMultiAcked          atomic.Int64
	MixedMultiDelivered      atomic.Int64
	MixedNormalGroupSent     atomic.Int64
	MixedNormalGroupAcked    atomic.Int64
	MixedNormalGroupDeliv    atomic.Int64
	MixedNormalGroupReadAck  atomic.Int64
	MixedSuperGroupSent      atomic.Int64
	MixedSuperGroupAcked     atomic.Int64

	AuthLatency            *LatencyHistogram
	BrokerAckLatency       *LatencyHistogram
	E2EDeliveryLatency     *LatencyHistogram
	HotBrokerAckLatency    *LatencyHistogram
	ColdBrokerAckLatency   *LatencyHistogram
	HotE2EDeliveryLatency  *LatencyHistogram
	ColdE2EDeliveryLatency *LatencyHistogram
	SuperGroupPullLatency  *LatencyHistogram
	ReconnectAuthLatency   *LatencyHistogram
	HttpSyncLatency        *LatencyHistogram
	MixedSingleE2ELatency  *LatencyHistogram
	MixedMultiE2ELatency   *LatencyHistogram
	MixedNormalGroupE2E    *LatencyHistogram

	// T4 观测窗口增量直方图（仅启用 ProgressInterval 时按周期原子轮换，无锁零争用）。
	intervalAckLatency atomic.Pointer[LatencyHistogram]
	intervalE2ELatency atomic.Pointer[LatencyHistogram]

	errMu        sync.Mutex
	serverErrMap map[int32]int64
}

func NewMetrics() *Metrics {
	return &Metrics{
		AuthLatency:            NewLatencyHistogram(),
		BrokerAckLatency:       NewLatencyHistogram(),
		E2EDeliveryLatency:     NewLatencyHistogram(),
		HotBrokerAckLatency:    NewLatencyHistogram(),
		ColdBrokerAckLatency:   NewLatencyHistogram(),
		HotE2EDeliveryLatency:  NewLatencyHistogram(),
		ColdE2EDeliveryLatency: NewLatencyHistogram(),
		SuperGroupPullLatency:  NewLatencyHistogram(),
		ReconnectAuthLatency:   NewLatencyHistogram(),
		HttpSyncLatency:        NewLatencyHistogram(),
		MixedSingleE2ELatency:  NewLatencyHistogram(),
		MixedMultiE2ELatency:   NewLatencyHistogram(),
		MixedNormalGroupE2E:    NewLatencyHistogram(),
		serverErrMap:           make(map[int32]int64),
	}
}

// EnableIntervalHistograms 初始化或重置当前观测窗口的增量延迟直方图。
func (m *Metrics) EnableIntervalHistograms() {
	m.intervalAckLatency.Store(NewLatencyHistogram())
	m.intervalE2ELatency.Store(NewLatencyHistogram())
}

// RecordIntervalAckNs 在启用窗口采样时记录单条 Broker ACK 延迟。
func (m *Metrics) RecordIntervalAckNs(ns int64) {
	if h := m.intervalAckLatency.Load(); h != nil {
		h.RecordNs(ns)
	}
}

// RecordIntervalE2ENs 在启用窗口采样时记录单条 E2E 投递延迟。
func (m *Metrics) RecordIntervalE2ENs(ns int64) {
	if h := m.intervalE2ELatency.Load(); h != nil {
		h.RecordNs(ns)
	}
}

// SwapIntervalHistograms 原子轮换并返回上一个观测窗口的 ACK 与 E2E 延迟快照。
func (m *Metrics) SwapIntervalHistograms() (LatencySnapshot, LatencySnapshot) {
	var ackSnap, e2eSnap LatencySnapshot
	if prev := m.intervalAckLatency.Swap(NewLatencyHistogram()); prev != nil {
		ackSnap = prev.Snapshot()
	}
	if prev := m.intervalE2ELatency.Swap(NewLatencyHistogram()); prev != nil {
		e2eSnap = prev.Snapshot()
	}
	return ackSnap, e2eSnap
}

func (m *Metrics) RecordServerError(code int32) {
	m.ServerErrors.Add(1)
	m.errMu.Lock()
	m.serverErrMap[code]++
	m.errMu.Unlock()
}

func (m *Metrics) ServerErrorCodes() map[int32]int64 {
	m.errMu.Lock()
	defer m.errMu.Unlock()
	out := make(map[int32]int64, len(m.serverErrMap))
	for k, v := range m.serverErrMap {
		out[k] = v
	}
	return out
}

package main

import (
	"bufio"
	"encoding/gob"
	"fmt"
	"hash/maphash"
	"io"
	"math"
	"os"
	"sync"
	"sync/atomic"
)

// 一条消息及其全部设备投递始终在同一分片，哈希只用于分片，核账比较原始身份。
// 固定写缓存，超过缓存的记录分批顺序写入私有临时文件；排空后仅展开一个分片。
const (
	ledgerPartitions    = 512
	ledgerBatch         = 128
	maxPartitionRecords = 1_200_000
	maxPartitionBytes   = 192 << 20
	maxPendingRequests  = 250_000
)

type ledgerEvent struct {
	Device             int
	ServerID, ClientID string
	Sender, Target     string
	Accepted, Echo     bool
}

type deliveryLedger struct {
	seed  maphash.Seed
	parts [ledgerPartitions]ledgerPartition
}

type ledgerPartition struct {
	mu          sync.Mutex
	batch       []ledgerEvent
	file        *os.File
	encoder     *gob.Encoder
	count, size int
	err         error
}

func (l *deliveryLedger) add(ev ledgerEvent) {
	p := &l.parts[maphash.String(l.seed, ev.ServerID)%ledgerPartitions]
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.err != nil {
		return
	}
	p.count++
	p.size += len(ev.ServerID) + len(ev.ClientID) + len(ev.Sender) + len(ev.Target)
	if p.count > maxPartitionRecords || p.size > maxPartitionBytes {
		p.err = fmt.Errorf("ledger partition capacity exceeded (%d records, %d identity bytes)", p.count, p.size)
		return
	}
	p.batch = append(p.batch, ev)
	if len(p.batch) < ledgerBatch {
		return
	}
	if p.file == nil {
		p.file, p.err = os.CreateTemp("", "cheeseim-ledger-*")
		if p.err != nil {
			return
		}
		p.encoder = gob.NewEncoder(p.file)
	}
	p.err = p.encoder.Encode(p.batch)
	clear(p.batch)
	p.batch = p.batch[:0]
}

// 单次 Run 退出时只清理本轮创建的核账文件。
func (l *deliveryLedger) close() error {
	var err error
	for i := range l.parts {
		p := &l.parts[i]
		if p.file != nil {
			if e := p.file.Close(); e != nil {
				err = e
			}
			if e := os.Remove(p.file.Name()); e != nil {
				err = e
			}
		}
	}
	return err
}

func (p *ledgerPartition) read() ([]ledgerEvent, error) {
	if p.err != nil {
		return nil, p.err
	}
	if p.file == nil {
		return p.batch, nil
	}
	if _, err := p.file.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	decoder := gob.NewDecoder(bufio.NewReaderSize(p.file, 64<<10))
	events := make([]ledgerEvent, 0, p.count)
	for len(events) < p.count-len(p.batch) {
		var batch []ledgerEvent
		if err := decoder.Decode(&batch); err != nil {
			return nil, err
		}
		if len(batch) != ledgerBatch {
			return nil, fmt.Errorf("invalid ledger batch size %d", len(batch))
		}
		events = append(events, batch...)
	}
	return append(events, p.batch...), nil
}

type deviceMessage struct {
	device int
	id     string
}

type ledgerResult struct {
	matched, unexpected, duplicates, otherEcho, invalid int64
}

// 每个已受理身份只对应一组有限的预期设备。逐台校验实收且去重后，
// 总应收减去合法实收即漏收数，避免为每条群消息再复制一整份成员清单。
func (r *Runner) reconcile() (ledgerResult, error) {
	var result ledgerResult
	for i := range r.ledger.parts {
		part := &r.ledger.parts[i]
		if part.count == 0 {
			continue
		}
		events, err := part.read()
		if err != nil {
			return result, fmt.Errorf("ledger partition %d: %w", i, err)
		}
		accepted := make(map[string]*ledgerEvent)
		for j := range events {
			ev := &events[j]
			if ev.Device < 0 || ev.Device >= len(r.clients) {
				return result, fmt.Errorf("invalid ledger device %d", ev.Device)
			}
			if ev.Accepted {
				if accepted[ev.ServerID] != nil {
					result.invalid++
				}
				accepted[ev.ServerID] = ev
			}
		}
		seen := make(map[deviceMessage]struct{})
		for _, ev := range events {
			if ev.Accepted {
				continue
			}
			key := deviceMessage{ev.Device, ev.ServerID}
			if _, ok := seen[key]; ok {
				if ev.Echo {
					result.invalid++
				} else {
					result.duplicates++
				}
				continue
			}
			seen[key] = struct{}{}
			ack := accepted[ev.ServerID]
			if ev.Echo {
				if ack == nil || ack.ClientID != ev.ClientID || r.clients[ack.Device].userID != r.clients[ev.Device].userID {
					result.invalid++
				} else if ack.Device != ev.Device {
					result.otherEcho++
				}
				continue
			}
			if ack != nil && ack.ClientID == ev.ClientID && r.expectedDevice(r.clients[ack.Device], r.clients[ev.Device], ev) {
				result.matched++
			} else {
				result.unexpected++
			}
		}
	}
	return result, nil
}

func (r *Runner) expectedDevice(sender, receiver *clientConn, ev ledgerEvent) bool {
	if sender.userID != ev.Sender || sender.userID == receiver.userID {
		return false
	}
	if sender.inGroup {
		return r.cfg.Scenario != ScenarioSuperGroup && sender.cohort != cohortSuperGroup &&
			sender.groupID == ev.Target && receiver.inGroup && receiver.groupID == sender.groupID && receiver.cohort == sender.cohort
	}
	return receiver.userID == ev.Target && receiver.userID == sender.peerID
}

// 以发送时间归入原始阶段，排空期间收到的慢样本也参与原阶段门禁。
type stageSample struct {
	start    atomic.Int64
	ack, e2e *LatencyHistogram
}

func (r *Runner) stageFor(sentNs int64) *stageSample {
	for i := len(r.stageSamples) - 1; i >= 0; i-- {
		if start := r.stageSamples[i].start.Load(); start > 0 && sentNs >= start {
			return &r.stageSamples[i]
		}
	}
	return nil
}

func (cfg *RunConfig) configureGates() error {
	if cfg.MinRateRatio == 0 {
		cfg.MinRateRatio = 0.99
	}
	if cfg.MaxAckP99Ms == 0 {
		cfg.MaxAckP99Ms = 200
	}
	if cfg.MaxE2EP99Ms == 0 {
		cfg.MaxE2EP99Ms = 500
	}
	if !(cfg.MinRateRatio > 0 && cfg.MinRateRatio <= 1 && cfg.MaxAckP99Ms > 0 && cfg.MaxE2EP99Ms > 0) ||
		math.IsInf(cfg.MaxAckP99Ms, 0) || math.IsInf(cfg.MaxE2EP99Ms, 0) {
		return fmt.Errorf("invalid gates: rate ratio must be in (0,1], P99 limits must be positive and finite")
	}
	return nil
}

func (r *Runner) checkGates(s *RunSummary) []string {
	var reasons []string
	checkLatency := func(label string, ack, e2e LatencySnapshot) {
		if ack.P99Ms > r.cfg.MaxAckP99Ms {
			reasons = append(reasons, fmt.Sprintf("%s ACK P99 %.2fms > %.2fms", label, ack.P99Ms, r.cfg.MaxAckP99Ms))
		}
		if e2e.P99Ms > r.cfg.MaxE2EP99Ms {
			reasons = append(reasons, fmt.Sprintf("%s E2E P99 %.2fms > %.2fms", label, e2e.P99Ms, r.cfg.MaxE2EP99Ms))
		}
	}
	for _, stage := range s.Stages {
		if stage.TargetRate <= 0 {
			continue
		}
		label := fmt.Sprintf("stage %d", stage.Index)
		if stage.RateRatio < r.cfg.MinRateRatio {
			reasons = append(reasons, fmt.Sprintf("%s rate ratio %.6f < %.6f", label, stage.RateRatio, r.cfg.MinRateRatio))
		}
		checkLatency(label, stage.AckLatency, stage.E2ELatency)
	}
	checkLatency("overall", s.BrokerAckLatency, s.E2EDeliveryLatency)
	return reasons
}

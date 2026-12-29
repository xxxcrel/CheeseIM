package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/maphash"
	"io"
	"math"
	"math/rand/v2"
	"net"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// RateStage 描述 T3 等阶梯加压场景的单个发送速率阶段。
type RateStage struct {
	RatePerSec int           `json:"ratePerSec"`
	Duration   time.Duration `json:"durationNs"`
	DurationS  string        `json:"duration"`
}

// ParseRateStages 解析形如 "500:2m,1000:2m,1500:2m,2000:2m" 的阶梯配置。
func ParseRateStages(spec string) ([]RateStage, error) {
	spec = strings.TrimSpace(spec)
	if spec == "" {
		return nil, nil
	}
	parts := strings.Split(spec, ",")
	stages := make([]RateStage, 0, len(parts))
	for _, raw := range parts {
		raw = strings.TrimSpace(raw)
		if raw == "" {
			continue
		}
		kv := strings.Split(raw, ":")
		if len(kv) != 2 {
			return nil, fmt.Errorf("invalid rate stage %q, expected <rate>:<duration>", raw)
		}
		rate, err := strconv.Atoi(strings.TrimSpace(kv[0]))
		if err != nil || rate < 0 {
			return nil, fmt.Errorf("invalid rate in stage %q", raw)
		}
		dur, err := time.ParseDuration(strings.TrimSpace(kv[1]))
		if err != nil || dur <= 0 {
			return nil, fmt.Errorf("invalid duration in stage %q", raw)
		}
		stages = append(stages, RateStage{
			RatePerSec: rate,
			Duration:   dur,
			DurationS:  dur.String(),
		})
	}
	return stages, nil
}

const (
	ScenarioDirect         = "direct"
	ScenarioNormalGroup    = "normal-group"
	ScenarioSuperGroup     = "super-group"
	ScenarioReconnectStorm = "reconnect-storm"
	ScenarioMixed          = "mixed"
)

type clientCohort uint8

const (
	cohortDefault clientCohort = iota
	cohortDirectSingle
	cohortDirectMulti
	cohortNormalGroup
	cohortSuperGroup
)

// RunConfig 定义单次压测运行的全部参数。
type RunConfig struct {
	MinRateRatio             float64
	MaxAckP99Ms              float64
	MaxE2EP99Ms              float64
	RunID                    string
	ModeLabel                string
	Scenario                 string
	Addrs                    []string
	LocalIPs                 []net.IP
	Connections              int
	Ramp                     time.Duration
	Hold                     time.Duration
	Drain                    time.Duration
	RatePerSec               int
	RateStages               []RateStage
	Heartbeat                time.Duration
	DialTimeout              time.Duration
	AuthTimeout              time.Duration
	WriteTimeout             time.Duration
	PayloadBytes             int
	SendDeliveryAck          bool
	DeliveryAckInterval      time.Duration
	SendReadAck              bool
	GroupReadRatio           float64
	GroupReadAckInterval     time.Duration
	UserPrefix               string
	PlatformID               int
	Token                    TokenConfig
	HotRatio                 float64
	HotPairs                 int
	GroupID                  string
	GroupSize                int
	APIBase                  string
	ServerSecret             string
	ProvisionGroup           bool
	SuperGroupPullSample     int
	ReconnectRounds          int
	ReconnectStormRamp       time.Duration
	ReconnectHttpSyncSample  int
	ReconnectHttpConcurrency int
	ProgressInterval         time.Duration
	MixedMultiDeviceRatio    float64
	MixedNormalGroupSize     int
	MixedNormalGroupRate     int
	MixedSuperGroupSize      int
	MixedSuperGroupRate      int
	MixedReadRatio           float64
	MixedNormalGroupID       string
	MixedSuperGroupID        string
}

// IntervalSnapshot 记录 T4 稳态压测单个观测窗口的增量吞吐、窗口延迟（每窗口重置直方图）与运行时指标。
type IntervalSnapshot struct {
	Index          int     `json:"index"`
	ElapsedSec     float64 `json:"elapsedSec"`
	WindowSec      float64 `json:"windowSec"`
	Sent           int64   `json:"sent"`
	SentDelta      int64   `json:"sentDelta"`
	Acked          int64   `json:"acked"`
	AckedDelta     int64   `json:"ackedDelta"`
	Delivered      int64   `json:"delivered"`
	DeliveredDelta int64   `json:"deliveredDelta"`
	SendRatePerSec float64 `json:"sendRatePerSec"`
	AckP50Ms       float64 `json:"ackP50Ms"`
	AckP99Ms       float64 `json:"ackP99Ms"`
	E2EP50Ms       float64 `json:"e2eP50Ms"`
	E2EP99Ms       float64 `json:"e2eP99Ms"`
	SendErrors     int64   `json:"sendErrors"`
	Disconnects    int64   `json:"disconnects"`
	ActiveConns    int64   `json:"activeConns"`
	Goroutines     int     `json:"goroutines"`
	HeapAllocMB    float64 `json:"heapAllocMB"`
}

type MixedDirectSingleReport struct {
	Connections  int     `json:"connections"`
	Sent         int64   `json:"sent"`
	Acked        int64   `json:"acked"`
	Delivered    int64   `json:"delivered"`
	ReadAcksSent int64   `json:"readAcksSent"`
	E2EP50Ms     float64 `json:"e2eP50Ms"`
	E2EP99Ms     float64 `json:"e2eP99Ms"`
}

type MixedDirectMultiReport struct {
	Users                    int     `json:"users"`
	Connections              int     `json:"connections"`
	PlatformIDs              []int   `json:"platformIds"`
	Sent                     int64   `json:"sent"`
	Acked                    int64   `json:"acked"`
	RecipientDevicesExpected int64   `json:"recipientDevicesExpected"`
	RecipientDevicesReceived int64   `json:"recipientDevicesReceived"`
	SelfEchoReceived         int64   `json:"selfEchoReceived"`
	E2EP50Ms                 float64 `json:"e2eP50Ms"`
	E2EP99Ms                 float64 `json:"e2eP99Ms"`
}

type MixedNormalGroupReport struct {
	GroupID            string  `json:"groupId"`
	Members            int     `json:"members"`
	Sent               int64   `json:"sent"`
	Acked              int64   `json:"acked"`
	ExpectedDeliveries int64   `json:"expectedDeliveries"`
	ReceivedDeliveries int64   `json:"receivedDeliveries"`
	ReadAcksSent       int64   `json:"readAcksSent"`
	E2EP50Ms           float64 `json:"e2eP50Ms"`
	E2EP99Ms           float64 `json:"e2eP99Ms"`
}

type MixedSuperGroupReport struct {
	GroupID         string          `json:"groupId"`
	Members         int             `json:"members"`
	Sent            int64           `json:"sent"`
	Acked           int64           `json:"acked"`
	NudgeReceived   int64           `json:"nudgeReceived"`
	MembersNudged   int             `json:"membersNudged"`
	PullSampleOK    int             `json:"pullSampleOK"`
	PullSampleTotal int             `json:"pullSampleTotal"`
	PullErrors      []string        `json:"pullErrors,omitempty"`
	PullLatency     LatencySnapshot `json:"pullLatency"`
}

// MixedReport 汇总 T8 混合负载场景下四类业务队列的独立指标。
type MixedReport struct {
	DirectSingleDevice MixedDirectSingleReport `json:"directSingleDevice"`
	DirectMultiDevice  MixedDirectMultiReport  `json:"directMultiDevice"`
	NormalGroup        MixedNormalGroupReport  `json:"normalGroup"`
	SuperGroup         MixedSuperGroupReport   `json:"superGroup"`
}

type ReconnectStormReport struct {
	StormConnections             int             `json:"stormConnections"`
	StormRounds                  int             `json:"stormRounds"`
	StormRamp                    string          `json:"stormRamp"`
	TotalStormSeconds            float64         `json:"totalStormSeconds"`
	EffectiveReconnectRatePerSec float64         `json:"effectiveReconnectRatePerSec"`
	ReconnectConnected           int64           `json:"reconnectConnected"`
	ReconnectConnectFailed       int64           `json:"reconnectConnectFailed"`
	ReconnectAuthOk              int64           `json:"reconnectAuthOk"`
	ReconnectAuthFailed          int64           `json:"reconnectAuthFailed"`
	ReconnectAuthSuccessRate     float64         `json:"reconnectAuthSuccessRate"`
	ReconnectAuthLatency         LatencySnapshot `json:"reconnectAuthLatency"`
	HttpSyncAttempted            int64           `json:"httpSyncAttempted"`
	HttpSyncOk                   int64           `json:"httpSyncOk"`
	HttpSyncFailed               int64           `json:"httpSyncFailed"`
	HttpSyncRateLimited          int64           `json:"httpSyncRateLimited"`
	HttpSyncLatency              LatencySnapshot `json:"httpSyncLatency"`
}

type HotspotReport struct {
	HotRatio       float64         `json:"hotRatio"`
	HotPairs       int             `json:"hotPairs"`
	HotSent        int64           `json:"hotSent"`
	ColdSent       int64           `json:"coldSent"`
	HotReceived    int64           `json:"hotReceived"`
	ColdReceived   int64           `json:"coldReceived"`
	HotAckLatency  LatencySnapshot `json:"hotAckLatency"`
	ColdAckLatency LatencySnapshot `json:"coldAckLatency"`
	HotE2ELatency  LatencySnapshot `json:"hotE2ELatency"`
	ColdE2ELatency LatencySnapshot `json:"coldE2ELatency"`
}

type GroupReport struct {
	GroupID                     string  `json:"groupId"`
	GroupType                   string  `json:"groupType"`
	GroupSize                   int     `json:"groupSize"`
	FanoutFactor                int     `json:"fanoutFactor"`
	ExpectedDeliveries          int64   `json:"expectedDeliveries"`
	EffectiveDeliveryRatePerSec float64 `json:"effectiveDeliveryRatePerSec"`
	GroupReadRatio              float64 `json:"groupReadRatio"`
	GroupReadAckInterval        string  `json:"groupReadAckInterval,omitempty"`
	GroupReadActiveReaders      int     `json:"groupReadActiveReaders"`
	ReadAckMatchedReaders       int     `json:"readAckMatchedReaders"`
	ReadVisibleMinSeq           int64   `json:"readVisibleMinSeq"`
	ReadVisibleMaxSeq           int64   `json:"readVisibleMaxSeq"`
	ReadSentMinSeq              int64   `json:"readSentMinSeq"`
	ReadSentMaxSeq              int64   `json:"readSentMaxSeq"`
	ReadProcessedMinSeq         int64   `json:"readProcessedMinSeq"`
	ReadProcessedMaxSeq         int64   `json:"readProcessedMaxSeq"`
}

type SuperGroupReport struct {
	GroupID                 string          `json:"groupId"`
	GroupSize               int             `json:"groupSize"`
	NudgesReceived          int64           `json:"nudgesReceived"`
	NudgeDistinctRecipients int             `json:"nudgeDistinctRecipients"`
	NudgeCoverageRate       float64         `json:"nudgeCoverageRate"`
	NudgeMaxSeqObserved     int64           `json:"nudgeMaxSeqObserved"`
	PullSampledClients      int             `json:"pullSampledClients"`
	PullConvergedClients    int             `json:"pullConvergedClients"`
	PullErrors              []string        `json:"pullErrors,omitempty"`
	PullLatency             LatencySnapshot `json:"pullLatency"`
	ReadAcksSent            int64           `json:"readAcksSent"`
	ReadAckProcessed        int64           `json:"readAckProcessed"`
	ReadAckRejected         int64           `json:"readAckRejected"`
	ReadVisibleMaxSeq       int64           `json:"readVisibleMaxSeq"`
}

// SendStopSnapshot 记录停发瞬间（排空开始前）的累计受理与实收快照，用于区分持续吞吐与排空追平。
type SendStopSnapshot struct {
	ElapsedSec         float64 `json:"elapsedSec"`
	ChatSent           int64   `json:"chatSent"`
	BrokerAccepted     int64   `json:"brokerAccepted"`
	ExpectedDeliveries int64   `json:"expectedDeliveries"`
	ReceivedUnique     int64   `json:"receivedUnique"`
	PendingDeliveries  int64   `json:"pendingDeliveries"`
	ReadAckSent        int64   `json:"readAckSent"`
	ReadAckProcessed   int64   `json:"readAckProcessed"`
}

type StageReport struct {
	RateRatio       float64         `json:"rateRatio"`
	AckLatency      LatencySnapshot `json:"ackLatency"`
	E2ELatency      LatencySnapshot `json:"e2eLatency"`
	Index           int             `json:"index"`
	TargetRate      int             `json:"targetRatePerSec"`
	Duration        string          `json:"duration"`
	SentDelta       int64           `json:"sentDelta"`
	AcceptedDelta   int64           `json:"acceptedDelta"`
	ReceivedDelta   int64           `json:"receivedDelta"`
	ErrorsDelta     int64           `json:"errorsDelta"`
	AckLatencyAfter LatencySnapshot `json:"ackLatencyCumulative"`
	E2ELatencyAfter LatencySnapshot `json:"e2eLatencyCumulative"`
}

type RunSummary struct {
	RunID                 string                `json:"runId"`
	ModeLabel             string                `json:"modeLabel"`
	Scenario              string                `json:"scenario"`
	StartedAt             string                `json:"startedAt"`
	EndedAt               string                `json:"endedAt"`
	DurationSeconds       float64               `json:"durationSeconds"`
	TargetConnections     int                   `json:"targetConnections"`
	TargetRatePerSec      int                   `json:"targetRatePerSec"`
	Addrs                 []string              `json:"addrs"`
	ClientMsgIDPrefix     string                `json:"clientMsgIdPrefix"`
	ConnectAttempted      int64                 `json:"connectAttempted"`
	Connected             int64                 `json:"connected"`
	ConnectFailed         int64                 `json:"connectFailed"`
	AuthOk                int64                 `json:"authOk"`
	AuthFailed            int64                 `json:"authFailed"`
	UnexpectedDisconnects int64                 `json:"unexpectedDisconnects"`
	HeartbeatsSent        int64                 `json:"heartbeatsSent"`
	HeartbeatsRecv        int64                 `json:"heartbeatsRecv"`
	ChatSent              int64                 `json:"chatSent"`
	ChatSendFailed        int64                 `json:"chatSendFailed"`
	BrokerAccepted        int64                 `json:"brokerAccepted"`
	ExpectedDeliveries    int64                 `json:"expectedDeliveries"`
	ReceivedUnique        int64                 `json:"receivedUnique"`
	ReceivedSelfSync      int64                 `json:"receivedSelfSync"`
	ReceivedDuplicate     int64                 `json:"receivedDuplicate"`
	ReceivedOutOfOrder    int64                 `json:"receivedOutOfOrder"`
	ReceivedMissing       int64                 `json:"receivedMissing"`
	ReceivedUnexpected    int64                 `json:"receivedUnexpected"`
	DeliveryAckSent           int64                 `json:"deliveryAckSent"`
	DeliveryAckProcessed      int64                 `json:"deliveryAckProcessed"`
	DeliveryAckRejected       int64                 `json:"deliveryAckRejected"`
	DeliveryAckPending        int64                 `json:"deliveryAckPending"`
	GroupDeliveryAckAttempted int64                 `json:"groupDeliveryAckAttempted"`
	ReadAckSent               int64                 `json:"readAckSent"`
	ReadAckProcessed          int64                 `json:"readAckProcessed"`
	ReadAckRejected           int64                 `json:"readAckRejected"`
	ReadAckPending            int64                 `json:"readAckPending"`
	GroupReadActiveReaders    int                   `json:"groupReadActiveReaders"`
	ProtocolErrors            int64                 `json:"protocolErrors"`
	ServerErrors              int64                 `json:"serverErrors"`
	ForceLogouts              int64                 `json:"forceLogouts"`
	ServerErrorCodes          map[int32]int64       `json:"serverErrorCodes"`
	ConnectSuccessRate        float64               `json:"connectSuccessRate"`
	AuthSuccessRate           float64               `json:"authSuccessRate"`
	BrokerAcceptRate          float64               `json:"brokerAcceptRate"`
	DeliveryReceiveRate       float64               `json:"deliveryReceiveRate"`
	DrainDurationSeconds      float64               `json:"drainDurationSeconds"`
	AuthLatency               LatencySnapshot       `json:"authLatency"`
	BrokerAckLatency          LatencySnapshot       `json:"brokerAckLatency"`
	E2EDeliveryLatency        LatencySnapshot       `json:"e2eDeliveryLatency"`
	StopSend                  *SendStopSnapshot     `json:"stopSend,omitempty"`
	Hotspot               *HotspotReport        `json:"hotspot,omitempty"`
	Group                 *GroupReport          `json:"group,omitempty"`
	SuperGroup            *SuperGroupReport     `json:"superGroup,omitempty"`
	ReconnectStorm        *ReconnectStormReport `json:"reconnectStorm,omitempty"`
	Mixed                 *MixedReport          `json:"mixed,omitempty"`
	Stages                []StageReport         `json:"stages,omitempty"`
	Intervals             []IntervalSnapshot    `json:"intervals,omitempty"`
	Passed                bool                  `json:"passed"`
	FailureReasons        []string              `json:"failureReasons,omitempty"`
}

type clientConn struct {
	idx                 int
	cohort              clientCohort
	userID              string
	peerID              string
	peerIdx             int
	peerConns           []int
	deviceID            string
	platformID          int
	groupID             string
	convID              string
	isHot               bool
	inGroup             bool
	groupReadActive     bool
	deliveryAckInterval time.Duration
	sendReadAck         bool
	readAckInterval     time.Duration
	readRatio           float64
	token               string
	addr                string
	localIP             net.IP

	conn          net.Conn
	writeMu       sync.Mutex
	authenticated atomic.Bool
	closed        atomic.Bool
	closing       atomic.Bool
	authSentNs    atomic.Int64
	authCh        chan error
	authOnce      sync.Once

	pendingMu sync.Mutex
	pending   map[string]pendingSend // requestId -> 发送请求

	nextHeartbeatNs atomic.Int64
	// 以下状态由 ackMu 保护，readLoop、排空末次刷新与排空后核账安全共享。
	ackMu            sync.Mutex
	conversations    map[string]*conversationProgress
	pendingDelivery  map[string]deliveryRequest
	pendingRead      map[string]readRequest
	deliverySequence uint64
	readSequence     uint64
	nudgesReceived   int64
	maxNudgeSeq      int64
}

type pendingSend struct {
	clientMsgID string
	sentNs      int64
}

type conversationProgress struct {
	maxReceivedSeq      int64
	maxAckSentSeq       int64
	maxAckProcessedSeq  int64
	lastAckSentNs       int64
	maxReadSentSeq      int64
	maxReadProcessedSeq int64
	lastReadSentNs      int64
	readBudget          float64
}

type deliveryRequest struct {
	conversationID string
	seq            int64
}

type readRequest struct {
	conversationID string
	seq            int64
}

func (c *clientConn) signalAuth(err error) {
	c.authOnce.Do(func() {
		c.authCh <- err
	})
}

func (c *clientConn) writeFrame(frame []byte, timeout time.Duration) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.closed.Load() || c.conn == nil {
		return net.ErrClosed
	}
	if timeout > 0 {
		_ = c.conn.SetWriteDeadline(time.Now().Add(timeout))
	}
	_, err := c.conn.Write(frame)
	return err
}

func (c *clientConn) closeGraceful() {
	c.closing.Store(true)
	if c.closed.Swap(true) {
		return
	}
	if c.conn != nil {
		_ = c.conn.Close()
	}
}

func (c *clientConn) resetForReconnect() {
	c.conn = nil
	c.authenticated.Store(false)
	c.closed.Store(false)
	c.closing.Store(false)
	c.authSentNs.Store(0)
	c.authCh = make(chan error, 1)
	c.authOnce = sync.Once{}
}

func (c *clientConn) flushInterval(sendDeliveryAck bool) time.Duration {
	var minInterval time.Duration
	if sendDeliveryAck && !c.inGroup && c.deliveryAckInterval > 0 {
		minInterval = c.deliveryAckInterval
	}
	if c.sendReadAck && c.readAckInterval > 0 {
		if minInterval == 0 || c.readAckInterval < minInterval {
			minInterval = c.readAckInterval
		}
	}
	return minInterval
}

func isSingleChatConversation(convID string) bool {
	return strings.HasPrefix(convID, "s:")
}

func selectGroupReadActiveCount(groupSize int, ratio float64) int {
	if groupSize <= 0 || ratio <= 0 {
		return 0
	}
	n := int(math.Round(float64(groupSize) * ratio))
	if n > groupSize {
		n = groupSize
	}
	return n
}

type mixedCohortPlan struct {
	singleStart int
	singleConns int
	multiStart  int
	multiConns  int
	normalStart int
	normalConns int
	superStart  int
	superConns  int
}

func secondaryPlatformID(primary int) int {
	if primary == PlatformWeb || primary == PlatformMiniWeb {
		return PlatformIOS
	}
	return PlatformWeb
}

// planMixedCohorts 按连接数与混合参数划分四类独立连接队列；当 --connections 小于默认群规模时按比例平滑缩放。
func planMixedCohorts(cfg RunConfig) (mixedCohortPlan, error) {
	total := cfg.Connections
	if total < 2 {
		return mixedCohortPlan{}, fmt.Errorf("mixed scenario requires connections >= 2, got %d", total)
	}
	if cfg.MixedMultiDeviceRatio < 0 || cfg.MixedMultiDeviceRatio > 1 {
		return mixedCohortPlan{}, fmt.Errorf("mixed-multi-device-ratio must be in [0, 1], got %f", cfg.MixedMultiDeviceRatio)
	}
	if cfg.MixedReadRatio < 0 || cfg.MixedReadRatio > 1 {
		return mixedCohortPlan{}, fmt.Errorf("mixed-read-ratio must be in [0, 1], got %f", cfg.MixedReadRatio)
	}
	if cfg.MixedNormalGroupSize < 0 || cfg.MixedNormalGroupSize > 500 {
		return mixedCohortPlan{}, fmt.Errorf("mixed-normal-group-size must be in [0, 500], got %d", cfg.MixedNormalGroupSize)
	}
	if cfg.MixedSuperGroupSize < 0 {
		return mixedCohortPlan{}, fmt.Errorf("mixed-super-group-size must be >= 0, got %d", cfg.MixedSuperGroupSize)
	}
	if cfg.MixedNormalGroupRate < 0 || cfg.MixedSuperGroupRate < 0 {
		return mixedCohortPlan{}, fmt.Errorf("mixed group rates must be >= 0")
	}

	wantMulti := cfg.MixedMultiDeviceRatio > 0
	wantNormal := cfg.MixedNormalGroupSize > 0
	wantSuper := cfg.MixedSuperGroupSize > 0
	wantSingle := !(cfg.MixedMultiDeviceRatio == 1 && !wantNormal && !wantSuper)

	minSingle := 0
	if wantSingle {
		minSingle = 2
	}
	minMulti := 0
	if wantMulti {
		minMulti = 4
	}
	minNormal := 0
	if wantNormal {
		minNormal = 2
	}
	minSuper := 0
	if wantSuper {
		minSuper = 2
	}
	minRequired := minSingle + minMulti + minNormal + minSuper
	if total < minRequired {
		return mixedCohortPlan{}, fmt.Errorf(
			"mixed scenario requires at least %d connections (single>=%d multi>=%d normalGroup>=%d superGroup>=%d), got %d",
			minRequired, minSingle, minMulti, minNormal, minSuper, total)
	}

	multiConns := 0
	if wantMulti {
		raw := int(math.Round(float64(total) * cfg.MixedMultiDeviceRatio))
		multiConns = (raw / 4) * 4
		if multiConns < 4 {
			multiConns = 4
		}
		maxMulti := ((total - minSingle - minNormal - minSuper) / 4) * 4
		if multiConns > maxMulti {
			multiConns = maxMulti
		}
	}

	rem := total - multiConns
	var normalConns, superConns, singleConns int

	switch {
	case !wantNormal && !wantSuper:
		singleConns = rem
		if singleConns%2 != 0 {
			return mixedCohortPlan{}, fmt.Errorf(
				"mixed scenario without group cohorts requires even single-device connections, got %d (total=%d multi=%d)",
				singleConns, total, multiConns)
		}
	case cfg.MixedNormalGroupSize+cfg.MixedSuperGroupSize+minSingle <= rem:
		normalConns = cfg.MixedNormalGroupSize
		superConns = cfg.MixedSuperGroupSize
		singleConns = rem - normalConns - superConns
	default:
		// 小规模压测或单元测试：保留至少 30%（且 >=2）给单端直聊，剩余名额按请求群规模比例缩放。
		targetSingle := (int(math.Round(float64(rem)*0.30)) / 2) * 2
		if targetSingle < minSingle {
			targetSingle = minSingle
		}
		maxSingle := ((rem - minNormal - minSuper) / 2) * 2
		if targetSingle > maxSingle {
			targetSingle = maxSingle
		}
		groupBudget := rem - targetSingle
		switch {
		case wantNormal && wantSuper:
			reqSum := cfg.MixedNormalGroupSize + cfg.MixedSuperGroupSize
			normalConns = int(math.Round(float64(groupBudget) * float64(cfg.MixedNormalGroupSize) / float64(reqSum)))
			if normalConns < 2 {
				normalConns = 2
			}
			if normalConns > 500 {
				normalConns = 500
			}
			if normalConns > groupBudget-2 {
				normalConns = groupBudget - 2
			}
			superConns = groupBudget - normalConns
		case wantNormal:
			normalConns = min(groupBudget, 500)
		case wantSuper:
			superConns = groupBudget
		}
		singleConns = rem - normalConns - superConns
	}

	// 单端直聊必须成对（偶数条连接）；若为奇数则向群队列微调 1 条连接。
	if singleConns%2 != 0 {
		switch {
		case wantSuper && singleConns-1 >= minSingle:
			superConns++
			singleConns--
		case wantSuper && superConns > 2:
			superConns--
			singleConns++
		case wantNormal && normalConns < 500 && singleConns-1 >= minSingle:
			normalConns++
			singleConns--
		case wantNormal && normalConns > 2:
			normalConns--
			singleConns++
		default:
			return mixedCohortPlan{}, fmt.Errorf("unable to balance even single-device connections for total=%d", total)
		}
	}

	if singleConns+multiConns+normalConns+superConns != total ||
		singleConns%2 != 0 || multiConns%4 != 0 ||
		(wantNormal && (normalConns < 2 || normalConns > 500)) ||
		(wantSuper && superConns < 2) {
		return mixedCohortPlan{}, fmt.Errorf(
			"invalid mixed cohort partition for total=%d (single=%d multi=%d normal=%d super=%d)",
			total, singleConns, multiConns, normalConns, superConns)
	}

	return mixedCohortPlan{
		singleStart: 0,
		singleConns: singleConns,
		multiStart:  singleConns,
		multiConns:  multiConns,
		normalStart: singleConns + multiConns,
		normalConns: normalConns,
		superStart:  singleConns + multiConns + normalConns,
		superConns:  superConns,
	}, nil
}

// computeMixedStageRates 将单阶段全局速率分配给四个混合队列；当全局速率充足时严格保留群目标速率。
func (r *Runner) computeMixedStageRates(stageRate int) (singleRate, multiRate, normalRate, superRate int) {
	if stageRate <= 0 {
		return 0, 0, 0, 0
	}
	p := r.mixedPlan
	hasSingle := p.singleConns > 0
	hasMulti := p.multiConns > 0
	hasNormal := p.normalConns > 0 && r.cfg.MixedNormalGroupRate > 0
	hasSuper := p.superConns > 0 && r.cfg.MixedSuperGroupRate > 0

	if hasNormal {
		normalRate = r.cfg.MixedNormalGroupRate
	}
	if hasSuper {
		superRate = r.cfg.MixedSuperGroupRate
	}

	directMin := 0
	if hasSingle {
		directMin++
	}
	if hasMulti {
		directMin++
	}

	if normalRate+superRate+directMin > stageRate {
		maxGroup := stageRate - directMin
		if maxGroup < 0 {
			maxGroup = 0
		}
		switch {
		case hasNormal && hasSuper:
			if maxGroup >= 2 {
				reqSum := normalRate + superRate
				n := int(math.Round(float64(maxGroup) * float64(normalRate) / float64(reqSum)))
				if n < 1 {
					n = 1
				}
				if n > maxGroup-1 {
					n = maxGroup - 1
				}
				normalRate = n
				superRate = maxGroup - n
			} else if maxGroup == 1 {
				normalRate = 1
				superRate = 0
			} else {
				normalRate = 0
				superRate = 0
			}
		case hasNormal:
			normalRate = min(normalRate, maxGroup)
		case hasSuper:
			superRate = min(superRate, maxGroup)
		}
	}

	directRate := stageRate - normalRate - superRate
	if directRate < 0 {
		directRate = 0
	}
	switch {
	case hasSingle && hasMulti:
		multiRate = int(math.Round(float64(directRate) * float64(p.multiConns) / float64(p.singleConns+p.multiConns)))
		if directRate >= 2 {
			if multiRate < 1 {
				multiRate = 1
			}
			if multiRate > directRate-1 {
				multiRate = directRate - 1
			}
		}
		singleRate = directRate - multiRate
	case hasMulti:
		multiRate = directRate
	case hasSingle:
		singleRate = directRate
	}
	return singleRate, multiRate, normalRate, superRate
}

type Runner struct {
	ledger             deliveryLedger
	pendingCount       atomic.Int64
	stageSamples       []stageSample
	cfg                RunConfig
	metrics            *Metrics
	reqSeq             atomic.Uint64
	clients            []*clientConn
	groupAPI           *groupAPIClient
	activeSendSec      float64
	drainSec           float64
	stopSend           *SendStopSnapshot
	superPull          *superGroupPullOutcome
	reconnectStats     *reconnectStormState
	inStormWave        atomic.Bool
	mixedPlan          mixedCohortPlan
	mixedNormalGroupID string
	mixedSuperGroupID  string
	mixedPlatforms     [2]int
	intervalsMu        sync.Mutex
	intervals          []IntervalSnapshot
	wg                 sync.WaitGroup
}

type reconnectStormState struct {
	totalStormSec   float64
	connected       atomic.Int64
	connectFailed   atomic.Int64
	authOk          atomic.Int64
	authFailed      atomic.Int64
	httpAttempted   atomic.Int64
	httpOk          atomic.Int64
	httpFailed      atomic.Int64
	httpRateLimited atomic.Int64
}

type superGroupPullOutcome struct {
	sampled   int
	converged int
	errors    []string
}

func NewRunner(cfg RunConfig) (*Runner, error) {
	if err := cfg.configureGates(); err != nil {
		return nil, err
	}
	if cfg.Scenario == "" {
		cfg.Scenario = ScenarioDirect
	}
	switch cfg.Scenario {
	case ScenarioDirect:
		if cfg.Connections <= 0 || cfg.Connections%2 != 0 {
			return nil, fmt.Errorf("connections must be a positive even number for direct scenario, got %d", cfg.Connections)
		}
		if cfg.HotRatio < 0 || cfg.HotRatio > 1 {
			return nil, fmt.Errorf("hot-ratio must be in [0, 1], got %f", cfg.HotRatio)
		}
		if cfg.HotRatio > 0 {
			if cfg.HotPairs <= 0 {
				cfg.HotPairs = 1
			}
			if cfg.HotPairs*2 >= cfg.Connections {
				return nil, fmt.Errorf("hot-pairs (%d) requires connections > %d to leave cold pairs", cfg.HotPairs, cfg.HotPairs*2)
			}
		}
	case ScenarioNormalGroup:
		if cfg.Connections < 2 {
			return nil, fmt.Errorf("connections must be >= 2 for normal-group scenario, got %d", cfg.Connections)
		}
		if cfg.GroupSize <= 0 {
			cfg.GroupSize = cfg.Connections
		}
		if cfg.GroupSize < 2 || cfg.GroupSize > 500 || cfg.GroupSize > cfg.Connections {
			return nil, fmt.Errorf("normal-group size must be in [2, min(500, connections=%d)], got %d", cfg.Connections, cfg.GroupSize)
		}
		if strings.TrimSpace(cfg.GroupID) == "" {
			cfg.GroupID = fmt.Sprintf("perf_ng_%s", cfg.RunID)
		}
	case ScenarioSuperGroup:
		if cfg.Connections < 2 {
			return nil, fmt.Errorf("connections must be >= 2 for super-group scenario, got %d", cfg.Connections)
		}
		if cfg.GroupSize <= 0 {
			cfg.GroupSize = cfg.Connections
		}
		if cfg.GroupSize < 2 || cfg.GroupSize > cfg.Connections {
			return nil, fmt.Errorf("super-group size must be in [2, connections=%d], got %d", cfg.Connections, cfg.GroupSize)
		}
		if strings.TrimSpace(cfg.GroupID) == "" {
			cfg.GroupID = fmt.Sprintf("perf_sg_%s", cfg.RunID)
		}
		if cfg.SuperGroupPullSample < 0 {
			cfg.SuperGroupPullSample = 0
		}
	case ScenarioReconnectStorm:
		if cfg.Connections <= 0 {
			return nil, fmt.Errorf("connections must be > 0 for reconnect-storm scenario, got %d", cfg.Connections)
		}
		if cfg.ReconnectRounds <= 0 {
			cfg.ReconnectRounds = 1
		}
		if cfg.ReconnectStormRamp <= 0 {
			cfg.ReconnectStormRamp = 3 * time.Second
		}
		if cfg.ReconnectHttpConcurrency <= 0 {
			cfg.ReconnectHttpConcurrency = 64
		}
	case ScenarioMixed:
		if _, err := planMixedCohorts(cfg); err != nil {
			return nil, err
		}
		if strings.TrimSpace(cfg.MixedNormalGroupID) == "" {
			cfg.MixedNormalGroupID = fmt.Sprintf("perf_mix_ng_%s", cfg.RunID)
		}
		if strings.TrimSpace(cfg.MixedSuperGroupID) == "" {
			cfg.MixedSuperGroupID = fmt.Sprintf("perf_mix_sg_%s", cfg.RunID)
		}
		if cfg.SuperGroupPullSample < 0 {
			cfg.SuperGroupPullSample = 0
		}
	default:
		return nil, fmt.Errorf("unsupported scenario %q (expected direct | normal-group | super-group | reconnect-storm | mixed)", cfg.Scenario)
	}
	if len(cfg.Addrs) == 0 {
		return nil, errors.New("at least one TCP target address is required")
	}
	if cfg.PayloadBytes < 16 {
		cfg.PayloadBytes = 16
	}
	if math.IsNaN(cfg.GroupReadRatio) || cfg.GroupReadRatio < 0 || cfg.GroupReadRatio > 1 {
		return nil, fmt.Errorf("group-read-ratio must be in [0, 1], got %f", cfg.GroupReadRatio)
	}
	if cfg.GroupReadAckInterval < 0 {
		return nil, fmt.Errorf("group-read-ack-interval must be >= 0, got %s", cfg.GroupReadAckInterval)
	}
	if cfg.Scenario == ScenarioNormalGroup && cfg.SendReadAck && cfg.GroupReadRatio > 0 && cfg.GroupReadAckInterval <= 0 {
		return nil, fmt.Errorf("group-read-ack-interval must be > 0 when normal-group read ACK is active, got %s", cfg.GroupReadAckInterval)
	}
	if cfg.DialTimeout <= 0 {
		cfg.DialTimeout = 5 * time.Second
	}
	if cfg.AuthTimeout <= 0 {
		cfg.AuthTimeout = 10 * time.Second
	}
	if cfg.WriteTimeout <= 0 {
		cfg.WriteTimeout = 3 * time.Second
	}
	if cfg.UserPrefix == "" {
		cfg.UserPrefix = "tcp"
	}
	if cfg.PlatformID <= 0 {
		cfg.PlatformID = 1
	}

	var apiClient *groupAPIClient
	if strings.TrimSpace(cfg.APIBase) != "" {
		apiClient = newGroupAPIClient(cfg.APIBase, cfg.ServerSecret)
	}

	r := &Runner{
		ledger:   deliveryLedger{seed: maphash.MakeSeed()},
		cfg:      cfg,
		metrics:  NewMetrics(),
		clients:  make([]*clientConn, cfg.Connections),
		groupAPI: apiClient,
	}
	if cfg.ProgressInterval > 0 {
		r.metrics.EnableIntervalHistograms()
	}

	now := time.Now()
	if cfg.Scenario == ScenarioMixed {
		plan, err := planMixedCohorts(cfg)
		if err != nil {
			return nil, err
		}
		r.mixedPlan = plan
		r.mixedNormalGroupID = cfg.MixedNormalGroupID
		r.mixedSuperGroupID = cfg.MixedSuperGroupID
		p1 := cfg.PlatformID
		p2 := secondaryPlatformID(p1)
		r.mixedPlatforms = [2]int{p1, p2}
		if err := r.initMixedClients(now); err != nil {
			return nil, err
		}
		return r, nil
	}

	activeGroupReaders := 0
	if cfg.Scenario == ScenarioNormalGroup && cfg.SendReadAck {
		activeGroupReaders = selectGroupReadActiveCount(cfg.GroupSize, cfg.GroupReadRatio)
	}
	for i := 0; i < cfg.Connections; i++ {
		uid := fmt.Sprintf("perf_%s_u%06d", cfg.UserPrefix, i)
		peerIdx := i ^ 1
		if peerIdx >= cfg.Connections {
			peerIdx = 0
		}
		peerUID := fmt.Sprintf("perf_%s_u%06d", cfg.UserPrefix, peerIdx)
		did := fmt.Sprintf("d%06d", i)
		jti := fmt.Sprintf("%s-%d", cfg.RunID, i)
		tok, err := IssueIMToken(cfg.Token, uid, did, cfg.PlatformID, jti, now)
		if err != nil {
			return nil, fmt.Errorf("issue token for %s: %w", uid, err)
		}
		var localIP net.IP
		if len(cfg.LocalIPs) > 0 {
			localIP = cfg.LocalIPs[i%len(cfg.LocalIPs)]
		}
		convID := PrivateConversationID(uid, peerUID)
		inGroup := false
		groupID := ""
		if cfg.Scenario == ScenarioNormalGroup || cfg.Scenario == ScenarioSuperGroup {
			inGroup = i < cfg.GroupSize
			if inGroup {
				groupID = cfg.GroupID
				convID = GroupConversationID(cfg.GroupID)
			}
		}
		isHot := cfg.Scenario == ScenarioDirect && cfg.HotRatio > 0 && i < cfg.HotPairs*2
		delivInterval := cfg.DeliveryAckInterval
		sendRead := cfg.SendReadAck
		readInterval := cfg.DeliveryAckInterval
		readRatio := 1.0
		groupReadActive := false
		switch cfg.Scenario {
		case ScenarioNormalGroup:
			delivInterval = 0
			groupReadActive = inGroup && cfg.SendReadAck && i < activeGroupReaders
			sendRead = groupReadActive
			if groupReadActive {
				readInterval = cfg.GroupReadAckInterval
			} else {
				readInterval = 0
				readRatio = 0
			}
		case ScenarioSuperGroup:
			// 超级群仅在授权 HTTP 补拉成功且消息实际可见后触发已读，实时推送与 Nudge 期间不发送 CHAT_READ。
			delivInterval = 0
			sendRead = false
			readInterval = 0
			readRatio = 0
		}
		r.clients[i] = &clientConn{
			idx:                 i,
			cohort:              cohortDefault,
			userID:              uid,
			peerID:              peerUID,
			peerIdx:             peerIdx,
			deviceID:            did,
			platformID:          cfg.PlatformID,
			groupID:             groupID,
			convID:              convID,
			isHot:               isHot,
			inGroup:             inGroup,
			groupReadActive:     groupReadActive,
			deliveryAckInterval: delivInterval,
			sendReadAck:         sendRead,
			readAckInterval:     readInterval,
			readRatio:           readRatio,
			token:               tok,
			addr:                cfg.Addrs[i%len(cfg.Addrs)],
			localIP:             localIP,
			authCh:              make(chan error, 1),
			pending:             make(map[string]pendingSend, 4),
			conversations:       make(map[string]*conversationProgress),
			pendingDelivery:     make(map[string]deliveryRequest),
			pendingRead:         make(map[string]readRequest),
		}
	}
	return r, nil
}

func (r *Runner) initMixedClients(now time.Time) error {
	cfg := r.cfg
	p := r.mixedPlan
	p1, p2 := r.mixedPlatforms[0], r.mixedPlatforms[1]

	readEnabled := cfg.MixedReadRatio > 0 || cfg.SendReadAck
	readRatio := cfg.MixedReadRatio
	if readRatio <= 0 && cfg.SendReadAck {
		readRatio = 1.0
	}

	makeClient := func(
		idx int,
		cohort clientCohort,
		uid, peerID string,
		peerIdx int,
		peerConns []int,
		did string,
		platformID int,
		groupID, convID string,
		inGroup bool,
		delivInterval time.Duration,
		sendRead bool,
		readInterval time.Duration,
		cReadRatio float64,
	) error {
		jti := fmt.Sprintf("%s-%d", cfg.RunID, idx)
		tok, err := IssueIMToken(cfg.Token, uid, did, platformID, jti, now)
		if err != nil {
			return fmt.Errorf("issue token for %s (%s): %w", uid, did, err)
		}
		var localIP net.IP
		if len(cfg.LocalIPs) > 0 {
			localIP = cfg.LocalIPs[idx%len(cfg.LocalIPs)]
		}
		r.clients[idx] = &clientConn{
			idx:                 idx,
			cohort:              cohort,
			userID:              uid,
			peerID:              peerID,
			peerIdx:             peerIdx,
			peerConns:           peerConns,
			deviceID:            did,
			platformID:          platformID,
			groupID:             groupID,
			convID:              convID,
			inGroup:             inGroup,
			deliveryAckInterval: delivInterval,
			sendReadAck:         sendRead,
			readAckInterval:     readInterval,
			readRatio:           cReadRatio,
			token:               tok,
			addr:                cfg.Addrs[idx%len(cfg.Addrs)],
			localIP:             localIP,
			authCh:              make(chan error, 1),
			pending:             make(map[string]pendingSend, 4),
			conversations:       make(map[string]*conversationProgress),
			pendingDelivery:     make(map[string]deliveryRequest),
			pendingRead:         make(map[string]readRequest),
		}
		return nil
	}

	// 混合场景维持既有 --mixed-read-ratio 语义与普通群 500ms 节流周期。
	groupReadInterval := cfg.DeliveryAckInterval
	if groupReadInterval < 500*time.Millisecond {
		groupReadInterval = 500 * time.Millisecond
	}

	// 1) 单端 1v1 单聊队列（附带 CHAT_DELIVERY + CHAT_READ）
	for offset := 0; offset < p.singleConns; offset++ {
		idx := p.singleStart + offset
		peerIdx := p.singleStart + (offset ^ 1)
		uid := fmt.Sprintf("perf_%s_s%06d", cfg.UserPrefix, offset)
		peerUID := fmt.Sprintf("perf_%s_s%06d", cfg.UserPrefix, offset^1)
		did := fmt.Sprintf("ds%06d", offset)
		if err := makeClient(
			idx, cohortDirectSingle, uid, peerUID, peerIdx, nil, did, p1, "",
			PrivateConversationID(uid, peerUID), false,
			cfg.DeliveryAckInterval, readEnabled, cfg.DeliveryAckInterval, readRatio,
		); err != nil {
			return err
		}
	}

	// 2) 多端 1v1 单聊队列（每对 (A, B) 占 4 条连接：A@p1, A@p2, B@p1, B@p2）
	multiPairs := p.multiConns / 4
	for pair := 0; pair < multiPairs; pair++ {
		base := p.multiStart + pair*4
		uidA := fmt.Sprintf("perf_%s_m%06da", cfg.UserPrefix, pair)
		uidB := fmt.Sprintf("perf_%s_m%06db", cfg.UserPrefix, pair)
		convID := PrivateConversationID(uidA, uidB)
		peerConnsA := []int{base + 2, base + 3}
		peerConnsB := []int{base, base + 1}

		specs := []struct {
			idx        int
			uid        string
			peerUID    string
			peerConns  []int
			did        string
			platformID int
		}{
			{base + 0, uidA, uidB, peerConnsA, fmt.Sprintf("dm%06da1", pair), p1},
			{base + 1, uidA, uidB, peerConnsA, fmt.Sprintf("dm%06da2", pair), p2},
			{base + 2, uidB, uidA, peerConnsB, fmt.Sprintf("dm%06db1", pair), p1},
			{base + 3, uidB, uidA, peerConnsB, fmt.Sprintf("dm%06db2", pair), p2},
		}
		for _, sp := range specs {
			if err := makeClient(
				sp.idx, cohortDirectMulti, sp.uid, sp.peerUID, -1, sp.peerConns,
				sp.did, sp.platformID, "", convID, false,
				cfg.DeliveryAckInterval, cfg.SendReadAck, cfg.DeliveryAckInterval, readRatio,
			); err != nil {
				return err
			}
		}
	}

	// 3) 普通群队列（禁用群设备送达 ACK，沿用混合场景周期 CHAT_READ）
	normalConvID := GroupConversationID(r.mixedNormalGroupID)
	for offset := 0; offset < p.normalConns; offset++ {
		idx := p.normalStart + offset
		uid := fmt.Sprintf("perf_%s_ng%06d", cfg.UserPrefix, offset)
		did := fmt.Sprintf("dng%06d", offset)
		if err := makeClient(
			idx, cohortNormalGroup, uid, "", -1, nil, did, p1,
			r.mixedNormalGroupID, normalConvID, true,
			0, readEnabled, groupReadInterval, readRatio,
		); err != nil {
			return err
		}
	}

	// 4) 超级群队列（SEQ_NUDGE + 排空后 HTTP 拉取校验）
	superConvID := GroupConversationID(r.mixedSuperGroupID)
	for offset := 0; offset < p.superConns; offset++ {
		idx := p.superStart + offset
		uid := fmt.Sprintf("perf_%s_sg%06d", cfg.UserPrefix, offset)
		did := fmt.Sprintf("dsg%06d", offset)
		if err := makeClient(
			idx, cohortSuperGroup, uid, "", -1, nil, did, p1,
			r.mixedSuperGroupID, superConvID, true,
			0, false, 0, 0,
		); err != nil {
			return err
		}
	}
	return nil
}

func (r *Runner) nextSeqAndRequestID() (uint64, string) {
	seq := r.reqSeq.Add(1)
	return seq, fmt.Sprintf("r%015x", seq)
}

func (r *Runner) nextRequestID() string {
	_, reqID := r.nextSeqAndRequestID()
	return reqID
}

func (r *Runner) Run(ctx context.Context) (summary RunSummary) {
	defer func() {
		if err := r.ledger.close(); err != nil {
			summary.Passed = false
			summary.FailureReasons = append(summary.FailureReasons, fmt.Sprintf("ledger cleanup failed: %v", err))
		}
	}()
	r.stageSamples = make([]stageSample, max(1, len(r.cfg.RateStages)))
	for i := range r.stageSamples {
		r.stageSamples[i].ack = NewLatencyHistogram()
		r.stageSamples[i].e2e = NewLatencyHistogram()
	}
	startedAt := time.Now()

	// 0) 群聊与混合场景按需通过 S2S 管理接口自动建群并填充成员
	if r.cfg.ProvisionGroup && r.groupAPI != nil {
		if r.cfg.Scenario == ScenarioNormalGroup || r.cfg.Scenario == ScenarioSuperGroup {
			groupType := GroupTypeNormal
			if r.cfg.Scenario == ScenarioSuperGroup {
				groupType = GroupTypeSuper
			}
			memberIDs := make([]string, 0, r.cfg.GroupSize)
			for i := 0; i < r.cfg.GroupSize; i++ {
				memberIDs = append(memberIDs, r.clients[i].userID)
			}
			fmt.Printf("[provision] creating groupId=%s type=%d members=%d via %s\n",
				r.cfg.GroupID, groupType, len(memberIDs), r.cfg.APIBase)
			if err := r.groupAPI.ProvisionGroup(ctx, r.cfg.GroupID, groupType, memberIDs); err != nil {
				endedAt := time.Now()
				s := r.buildSummary(startedAt, endedAt, nil)
				s.Passed = false
				s.FailureReasons = append([]string{fmt.Sprintf("group provision failed: %v", err)}, s.FailureReasons...)
				return s
			}
		} else if r.cfg.Scenario == ScenarioMixed {
			p := r.mixedPlan
			if p.normalConns > 0 {
				memberIDs := make([]string, 0, p.normalConns)
				for i := p.normalStart; i < p.normalStart+p.normalConns; i++ {
					memberIDs = append(memberIDs, r.clients[i].userID)
				}
				fmt.Printf("[provision] creating mixed normal groupId=%s type=%d members=%d via %s\n",
					r.mixedNormalGroupID, GroupTypeNormal, len(memberIDs), r.cfg.APIBase)
				if err := r.groupAPI.ProvisionGroup(ctx, r.mixedNormalGroupID, GroupTypeNormal, memberIDs); err != nil {
					endedAt := time.Now()
					s := r.buildSummary(startedAt, endedAt, nil)
					s.Passed = false
					s.FailureReasons = append([]string{fmt.Sprintf("mixed normal-group provision failed: %v", err)}, s.FailureReasons...)
					return s
				}
			}
			if p.superConns > 0 {
				memberIDs := make([]string, 0, p.superConns)
				for i := p.superStart; i < p.superStart+p.superConns; i++ {
					memberIDs = append(memberIDs, r.clients[i].userID)
				}
				fmt.Printf("[provision] creating mixed super groupId=%s type=%d members=%d via %s\n",
					r.mixedSuperGroupID, GroupTypeSuper, len(memberIDs), r.cfg.APIBase)
				if err := r.groupAPI.ProvisionGroup(ctx, r.mixedSuperGroupID, GroupTypeSuper, memberIDs); err != nil {
					endedAt := time.Now()
					s := r.buildSummary(startedAt, endedAt, nil)
					s.Passed = false
					s.FailureReasons = append([]string{fmt.Sprintf("mixed super-group provision failed: %v", err)}, s.FailureReasons...)
					return s
				}
			}
		}
	}

	progressCtx, cancelProgress := context.WithCancel(ctx)
	var bgWg sync.WaitGroup

	// 1) 每 5 秒打印实时进度
	bgWg.Add(1)
	go func() {
		defer bgWg.Done()
		r.reportProgressLoop(progressCtx)
	}()

	// 2) 按 Ramp 速率平滑建连 + AUTH
	r.rampUp(ctx)

	if r.cfg.Scenario == ScenarioReconnectStorm {
		r.runReconnectStorm(ctx)
		for _, c := range r.clients {
			c.closeGraceful()
		}
		r.wg.Wait()
		cancelProgress()
		bgWg.Wait()
		return r.buildSummary(startedAt, time.Now(), nil)
	}

	// 3) 启动共享心跳调度协程（固定 16 分片，避免每连接一个 ticker）
	hbCtx, cancelHB := context.WithCancel(ctx)
	if r.cfg.Heartbeat > 0 {
		shards := 16
		if len(r.clients) < shards {
			shards = len(r.clients)
		}
		for s := 0; s < shards; s++ {
			bgWg.Add(1)
			go func(shard int) {
				defer bgWg.Done()
				r.heartbeatWorker(hbCtx, shard, shards)
			}(s)
		}
	}

	// 4) 稳态保持与消息压测（支持固定速率或阶梯速率）
	var stageReports []StageReport
	stages := r.cfg.RateStages
	if len(stages) == 0 {
		stages = []RateStage{{
			RatePerSec: r.cfg.RatePerSec,
			Duration:   r.cfg.Hold,
			DurationS:  r.cfg.Hold.String(),
		}}
	}

	sendStart := time.Now()
	var intervalWg sync.WaitGroup
	var cancelInterval context.CancelFunc
	if r.cfg.ProgressInterval > 0 {
		// 进入发压阶段后改由 T4 周期观测器按 ProgressInterval 输出单行快照，避免与 5s 进度重复刷屏。
		cancelProgress()
		r.metrics.EnableIntervalHistograms()
		var intervalCtx context.Context
		intervalCtx, cancelInterval = context.WithCancel(ctx)
		intervalWg.Add(1)
		go func() {
			defer intervalWg.Done()
			r.runIntervalSampler(intervalCtx, sendStart)
		}()
	}
	for idx, st := range stages {
		if ctx.Err() != nil {
			break
		}
		sentBefore := r.metrics.ChatSent.Load()
		accBefore := r.metrics.BrokerAccepted.Load()
		recvBefore := r.metrics.ReceivedUnique.Load()
		errBefore := r.metrics.ProtocolErrors.Load() + r.metrics.ServerErrors.Load()

		fmt.Printf("[stage %d/%d] targetRate=%d msg/s duration=%s active=%d\n",
			idx+1, len(stages), st.RatePerSec, st.Duration, r.metrics.ActiveConnections.Load())
		r.stageSamples[idx].start.Store(time.Now().UnixNano())
		r.runSendStage(ctx, st.RatePerSec, st.Duration)
		sentDelta := r.metrics.ChatSent.Load() - sentBefore
		var rateRatio float64
		if st.RatePerSec > 0 && st.Duration > 0 {
			rateRatio = float64(sentDelta) / (float64(st.RatePerSec) * st.Duration.Seconds())
		}
		stageReports = append(stageReports, StageReport{
			RateRatio:       rateRatio,
			Index:           idx + 1,
			TargetRate:      st.RatePerSec,
			Duration:        st.Duration.String(),
			SentDelta:       sentDelta,
			AcceptedDelta:   r.metrics.BrokerAccepted.Load() - accBefore,
			ReceivedDelta:   r.metrics.ReceivedUnique.Load() - recvBefore,
			ErrorsDelta:     (r.metrics.ProtocolErrors.Load() + r.metrics.ServerErrors.Load()) - errBefore,
			AckLatencyAfter: r.metrics.BrokerAckLatency.Snapshot(),
			E2ELatencyAfter: r.metrics.E2EDeliveryLatency.Snapshot(),
		})
	}
	if cancelInterval != nil {
		cancelInterval()
		intervalWg.Wait()
	}
	r.activeSendSec = time.Since(sendStart).Seconds()
	r.stopSend = r.captureStopSendSnapshot(sendStart)
	fmt.Printf("[stop-send] elapsed=%.2fs sent=%d accepted=%d expected=%d received=%d pending=%d\n",
		r.stopSend.ElapsedSec, r.stopSend.ChatSent, r.stopSend.BrokerAccepted,
		r.stopSend.ExpectedDeliveries, r.stopSend.ReceivedUnique, r.stopSend.PendingDeliveries)

	// 5) 停止发消息并排空在途 ACK 与推送，排空尾段强制刷新合并中的高水位回执。
	drainStart := time.Now()
	if ctx.Err() == nil && r.metrics.ChatSent.Load() > 0 {
		if r.cfg.Drain > 0 {
			fmt.Printf("[drain] waiting %s for in-flight ACKs and deliveries...\n", r.cfg.Drain)
			tailWait := min(r.cfg.Drain/2, 500*time.Millisecond)
			firstWait := r.cfg.Drain - tailWait
			if firstWait > 0 {
				select {
				case <-time.After(firstWait):
				case <-ctx.Done():
				}
			}
			if ctx.Err() == nil {
				r.flushAllPendingAcks(time.Now().UnixNano(), true)
			}
			if tailWait > 0 && ctx.Err() == nil {
				select {
				case <-time.After(tailWait):
				case <-ctx.Done():
				}
			}
		} else {
			r.flushAllPendingAcks(time.Now().UnixNano(), true)
		}
	}

	// 5b) 超级大群/混合场景超级群队列：抽样（含首/中/尾成员）经 HTTP /max-seqs + /sync/pull 验证读扩散收敛
	if r.groupAPI != nil && r.cfg.SuperGroupPullSample > 0 && ctx.Err() == nil {
		if r.cfg.Scenario == ScenarioSuperGroup && r.metrics.BrokerAccepted.Load() > 0 {
			r.superPull = r.runSuperGroupPullVerification(
				ctx, r.cfg.GroupID, r.clients[:r.cfg.GroupSize], r.metrics.BrokerAccepted.Load())
		} else if r.cfg.Scenario == ScenarioMixed && r.mixedPlan.superConns > 0 && r.metrics.MixedSuperGroupAcked.Load() > 0 {
			members := r.clients[r.mixedPlan.superStart : r.mixedPlan.superStart+r.mixedPlan.superConns]
			r.superPull = r.runSuperGroupPullVerification(
				ctx, r.mixedSuperGroupID, members, r.metrics.MixedSuperGroupAcked.Load())
		}
		if r.cfg.SendReadAck && r.metrics.ReadAckSent.Load() > 0 && ctx.Err() == nil {
			r.waitPendingReadAcks(ctx, 500*time.Millisecond)
		}
	}
	r.drainSec = time.Since(drainStart).Seconds()

	// 6) 平滑关闭连接并等待协程退出
	cancelHB()
	for _, c := range r.clients {
		c.closeGraceful()
	}
	r.wg.Wait()
	cancelProgress()
	bgWg.Wait()

	endedAt := time.Now()
	for i := range stageReports {
		stageReports[i].AckLatency = r.stageSamples[i].ack.Snapshot()
		stageReports[i].E2ELatency = r.stageSamples[i].e2e.Snapshot()
	}
	summary = r.buildSummary(startedAt, endedAt, stageReports)
	if ctx.Err() != nil || len(stageReports) != len(stages) {
		summary.Passed = false
		summary.FailureReasons = append(summary.FailureReasons, "interrupted run")
	}
	return summary
}

func (r *Runner) rampUp(ctx context.Context) {
	r.rampUpWithParams(ctx, r.cfg.Ramp, 64, false)
}

func (r *Runner) rampUpWithParams(ctx context.Context, ramp time.Duration, maxWorkers int, stormWave bool) {
	total := len(r.clients)
	workers := maxWorkers
	if total < workers {
		workers = total
	}
	jobs := make(chan *clientConn, workers*2)
	var dialWg sync.WaitGroup
	for w := 0; w < workers; w++ {
		dialWg.Add(1)
		go func() {
			defer dialWg.Done()
			for c := range jobs {
				if ctx.Err() != nil {
					return
				}
				r.connectAndAuth(ctx, c, stormWave)
			}
		}()
	}

	interval := time.Duration(0)
	if ramp > 0 && total > 1 {
		interval = ramp / time.Duration(total)
	}
	start := time.Now()
rampLoop:
	for i, c := range r.clients {
		if ctx.Err() != nil {
			break
		}
		if interval > 0 {
			target := start.Add(time.Duration(i) * interval)
			if wait := time.Until(target); wait > time.Millisecond {
				select {
				case <-time.After(wait):
				case <-ctx.Done():
					break rampLoop
				}
			}
		}
		jobs <- c
	}
	close(jobs)
	dialWg.Wait()
}

func (r *Runner) runReconnectStorm(ctx context.Context) {
	r.reconnectStats = &reconnectStormState{}
	for round := 1; round <= r.cfg.ReconnectRounds; round++ {
		if ctx.Err() != nil {
			break
		}
		fmt.Printf("[reconnect-storm round %d/%d] disconnecting %d connections simultaneously...\n",
			round, r.cfg.ReconnectRounds, len(r.clients))
		for _, c := range r.clients {
			c.closeGraceful()
		}
		r.wg.Wait()

		select {
		case <-time.After(1 * time.Second):
		case <-ctx.Done():
			return
		}
		for _, c := range r.clients {
			c.resetForReconnect()
		}

		fmt.Printf("[reconnect-storm round %d/%d] reconnecting %d connections over %s...\n",
			round, r.cfg.ReconnectRounds, len(r.clients), r.cfg.ReconnectStormRamp)
		r.inStormWave.Store(true)
		waveStart := time.Now()
		r.rampUpWithParams(ctx, r.cfg.ReconnectStormRamp, 256, true)
		waveElapsed := time.Since(waveStart).Seconds()
		r.inStormWave.Store(false)
		r.reconnectStats.totalStormSec += waveElapsed
		fmt.Printf("[reconnect-storm round %d/%d] wave done in %.2fs (authOk=%d authFail=%d)\n",
			round, r.cfg.ReconnectRounds, waveElapsed,
			r.reconnectStats.authOk.Load(), r.reconnectStats.authFailed.Load())

		if r.groupAPI != nil && r.cfg.ReconnectHttpSyncSample > 0 && ctx.Err() == nil {
			r.runReconnectHttpSyncWave(ctx)
		}

		if r.cfg.Hold > 0 && ctx.Err() == nil {
			select {
			case <-time.After(r.cfg.Hold):
			case <-ctx.Done():
				return
			}
		}
	}
}

func (r *Runner) runReconnectHttpSyncWave(ctx context.Context) {
	sample := r.cfg.ReconnectHttpSyncSample
	if sample > len(r.clients) {
		sample = len(r.clients)
	}
	concurrency := r.cfg.ReconnectHttpConcurrency
	if concurrency > sample {
		concurrency = sample
	}
	fmt.Printf("[reconnect-http-sync] launching %d concurrent HTTP syncs (concurrency=%d)...\n", sample, concurrency)
	jobs := make(chan *clientConn, sample)
	step := float64(len(r.clients)) / float64(sample)
	for i := 0; i < sample; i++ {
		idx := int(float64(i) * step)
		if idx >= len(r.clients) {
			idx = len(r.clients) - 1
		}
		jobs <- r.clients[idx]
	}
	close(jobs)

	var syncWg sync.WaitGroup
	for w := 0; w < concurrency; w++ {
		syncWg.Add(1)
		go func() {
			defer syncWg.Done()
			for c := range jobs {
				if ctx.Err() != nil {
					return
				}
				r.reconnectStats.httpAttempted.Add(1)
				statusCode, elapsed, err := r.groupAPI.ExecuteReconnectSync(ctx, c.token)
				r.metrics.HttpSyncLatency.RecordNs(elapsed.Nanoseconds())
				if err != nil {
					r.reconnectStats.httpFailed.Add(1)
					if statusCode == 429 {
						r.reconnectStats.httpRateLimited.Add(1)
					}
					continue
				}
				r.reconnectStats.httpOk.Add(1)
			}
		}()
	}
	syncWg.Wait()
}

func (r *Runner) connectAndAuth(ctx context.Context, c *clientConn, stormWave bool) {
	if !stormWave {
		r.metrics.ConnectAttempted.Add(1)
	}
	dialer := &net.Dialer{Timeout: r.cfg.DialTimeout}
	if c.localIP != nil {
		dialer.LocalAddr = &net.TCPAddr{IP: c.localIP}
	}
	conn, err := dialer.DialContext(ctx, "tcp", c.addr)
	if err != nil {
		if stormWave && r.reconnectStats != nil {
			r.reconnectStats.connectFailed.Add(1)
		} else {
			r.metrics.ConnectFailed.Add(1)
		}
		return
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	c.conn = conn
	if stormWave && r.reconnectStats != nil {
		r.reconnectStats.connected.Add(1)
	} else {
		r.metrics.Connected.Add(1)
	}
	r.metrics.ActiveConnections.Add(1)

	// 先启动读循环，再发送 AUTH
	r.wg.Add(1)
	go r.readLoop(c)

	authPayload := EncodeAuthRequest(c.token)
	reqID := r.nextRequestID()
	frame, err := EncodeTCPFrame(MsgAuthReq, reqID, time.Now().UnixMilli(), authPayload)
	if err != nil {
		if stormWave && r.reconnectStats != nil {
			r.reconnectStats.authFailed.Add(1)
		} else {
			r.metrics.AuthFailed.Add(1)
		}
		c.closeGraceful()
		return
	}
	c.authSentNs.Store(time.Now().UnixNano())
	if err := c.writeFrame(frame, r.cfg.WriteTimeout); err != nil {
		if stormWave && r.reconnectStats != nil {
			r.reconnectStats.authFailed.Add(1)
		} else {
			r.metrics.AuthFailed.Add(1)
		}
		c.closeGraceful()
		return
	}

	timer := time.NewTimer(r.cfg.AuthTimeout)
	defer timer.Stop()
	select {
	case authErr := <-c.authCh:
		if authErr != nil {
			if stormWave && r.reconnectStats != nil {
				r.reconnectStats.authFailed.Add(1)
			} else {
				r.metrics.AuthFailed.Add(1)
			}
			c.closeGraceful()
			return
		}
		// 设置带随机抖动的首个心跳时间，防止 1w 连接同时发心跳
		if r.cfg.Heartbeat > 0 {
			jitter := time.Duration(rand.Int64N(int64(r.cfg.Heartbeat)))
			c.nextHeartbeatNs.Store(time.Now().Add(jitter).UnixNano())
		}
	case <-timer.C:
		if stormWave && r.reconnectStats != nil {
			r.reconnectStats.authFailed.Add(1)
		} else {
			r.metrics.AuthFailed.Add(1)
		}
		c.closeGraceful()
	case <-ctx.Done():
		c.closeGraceful()
	}
}

func (r *Runner) readLoop(c *clientConn) {
	defer r.wg.Done()
	defer func() {
		if !c.closing.Load() {
			r.metrics.UnexpectedDisconnects.Add(1)
		}
		c.closed.Store(true)
		_ = c.conn.Close()
		r.metrics.ActiveConnections.Add(-1)
		c.signalAuth(errors.New("connection closed before auth"))
	}()

	reader := bufio.NewReaderSize(c.conn, 2048)
	flushInterval := c.flushInterval(r.cfg.SendDeliveryAck)
	for {
		if flushInterval > 0 {
			// 仅在帧边界 Peek(1) 上设读超时，避免在帧中途超时破坏 TCP 帧边界。
			_ = c.conn.SetReadDeadline(time.Now().Add(flushInterval))
			if _, err := reader.Peek(1); err != nil {
				var netErr net.Error
				if errors.As(err, &netErr) && netErr.Timeout() {
					r.flushPendingAcks(c, time.Now().UnixNano())
					continue
				}
				if !c.closing.Load() && !errors.Is(err, io.EOF) && !errors.Is(err, net.ErrClosed) {
					r.metrics.ProtocolErrors.Add(1)
				}
				return
			}
			_ = c.conn.SetReadDeadline(time.Time{})
		}
		frame, err := ReadTCPFrame(reader)
		if err != nil {
			if !c.closing.Load() && !errors.Is(err, io.EOF) && !errors.Is(err, net.ErrClosed) {
				if errors.Is(err, ErrInvalidMagic) || errors.Is(err, ErrInvalidVersion) || errors.Is(err, ErrFrameTooLarge) {
					r.metrics.ProtocolErrors.Add(1)
				}
			}
			return
		}
		r.handleFrame(c, frame)
	}
}

func (r *Runner) handleFrame(c *clientConn, frame TCPFrame) {
	nowNs := time.Now().UnixNano()
	switch frame.MsgType {
	case MsgConnectSuccess:
		return
	case MsgAuthSuccess:
		c.authenticated.Store(true)
		if r.inStormWave.Load() && r.reconnectStats != nil {
			r.reconnectStats.authOk.Add(1)
			if sentNs := c.authSentNs.Load(); sentNs > 0 {
				r.metrics.ReconnectAuthLatency.RecordNs(nowNs - sentNs)
			}
		} else {
			r.metrics.AuthOk.Add(1)
			if sentNs := c.authSentNs.Load(); sentNs > 0 {
				r.metrics.AuthLatency.RecordNs(nowNs - sentNs)
			}
		}
		c.signalAuth(nil)
	case MsgHeartbeatResp:
		r.metrics.HeartbeatsRecv.Add(1)
	case MsgSendMsgResp:
		ack, err := DecodeChatSendAck(frame.Payload)
		if err != nil || ack.ServerMsgID == "" || ack.AcceptedState != ChatSendBrokerAccepted {
			r.metrics.ProtocolErrors.Add(1)
			return
		}
		c.pendingMu.Lock()
		pending, ok := c.pending[frame.RequestID]
		if ok {
			delete(c.pending, frame.RequestID)
			r.pendingCount.Add(-1)
		}
		c.pendingMu.Unlock()
		if !ok || ack.ClientMsgID != pending.clientMsgID {
			r.metrics.ProtocolErrors.Add(1)
			return
		}
		r.ledger.add(ledgerEvent{Device: c.idx, ServerID: ack.ServerMsgID, ClientID: ack.ClientMsgID, Accepted: true})
		r.metrics.BrokerAccepted.Add(1)
		switch c.cohort {
		case cohortDirectSingle:
			r.metrics.MixedSingleAcked.Add(1)
		case cohortDirectMulti:
			r.metrics.MixedMultiAcked.Add(1)
		case cohortNormalGroup:
			r.metrics.MixedNormalGroupAcked.Add(1)
		case cohortSuperGroup:
			r.metrics.MixedSuperGroupAcked.Add(1)
		}
		ackLatencyNs := nowNs - pending.sentNs
		if stage := r.stageFor(pending.sentNs); stage != nil {
			stage.ack.RecordNs(ackLatencyNs)
		}
		r.metrics.BrokerAckLatency.RecordNs(ackLatencyNs)
		r.metrics.RecordIntervalAckNs(ackLatencyNs)
		if r.cfg.HotRatio > 0 {
			if c.isHot {
				r.metrics.HotBrokerAckLatency.RecordNs(ackLatencyNs)
			} else {
				r.metrics.ColdBrokerAckLatency.RecordNs(ackLatencyNs)
			}
		}
	case MsgRecvMsgNotify:
		r.handleRecvMessage(c, frame.Payload, nowNs)
	case MsgDeliveryNotify:
		r.handleDeliveryNotify(c, frame)
	case MsgReadNotify:
		r.handleReadNotify(c, frame)
	case MsgTypingNotify, MsgRevokeNotify:
		return
	case MsgForceLogout:
		r.metrics.ForceLogouts.Add(1)
	case MsgErrorResp:
		errResp, err := DecodeErrorResp(frame.Payload)
		if err != nil {
			r.metrics.ProtocolErrors.Add(1)
			return
		}
		r.metrics.RecordServerError(errResp.Code)
		c.ackMu.Lock()
		if _, ok := c.pendingDelivery[frame.RequestID]; ok {
			delete(c.pendingDelivery, frame.RequestID)
			r.pendingCount.Add(-1)
			r.metrics.DeliveryAckRejected.Add(1)
		}
		if _, ok := c.pendingRead[frame.RequestID]; ok {
			delete(c.pendingRead, frame.RequestID)
			r.pendingCount.Add(-1)
			r.metrics.ReadAckRejected.Add(1)
		}
		c.ackMu.Unlock()
		if !c.authenticated.Load() {
			c.signalAuth(fmt.Errorf("server error %d: %s", errResp.Code, errResp.Message))
		}
	default:
		r.metrics.ProtocolErrors.Add(1)
	}
}

func (r *Runner) handleRecvMessage(c *clientConn, payload []byte, nowNs int64) {
	msg, err := DecodeRecvMessage(payload)
	if err != nil || msg.ServerMsgID == "" || msg.Seq <= 0 {
		r.metrics.ProtocolErrors.Add(1)
		return
	}
	// 超级大群节流水位提示（SEQ_NUDGE=7003）单独统计，不计入写扩散消息、设备送达 ACK 与消息已读。
	if msg.ContentType == ContentTypeSeqNudge {
		c.ackMu.Lock()
		c.nudgesReceived++
		if msg.Seq > c.maxNudgeSeq {
			c.maxNudgeSeq = msg.Seq
		}
		c.ackMu.Unlock()
		r.metrics.NudgesReceived.Add(1)
		return
	}
	// 发件人多端自同步副本单独计数，不计入对端接收与 ACK 回执。
	if msg.SenderID == c.userID {
		r.metrics.ReceivedSelfSync.Add(1)
		if c.cohort == cohortDirectMulti {
			r.ledger.add(ledgerEvent{Device: c.idx, ServerID: msg.ServerMsgID, ClientID: msg.ClientMsgID, Echo: true})
		}
		return
	}
	isGroupMsg := msg.ChatType == ChatTypeGroup || msg.GroupID != ""
	targetField := msg.ReceiverID
	if isGroupMsg {
		targetField = msg.GroupID
	}
	r.ledger.add(ledgerEvent{Device: c.idx, ServerID: msg.ServerMsgID, ClientID: msg.ClientMsgID, Sender: msg.SenderID, Target: targetField})
	r.metrics.ReceivedUnique.Add(1)

	// 从消息体前 8 字节解析纳秒发送时间戳，计算同机 E2E 投递延迟
	var e2eNs int64 = -1
	if len(msg.Content) >= 8 {
		sentNs := int64(binary.BigEndian.Uint64(msg.Content[0:8]))
		if sentNs > 0 && nowNs >= sentNs && (nowNs-sentNs) < int64(10*time.Minute) {
			e2eNs = nowNs - sentNs
			if stage := r.stageFor(sentNs); stage != nil {
				stage.e2e.RecordNs(e2eNs)
			}
			r.metrics.E2EDeliveryLatency.RecordNs(e2eNs)
			r.metrics.RecordIntervalE2ENs(e2eNs)
		}
	}
	switch c.cohort {
	case cohortDirectSingle:
		r.metrics.MixedSingleDelivered.Add(1)
		if e2eNs >= 0 {
			r.metrics.MixedSingleE2ELatency.RecordNs(e2eNs)
		}
	case cohortDirectMulti:
		r.metrics.MixedMultiDelivered.Add(1)
		if e2eNs >= 0 {
			r.metrics.MixedMultiE2ELatency.RecordNs(e2eNs)
		}
	case cohortNormalGroup:
		r.metrics.MixedNormalGroupDeliv.Add(1)
		if e2eNs >= 0 {
			r.metrics.MixedNormalGroupE2E.RecordNs(e2eNs)
		}
	}
	if r.cfg.HotRatio > 0 {
		if c.isHot {
			r.metrics.HotReceivedUnique.Add(1)
			if e2eNs >= 0 {
				r.metrics.HotE2EDeliveryLatency.RecordNs(e2eNs)
			}
		} else {
			r.metrics.ColdReceivedUnique.Add(1)
			if e2eNs >= 0 {
				r.metrics.ColdE2EDeliveryLatency.RecordNs(e2eNs)
			}
		}
	}

	var convID string
	if isGroupMsg {
		convID = GroupConversationID(msg.GroupID)
	} else if msg.ChatType == ChatTypeNotification {
		convID = "n:" + msg.SenderID
	} else {
		convID = PrivateConversationID(c.userID, msg.SenderID)
		if msg.SenderID == "" {
			convID = c.convID
		}
	}
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	progress := c.conversations[convID]
	if progress == nil {
		progress = &conversationProgress{}
		c.conversations[convID] = progress
	}
	if msg.Seq <= progress.maxReceivedSeq {
		r.metrics.ReceivedOutOfOrder.Add(1)
	}
	progress.maxReceivedSeq = max(progress.maxReceivedSeq, msg.Seq)

	// --send-delivery-ack 仅对单聊（s:...）生效；群聊与通知会话绝不生成或发送 CHAT_DELIVERY。
	if r.cfg.SendDeliveryAck && isSingleChatConversation(convID) && !c.inGroup && msg.ChatType != ChatTypeNotification && msg.Seq > progress.maxAckSentSeq {
		if c.deliveryAckInterval <= 0 || progress.lastAckSentNs == 0 ||
			nowNs-progress.lastAckSentNs >= int64(c.deliveryAckInterval) {
			r.sendDeliveryAckLocked(c, convID, progress, nowNs)
		}
	}
	if c.sendReadAck && !isSuperGroupClient(c, r.cfg.Scenario) && progress.maxReceivedSeq > progress.maxReadSentSeq {
		r.maybeSendReadAckLocked(c, convID, progress, nowNs, false)
	}
}

func isSuperGroupClient(c *clientConn, scenario string) bool {
	return scenario == ScenarioSuperGroup || c.cohort == cohortSuperGroup
}

func (r *Runner) maybeSendReadAck(c *clientConn, convID string, progress *conversationProgress, nowNs int64) {
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	r.maybeSendReadAckLocked(c, convID, progress, nowNs, false)
}

func (r *Runner) maybeSendReadAckLocked(c *clientConn, convID string, progress *conversationProgress, nowNs int64, ignoreInterval bool) {
	if c.readRatio <= 0 || progress.maxReceivedSeq <= progress.maxReadSentSeq {
		return
	}
	if !ignoreInterval && c.readAckInterval > 0 && progress.lastReadSentNs != 0 &&
		nowNs-progress.lastReadSentNs < int64(c.readAckInterval) {
		return
	}
	if c.readRatio < 1.0 {
		progress.readBudget += c.readRatio
		if progress.readBudget < 1.0 {
			return
		}
		progress.readBudget -= 1.0
	}
	r.sendReadAckLocked(c, convID, progress, nowNs)
}

func (r *Runner) sendReadAck(c *clientConn, convID string, progress *conversationProgress, nowNs int64) {
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	r.sendReadAckLocked(c, convID, progress, nowNs)
}

func (r *Runner) sendReadAckLocked(c *clientConn, convID string, progress *conversationProgress, nowNs int64) {
	if progress.maxReceivedSeq <= progress.maxReadSentSeq {
		return
	}
	if r.pendingCount.Add(1) > maxPendingRequests {
		r.pendingCount.Add(-1)
		r.metrics.ProtocolErrors.Add(1)
		return
	}
	// 已读回执 ID 固定 16 字节（a + 6B 设备序号 + 9B 递增序列），与发送/送达回执完全隔离。
	c.readSequence++
	reqID := fmt.Sprintf("a%06x%09x", c.idx, c.readSequence)
	body := EncodeReadCommand(convID, progress.maxReceivedSeq, c.deviceID, reqID)
	frame, err := EncodeTCPFrame(MsgReadMsgReq, reqID, time.Now().UnixMilli(), body)
	if err == nil && c.writeFrame(frame, r.cfg.WriteTimeout) == nil {
		c.pendingRead[reqID] = readRequest{convID, progress.maxReceivedSeq}
		progress.maxReadSentSeq = progress.maxReceivedSeq
		progress.lastReadSentNs = nowNs
		r.metrics.ReadAckSent.Add(1)
		switch c.cohort {
		case cohortDirectSingle:
			r.metrics.MixedSingleReadAckSent.Add(1)
		case cohortNormalGroup:
			r.metrics.MixedNormalGroupReadAck.Add(1)
		}
	} else {
		r.pendingCount.Add(-1)
		r.metrics.ProtocolErrors.Add(1)
	}
}

func (r *Runner) sendDeliveryAck(c *clientConn, convID string, progress *conversationProgress, nowNs int64) {
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	r.sendDeliveryAckLocked(c, convID, progress, nowNs)
}

func (r *Runner) sendDeliveryAckLocked(c *clientConn, convID string, progress *conversationProgress, nowNs int64) {
	if !isSingleChatConversation(convID) || c.inGroup || c.cohort == cohortNormalGroup || c.cohort == cohortSuperGroup {
		r.metrics.GroupDeliveryAckAttempted.Add(1)
		return
	}
	if progress.maxReceivedSeq <= progress.maxAckSentSeq {
		return
	}
	if r.pendingCount.Add(1) > maxPendingRequests {
		r.pendingCount.Add(-1)
		r.metrics.ProtocolErrors.Add(1)
		return
	}
	// 回执 ID 固定 16 字节，按连接独立递增。已发范围内且不在途的响应必为重复。
	c.deliverySequence++
	reqID := fmt.Sprintf("d%06x%09x", c.idx, c.deliverySequence)
	body := EncodeDeliveryAck(convID, progress.maxReceivedSeq, c.deviceID, reqID)
	frame, err := EncodeTCPFrame(MsgDeliveryAckReq, reqID, time.Now().UnixMilli(), body)
	if err == nil && c.writeFrame(frame, r.cfg.WriteTimeout) == nil {
		c.pendingDelivery[reqID] = deliveryRequest{convID, progress.maxReceivedSeq}
		progress.maxAckSentSeq = progress.maxReceivedSeq
		progress.lastAckSentNs = nowNs
		r.metrics.DeliveryAckSent.Add(1)
	} else {
		r.pendingCount.Add(-1)
		r.metrics.ProtocolErrors.Add(1)
	}
}

func (r *Runner) flushPendingAcks(c *clientConn, nowNs int64) {
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	r.flushPendingAcksLocked(c, nowNs, false)
}

func (r *Runner) flushAllPendingAcks(nowNs int64, force bool) {
	for _, c := range r.clients {
		if c == nil || c.closed.Load() || !c.authenticated.Load() {
			continue
		}
		c.ackMu.Lock()
		r.flushPendingAcksLocked(c, nowNs, force)
		c.ackMu.Unlock()
	}
}

func (r *Runner) flushPendingAcksLocked(c *clientConn, nowNs int64, force bool) {
	for convID, progress := range c.conversations {
		if r.cfg.SendDeliveryAck && isSingleChatConversation(convID) && !c.inGroup && progress.maxReceivedSeq > progress.maxAckSentSeq {
			r.sendDeliveryAckLocked(c, convID, progress, nowNs)
		}
		if c.sendReadAck && c.readRatio > 0 && !isSuperGroupClient(c, r.cfg.Scenario) && progress.maxReceivedSeq > progress.maxReadSentSeq {
			if force || (c.readAckInterval > 0 && (progress.lastReadSentNs == 0 || nowNs-progress.lastReadSentNs >= int64(c.readAckInterval))) {
				r.maybeSendReadAckLocked(c, convID, progress, nowNs, force)
			}
		}
	}
}

func (r *Runner) handleDeliveryNotify(c *clientConn, frame TCPFrame) {
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	request, ok := c.pendingDelivery[frame.RequestID]
	if !ok {
		if len(frame.RequestID) == 16 && frame.RequestID[0] == 'd' {
			device, err := strconv.ParseUint(frame.RequestID[1:7], 16, 32)
			seq, seqErr := strconv.ParseUint(frame.RequestID[7:], 16, 64)
			if err == nil && seqErr == nil && int(device) == c.idx && seq > 0 && seq <= c.deliverySequence {
				r.metrics.ProtocolErrors.Add(1)
			}
		}
		// 对端的水位通知不属于本设备发出的回执请求。
		return
	}
	delete(c.pendingDelivery, frame.RequestID)
	r.pendingCount.Add(-1)
	notify, err := DecodeDeliveryNotify(frame.Payload)
	if err != nil || notify.ConversationID != request.conversationID ||
		notify.RecipientID != c.userID || notify.DeviceID != c.deviceID ||
		notify.DeliveredSeq < request.seq {
		r.metrics.ProtocolErrors.Add(1)
		return
	}
	progress := c.conversations[request.conversationID]
	progress.maxAckProcessedSeq = max(progress.maxAckProcessedSeq, notify.DeliveredSeq)
	r.metrics.DeliveryAckProcessed.Add(1)
}

func (r *Runner) handleReadNotify(c *clientConn, frame TCPFrame) {
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	request, ok := c.pendingRead[frame.RequestID]
	if !ok {
		if len(frame.RequestID) == 16 && frame.RequestID[0] == 'a' {
			device, err := strconv.ParseUint(frame.RequestID[1:7], 16, 32)
			seq, seqErr := strconv.ParseUint(frame.RequestID[7:], 16, 64)
			if err == nil && seqErr == nil && int(device) == c.idx && seq > 0 && seq <= c.readSequence {
				r.metrics.ProtocolErrors.Add(1)
			}
		}
		// 其他设备或对端触发的已读通知不属于本连接在途已读回执。
		return
	}
	delete(c.pendingRead, frame.RequestID)
	r.pendingCount.Add(-1)
	notify, err := DecodeReadNotify(frame.Payload)
	if err != nil || notify.ConversationID != request.conversationID ||
		notify.ReaderID != c.userID || notify.ReadSeq < request.seq {
		r.metrics.ProtocolErrors.Add(1)
		return
	}
	if progress := c.conversations[request.conversationID]; progress != nil {
		progress.maxReadProcessedSeq = max(progress.maxReadProcessedSeq, notify.ReadSeq)
	}
	r.metrics.ReadAckProcessed.Add(1)
}

func (r *Runner) heartbeatWorker(ctx context.Context, shard, totalShards int) {
	ticker := time.NewTicker(200 * time.Millisecond)
	defer ticker.Stop()
	hbNs := int64(r.cfg.Heartbeat)

	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			nowNs := now.UnixNano()
			nowMs := now.UnixMilli()
			for i := shard; i < len(r.clients); i += totalShards {
				c := r.clients[i]
				if !c.authenticated.Load() || c.closed.Load() {
					continue
				}
				due := c.nextHeartbeatNs.Load()
				if due == 0 || nowNs < due {
					continue
				}
				c.nextHeartbeatNs.Store(nowNs + hbNs)
				frame, err := EncodeTCPFrame(MsgHeartbeatReq, r.nextRequestID(), nowMs, nil)
				if err == nil && c.writeFrame(frame, r.cfg.WriteTimeout) == nil {
					r.metrics.HeartbeatsSent.Add(1)
				}
			}
		}
	}
}

func (r *Runner) runSendStage(ctx context.Context, ratePerSec int, duration time.Duration) {
	if duration <= 0 {
		return
	}
	if ratePerSec <= 0 {
		select {
		case <-time.After(duration):
		case <-ctx.Done():
		}
		return
	}
	if r.cfg.Scenario == ScenarioMixed {
		r.runMixedSendStage(ctx, ratePerSec, duration)
		return
	}

	// 收集当前可发送候选连接：单聊要求双方均已认证；群聊要求成员本身已认证。
	ready := make([]*clientConn, 0, len(r.clients))
	hotReady := make([]*clientConn, 0, r.cfg.HotPairs*2)
	coldReady := make([]*clientConn, 0, len(r.clients))
	for _, c := range r.clients {
		if !c.authenticated.Load() || c.closed.Load() {
			continue
		}
		if r.cfg.Scenario == ScenarioNormalGroup || r.cfg.Scenario == ScenarioSuperGroup {
			if c.inGroup {
				ready = append(ready, c)
			}
			continue
		}
		peer := r.clients[c.idx^1]
		if peer.authenticated.Load() && !peer.closed.Load() {
			ready = append(ready, c)
			if r.cfg.HotRatio > 0 {
				if c.isHot {
					hotReady = append(hotReady, c)
				} else {
					coldReady = append(coldReady, c)
				}
			}
		}
	}
	if len(ready) == 0 {
		select {
		case <-time.After(duration):
		case <-ctx.Done():
		}
		return
	}

	// 使用 10ms 节奏桶发送，兼顾精度与低 CPU 唤醒开销
	const tickInterval = 10 * time.Millisecond
	stageCtx, cancel := context.WithTimeout(ctx, duration)
	defer cancel()

	// 并发发送工作池，避免单个慢写阻塞全局发送节奏
	sendWorkers := 16
	sendCh := make(chan *clientConn, 1024)
	var sendWg sync.WaitGroup
	for w := 0; w < sendWorkers; w++ {
		sendWg.Add(1)
		go func() {
			defer sendWg.Done()
			payloadBuf := make([]byte, r.cfg.PayloadBytes)
			for i := 8; i < len(payloadBuf); i++ {
				payloadBuf[i] = 'a' + byte(i%26)
			}
			for c := range sendCh {
				r.sendOneMessage(c, payloadBuf)
			}
		}()
	}

	ticker := time.NewTicker(tickInterval)
	defer ticker.Stop()

	var accumulator float64
	var hotAccumulator float64
	perTick := float64(ratePerSec) * tickInterval.Seconds()
	cursor := 0
	hotCursor := 0
	coldCursor := 0
	useHotSplit := r.cfg.Scenario == ScenarioDirect && r.cfg.HotRatio > 0 && len(hotReady) > 0 && len(coldReady) > 0

	for {
		select {
		case <-stageCtx.Done():
			close(sendCh)
			sendWg.Wait()
			return
		case <-ticker.C:
			accumulator += perTick
			toSend := int(accumulator)
			accumulator -= float64(toSend)
			for i := 0; i < toSend; i++ {
				var c *clientConn
				if useHotSplit {
					hotAccumulator += r.cfg.HotRatio
					if hotAccumulator >= 1.0 {
						hotAccumulator -= 1.0
						c = hotReady[hotCursor%len(hotReady)]
						hotCursor++
					} else {
						c = coldReady[coldCursor%len(coldReady)]
						coldCursor++
					}
				} else {
					c = ready[cursor%len(ready)]
					cursor++
				}
				select {
				case sendCh <- c:
				default:
					// 发送池打满时同步退避或跳过，记录发送失败
					r.metrics.ChatSendFailed.Add(1)
				}
			}
		}
	}
}

func (r *Runner) runMixedSendStage(ctx context.Context, ratePerSec int, duration time.Duration) {
	p := r.mixedPlan
	singleReady := make([]*clientConn, 0, p.singleConns)
	multiReady := make([]*clientConn, 0, p.multiConns)
	normalReady := make([]*clientConn, 0, p.normalConns)
	superReady := make([]*clientConn, 0, p.superConns)

	for _, c := range r.clients {
		if !c.authenticated.Load() || c.closed.Load() {
			continue
		}
		switch c.cohort {
		case cohortDirectSingle:
			peer := r.clients[c.peerIdx]
			if peer.authenticated.Load() && !peer.closed.Load() {
				singleReady = append(singleReady, c)
			}
		case cohortDirectMulti:
			allPeersReady := len(c.peerConns) > 0
			for _, pidx := range c.peerConns {
				peer := r.clients[pidx]
				if !peer.authenticated.Load() || peer.closed.Load() {
					allPeersReady = false
					break
				}
			}
			if allPeersReady {
				multiReady = append(multiReady, c)
			}
		case cohortNormalGroup:
			normalReady = append(normalReady, c)
		case cohortSuperGroup:
			superReady = append(superReady, c)
		}
	}

	if len(singleReady) == 0 && len(multiReady) == 0 && len(normalReady) == 0 && len(superReady) == 0 {
		select {
		case <-time.After(duration):
		case <-ctx.Done():
		}
		return
	}

	singleRate, multiRate, normalRate, superRate := r.computeMixedStageRates(ratePerSec)
	fmt.Printf("[mixed-stage] rates(single=%d/s multi=%d/s normalGroup=%d/s superGroup=%d/s) ready(single=%d multi=%d normal=%d super=%d)\n",
		singleRate, multiRate, normalRate, superRate, len(singleReady), len(multiReady), len(normalReady), len(superReady))

	const tickInterval = 10 * time.Millisecond
	stageCtx, cancel := context.WithTimeout(ctx, duration)
	defer cancel()

	sendWorkers := 16
	sendCh := make(chan *clientConn, 1024)
	var sendWg sync.WaitGroup
	for w := 0; w < sendWorkers; w++ {
		sendWg.Add(1)
		go func() {
			defer sendWg.Done()
			payloadBuf := make([]byte, r.cfg.PayloadBytes)
			for i := 8; i < len(payloadBuf); i++ {
				payloadBuf[i] = 'a' + byte(i%26)
			}
			for c := range sendCh {
				r.sendOneMessage(c, payloadBuf)
			}
		}()
	}

	type cohortBucket struct {
		ready   []*clientConn
		perTick float64
		acc     float64
		cursor  int
	}
	buckets := []*cohortBucket{
		{ready: singleReady, perTick: float64(singleRate) * tickInterval.Seconds()},
		{ready: multiReady, perTick: float64(multiRate) * tickInterval.Seconds()},
		{ready: normalReady, perTick: float64(normalRate) * tickInterval.Seconds()},
		{ready: superReady, perTick: float64(superRate) * tickInterval.Seconds()},
	}

	ticker := time.NewTicker(tickInterval)
	defer ticker.Stop()

	for {
		select {
		case <-stageCtx.Done():
			close(sendCh)
			sendWg.Wait()
			return
		case <-ticker.C:
			for _, b := range buckets {
				if len(b.ready) == 0 || b.perTick <= 0 {
					continue
				}
				b.acc += b.perTick
				toSend := int(b.acc)
				b.acc -= float64(toSend)
				for i := 0; i < toSend; i++ {
					c := b.ready[b.cursor%len(b.ready)]
					b.cursor++
					select {
					case sendCh <- c:
					default:
						r.metrics.ChatSendFailed.Add(1)
					}
				}
			}
		}
	}
}

func (r *Runner) sendOneMessage(c *clientConn, template []byte) {
	if !c.authenticated.Load() || c.closed.Load() {
		return
	}
	seq, reqID := r.nextSeqAndRequestID()
	clientMsgID := fmt.Sprintf("perf-%s-%d", r.cfg.RunID, seq)

	now := time.Now()
	nowNs := now.UnixNano()
	nowMs := now.UnixMilli()

	content := make([]byte, len(template))
	copy(content, template)
	binary.BigEndian.PutUint64(content[0:8], uint64(nowNs))

	var body []byte
	if c.groupID != "" {
		body = EncodeGroupChatMessage(clientMsgID, c.groupID, content, nowMs)
	} else {
		body = EncodeSingleChatMessage(clientMsgID, c.peerID, content, nowMs)
	}
	frame, err := EncodeTCPFrame(MsgSendMsgReq, reqID, nowMs, body)
	if err != nil {
		r.metrics.ChatSendFailed.Add(1)
		return
	}

	c.pendingMu.Lock()
	if r.pendingCount.Add(1) > maxPendingRequests {
		r.pendingCount.Add(-1)
		c.pendingMu.Unlock()
		r.metrics.ChatSendFailed.Add(1)
		return
	}
	c.pending[reqID] = pendingSend{clientMsgID, nowNs}
	c.pendingMu.Unlock()

	if err := c.writeFrame(frame, r.cfg.WriteTimeout); err != nil {
		c.pendingMu.Lock()
		if _, ok := c.pending[reqID]; ok {
			delete(c.pending, reqID)
			r.pendingCount.Add(-1)
		}
		c.pendingMu.Unlock()
		r.metrics.ChatSendFailed.Add(1)
		return
	}
	r.metrics.ChatSent.Add(1)
	switch c.cohort {
	case cohortDirectSingle:
		r.metrics.MixedSingleSent.Add(1)
	case cohortDirectMulti:
		r.metrics.MixedMultiSent.Add(1)
	case cohortNormalGroup:
		r.metrics.MixedNormalGroupSent.Add(1)
	case cohortSuperGroup:
		r.metrics.MixedSuperGroupSent.Add(1)
	}
	if r.cfg.HotRatio > 0 {
		if c.isHot {
			r.metrics.HotChatSent.Add(1)
		} else {
			r.metrics.ColdChatSent.Add(1)
		}
	}
}

func (r *Runner) runSuperGroupPullVerification(
	ctx context.Context,
	groupID string,
	members []*clientConn,
	expectedMinMaxSeq int64,
) *superGroupPullOutcome {
	sampleIndices := selectSuperGroupSampleIndices(len(members), r.cfg.SuperGroupPullSample)
	outcome := &superGroupPullOutcome{sampled: len(sampleIndices)}
	convID := GroupConversationID(groupID)
	fmt.Printf("[super-group-pull] groupId=%s sampling %d members (including tail idx=%d) expectedMaxSeq>=%d...\n",
		groupID, len(sampleIndices), len(members)-1, expectedMinMaxSeq)
	for _, idx := range sampleIndices {
		c := members[idx]
		_, pulled, maxPulledSeq, elapsed, err := r.groupAPI.VerifySuperGroupPull(ctx, c.token, convID, expectedMinMaxSeq, 200)
		r.metrics.SuperGroupPullLatency.RecordNs(elapsed.Nanoseconds())
		if err != nil {
			outcome.errors = append(outcome.errors, fmt.Sprintf("member[%d](%s): %v", idx, c.userID, err))
			continue
		}
		outcome.converged++
		if pulled > 0 && maxPulledSeq > 0 {
			r.onSuperGroupMessagesVisible(c, convID, maxPulledSeq, time.Now().UnixNano())
		}
	}
	return outcome
}

// onSuperGroupMessagesVisible 仅在超级群授权补拉成功且消息实际可见后记录可见水位并按需上报 CHAT_READ。
func (r *Runner) onSuperGroupMessagesVisible(c *clientConn, convID string, visibleSeq int64, nowNs int64) {
	if c == nil || visibleSeq <= 0 {
		return
	}
	c.ackMu.Lock()
	defer c.ackMu.Unlock()
	progress := c.conversations[convID]
	if progress == nil {
		progress = &conversationProgress{}
		c.conversations[convID] = progress
	}
	progress.maxReceivedSeq = max(progress.maxReceivedSeq, visibleSeq)
	if r.cfg.SendReadAck && r.cfg.Scenario == ScenarioSuperGroup && !c.closed.Load() && c.authenticated.Load() {
		r.sendReadAckLocked(c, convID, progress, nowNs)
	}
}

func (r *Runner) waitPendingReadAcks(ctx context.Context, maxWait time.Duration) {
	deadline := time.Now().Add(maxWait)
	for time.Now().Before(deadline) {
		var pending int
		for _, c := range r.clients {
			if c == nil {
				continue
			}
			c.ackMu.Lock()
			pending += len(c.pendingRead)
			c.ackMu.Unlock()
		}
		if pending == 0 {
			return
		}
		select {
		case <-time.After(20 * time.Millisecond):
		case <-ctx.Done():
			return
		}
	}
}

func (r *Runner) expectedDeliveriesForAccepted(accepted int64) int64 {
	if r.cfg.Scenario == ScenarioNormalGroup {
		return accepted * int64(r.cfg.GroupSize-1)
	}
	if r.cfg.Scenario == ScenarioSuperGroup || r.cfg.Scenario == ScenarioReconnectStorm {
		return 0
	}
	if r.cfg.Scenario == ScenarioMixed {
		p := r.mixedPlan
		var normalFactor int64
		if p.normalConns > 1 {
			normalFactor = int64(p.normalConns - 1)
		}
		return r.metrics.MixedSingleAcked.Load() +
			r.metrics.MixedMultiAcked.Load()*2 +
			r.metrics.MixedNormalGroupAcked.Load()*normalFactor
	}
	return accepted
}

func (r *Runner) captureStopSendSnapshot(sendStart time.Time) *SendStopSnapshot {
	accepted := r.metrics.BrokerAccepted.Load()
	expected := r.expectedDeliveriesForAccepted(accepted)
	received := r.metrics.ReceivedUnique.Load()
	return &SendStopSnapshot{
		ElapsedSec:         round2(time.Since(sendStart).Seconds()),
		ChatSent:           r.metrics.ChatSent.Load(),
		BrokerAccepted:     accepted,
		ExpectedDeliveries: expected,
		ReceivedUnique:     received,
		PendingDeliveries:  max(0, expected-received),
		ReadAckSent:        r.metrics.ReadAckSent.Load(),
		ReadAckProcessed:   r.metrics.ReadAckProcessed.Load(),
	}
}

func selectSuperGroupSampleIndices(groupSize, maxSamples int) []int {
	if groupSize <= 0 || maxSamples <= 0 {
		return nil
	}
	if maxSamples >= groupSize {
		out := make([]int, groupSize)
		for i := range out {
			out[i] = i
		}
		return out
	}
	seen := make(map[int]struct{}, maxSamples)
	out := make([]int, 0, maxSamples)
	add := func(idx int) {
		if idx < 0 || idx >= groupSize {
			return
		}
		if _, ok := seen[idx]; ok {
			return
		}
		seen[idx] = struct{}{}
		out = append(out, idx)
	}
	// 始终覆盖首位、尾位与中位成员，其余均匀采样。
	add(0)
	add(groupSize - 1)
	add(groupSize / 2)
	if len(out) < maxSamples {
		step := float64(groupSize-1) / float64(maxSamples-1)
		for i := 0; i < maxSamples && len(out) < maxSamples; i++ {
			add(int(math.Round(float64(i) * step)))
		}
	}
	return out
}

type intervalSamplerState struct {
	sendStart     time.Time
	lastTick      time.Time
	index         int
	prevSent      int64
	prevAcked     int64
	prevDelivered int64
}

func (r *Runner) captureIntervalSnapshot(st *intervalSamplerState, now time.Time) IntervalSnapshot {
	st.index++
	elapsedSec := now.Sub(st.sendStart).Seconds()
	if elapsedSec < 0 {
		elapsedSec = 0
	}
	windowSec := now.Sub(st.lastTick).Seconds()
	if windowSec < 0 {
		windowSec = 0
	}

	sent := r.metrics.ChatSent.Load()
	acked := r.metrics.BrokerAccepted.Load()
	delivered := r.metrics.ReceivedUnique.Load()
	sentDelta := sent - st.prevSent
	ackedDelta := acked - st.prevAcked
	deliveredDelta := delivered - st.prevDelivered
	var sendRate float64
	if windowSec > 0 {
		sendRate = round2(float64(sentDelta) / windowSec)
	}

	ackSnap, e2eSnap := r.metrics.SwapIntervalHistograms()
	var mem runtime.MemStats
	runtime.ReadMemStats(&mem)

	st.lastTick = now
	st.prevSent = sent
	st.prevAcked = acked
	st.prevDelivered = delivered

	return IntervalSnapshot{
		Index:          st.index,
		ElapsedSec:     round2(elapsedSec),
		WindowSec:      round2(windowSec),
		Sent:           sent,
		SentDelta:      sentDelta,
		Acked:          acked,
		AckedDelta:     ackedDelta,
		Delivered:      delivered,
		DeliveredDelta: deliveredDelta,
		SendRatePerSec: sendRate,
		AckP50Ms:       ackSnap.P50Ms,
		AckP99Ms:       ackSnap.P99Ms,
		E2EP50Ms:       e2eSnap.P50Ms,
		E2EP99Ms:       e2eSnap.P99Ms,
		SendErrors:     r.metrics.ChatSendFailed.Load() + r.metrics.ProtocolErrors.Load() + r.metrics.ServerErrors.Load(),
		Disconnects:    r.metrics.UnexpectedDisconnects.Load(),
		ActiveConns:    r.metrics.ActiveConnections.Load(),
		Goroutines:     runtime.NumGoroutine(),
		HeapAllocMB:    round2(float64(mem.HeapAlloc) / (1024 * 1024)),
	}
}

func (r *Runner) runIntervalSampler(ctx context.Context, sendStart time.Time) {
	st := &intervalSamplerState{
		sendStart:     sendStart,
		lastTick:      sendStart,
		prevSent:      r.metrics.ChatSent.Load(),
		prevAcked:     r.metrics.BrokerAccepted.Load(),
		prevDelivered: r.metrics.ReceivedUnique.Load(),
	}
	ticker := time.NewTicker(r.cfg.ProgressInterval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			snap := r.captureIntervalSnapshot(st, now)
			r.intervalsMu.Lock()
			r.intervals = append(r.intervals, snap)
			r.intervalsMu.Unlock()
			fmt.Printf("[interval #%d t=%.0fs] sent=%d(+%d %.0f/s) ack=%d(+%d) deliv=%d(+%d) winP99(ack=%.1fms e2e=%.1fms) err=%d disc=%d active=%d goroutines=%d heap=%.1fMB\n",
				snap.Index, snap.ElapsedSec, snap.Sent, snap.SentDelta, snap.SendRatePerSec,
				snap.Acked, snap.AckedDelta, snap.Delivered, snap.DeliveredDelta,
				snap.AckP99Ms, snap.E2EP99Ms, snap.SendErrors, snap.Disconnects,
				snap.ActiveConns, snap.Goroutines, snap.HeapAllocMB)
		}
	}
}

func (r *Runner) reportProgressLoop(ctx context.Context) {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	var prevSent, prevAck, prevRecv int64
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			sent := r.metrics.ChatSent.Load()
			ack := r.metrics.BrokerAccepted.Load()
			recv := r.metrics.ReceivedUnique.Load()
			ackSnap := r.metrics.BrokerAckLatency.Snapshot()
			e2eSnap := r.metrics.E2EDeliveryLatency.Snapshot()
			fmt.Printf("[progress] active=%d authOk=%d fail(conn=%d auth=%d disc=%d) rate(send=%.0f/s ack=%.0f/s recv=%.0f/s) p99(ack=%.1fms e2e=%.1fms) err(proto=%d srv=%d dup=%d)\n",
				r.metrics.ActiveConnections.Load(),
				r.metrics.AuthOk.Load(),
				r.metrics.ConnectFailed.Load(),
				r.metrics.AuthFailed.Load(),
				r.metrics.UnexpectedDisconnects.Load(),
				float64(sent-prevSent)/5.0,
				float64(ack-prevAck)/5.0,
				float64(recv-prevRecv)/5.0,
				ackSnap.P99Ms,
				e2eSnap.P99Ms,
				r.metrics.ProtocolErrors.Load(),
				r.metrics.ServerErrors.Load(),
				r.metrics.ReceivedDuplicate.Load(),
			)
			prevSent, prevAck, prevRecv = sent, ack, recv
		}
	}
}

func (r *Runner) buildSummary(startedAt, endedAt time.Time, stages []StageReport) RunSummary {
	attempted := r.metrics.ConnectAttempted.Load()
	connected := r.metrics.Connected.Load()
	authOk := r.metrics.AuthOk.Load()
	sent := r.metrics.ChatSent.Load()
	accepted := r.metrics.BrokerAccepted.Load()
	received := r.metrics.ReceivedUnique.Load()
	var deliveryAckPending int64
	var readAckPending int64
	for _, c := range r.clients {
		c.ackMu.Lock()
		deliveryAckPending += int64(len(c.pendingDelivery))
		readAckPending += int64(len(c.pendingRead))
		c.ackMu.Unlock()
	}
	dups := r.metrics.ReceivedDuplicate.Load()
	protoErrs := r.metrics.ProtocolErrors.Load()
	unexpDisc := r.metrics.UnexpectedDisconnects.Load()

	ratio := func(num, den int64) float64 {
		if den == 0 {
			return 0
		}
		return math.Round(float64(num)/float64(den)*100000) / 100000
	}

	expectedDeliveries := r.expectedDeliveriesForAccepted(accepted)

	r.intervalsMu.Lock()
	var intervalsCopy []IntervalSnapshot
	if len(r.intervals) > 0 {
		intervalsCopy = append([]IntervalSnapshot(nil), r.intervals...)
	}
	r.intervalsMu.Unlock()

	s := RunSummary{
		RunID:                     r.cfg.RunID,
		ModeLabel:                 r.cfg.ModeLabel,
		Scenario:                  r.cfg.Scenario,
		StartedAt:                 startedAt.Format(time.RFC3339),
		EndedAt:                   endedAt.Format(time.RFC3339),
		DurationSeconds:           round2(endedAt.Sub(startedAt).Seconds()),
		TargetConnections:         r.cfg.Connections,
		TargetRatePerSec:          r.cfg.RatePerSec,
		Addrs:                     r.cfg.Addrs,
		ClientMsgIDPrefix:         fmt.Sprintf("perf-%s-", r.cfg.RunID),
		ConnectAttempted:          attempted,
		Connected:                 connected,
		ConnectFailed:             r.metrics.ConnectFailed.Load(),
		AuthOk:                    authOk,
		AuthFailed:                r.metrics.AuthFailed.Load(),
		UnexpectedDisconnects:     unexpDisc,
		HeartbeatsSent:            r.metrics.HeartbeatsSent.Load(),
		HeartbeatsRecv:            r.metrics.HeartbeatsRecv.Load(),
		ChatSent:                  sent,
		ChatSendFailed:            r.metrics.ChatSendFailed.Load(),
		BrokerAccepted:            accepted,
		ExpectedDeliveries:        expectedDeliveries,
		ReceivedUnique:            received,
		ReceivedSelfSync:          r.metrics.ReceivedSelfSync.Load(),
		ReceivedDuplicate:         dups,
		ReceivedOutOfOrder:        r.metrics.ReceivedOutOfOrder.Load(),
		DeliveryAckSent:           r.metrics.DeliveryAckSent.Load(),
		DeliveryAckProcessed:      r.metrics.DeliveryAckProcessed.Load(),
		DeliveryAckRejected:       r.metrics.DeliveryAckRejected.Load(),
		DeliveryAckPending:        deliveryAckPending,
		GroupDeliveryAckAttempted: r.metrics.GroupDeliveryAckAttempted.Load(),
		ReadAckSent:               r.metrics.ReadAckSent.Load(),
		ReadAckProcessed:          r.metrics.ReadAckProcessed.Load(),
		ReadAckRejected:           r.metrics.ReadAckRejected.Load(),
		ReadAckPending:            readAckPending,
		ProtocolErrors:            protoErrs,
		ServerErrors:              r.metrics.ServerErrors.Load(),
		ForceLogouts:              r.metrics.ForceLogouts.Load(),
		ServerErrorCodes:          r.metrics.ServerErrorCodes(),
		ConnectSuccessRate:        ratio(connected, attempted),
		AuthSuccessRate:           ratio(authOk, int64(r.cfg.Connections)),
		BrokerAcceptRate:          ratio(accepted, sent),
		DeliveryReceiveRate:       ratio(received, expectedDeliveries),
		DrainDurationSeconds:      round2(r.drainSec),
		AuthLatency:               r.metrics.AuthLatency.Snapshot(),
		BrokerAckLatency:          r.metrics.BrokerAckLatency.Snapshot(),
		E2EDeliveryLatency:        r.metrics.E2EDeliveryLatency.Snapshot(),
		StopSend:                  r.stopSend,
		Stages:                    stages,
		Intervals:                 intervalsCopy,
	}

	if r.cfg.Scenario == ScenarioDirect && r.cfg.HotRatio > 0 {
		s.Hotspot = &HotspotReport{
			HotRatio:       r.cfg.HotRatio,
			HotPairs:       r.cfg.HotPairs,
			HotSent:        r.metrics.HotChatSent.Load(),
			ColdSent:       r.metrics.ColdChatSent.Load(),
			HotReceived:    r.metrics.HotReceivedUnique.Load(),
			ColdReceived:   r.metrics.ColdReceivedUnique.Load(),
			HotAckLatency:  r.metrics.HotBrokerAckLatency.Snapshot(),
			ColdAckLatency: r.metrics.ColdBrokerAckLatency.Snapshot(),
			HotE2ELatency:  r.metrics.HotE2EDeliveryLatency.Snapshot(),
			ColdE2ELatency: r.metrics.ColdE2EDeliveryLatency.Snapshot(),
		}
	}

	result, ledgerErr := r.reconcile()
	s.ReceivedMissing = max(0, expectedDeliveries-result.matched)
	s.ReceivedUnexpected = result.unexpected
	s.ProtocolErrors += result.invalid
	s.ReceivedDuplicate += result.duplicates
	s.ReceivedUnique -= result.duplicates
	s.DeliveryReceiveRate = ratio(s.ReceivedUnique, expectedDeliveries)
	var normalGroupActiveReaders int
	var normalGroupMatchedReaders int
	var normalGroupAnyVisible bool
	switch r.cfg.Scenario {
	case ScenarioNormalGroup:
		var effectiveRate float64
		if r.activeSendSec > 0 {
			effectiveRate = round2(float64(s.ReceivedUnique) / r.activeSendSec)
		}
		var visMin, visMax, sentMin, sentMax, procMin, procMax int64
		for i := 0; i < r.cfg.GroupSize; i++ {
			c := r.clients[i]
			if !c.groupReadActive {
				continue
			}
			normalGroupActiveReaders++
			var visSeq, sentSeq, procSeq int64
			c.ackMu.Lock()
			if prog := c.conversations[c.convID]; prog != nil {
				visSeq = prog.maxReceivedSeq
				sentSeq = prog.maxReadSentSeq
				procSeq = prog.maxReadProcessedSeq
			}
			c.ackMu.Unlock()
			if visSeq > 0 {
				normalGroupAnyVisible = true
			}
			if normalGroupActiveReaders == 1 {
				visMin, visMax = visSeq, visSeq
				sentMin, sentMax = sentSeq, sentSeq
				procMin, procMax = procSeq, procSeq
			} else {
				visMin, visMax = min(visMin, visSeq), max(visMax, visSeq)
				sentMin, sentMax = min(sentMin, sentSeq), max(sentMax, sentSeq)
				procMin, procMax = min(procMin, procSeq), max(procMax, procSeq)
			}
			if sentSeq >= visSeq && procSeq >= visSeq {
				normalGroupMatchedReaders++
			}
		}
		s.GroupReadActiveReaders = normalGroupActiveReaders
		var readIntervalStr string
		if r.cfg.SendReadAck && normalGroupActiveReaders > 0 {
			readIntervalStr = r.cfg.GroupReadAckInterval.String()
		}
		s.Group = &GroupReport{
			GroupID:                     r.cfg.GroupID,
			GroupType:                   "NORMAL_GROUP",
			GroupSize:                   r.cfg.GroupSize,
			FanoutFactor:                r.cfg.GroupSize - 1,
			ExpectedDeliveries:          expectedDeliveries,
			EffectiveDeliveryRatePerSec: effectiveRate,
			GroupReadRatio:              r.cfg.GroupReadRatio,
			GroupReadAckInterval:        readIntervalStr,
			GroupReadActiveReaders:      normalGroupActiveReaders,
			ReadAckMatchedReaders:       normalGroupMatchedReaders,
			ReadVisibleMinSeq:           visMin,
			ReadVisibleMaxSeq:           visMax,
			ReadSentMinSeq:              sentMin,
			ReadSentMaxSeq:              sentMax,
			ReadProcessedMinSeq:         procMin,
			ReadProcessedMaxSeq:         procMax,
		}
	case ScenarioSuperGroup:
		var distinctNudged int
		var maxNudgeSeq int64
		var maxVisibleSeq int64
		for i := 0; i < r.cfg.GroupSize; i++ {
			member := r.clients[i]
			member.ackMu.Lock()
			if member.nudgesReceived > 0 {
				distinctNudged++
			}
			if member.maxNudgeSeq > maxNudgeSeq {
				maxNudgeSeq = member.maxNudgeSeq
			}
			if prog := member.conversations[member.convID]; prog != nil && prog.maxReceivedSeq > maxVisibleSeq {
				maxVisibleSeq = prog.maxReceivedSeq
			}
			member.ackMu.Unlock()
		}
		sg := &SuperGroupReport{
			GroupID:                 r.cfg.GroupID,
			GroupSize:               r.cfg.GroupSize,
			NudgesReceived:          r.metrics.NudgesReceived.Load(),
			NudgeDistinctRecipients: distinctNudged,
			NudgeCoverageRate:       ratio(int64(distinctNudged), int64(r.cfg.GroupSize)),
			NudgeMaxSeqObserved:     maxNudgeSeq,
			PullLatency:             r.metrics.SuperGroupPullLatency.Snapshot(),
			ReadAcksSent:            s.ReadAckSent,
			ReadAckProcessed:        s.ReadAckProcessed,
			ReadAckRejected:         s.ReadAckRejected,
			ReadVisibleMaxSeq:       maxVisibleSeq,
		}
		if r.superPull != nil {
			sg.PullSampledClients = r.superPull.sampled
			sg.PullConvergedClients = r.superPull.converged
			sg.PullErrors = r.superPull.errors
		}
		s.SuperGroup = sg
	case ScenarioReconnectStorm:
		if r.reconnectStats != nil {
			targetReconn := int64(r.cfg.Connections) * int64(r.cfg.ReconnectRounds)
			authOkReconn := r.reconnectStats.authOk.Load()
			var effRate float64
			if r.reconnectStats.totalStormSec > 0 {
				effRate = round2(float64(authOkReconn) / r.reconnectStats.totalStormSec)
			}
			s.ReconnectStorm = &ReconnectStormReport{
				StormConnections:             r.cfg.Connections,
				StormRounds:                  r.cfg.ReconnectRounds,
				StormRamp:                    r.cfg.ReconnectStormRamp.String(),
				TotalStormSeconds:            round2(r.reconnectStats.totalStormSec),
				EffectiveReconnectRatePerSec: effRate,
				ReconnectConnected:           r.reconnectStats.connected.Load(),
				ReconnectConnectFailed:       r.reconnectStats.connectFailed.Load(),
				ReconnectAuthOk:              authOkReconn,
				ReconnectAuthFailed:          r.reconnectStats.authFailed.Load(),
				ReconnectAuthSuccessRate:     ratio(authOkReconn, targetReconn),
				ReconnectAuthLatency:         r.metrics.ReconnectAuthLatency.Snapshot(),
				HttpSyncAttempted:            r.reconnectStats.httpAttempted.Load(),
				HttpSyncOk:                   r.reconnectStats.httpOk.Load(),
				HttpSyncFailed:               r.reconnectStats.httpFailed.Load(),
				HttpSyncRateLimited:          r.reconnectStats.httpRateLimited.Load(),
				HttpSyncLatency:              r.metrics.HttpSyncLatency.Snapshot(),
			}
		}
	case ScenarioMixed:
		p := r.mixedPlan
		// 超级群 Nudge 覆盖与读扩散校验（成员不应收到写扩散消息体）
		var superNudges int64
		var superMembersNudged int
		for i := p.superStart; i < p.superStart+p.superConns; i++ {
			member := r.clients[i]
			superNudges += member.nudgesReceived
			if member.nudgesReceived > 0 {
				superMembersNudged++
			}
		}

		singleE2E := r.metrics.MixedSingleE2ELatency.Snapshot()
		multiE2E := r.metrics.MixedMultiE2ELatency.Snapshot()
		normalE2E := r.metrics.MixedNormalGroupE2E.Snapshot()
		var normalFactor int64
		if p.normalConns > 1 {
			normalFactor = int64(p.normalConns - 1)
		}
		sgReport := MixedSuperGroupReport{
			GroupID:       r.mixedSuperGroupID,
			Members:       p.superConns,
			Sent:          r.metrics.MixedSuperGroupSent.Load(),
			Acked:         r.metrics.MixedSuperGroupAcked.Load(),
			NudgeReceived: superNudges,
			MembersNudged: superMembersNudged,
			PullLatency:   r.metrics.SuperGroupPullLatency.Snapshot(),
		}
		if r.superPull != nil {
			sgReport.PullSampleOK = r.superPull.converged
			sgReport.PullSampleTotal = r.superPull.sampled
			sgReport.PullErrors = r.superPull.errors
		}
		s.Mixed = &MixedReport{
			DirectSingleDevice: MixedDirectSingleReport{
				Connections:  p.singleConns,
				Sent:         r.metrics.MixedSingleSent.Load(),
				Acked:        r.metrics.MixedSingleAcked.Load(),
				Delivered:    r.metrics.MixedSingleDelivered.Load(),
				ReadAcksSent: r.metrics.MixedSingleReadAckSent.Load(),
				E2EP50Ms:     singleE2E.P50Ms,
				E2EP99Ms:     singleE2E.P99Ms,
			},
			DirectMultiDevice: MixedDirectMultiReport{
				Users:                    p.multiConns / 2,
				Connections:              p.multiConns,
				PlatformIDs:              []int{r.mixedPlatforms[0], r.mixedPlatforms[1]},
				Sent:                     r.metrics.MixedMultiSent.Load(),
				Acked:                    r.metrics.MixedMultiAcked.Load(),
				RecipientDevicesExpected: r.metrics.MixedMultiAcked.Load() * 2,
				RecipientDevicesReceived: r.metrics.MixedMultiDelivered.Load(),
				SelfEchoReceived:         result.otherEcho,
				E2EP50Ms:                 multiE2E.P50Ms,
				E2EP99Ms:                 multiE2E.P99Ms,
			},
			NormalGroup: MixedNormalGroupReport{
				GroupID:            r.mixedNormalGroupID,
				Members:            p.normalConns,
				Sent:               r.metrics.MixedNormalGroupSent.Load(),
				Acked:              r.metrics.MixedNormalGroupAcked.Load(),
				ExpectedDeliveries: r.metrics.MixedNormalGroupAcked.Load() * normalFactor,
				ReceivedDeliveries: r.metrics.MixedNormalGroupDeliv.Load(),
				ReadAcksSent:       r.metrics.MixedNormalGroupReadAck.Load(),
				E2EP50Ms:           normalE2E.P50Ms,
				E2EP99Ms:           normalE2E.P99Ms,
			},
			SuperGroup: sgReport,
		}
	}

	reasons := r.checkGates(&s)
	if ledgerErr != nil {
		reasons = append(reasons, ledgerErr.Error())
	}
	if s.ChatSendFailed != 0 {
		reasons = append(reasons, fmt.Sprintf("chatSendFailed=%d", s.ChatSendFailed))
	}
	if s.ServerErrors != 0 {
		reasons = append(reasons, fmt.Sprintf("serverErrors=%d", s.ServerErrors))
	}
	messageLoad := r.cfg.RatePerSec > 0 && len(r.cfg.RateStages) == 0
	for _, stage := range r.cfg.RateStages {
		messageLoad = messageLoad || stage.RatePerSec > 0
	}
	if r.cfg.Scenario == ScenarioReconnectStorm {
		if s.ReconnectStorm == nil {
			reasons = append(reasons, "missing reconnect storm stats")
		} else {
			if s.ReconnectStorm.ReconnectAuthSuccessRate < 0.999 {
				reasons = append(reasons, fmt.Sprintf("reconnectAuthSuccessRate=%.5f (< 0.999)", s.ReconnectStorm.ReconnectAuthSuccessRate))
			}
			if s.ReconnectStorm.HttpSyncAttempted > 0 && s.ReconnectStorm.HttpSyncFailed > 0 {
				reasons = append(reasons, fmt.Sprintf("httpSyncFailed=%d/%d (rateLimited=%d)",
					s.ReconnectStorm.HttpSyncFailed, s.ReconnectStorm.HttpSyncAttempted, s.ReconnectStorm.HttpSyncRateLimited))
			}
		}
	} else if r.cfg.Scenario == ScenarioSuperGroup {
		if messageLoad && (sent == 0 || accepted == 0) {
			reasons = append(reasons, "missing message load samples")
		}
		if s.BrokerAckLatency.Count != accepted {
			reasons = append(reasons, "missing broker ACK latency samples")
		}
		if received > 0 {
			reasons = append(reasons, fmt.Sprintf("super-group unexpectedly write-fanned out %d chat frames", received))
		}
		if s.SuperGroup != nil && s.SuperGroup.PullSampledClients > 0 &&
			s.SuperGroup.PullConvergedClients != s.SuperGroup.PullSampledClients {
			reasons = append(reasons, fmt.Sprintf("super-group pull convergence %d/%d",
				s.SuperGroup.PullConvergedClients, s.SuperGroup.PullSampledClients))
		}
	} else {
		if messageLoad && (sent == 0 || accepted == 0 || (expectedDeliveries > 0 && s.E2EDeliveryLatency.Count == 0)) {
			reasons = append(reasons, "missing message load samples")
		}
		if s.E2EDeliveryLatency.Count != received || s.BrokerAckLatency.Count != accepted {
			reasons = append(reasons, "missing latency samples")
		}
		if s.ReceivedMissing > 0 || s.ReceivedUnexpected > 0 {
			reasons = append(reasons, fmt.Sprintf("delivery reconciliation missing=%d unexpected=%d", s.ReceivedMissing, s.ReceivedUnexpected))
		}
		singleChatReceived := received
		switch r.cfg.Scenario {
		case ScenarioNormalGroup:
			singleChatReceived = 0
		case ScenarioMixed:
			singleChatReceived = r.metrics.MixedSingleDelivered.Load() + r.metrics.MixedMultiDelivered.Load()
		}
		if r.cfg.SendDeliveryAck && (r.cfg.Scenario == ScenarioDirect || r.cfg.Scenario == ScenarioMixed) {
			if s.DeliveryAckSent != s.DeliveryAckProcessed || s.DeliveryAckRejected > 0 || s.DeliveryAckPending > 0 || (singleChatReceived > 0 && s.DeliveryAckSent == 0) {
				reasons = append(reasons, fmt.Sprintf("delivery ACK sent=%d processed=%d rejected=%d pending=%d", s.DeliveryAckSent, s.DeliveryAckProcessed, s.DeliveryAckRejected, s.DeliveryAckPending))
			}
			var incomplete int
			for _, c := range r.clients {
				if c.inGroup || c.cohort == cohortNormalGroup || c.cohort == cohortSuperGroup {
					continue
				}
				c.ackMu.Lock()
				for convID, progress := range c.conversations {
					if !isSingleChatConversation(convID) {
						continue
					}
					if progress.maxAckSentSeq < progress.maxReceivedSeq || progress.maxAckProcessedSeq < progress.maxReceivedSeq {
						incomplete++
					}
				}
				c.ackMu.Unlock()
			}
			if incomplete > 0 {
				reasons = append(reasons, fmt.Sprintf("delivery ACK incomplete device/conversation pairs=%d", incomplete))
			}
		}
		if r.cfg.Scenario == ScenarioNormalGroup {
			if r.cfg.SendReadAck && normalGroupActiveReaders > 0 {
				if s.ReadAckSent != s.ReadAckProcessed || s.ReadAckPending > 0 || (normalGroupAnyVisible && s.ReadAckSent == 0) {
					reasons = append(reasons, fmt.Sprintf("read ACK sent=%d processed=%d rejected=%d pending=%d", s.ReadAckSent, s.ReadAckProcessed, s.ReadAckRejected, s.ReadAckPending))
				}
				if normalGroupMatchedReaders != normalGroupActiveReaders {
					reasons = append(reasons, fmt.Sprintf("group read watermark matched %d/%d active readers", normalGroupMatchedReaders, normalGroupActiveReaders))
				}
			} else if s.ReadAckSent > 0 {
				reasons = append(reasons, fmt.Sprintf("unexpected group readAckSent=%d when active readers=%d", s.ReadAckSent, normalGroupActiveReaders))
			}
		}
		if expectedDeliveries != received {
			reasons = append(reasons, fmt.Sprintf("deliveryReceiveRate=%.5f (expected 1)", s.DeliveryReceiveRate))
		}
		if r.cfg.Scenario == ScenarioMixed {
			if s.ForceLogouts > 0 {
				reasons = append(reasons, fmt.Sprintf("forceLogouts=%d (must be 0 for multi-device)", s.ForceLogouts))
			}
			if s.Mixed != nil && s.Mixed.SuperGroup.PullSampleTotal > 0 &&
				s.Mixed.SuperGroup.PullSampleOK != s.Mixed.SuperGroup.PullSampleTotal {
				reasons = append(reasons, fmt.Sprintf("mixed super-group pull convergence %d/%d",
					s.Mixed.SuperGroup.PullSampleOK, s.Mixed.SuperGroup.PullSampleTotal))
			}
		}
	}
	if s.GroupDeliveryAckAttempted > 0 {
		reasons = append(reasons, fmt.Sprintf("groupDeliveryAckAttempted=%d (must be 0)", s.GroupDeliveryAckAttempted))
	}
	if (r.cfg.Scenario == ScenarioNormalGroup || r.cfg.Scenario == ScenarioSuperGroup) && s.DeliveryAckSent > 0 {
		reasons = append(reasons, fmt.Sprintf("group deliveryAckSent=%d (must be 0)", s.DeliveryAckSent))
	}
	if s.ReadAckRejected > 0 {
		reasons = append(reasons, fmt.Sprintf("readAckRejected=%d (must be 0)", s.ReadAckRejected))
	}
	if s.ProtocolErrors > 0 {
		reasons = append(reasons, fmt.Sprintf("protocolErrors=%d (must be 0)", s.ProtocolErrors))
	}
	if s.ReceivedDuplicate > 0 {
		reasons = append(reasons, fmt.Sprintf("receivedDuplicate=%d (must be 0)", s.ReceivedDuplicate))
	}
	if s.AuthSuccessRate < 0.999 {
		reasons = append(reasons, fmt.Sprintf("authSuccessRate=%.5f (< 0.999)", s.AuthSuccessRate))
	}
	if unexpDisc > 0 {
		reasons = append(reasons, fmt.Sprintf("unexpectedDisconnects=%d (must be 0)", unexpDisc))
	}
	if sent != accepted {
		reasons = append(reasons, fmt.Sprintf("brokerAcceptRate=%.5f (expected 1)", s.BrokerAcceptRate))
	}
	s.FailureReasons = reasons
	s.Passed = len(reasons) == 0
	return s
}

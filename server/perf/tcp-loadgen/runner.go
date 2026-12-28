package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"math/rand/v2"
	"net"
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
	ScenarioDirect      = "direct"
	ScenarioNormalGroup = "normal-group"
	ScenarioSuperGroup  = "super-group"
)

// RunConfig 定义单次压测运行的全部参数。
type RunConfig struct {
	RunID                string
	ModeLabel            string
	Scenario             string
	Addrs                []string
	LocalIPs             []net.IP
	Connections          int
	Ramp                 time.Duration
	Hold                 time.Duration
	Drain                time.Duration
	RatePerSec           int
	RateStages           []RateStage
	Heartbeat            time.Duration
	DialTimeout          time.Duration
	AuthTimeout          time.Duration
	WriteTimeout         time.Duration
	PayloadBytes         int
	SendDeliveryAck      bool
	DeliveryAckInterval  time.Duration
	SendReadAck          bool
	UserPrefix           string
	PlatformID           int
	Token                TokenConfig
	HotRatio             float64
	HotPairs             int
	GroupID              string
	GroupSize            int
	APIBase              string
	ServerSecret         string
	ProvisionGroup       bool
	SuperGroupPullSample int
}

type HotspotReport struct {
	HotRatio      float64         `json:"hotRatio"`
	HotPairs      int             `json:"hotPairs"`
	HotSent       int64           `json:"hotSent"`
	ColdSent      int64           `json:"coldSent"`
	HotReceived   int64           `json:"hotReceived"`
	ColdReceived  int64           `json:"coldReceived"`
	HotAckLatency LatencySnapshot `json:"hotAckLatency"`
	ColdAckLatency LatencySnapshot `json:"coldAckLatency"`
	HotE2ELatency LatencySnapshot `json:"hotE2ELatency"`
	ColdE2ELatency LatencySnapshot `json:"coldE2ELatency"`
}

type GroupReport struct {
	GroupID                     string  `json:"groupId"`
	GroupType                   string  `json:"groupType"`
	GroupSize                   int     `json:"groupSize"`
	FanoutFactor                int     `json:"fanoutFactor"`
	ExpectedDeliveries          int64   `json:"expectedDeliveries"`
	EffectiveDeliveryRatePerSec float64 `json:"effectiveDeliveryRatePerSec"`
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
}

type StageReport struct {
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
	RunID                 string            `json:"runId"`
	ModeLabel             string            `json:"modeLabel"`
	Scenario              string            `json:"scenario"`
	StartedAt             string            `json:"startedAt"`
	EndedAt               string            `json:"endedAt"`
	DurationSeconds       float64           `json:"durationSeconds"`
	TargetConnections     int               `json:"targetConnections"`
	TargetRatePerSec      int               `json:"targetRatePerSec"`
	Addrs                 []string          `json:"addrs"`
	ClientMsgIDPrefix     string            `json:"clientMsgIdPrefix"`
	ConnectAttempted      int64             `json:"connectAttempted"`
	Connected             int64             `json:"connected"`
	ConnectFailed         int64             `json:"connectFailed"`
	AuthOk                int64             `json:"authOk"`
	AuthFailed            int64             `json:"authFailed"`
	UnexpectedDisconnects int64             `json:"unexpectedDisconnects"`
	HeartbeatsSent        int64             `json:"heartbeatsSent"`
	HeartbeatsRecv        int64             `json:"heartbeatsRecv"`
	ChatSent              int64             `json:"chatSent"`
	ChatSendFailed        int64             `json:"chatSendFailed"`
	BrokerAccepted        int64             `json:"brokerAccepted"`
	ExpectedDeliveries    int64             `json:"expectedDeliveries"`
	ReceivedUnique        int64             `json:"receivedUnique"`
	ReceivedSelfSync      int64             `json:"receivedSelfSync"`
	ReceivedDuplicate     int64             `json:"receivedDuplicate"`
	ReceivedOutOfOrder    int64             `json:"receivedOutOfOrder"`
	ReceivedMissing       int64             `json:"receivedMissing"`
	ReceivedUnexpected    int64             `json:"receivedUnexpected"`
	DeliveryAckSent       int64             `json:"deliveryAckSent"`
	DeliveryAckProcessed  int64             `json:"deliveryAckProcessed"`
	ReadAckSent           int64             `json:"readAckSent"`
	ProtocolErrors        int64             `json:"protocolErrors"`
	ServerErrors          int64             `json:"serverErrors"`
	ForceLogouts          int64             `json:"forceLogouts"`
	ServerErrorCodes      map[int32]int64   `json:"serverErrorCodes"`
	ConnectSuccessRate    float64           `json:"connectSuccessRate"`
	AuthSuccessRate       float64           `json:"authSuccessRate"`
	BrokerAcceptRate      float64           `json:"brokerAcceptRate"`
	DeliveryReceiveRate   float64           `json:"deliveryReceiveRate"`
	AuthLatency           LatencySnapshot   `json:"authLatency"`
	BrokerAckLatency      LatencySnapshot   `json:"brokerAckLatency"`
	E2EDeliveryLatency    LatencySnapshot   `json:"e2eDeliveryLatency"`
	Hotspot               *HotspotReport    `json:"hotspot,omitempty"`
	Group                 *GroupReport      `json:"group,omitempty"`
	SuperGroup            *SuperGroupReport `json:"superGroup,omitempty"`
	Stages                []StageReport     `json:"stages,omitempty"`
	Passed                bool              `json:"passed"`
	FailureReasons        []string          `json:"failureReasons,omitempty"`
}

type clientConn struct {
	idx      int
	userID   string
	peerID   string
	deviceID string
	convID   string
	isHot    bool
	inGroup  bool
	token    string
	addr     string
	localIP  net.IP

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
	// 以下状态仅在 readLoop 中修改，排空后核账。
	conversations     map[string]*conversationProgress
	accepted          map[string]string // serverMsgID -> clientMsgID
	received          map[string]receivedIdentity
	pendingDelivery   map[string]deliveryRequest
	processedDelivery map[string]struct{}
	nudgesReceived    int64
	maxNudgeSeq       int64
}

type pendingSend struct {
	clientMsgID string
	sentNs      int64
}

type conversationProgress struct {
	maxReceivedSeq     int64
	maxAckSentSeq      int64
	maxAckProcessedSeq int64
	lastAckSentNs      int64
}

type receivedIdentity struct {
	clientMsgID string
	senderID    string
	receiverID  string
}

type deliveryRequest struct {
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
	if c.closed.Load() {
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

type Runner struct {
	cfg           RunConfig
	metrics       *Metrics
	reqSeq        atomic.Uint64
	clients       []*clientConn
	groupAPI      *groupAPIClient
	activeSendSec float64
	superPull     *superGroupPullOutcome
	wg            sync.WaitGroup
}

type superGroupPullOutcome struct {
	sampled   int
	converged int
	errors    []string
}

func NewRunner(cfg RunConfig) (*Runner, error) {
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
	default:
		return nil, fmt.Errorf("unsupported scenario %q (expected direct | normal-group | super-group)", cfg.Scenario)
	}
	if len(cfg.Addrs) == 0 {
		return nil, errors.New("at least one TCP target address is required")
	}
	if cfg.PayloadBytes < 16 {
		cfg.PayloadBytes = 16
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
		cfg:      cfg,
		metrics:  NewMetrics(),
		clients:  make([]*clientConn, cfg.Connections),
		groupAPI: apiClient,
	}

	now := time.Now()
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
		if cfg.Scenario == ScenarioNormalGroup || cfg.Scenario == ScenarioSuperGroup {
			inGroup = i < cfg.GroupSize
			if inGroup {
				convID = GroupConversationID(cfg.GroupID)
			}
		}
		isHot := cfg.Scenario == ScenarioDirect && cfg.HotRatio > 0 && i < cfg.HotPairs*2
		r.clients[i] = &clientConn{
			idx:               i,
			userID:            uid,
			peerID:            peerUID,
			deviceID:          did,
			convID:            convID,
			isHot:             isHot,
			inGroup:           inGroup,
			token:             tok,
			addr:              cfg.Addrs[i%len(cfg.Addrs)],
			localIP:           localIP,
			authCh:            make(chan error, 1),
			pending:           make(map[string]pendingSend, 4),
			received:          make(map[string]receivedIdentity, 8),
			accepted:          make(map[string]string, 8),
			conversations:     make(map[string]*conversationProgress),
			pendingDelivery:   make(map[string]deliveryRequest),
			processedDelivery: make(map[string]struct{}),
		}
	}
	return r, nil
}

func (r *Runner) nextSeqAndRequestID() (uint64, string) {
	seq := r.reqSeq.Add(1)
	return seq, fmt.Sprintf("r%015x", seq)
}

func (r *Runner) nextRequestID() string {
	_, reqID := r.nextSeqAndRequestID()
	return reqID
}

func (r *Runner) Run(ctx context.Context) RunSummary {
	startedAt := time.Now()

	// 0) 群聊场景按需通过 S2S 管理接口自动建群并填充成员
	if (r.cfg.Scenario == ScenarioNormalGroup || r.cfg.Scenario == ScenarioSuperGroup) &&
		r.cfg.ProvisionGroup && r.groupAPI != nil {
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
		r.runSendStage(ctx, st.RatePerSec, st.Duration)

		stageReports = append(stageReports, StageReport{
			Index:           idx + 1,
			TargetRate:      st.RatePerSec,
			Duration:        st.Duration.String(),
			SentDelta:       r.metrics.ChatSent.Load() - sentBefore,
			AcceptedDelta:   r.metrics.BrokerAccepted.Load() - accBefore,
			ReceivedDelta:   r.metrics.ReceivedUnique.Load() - recvBefore,
			ErrorsDelta:     (r.metrics.ProtocolErrors.Load() + r.metrics.ServerErrors.Load()) - errBefore,
			AckLatencyAfter: r.metrics.BrokerAckLatency.Snapshot(),
			E2ELatencyAfter: r.metrics.E2EDeliveryLatency.Snapshot(),
		})
	}
	r.activeSendSec = time.Since(sendStart).Seconds()

	// 5) 停止发消息并排空在途 ACK 与推送
	if r.cfg.Drain > 0 && ctx.Err() == nil && r.metrics.ChatSent.Load() > 0 {
		fmt.Printf("[drain] waiting %s for in-flight ACKs and deliveries...\n", r.cfg.Drain)
		select {
		case <-time.After(r.cfg.Drain):
		case <-ctx.Done():
		}
	}

	// 5b) 超级大群场景：抽样（含首/中/尾成员）经 HTTP /max-seqs + /sync/pull 验证读扩散收敛
	if r.cfg.Scenario == ScenarioSuperGroup && r.groupAPI != nil &&
		r.cfg.SuperGroupPullSample > 0 && r.metrics.BrokerAccepted.Load() > 0 && ctx.Err() == nil {
		r.superPull = r.runSuperGroupPullVerification(ctx, r.metrics.BrokerAccepted.Load())
	}

	// 6) 平滑关闭连接并等待协程退出
	cancelHB()
	for _, c := range r.clients {
		c.closeGraceful()
	}
	r.wg.Wait()
	cancelProgress()
	bgWg.Wait()

	endedAt := time.Now()
	return r.buildSummary(startedAt, endedAt, stageReports)
}

func (r *Runner) rampUp(ctx context.Context) {
	total := len(r.clients)
	workers := 64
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
				r.connectAndAuth(ctx, c)
			}
		}()
	}

	interval := time.Duration(0)
	if r.cfg.Ramp > 0 && total > 1 {
		interval = r.cfg.Ramp / time.Duration(total)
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

func (r *Runner) connectAndAuth(ctx context.Context, c *clientConn) {
	r.metrics.ConnectAttempted.Add(1)
	dialer := &net.Dialer{Timeout: r.cfg.DialTimeout}
	if c.localIP != nil {
		dialer.LocalAddr = &net.TCPAddr{IP: c.localIP}
	}
	conn, err := dialer.DialContext(ctx, "tcp", c.addr)
	if err != nil {
		r.metrics.ConnectFailed.Add(1)
		return
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	c.conn = conn
	r.metrics.Connected.Add(1)
	r.metrics.ActiveConnections.Add(1)

	// 先启动读循环，再发送 AUTH
	r.wg.Add(1)
	go r.readLoop(c)

	authPayload := EncodeAuthRequest(c.token)
	reqID := r.nextRequestID()
	frame, err := EncodeTCPFrame(MsgAuthReq, reqID, time.Now().UnixMilli(), authPayload)
	if err != nil {
		r.metrics.AuthFailed.Add(1)
		c.closeGraceful()
		return
	}
	c.authSentNs.Store(time.Now().UnixNano())
	if err := c.writeFrame(frame, r.cfg.WriteTimeout); err != nil {
		r.metrics.AuthFailed.Add(1)
		c.closeGraceful()
		return
	}

	timer := time.NewTimer(r.cfg.AuthTimeout)
	defer timer.Stop()
	select {
	case authErr := <-c.authCh:
		if authErr != nil {
			r.metrics.AuthFailed.Add(1)
			c.closeGraceful()
			return
		}
		// 设置带随机抖动的首个心跳时间，防止 1w 连接同时发心跳
		if r.cfg.Heartbeat > 0 {
			jitter := time.Duration(rand.Int64N(int64(r.cfg.Heartbeat)))
			c.nextHeartbeatNs.Store(time.Now().Add(jitter).UnixNano())
		}
	case <-timer.C:
		r.metrics.AuthFailed.Add(1)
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
	for {
		if r.cfg.SendDeliveryAck && r.cfg.DeliveryAckInterval > 0 {
			// 仅在帧边界 Peek(1) 上设读超时，避免在帧中途超时破坏 TCP 帧边界。
			_ = c.conn.SetReadDeadline(time.Now().Add(r.cfg.DeliveryAckInterval))
			if _, err := reader.Peek(1); err != nil {
				var netErr net.Error
				if errors.As(err, &netErr) && netErr.Timeout() {
					r.flushPendingDeliveryAcks(c, time.Now().UnixNano())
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
		r.metrics.AuthOk.Add(1)
		if sentNs := c.authSentNs.Load(); sentNs > 0 {
			r.metrics.AuthLatency.RecordNs(nowNs - sentNs)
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
		}
		c.pendingMu.Unlock()
		if !ok || ack.ClientMsgID != pending.clientMsgID {
			r.metrics.ProtocolErrors.Add(1)
			return
		}
		if _, exists := c.accepted[ack.ServerMsgID]; exists {
			r.metrics.ProtocolErrors.Add(1)
			return
		}
		c.accepted[ack.ServerMsgID] = ack.ClientMsgID
		r.metrics.BrokerAccepted.Add(1)
		ackLatencyNs := nowNs - pending.sentNs
		r.metrics.BrokerAckLatency.RecordNs(ackLatencyNs)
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
	case MsgReadNotify, MsgTypingNotify, MsgRevokeNotify:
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
	// 超级大群节流水位提示（SEQ_NUDGE=7003）单独统计，不计入写扩散消息与设备送达 ACK。
	if msg.ContentType == ContentTypeSeqNudge {
		c.nudgesReceived++
		if msg.Seq > c.maxNudgeSeq {
			c.maxNudgeSeq = msg.Seq
		}
		r.metrics.NudgesReceived.Add(1)
		return
	}
	// 发件人多端自同步副本单独计数，不计入对端接收与 ACK 回执。
	if msg.SenderID == c.userID {
		r.metrics.ReceivedSelfSync.Add(1)
		return
	}
	if _, dup := c.received[msg.ServerMsgID]; dup {
		r.metrics.ReceivedDuplicate.Add(1)
		return
	}
	isGroupMsg := msg.ChatType == ChatTypeGroup || msg.GroupID != ""
	targetField := msg.ReceiverID
	if isGroupMsg {
		targetField = msg.GroupID
	}
	c.received[msg.ServerMsgID] = receivedIdentity{msg.ClientMsgID, msg.SenderID, targetField}
	r.metrics.ReceivedUnique.Add(1)

	// 从消息体前 8 字节解析纳秒发送时间戳，计算同机 E2E 投递延迟
	var e2eNs int64 = -1
	if len(msg.Content) >= 8 {
		sentNs := int64(binary.BigEndian.Uint64(msg.Content[0:8]))
		if sentNs > 0 && nowNs >= sentNs && (nowNs-sentNs) < int64(10*time.Minute) {
			e2eNs = nowNs - sentNs
			r.metrics.E2EDeliveryLatency.RecordNs(e2eNs)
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
	} else {
		convID = PrivateConversationID(c.userID, msg.SenderID)
		if msg.SenderID == "" {
			convID = c.convID
		}
	}
	progress := c.conversations[convID]
	if progress == nil {
		progress = &conversationProgress{}
		c.conversations[convID] = progress
	}
	if msg.Seq <= progress.maxReceivedSeq {
		r.metrics.ReceivedOutOfOrder.Add(1)
	}
	progress.maxReceivedSeq = max(progress.maxReceivedSeq, msg.Seq)

	if r.cfg.SendDeliveryAck && msg.Seq > progress.maxAckSentSeq {
		if r.cfg.DeliveryAckInterval <= 0 || progress.lastAckSentNs == 0 ||
			nowNs-progress.lastAckSentNs >= int64(r.cfg.DeliveryAckInterval) {
			r.sendDeliveryAck(c, convID, progress, nowNs)
		}
	}
	if r.cfg.SendReadAck && msg.Seq == progress.maxReceivedSeq {
		reqID := r.nextRequestID()
		body := EncodeReadCommand(convID, msg.Seq, c.deviceID, reqID)
		frame, err := EncodeTCPFrame(MsgReadMsgReq, reqID, time.Now().UnixMilli(), body)
		if err == nil && c.writeFrame(frame, r.cfg.WriteTimeout) == nil {
			r.metrics.ReadAckSent.Add(1)
		}
	}
}

func (r *Runner) sendDeliveryAck(c *clientConn, convID string, progress *conversationProgress, nowNs int64) {
	if progress.maxReceivedSeq <= progress.maxAckSentSeq {
		return
	}
	reqID := r.nextRequestID()
	body := EncodeDeliveryAck(convID, progress.maxReceivedSeq, c.deviceID, reqID)
	frame, err := EncodeTCPFrame(MsgDeliveryAckReq, reqID, time.Now().UnixMilli(), body)
	if err == nil && c.writeFrame(frame, r.cfg.WriteTimeout) == nil {
		c.pendingDelivery[reqID] = deliveryRequest{convID, progress.maxReceivedSeq}
		progress.maxAckSentSeq = progress.maxReceivedSeq
		progress.lastAckSentNs = nowNs
		r.metrics.DeliveryAckSent.Add(1)
	}
}

func (r *Runner) flushPendingDeliveryAcks(c *clientConn, nowNs int64) {
	for convID, progress := range c.conversations {
		if progress.maxReceivedSeq > progress.maxAckSentSeq {
			r.sendDeliveryAck(c, convID, progress, nowNs)
		}
	}
}

func (r *Runner) handleDeliveryNotify(c *clientConn, frame TCPFrame) {
	request, ok := c.pendingDelivery[frame.RequestID]
	if !ok {
		if _, duplicate := c.processedDelivery[frame.RequestID]; duplicate {
			r.metrics.ProtocolErrors.Add(1)
		}
		// 对端的水位通知不属于本设备发出的回执请求。
		return
	}
	delete(c.pendingDelivery, frame.RequestID)
	notify, err := DecodeDeliveryNotify(frame.Payload)
	if err != nil || notify.ConversationID != request.conversationID ||
		notify.RecipientID != c.userID || notify.DeviceID != c.deviceID ||
		notify.DeliveredSeq < request.seq {
		r.metrics.ProtocolErrors.Add(1)
		return
	}
	progress := c.conversations[request.conversationID]
	progress.maxAckProcessedSeq = max(progress.maxAckProcessedSeq, notify.DeliveredSeq)
	c.processedDelivery[frame.RequestID] = struct{}{}
	r.metrics.DeliveryAckProcessed.Add(1)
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
	if r.cfg.Scenario == ScenarioNormalGroup || r.cfg.Scenario == ScenarioSuperGroup {
		body = EncodeGroupChatMessage(clientMsgID, r.cfg.GroupID, content, nowMs)
	} else {
		body = EncodeSingleChatMessage(clientMsgID, c.peerID, content, nowMs)
	}
	frame, err := EncodeTCPFrame(MsgSendMsgReq, reqID, nowMs, body)
	if err != nil {
		r.metrics.ChatSendFailed.Add(1)
		return
	}

	c.pendingMu.Lock()
	c.pending[reqID] = pendingSend{clientMsgID, nowNs}
	c.pendingMu.Unlock()

	if err := c.writeFrame(frame, r.cfg.WriteTimeout); err != nil {
		c.pendingMu.Lock()
		delete(c.pending, reqID)
		c.pendingMu.Unlock()
		r.metrics.ChatSendFailed.Add(1)
		return
	}
	r.metrics.ChatSent.Add(1)
	if r.cfg.HotRatio > 0 {
		if c.isHot {
			r.metrics.HotChatSent.Add(1)
		} else {
			r.metrics.ColdChatSent.Add(1)
		}
	}
}

func (r *Runner) runSuperGroupPullVerification(ctx context.Context, expectedMinMaxSeq int64) *superGroupPullOutcome {
	sampleIndices := selectSuperGroupSampleIndices(r.cfg.GroupSize, r.cfg.SuperGroupPullSample)
	outcome := &superGroupPullOutcome{sampled: len(sampleIndices)}
	convID := GroupConversationID(r.cfg.GroupID)
	fmt.Printf("[super-group-pull] sampling %d members (including tail idx=%d) expectedMaxSeq>=%d...\n",
		len(sampleIndices), r.cfg.GroupSize-1, expectedMinMaxSeq)
	for _, idx := range sampleIndices {
		c := r.clients[idx]
		_, _, elapsed, err := r.groupAPI.VerifySuperGroupPull(ctx, c.token, convID, expectedMinMaxSeq, 200)
		r.metrics.SuperGroupPullLatency.RecordNs(elapsed.Nanoseconds())
		if err != nil {
			outcome.errors = append(outcome.errors, fmt.Sprintf("member[%d](%s): %v", idx, c.userID, err))
			continue
		}
		outcome.converged++
	}
	return outcome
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
	dups := r.metrics.ReceivedDuplicate.Load()
	protoErrs := r.metrics.ProtocolErrors.Load()
	unexpDisc := r.metrics.UnexpectedDisconnects.Load()

	ratio := func(num, den int64) float64 {
		if den == 0 {
			return 0
		}
		return math.Round(float64(num)/float64(den)*100000) / 100000
	}

	expectedDeliveries := accepted
	if r.cfg.Scenario == ScenarioNormalGroup {
		expectedDeliveries = accepted * int64(r.cfg.GroupSize-1)
	} else if r.cfg.Scenario == ScenarioSuperGroup {
		expectedDeliveries = 0
	}

	s := RunSummary{
		RunID:                 r.cfg.RunID,
		ModeLabel:             r.cfg.ModeLabel,
		Scenario:              r.cfg.Scenario,
		StartedAt:             startedAt.Format(time.RFC3339),
		EndedAt:               endedAt.Format(time.RFC3339),
		DurationSeconds:       round2(endedAt.Sub(startedAt).Seconds()),
		TargetConnections:     r.cfg.Connections,
		TargetRatePerSec:      r.cfg.RatePerSec,
		Addrs:                 r.cfg.Addrs,
		ClientMsgIDPrefix:     fmt.Sprintf("perf-%s-", r.cfg.RunID),
		ConnectAttempted:      attempted,
		Connected:             connected,
		ConnectFailed:         r.metrics.ConnectFailed.Load(),
		AuthOk:                authOk,
		AuthFailed:            r.metrics.AuthFailed.Load(),
		UnexpectedDisconnects: unexpDisc,
		HeartbeatsSent:        r.metrics.HeartbeatsSent.Load(),
		HeartbeatsRecv:        r.metrics.HeartbeatsRecv.Load(),
		ChatSent:              sent,
		ChatSendFailed:        r.metrics.ChatSendFailed.Load(),
		BrokerAccepted:        accepted,
		ExpectedDeliveries:    expectedDeliveries,
		ReceivedUnique:        received,
		ReceivedSelfSync:      r.metrics.ReceivedSelfSync.Load(),
		ReceivedDuplicate:     dups,
		ReceivedOutOfOrder:    r.metrics.ReceivedOutOfOrder.Load(),
		DeliveryAckSent:       r.metrics.DeliveryAckSent.Load(),
		DeliveryAckProcessed:  r.metrics.DeliveryAckProcessed.Load(),
		ReadAckSent:           r.metrics.ReadAckSent.Load(),
		ProtocolErrors:        protoErrs,
		ServerErrors:          r.metrics.ServerErrors.Load(),
		ForceLogouts:          r.metrics.ForceLogouts.Load(),
		ServerErrorCodes:      r.metrics.ServerErrorCodes(),
		ConnectSuccessRate:    ratio(connected, attempted),
		AuthSuccessRate:       ratio(authOk, int64(r.cfg.Connections)),
		BrokerAcceptRate:      ratio(accepted, sent),
		DeliveryReceiveRate:   ratio(received, expectedDeliveries),
		AuthLatency:           r.metrics.AuthLatency.Snapshot(),
		BrokerAckLatency:      r.metrics.BrokerAckLatency.Snapshot(),
		E2EDeliveryLatency:    r.metrics.E2EDeliveryLatency.Snapshot(),
		Stages:                stages,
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

	switch r.cfg.Scenario {
	case ScenarioDirect:
		// 单聊负载模型为固定单聊对、每用户一台设备。以排空后的受理集合为分母。
		for _, c := range r.clients {
			sender := r.clients[c.idx^1]
			for id, clientID := range sender.accepted {
				if c.received[id] != (receivedIdentity{clientID, sender.userID, c.userID}) {
					s.ReceivedMissing++
				}
			}
			for id, identity := range c.received {
				clientID, exists := sender.accepted[id]
				if !exists || identity != (receivedIdentity{clientID, sender.userID, c.userID}) {
					s.ReceivedUnexpected++
				}
			}
		}
	case ScenarioNormalGroup:
		// 普通群独立按 (成员数 - 1) × 受理数 核对每名非发件成员的精确应收集合。
		acceptedByID := make(map[string]receivedIdentity, accepted)
		for i := 0; i < r.cfg.GroupSize; i++ {
			sender := r.clients[i]
			for srvID, clientID := range sender.accepted {
				acceptedByID[srvID] = receivedIdentity{clientID, sender.userID, r.cfg.GroupID}
			}
		}
		for i := 0; i < r.cfg.GroupSize; i++ {
			member := r.clients[i]
			for srvID, expected := range acceptedByID {
				if expected.senderID == member.userID {
					continue
				}
				if member.received[srvID] != expected {
					s.ReceivedMissing++
				}
			}
			for srvID, actual := range member.received {
				expected, exists := acceptedByID[srvID]
				if !exists || expected.senderID == member.userID || actual != expected {
					s.ReceivedUnexpected++
				}
			}
		}
		var effectiveRate float64
		if r.activeSendSec > 0 {
			effectiveRate = round2(float64(received) / r.activeSendSec)
		}
		s.Group = &GroupReport{
			GroupID:                     r.cfg.GroupID,
			GroupType:                   "NORMAL_GROUP",
			GroupSize:                   r.cfg.GroupSize,
			FanoutFactor:                r.cfg.GroupSize - 1,
			ExpectedDeliveries:          expectedDeliveries,
			EffectiveDeliveryRatePerSec: effectiveRate,
		}
	case ScenarioSuperGroup:
		var distinctNudged int
		var maxNudgeSeq int64
		for i := 0; i < r.cfg.GroupSize; i++ {
			member := r.clients[i]
			if member.nudgesReceived > 0 {
				distinctNudged++
			}
			if member.maxNudgeSeq > maxNudgeSeq {
				maxNudgeSeq = member.maxNudgeSeq
			}
		}
		sg := &SuperGroupReport{
			GroupID:                 r.cfg.GroupID,
			GroupSize:               r.cfg.GroupSize,
			NudgesReceived:          r.metrics.NudgesReceived.Load(),
			NudgeDistinctRecipients: distinctNudged,
			NudgeCoverageRate:       ratio(int64(distinctNudged), int64(r.cfg.GroupSize)),
			NudgeMaxSeqObserved:     maxNudgeSeq,
			PullLatency:             r.metrics.SuperGroupPullLatency.Snapshot(),
		}
		if r.superPull != nil {
			sg.PullSampledClients = r.superPull.sampled
			sg.PullConvergedClients = r.superPull.converged
			sg.PullErrors = r.superPull.errors
		}
		s.SuperGroup = sg
	}

	var reasons []string
	messageLoad := r.cfg.RatePerSec > 0 && len(r.cfg.RateStages) == 0
	for _, stage := range r.cfg.RateStages {
		messageLoad = messageLoad || stage.RatePerSec > 0
	}
	if r.cfg.Scenario == ScenarioSuperGroup {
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
		if messageLoad && (sent == 0 || accepted == 0 || s.E2EDeliveryLatency.Count == 0) {
			reasons = append(reasons, "missing message load samples")
		}
		if s.E2EDeliveryLatency.Count != received || s.BrokerAckLatency.Count != accepted {
			reasons = append(reasons, "missing latency samples")
		}
		if s.ReceivedMissing > 0 || s.ReceivedUnexpected > 0 {
			reasons = append(reasons, fmt.Sprintf("delivery reconciliation missing=%d unexpected=%d", s.ReceivedMissing, s.ReceivedUnexpected))
		}
		if r.cfg.SendDeliveryAck && (s.DeliveryAckSent != s.DeliveryAckProcessed || (received > 0 && s.DeliveryAckSent == 0)) {
			reasons = append(reasons, fmt.Sprintf("delivery ACK sent=%d processed=%d", s.DeliveryAckSent, s.DeliveryAckProcessed))
		}
		if r.cfg.SendDeliveryAck {
			var incomplete int
			for _, c := range r.clients {
				for _, progress := range c.conversations {
					if progress.maxAckSentSeq < progress.maxReceivedSeq || progress.maxAckProcessedSeq < progress.maxReceivedSeq {
						incomplete++
					}
				}
			}
			if incomplete > 0 {
				reasons = append(reasons, fmt.Sprintf("delivery ACK incomplete device/conversation pairs=%d", incomplete))
			}
		}
		if expectedDeliveries != received {
			reasons = append(reasons, fmt.Sprintf("deliveryReceiveRate=%.5f (expected 1)", s.DeliveryReceiveRate))
		}
	}
	if protoErrs > 0 {
		reasons = append(reasons, fmt.Sprintf("protocolErrors=%d (must be 0)", protoErrs))
	}
	if dups > 0 {
		reasons = append(reasons, fmt.Sprintf("receivedDuplicate=%d (must be 0)", dups))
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

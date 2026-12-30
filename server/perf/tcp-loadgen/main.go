package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

func main() {
	var (
		runID                = flag.String("run-id", fmt.Sprintf("tcp-%d", time.Now().Unix()), "唯一压测批次 ID（同时作为 clientMsgId 前缀）")
		modeLabel            = flag.String("mode", "standalone", "模式标签（如 standalone / standard / cluster）")
		scenario                 = flag.String("scenario", ScenarioDirect, "压测场景：direct（单聊/热点）| normal-group（普通群）| super-group（超级群）| reconnect-storm（断线重连风暴）| mixed（T8 混合负载）")
		addrsRaw             = flag.String("addrs", "127.0.0.1:5148", "逗号分隔的 TCP 网关地址列表")
		localIPsRaw          = flag.String("local-ips", "", "逗号分隔的本地源 IP 列表（用于 5w/10w 突破单 IP 端口限制）")
		connections          = flag.Int("connections", 10000, "目标并发 TCP 连接数（direct 场景必须为偶数）")
		ramp                 = flag.Duration("ramp", 10*time.Second, "建连爬坡时长")
		hold                 = flag.Duration("hold", 5*time.Minute, "稳态保持时长（未配置 rate-stages 时生效）")
		drain                = flag.Duration("drain", 15*time.Second, "停止发送后的收尾排空时长")
		rate                 = flag.Int("rate", 500, "全局目标发送速率（msg/s，0 表示纯连接心跳测试）")
		minRateRatio         = flag.Float64("min-rate-ratio", 0.99, "每档最低发送速率达成比例")
		maxAckP99Ms          = flag.Float64("max-ack-p99-ms", 200, "Broker ACK P99 上限（毫秒）")
		maxE2EP99Ms          = flag.Float64("max-e2e-p99-ms", 500, "在线投递 E2E P99 上限（毫秒）")
		rateStagesRaw        = flag.String("rate-stages", "", "阶梯速率配置，例如 500:2m,1000:2m,1500:2m,2000:2m")
		heartbeat            = flag.Duration("heartbeat", 30*time.Second, "心跳周期（0 表示关闭心跳）")
		dialTimeout          = flag.Duration("dial-timeout", 5*time.Second, "TCP 建连超时")
		authTimeout          = flag.Duration("auth-timeout", 10*time.Second, "AUTH 响应超时")
		writeTimeout         = flag.Duration("write-timeout", 3*time.Second, "单帧写入超时")
		payloadBytes         = flag.Int("payload-bytes", 64, "单条消息 content 字节数（>=16）")
		sendDeliveryAck      = flag.Bool("send-delivery-ack", true, "收件人是否发送单聊（s:...）CHAT_DELIVERY ACK")
		deliveryAckInterval  = flag.Duration("delivery-ack-interval", 0, "单聊（s:...）CHAT_DELIVERY 水位批量确认间隔（0 表示逐条立即发送；建议 200ms–500ms）")
		sendReadAck          = flag.Bool("send-read-ack", false, "收件人是否发送 CHAT_READ ACK")
		groupReadRatio       = flag.Float64("group-read-ratio", 0, "普通群前台活跃读者占比（0..1，仅 normal-group 且 --send-read-ack=true 时生效）")
		groupReadAckInterval = flag.Duration("group-read-ack-interval", 250*time.Millisecond, "普通群前台活跃读者 CHAT_READ 合并发送间隔（仅 normal-group 且 --send-read-ack=true 时生效）")
		userPrefix           = flag.String("user-prefix", "tcp1w", "压测用户 ID 前缀")
		platformID           = flag.Int("platform-id", 1, "IM Token 平台码")
		tokenSecret          = flag.String("token-secret", envOrDefault("CHEESEIM_TOKEN_SECRET", "cheeseim-dev-token-secret-change-in-production-32bytes"), "HS256 IM Token 密钥（>=32 字节）")
		tokenIssuer          = flag.String("token-issuer", envOrDefault("CHEESEIM_TOKEN_ISSUER", "cheeseim"), "IM Token iss")
		tokenTTL             = flag.Int64("token-ttl", 7200, "IM Token TTL（秒）")
		hotRatio             = flag.Float64("hot-ratio", 0, "T7 热点会话流量占比（0..1，如 0.5 / 0.9，仅 direct 场景生效）")
		hotPairs             = flag.Int("hot-pairs", 1, "T7 热点单聊会话对数量（默认 1 对）")
		groupID              = flag.String("group-id", "", "T5/T6 群组 ID（为空时按 run-id 自动生成）")
		groupSize            = flag.Int("group-size", 0, "T5/T6 群成员数（0 默认等于 connections）")
		apiBase              = flag.String("api-base", envOrDefault("CHEESEIM_API_BASE", ""), "postdesk HTTP 基址（群自动建群与超级群拉取校验用，如 http://127.0.0.1:8080）")
		serverSecret         = flag.String("server-secret", envOrDefault("CHEESEIM_SERVER_API_SECRET", ""), "S2S 管理密钥 X-IM-Server-Secret")
		provisionGroup       = flag.Bool("provision-group", true, "群聊场景是否经 /api/server/groups 自动建群")
		superGroupPullSample     = flag.Int("super-group-pull-sample", 20, "T6 超级群排空后经 HTTP 抽样校验 /max-seqs + /sync/pull 的成员数（0 关闭）")
		reconnectRounds          = flag.Int("reconnect-rounds", 1, "T9 断线重连风暴轮数")
		reconnectStormRamp       = flag.Duration("reconnect-storm-ramp", 3*time.Second, "T9 单轮集中重连爬坡时长")
		reconnectHttpSyncSample  = flag.Int("reconnect-http-sync-sample", 500, "T9 重连后并发执行 HTTP /sync/incremental + /max-seqs 的抽样用户数（0 关闭）")
		reconnectHttpConcurrency = flag.Int("reconnect-http-concurrency", 64, "T9 HTTP 离线同步并发度")
		progressInterval         = flag.Duration("progress-interval", 0, "T4 稳态周期观测与窗口快照采样间隔（0 关闭，例如 30s）")
		mixedMultiDeviceRatio    = flag.Float64("mixed-multi-device-ratio", 0.30, "T8 混合场景多端单聊连接占比（0..1，每对双端用户占 4 条连接）")
		mixedNormalGroupSize     = flag.Int("mixed-normal-group-size", 200, "T8 混合场景普通群成员数（0 关闭，上限 500）")
		mixedNormalGroupRate     = flag.Int("mixed-normal-group-rate", 10, "T8 混合场景普通群发送速率（msg/s）")
		mixedSuperGroupSize      = flag.Int("mixed-super-group-size", 1000, "T8 混合场景超级群成员数（0 关闭）")
		mixedSuperGroupRate      = flag.Int("mixed-super-group-rate", 5, "T8 混合场景超级群发送速率（msg/s）")
		mixedReadRatio           = flag.Float64("mixed-read-ratio", 1.0, "T8 混合场景已读回执 CHAT_READ 触发比例（0..1，默认 1.0）")
		summaryOut               = flag.String("summary-out", "", "输出 JSON summary 文件路径")
	)
	flag.Parse()

	addrs := splitCSV(*addrsRaw)
	var localIPs []net.IP
	for _, ipStr := range splitCSV(*localIPsRaw) {
		ip := net.ParseIP(ipStr)
		if ip == nil {
			fmt.Fprintf(os.Stderr, "invalid local IP: %q\n", ipStr)
			os.Exit(2)
		}
		localIPs = append(localIPs, ip)
	}

	stages, err := ParseRateStages(*rateStagesRaw)
	if err != nil {
		fmt.Fprintf(os.Stderr, "parse rate-stages failed: %v\n", err)
		os.Exit(2)
	}

	cfg := RunConfig{
		RunID:                *runID,
		ModeLabel:            *modeLabel,
		Scenario:             *scenario,
		Addrs:                addrs,
		LocalIPs:             localIPs,
		Connections:          *connections,
		Ramp:                 *ramp,
		Hold:                 *hold,
		Drain:                *drain,
		RatePerSec:           *rate,
		RateStages:           stages,
		MinRateRatio:         *minRateRatio,
		MaxAckP99Ms:          *maxAckP99Ms,
		MaxE2EP99Ms:          *maxE2EP99Ms,
		Heartbeat:            *heartbeat,
		DialTimeout:          *dialTimeout,
		AuthTimeout:          *authTimeout,
		WriteTimeout:         *writeTimeout,
		PayloadBytes:         *payloadBytes,
		SendDeliveryAck:      *sendDeliveryAck,
		DeliveryAckInterval:  *deliveryAckInterval,
		SendReadAck:          *sendReadAck,
		GroupReadRatio:       *groupReadRatio,
		GroupReadAckInterval: *groupReadAckInterval,
		UserPrefix:           *userPrefix,
		PlatformID:           *platformID,
		HotRatio:             *hotRatio,
		HotPairs:             *hotPairs,
		GroupID:              *groupID,
		GroupSize:            *groupSize,
		APIBase:              *apiBase,
		ServerSecret:         *serverSecret,
		ProvisionGroup:           *provisionGroup,
		SuperGroupPullSample:     *superGroupPullSample,
		ReconnectRounds:          *reconnectRounds,
		ReconnectStormRamp:       *reconnectStormRamp,
		ReconnectHttpSyncSample:  *reconnectHttpSyncSample,
		ReconnectHttpConcurrency: *reconnectHttpConcurrency,
		ProgressInterval:         *progressInterval,
		MixedMultiDeviceRatio:    *mixedMultiDeviceRatio,
		MixedNormalGroupSize:     *mixedNormalGroupSize,
		MixedNormalGroupRate:     *mixedNormalGroupRate,
		MixedSuperGroupSize:      *mixedSuperGroupSize,
		MixedSuperGroupRate:      *mixedSuperGroupRate,
		MixedReadRatio:           *mixedReadRatio,
		Token: TokenConfig{
			Secret:     *tokenSecret,
			Issuer:     *tokenIssuer,
			TTLSeconds: *tokenTTL,
		},
	}

	runner, err := NewRunner(cfg)
	if err != nil {
		fmt.Fprintf(os.Stderr, "init runner failed: %v\n", err)
		os.Exit(2)
	}

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	fmt.Printf("=== CheeseIM TCP Loadgen ===\nrunId=%s mode=%s scenario=%s addrs=%v conns=%d ramp=%s hold=%s rate=%d/s stages=%d hotRatio=%.2f groupSize=%d deliveryAck=%v readAck=%v groupReadRatio=%.2f groupReadAckInterval=%s progressInterval=%s\n",
		cfg.RunID, cfg.ModeLabel, cfg.Scenario, cfg.Addrs, cfg.Connections, cfg.Ramp, cfg.Hold, cfg.RatePerSec, len(cfg.RateStages), cfg.HotRatio, cfg.GroupSize, cfg.SendDeliveryAck, cfg.SendReadAck, cfg.GroupReadRatio, cfg.GroupReadAckInterval, cfg.ProgressInterval)

	summary := runner.Run(ctx)

	encoded, err := json.MarshalIndent(summary, "", "  ")
	if err != nil {
		fmt.Fprintf(os.Stderr, "marshal summary failed: %v\n", err)
		os.Exit(1)
	}
	fmt.Printf("\n=== Summary ===\n%s\n", string(encoded))

	if *summaryOut != "" {
		if dir := filepath.Dir(*summaryOut); dir != "" && dir != "." {
			if err := os.MkdirAll(dir, 0o755); err != nil {
				fmt.Fprintf(os.Stderr, "mkdir summary dir failed: %v\n", err)
				os.Exit(1)
			}
		}
		if err := os.WriteFile(*summaryOut, encoded, 0o644); err != nil {
			fmt.Fprintf(os.Stderr, "write summary failed: %v\n", err)
			os.Exit(1)
		}
	}

	if !summary.Passed {
		os.Exit(1)
	}
}

func splitCSV(raw string) []string {
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	parts := strings.Split(raw, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if s := strings.TrimSpace(p); s != "" {
			out = append(out, s)
		}
	}
	return out
}

func envOrDefault(key, fallback string) string {
	if val := strings.TrimSpace(os.Getenv(key)); val != "" {
		return val
	}
	return fallback
}

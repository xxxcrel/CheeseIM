package agent

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strings"
	"sync"
	"time"

	"github.com/cheeseim/cheesebot/internal/config"
	"github.com/cheeseim/cheesebot/internal/protocol"
	"github.com/cheeseim/cheeseim-go-sdk/types"
)

// ConversationSender 抽象向单聊/群聊投递卡片文本的能力，便于离线单测。
type ConversationSender interface {
	SendConversationText(ctx context.Context, clientMsgID, conversationID, text string) error
}

// Worker 消费 CheeseIM 实时入站消息，执行门禁、配额、审批、任务编排与卡片回传。
type Worker struct {
	cfg      config.AgentConfig
	selfID   string
	guard    *Guard
	ledger   *TaskLedger
	runner   Runner
	orch     *Orchestrator
	sender   ConversationSender
	logger   *slog.Logger

	sem chan struct{}

	mu            sync.Mutex
	activeCancels map[string]context.CancelFunc
	recentMsgs    map[string]string
	recentOrder   []string
}

// NewWorker 构造 Agent Remote Control Worker。
func NewWorker(
	cfg config.AgentConfig,
	selfUserID string,
	ledger *TaskLedger,
	runner Runner,
	sender ConversationSender,
	logger *slog.Logger,
) *Worker {
	if logger == nil {
		logger = slog.Default()
	}
	maxConc := cfg.MaxConcurrent
	if maxConc <= 0 {
		maxConc = 2
	}
	var orch *Orchestrator
	if len(cfg.Stages) > 0 {
		orch = NewOrchestrator(cfg.Stages, cfg.MaxHops, runner)
	}
	return &Worker{
		cfg:           cfg,
		selfID:        strings.TrimSpace(selfUserID),
		guard:         NewGuard(cfg, selfUserID),
		ledger:        ledger,
		runner:        runner,
		orch:          orch,
		sender:        sender,
		logger:        logger,
		sem:           make(chan struct{}, maxConc),
		activeCancels: make(map[string]context.CancelFunc),
		recentMsgs:    make(map[string]string),
	}
}

// RecoverPending 在启动时恢复重启中断或待补发的任务卡片。
func (w *Worker) RecoverPending(ctx context.Context) error {
	records, err := w.ledger.RecoverOnStartup()
	if err != nil {
		return err
	}
	for _, rec := range records {
		if rec.PendingCardID != "" && rec.PendingCardText != "" {
			if err := w.sender.SendConversationText(ctx, rec.PendingCardID, rec.ConversationID, rec.PendingCardText); err == nil {
				_ = w.ledger.MarkCardSent(rec.TaskID, rec.PendingCardID)
			}
			continue
		}
		if rec.Status == protocol.AgentTaskStatusFailed && rec.Error == "runner_restarted" {
			_ = w.emitTaskCard(ctx, rec, protocol.CardTemplateAlert, protocol.CardToneRose, "任务已中断", "Runner 重启，未自动重跑，请按需重新发起。")
		}
	}
	return nil
}

// HandleEvent 处理单条 SDK 实时事件。
func (w *Worker) HandleEvent(ctx context.Context, ev types.Event) {
	if ev.Kind != types.EventKindRealtime || ev.Message == nil {
		return
	}
	w.HandleIncoming(ctx, ev.ConversationID, ev.Message)
}

// HandleIncoming 处理单条入站聊天消息（含引用上下文缓存、控制命令与 @Agent 任务触发）。
func (w *Worker) HandleIncoming(ctx context.Context, convID string, msg *types.Message) {
	if msg == nil {
		return
	}
	text := strings.TrimSpace(string(msg.Content))
	if msg.ServerMsgID != "" && text != "" {
		w.rememberMessage(msg.ServerMsgID, text)
	}
	if !w.cfg.Enabled {
		return
	}
	senderID := strings.TrimSpace(msg.SenderID)
	if senderID == "" || (w.selfID != "" && senderID == w.selfID) {
		return
	}

	// 1. 优先识别显式控制命令（/agent approve|reject|cancel|status|pause|resume）
	if strings.HasPrefix(text, "/agent ") {
		w.handleControlCommand(ctx, convID, msg, text)
		return
	}

	// 2. 群白名单 / Owner 单聊门禁校验
	isOwnerDM := strings.HasPrefix(convID, "s:") && w.cfg.OwnerUserID != "" && senderID == strings.TrimSpace(w.cfg.OwnerUserID)
	var prompt string
	if isOwnerDM {
		if msg.ServerMsgID == "" || text == "" {
			return
		}
		prompt = strings.TrimSpace(strings.TrimPrefix(text, w.cfg.MentionPrefix))
		if prompt == "" {
			return
		}
	} else {
		dec := w.guard.ShouldHandle(Message{
			ServerMsgID: msg.ServerMsgID,
			GroupID:     msg.GroupID,
			SenderID:    senderID,
			Content:     text,
		})
		if !dec.Allow {
			return
		}
		prompt = dec.Prompt
		if prompt == "" {
			return
		}
	}

	// 3. 共享暂停与配额守卫（Owner 本人始终放行）
	isOwner := w.cfg.OwnerUserID != "" && senderID == strings.TrimSpace(w.cfg.OwnerUserID)
	if !isOwner && w.ledger.IsPaused(convID) {
		w.sendNoticeCard(ctx, convID, "pause_"+msg.ServerMsgID, protocol.CardToneAmber, "Agent 共享已暂停", "拥有者已暂停当前群的 Agent 触发权限。")
		return
	}
	if !isOwner && w.cfg.RateLimitPerHour > 0 {
		if ok, _ := w.ledger.AllowGroupQuota(convID, w.cfg.RateLimitPerHour, time.Now()); !ok {
			w.sendNoticeCard(ctx, convID, "quota_"+msg.ServerMsgID, protocol.CardToneAmber, "已达本小时调用上限", fmt.Sprintf("当前群每小时配额上限为 %d 次，请稍后再试。", w.cfg.RateLimitPerHour))
			return
		}
	}

	quotedText := w.resolveQuotedText(msg)
	mode := strings.TrimSpace(w.cfg.Mode)
	if mode == "" {
		mode = ModeReadOnly
	}
	rec, created, err := w.ledger.CreateOrGet(msg.ServerMsgID, convID, senderID, prompt, quotedText, mode)
	if err != nil {
		w.logger.Error("agent ledger create failed", "err", err)
		return
	}
	if !created {
		return
	}

	// 4. 若非 Owner 触发非只读模式，先进入 WAITING_APPROVAL 挂起审批
	if !isOwner && mode != ModeReadOnly {
		ttl := time.Duration(w.cfg.ApprovalTTLSec) * time.Second
		if ttl <= 0 {
			ttl = 10 * time.Minute
		}
		pending, err := w.ledger.RequestApproval(rec.TaskID, "approval", prompt, ttl)
		if err != nil {
			w.logger.Error("agent request approval failed", "err", err)
			return
		}
		_ = w.emitApprovalCard(ctx, pending)
		return
	}

	go w.executeTask(ctx, rec)
}

func (w *Worker) handleControlCommand(ctx context.Context, convID string, msg *types.Message, raw string) {
	fields := strings.Fields(raw)
	if len(fields) < 2 {
		return
	}
	action := strings.ToLower(fields[1])
	senderID := strings.TrimSpace(msg.SenderID)
	isOwner := w.cfg.OwnerUserID != "" && senderID == strings.TrimSpace(w.cfg.OwnerUserID)

	switch action {
	case "pause":
		if !isOwner {
			return
		}
		_ = w.ledger.SetPaused(convID, true)
		w.sendNoticeCard(ctx, convID, "ctl_"+msg.ServerMsgID, protocol.CardToneAmber, "已暂停群内 Agent 共享", "群成员的 @Agent 请求已临时拦截；发送 `/agent resume` 可恢复。")
	case "resume":
		if !isOwner {
			return
		}
		_ = w.ledger.SetPaused(convID, false)
		w.sendNoticeCard(ctx, convID, "ctl_"+msg.ServerMsgID, protocol.CardToneEmerald, "已恢复群内 Agent 共享", "群成员现在可以重新触发 @Agent。")
	case "cancel":
		if len(fields) < 3 {
			return
		}
		taskID := fields[2]
		rec, ok := w.ledger.Get(taskID)
		if !ok || rec.ConversationID != convID {
			return
		}
		if !isOwner && rec.SenderID != senderID {
			return
		}
		w.cancelActive(taskID)
		updated, err := w.ledger.AdvanceStage(taskID, "cancelled", protocol.AgentTaskStatusCancelled, "", "已由用户取消")
		if err == nil {
			_ = w.emitTaskCard(ctx, updated, protocol.CardTemplateAlert, protocol.CardToneSlate, "任务已取消", fmt.Sprintf("- 任务 ID: `%s`\n- 操作人: `%s`", taskID, senderID))
		}
	case "status":
		if len(fields) < 3 {
			return
		}
		rec, ok := w.ledger.Get(fields[2])
		if !ok || rec.ConversationID != convID {
			return
		}
		body := rec.ResultSummary
		if body == "" && rec.Error != "" {
			body = rec.Error
		}
		if body == "" {
			body = fmt.Sprintf("当前阶段: `%s`", rec.Stage)
		}
		_ = w.emitTaskCard(ctx, rec, protocol.CardTemplateDigest, statusTone(rec.Status), "任务状态查询", body)
	case "approve", "reject":
		if len(fields) < 4 {
			return
		}
		taskID, nonce := fields[2], fields[3]
		approve := action == "approve"
		updated, err := w.ledger.ConsumeApproval(taskID, nonce, senderID, w.cfg.OwnerUserID, approve, time.Now())
		if err != nil {
			w.sendNoticeCard(ctx, convID, "apv_"+msg.ServerMsgID, protocol.CardToneRose, "审批未通过", err.Error())
			return
		}
		if !approve {
			_ = w.emitTaskCard(ctx, updated, protocol.CardTemplateAlert, protocol.CardToneSlate, "审批已拒绝", fmt.Sprintf("- 任务 ID: `%s`\n- 审批人: `%s`", taskID, senderID))
			return
		}
		go w.executeTask(ctx, updated)
	}
}

func (w *Worker) executeTask(parentCtx context.Context, rec TaskRecord) {
	timeout := time.Duration(w.cfg.MaxDurationSec) * time.Second
	if timeout <= 0 {
		timeout = 120 * time.Second
	}
	taskCtx, cancel := context.WithTimeout(parentCtx, timeout)
	w.registerCancel(rec.TaskID, cancel)
	defer func() {
		w.unregisterCancel(rec.TaskID)
		cancel()
	}()

	select {
	case w.sem <- struct{}{}:
		defer func() { <-w.sem }()
	case <-taskCtx.Done():
		return
	}

	_ = w.emitTaskCard(taskCtx, rec, protocol.CardTemplateDigest, protocol.CardToneAmber, "Agent 任务运行中", fmt.Sprintf("- 请求: %s", truncateOneLine(rec.Prompt, 120)))

	var (
		res TaskResult
		err error
	)
	if w.orch != nil {
		res, err = w.orch.RunPipeline(taskCtx, rec, func(stageName, summary string) {
			updated, advErr := w.ledger.AdvanceStage(rec.TaskID, stageName, protocol.AgentTaskStatusRunning, summary, "")
			if advErr == nil {
				rec = updated
				_ = w.emitTaskCard(taskCtx, updated, protocol.CardTemplateDigest, protocol.CardToneSky, fmt.Sprintf("阶段完成 · %s", stageName), summary)
			}
		})
	} else {
		res, err = w.runner.Run(taskCtx, TaskRequest{
			TaskID:        rec.TaskID,
			CorrelationID: rec.CorrelationID,
			GroupID:       strings.TrimPrefix(rec.ConversationID, "g:"),
			SenderID:      rec.SenderID,
			Stage:         "analyze",
			SystemPrompt:  w.cfg.SystemPrompt,
			Prompt:        rec.Prompt,
			QuotedText:    rec.QuotedText,
			Mode:          rec.Mode,
			Workdir:       w.cfg.Workdir,
		})
	}

	if err != nil {
		status := protocol.AgentTaskStatusFailed
		title := "Agent 执行失败"
		if errors.Is(taskCtx.Err(), context.Canceled) {
			return
		}
		if errors.Is(taskCtx.Err(), context.DeadlineExceeded) {
			status = protocol.AgentTaskStatusTimedOut
			title = "Agent 执行超时"
		}
		updated, advErr := w.ledger.AdvanceStage(rec.TaskID, "done", status, "", RedactSecrets(err.Error()))
		if advErr == nil {
			_ = w.emitTaskCard(context.Background(), updated, protocol.CardTemplateAlert, protocol.CardToneRose, title, updated.Error)
		}
		return
	}

	updated, advErr := w.ledger.AdvanceStage(rec.TaskID, "done", protocol.AgentTaskStatusSucceeded, res.Summary, "")
	if advErr != nil {
		w.logger.Error("agent ledger finalize failed", "taskId", rec.TaskID, "err", advErr)
		return
	}
	_ = w.emitResultCard(context.Background(), updated, res)
}

func (w *Worker) emitApprovalCard(ctx context.Context, rec TaskRecord) error {
	card := protocol.CardMessage{
		Template: protocol.CardTemplateAlert,
		Tone:     protocol.CardToneAmber,
		Title:    "等待拥有者审批",
		Subtitle: fmt.Sprintf("task %s · 发起人 %s", rec.TaskID, rec.SenderID),
		Badge:    "待审批",
		TaskID:   rec.TaskID,
		Stage:    rec.Stage,
		Version:  rec.StateVersion,
		Status:   rec.Status,
		Fields: []protocol.CardField{
			{Key: "任务 ID", Value: rec.TaskID},
			{Key: "执行模式", Value: rec.Mode},
		},
		Actions: []protocol.CardAction{
			{Label: "批准执行", URL: fmt.Sprintf("cmd:/agent approve %s %s", rec.TaskID, rec.ApprovalNonce)},
			{Label: "拒绝", URL: fmt.Sprintf("cmd:/agent reject %s %s", rec.TaskID, rec.ApprovalNonce)},
		},
		Body: fmt.Sprintf("- 发起人: `%s`\n- 请求内容: %s", rec.SenderID, truncateOneLine(rec.Prompt, 240)),
	}
	return w.persistAndSendCard(ctx, rec, card)
}

func (w *Worker) emitTaskCard(ctx context.Context, rec TaskRecord, template, tone, title, body string) error {
	card := protocol.CardMessage{
		Template: template,
		Tone:     tone,
		Title:    title,
		Subtitle: fmt.Sprintf("task %s · %s", rec.TaskID, rec.Stage),
		Badge:    statusBadgeLabel(rec.Status),
		TaskID:   rec.TaskID,
		Stage:    rec.Stage,
		Version:  rec.StateVersion,
		Status:   rec.Status,
		Fields: []protocol.CardField{
			{Key: "任务 ID", Value: rec.TaskID},
			{Key: "阶段", Value: rec.Stage},
		},
		Body: body,
	}
	if rec.Status == protocol.AgentTaskStatusRunning {
		card.Actions = []protocol.CardAction{
			{Label: "取消任务", URL: fmt.Sprintf("cmd:/agent cancel %s", rec.TaskID)},
		}
	}
	return w.persistAndSendCard(ctx, rec, card)
}

func (w *Worker) emitResultCard(ctx context.Context, rec TaskRecord, res TaskResult) error {
	metrics := []protocol.CardMetric{
		{Label: "耗时", Value: res.Duration.Round(100 * time.Millisecond).String()},
	}
	if res.TokensUsed > 0 {
		metrics = append(metrics, protocol.CardMetric{Label: "Tokens", Value: fmt.Sprintf("%d", res.TokensUsed)})
	}
	card := protocol.CardMessage{
		Template: protocol.CardTemplateDigest,
		Tone:     protocol.CardToneEmerald,
		Title:    "Agent 分析完成",
		Subtitle: fmt.Sprintf("task %s · %s", rec.TaskID, res.Model),
		Badge:    "已完成",
		TaskID:   rec.TaskID,
		Stage:    rec.Stage,
		Version:  rec.StateVersion,
		Status:   rec.Status,
		Metrics:  metrics,
		Fields: []protocol.CardField{
			{Key: "任务 ID", Value: rec.TaskID},
			{Key: "发起人", Value: rec.SenderID},
		},
		Body: res.Summary,
	}
	if res.DetailURL != "" {
		card.Actions = []protocol.CardAction{{Label: "查看详情", URL: res.DetailURL}}
	}
	return w.persistAndSendCard(ctx, rec, card)
}

func (w *Worker) persistAndSendCard(ctx context.Context, rec TaskRecord, card protocol.CardMessage) error {
	text, err := protocol.FormatCardMessage(card)
	if err != nil {
		return err
	}
	clientMsgID := protocol.DeterministicAgentCardMsgID(rec.TaskID, rec.Stage, rec.StateVersion)
	if err := w.ledger.SavePendingCard(rec.TaskID, clientMsgID, text); err != nil {
		w.logger.Warn("agent save pending card failed", "taskId", rec.TaskID, "err", err)
	}
	if err := w.sender.SendConversationText(ctx, clientMsgID, rec.ConversationID, text); err != nil {
		w.logger.Error("agent send card failed", "taskId", rec.TaskID, "err", err)
		return err
	}
	_ = w.ledger.MarkCardSent(rec.TaskID, clientMsgID)
	return nil
}

func (w *Worker) sendNoticeCard(ctx context.Context, convID, key, tone, title, body string) {
	card := protocol.CardMessage{
		Template: protocol.CardTemplateAlert,
		Tone:     tone,
		Title:    title,
		Badge:    "Agent",
		Body:     body,
	}
	text, err := protocol.FormatCardMessage(card)
	if err != nil {
		return
	}
	clientMsgID := protocol.DeterministicAgentCardMsgID(key, "notice", 1)
	_ = w.sender.SendConversationText(ctx, clientMsgID, convID, text)
}

func (w *Worker) rememberMessage(serverMsgID, text string) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if _, exists := w.recentMsgs[serverMsgID]; !exists {
		w.recentOrder = append(w.recentOrder, serverMsgID)
		if len(w.recentOrder) > 500 {
			evict := w.recentOrder[0]
			w.recentOrder = w.recentOrder[1:]
			delete(w.recentMsgs, evict)
		}
	}
	w.recentMsgs[serverMsgID] = text
}

func (w *Worker) resolveQuotedText(msg *types.Message) string {
	if msg == nil || len(msg.Attributes) == 0 {
		return ""
	}
	replyID := strings.TrimSpace(msg.Attributes["replyToMsgId"])
	if replyID != "" {
		w.mu.Lock()
		full, ok := w.recentMsgs[replyID]
		w.mu.Unlock()
		if ok && full != "" {
			return full
		}
	}
	return strings.TrimSpace(msg.Attributes["replyToPreview"])
}

func (w *Worker) registerCancel(taskID string, cancel context.CancelFunc) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.activeCancels[taskID] = cancel
}

func (w *Worker) unregisterCancel(taskID string) {
	w.mu.Lock()
	defer w.mu.Unlock()
	delete(w.activeCancels, taskID)
}

func (w *Worker) cancelActive(taskID string) {
	w.mu.Lock()
	cancel, ok := w.activeCancels[taskID]
	w.mu.Unlock()
	if ok && cancel != nil {
		cancel()
	}
}

func statusBadgeLabel(status string) string {
	switch status {
	case protocol.AgentTaskStatusRunning:
		return "运行中"
	case protocol.AgentTaskStatusWaitingApproval:
		return "待审批"
	case protocol.AgentTaskStatusSucceeded:
		return "已完成"
	case protocol.AgentTaskStatusFailed:
		return "失败"
	case protocol.AgentTaskStatusCancelled:
		return "已取消"
	case protocol.AgentTaskStatusTimedOut:
		return "超时"
	default:
		return status
	}
}

func statusTone(status string) string {
	switch status {
	case protocol.AgentTaskStatusSucceeded:
		return protocol.CardToneEmerald
	case protocol.AgentTaskStatusRunning, protocol.AgentTaskStatusWaitingApproval:
		return protocol.CardToneAmber
	case protocol.AgentTaskStatusFailed, protocol.AgentTaskStatusTimedOut:
		return protocol.CardToneRose
	default:
		return protocol.CardToneSlate
	}
}

func truncateOneLine(s string, maxRunes int) string {
	one := strings.Join(strings.Fields(s), " ")
	runes := []rune(one)
	if len(runes) <= maxRunes {
		return one
	}
	return string(runes[:maxRunes]) + "…"
}

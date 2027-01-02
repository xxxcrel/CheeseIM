package engine

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	"github.com/cheeseim/cheeseim-go-sdk/transport/tcpim"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type maxSeqRefresher interface {
	GetConversationMaxSeqs(ctx context.Context) ([]sdktypes.ReadSnapshot, error)
}

type maxSeqPageRefresher interface {
	GetConversationMaxSeqsPage(ctx context.Context, conversationIDs []string, cursor string, limit int) (sdktypes.ReadSnapshotPage, error)
}

type mutationSyncClient interface {
	SyncConversationMutations(ctx context.Context, conversationID string, cursor sdktypes.MessageMutationSyncCursor, limit int) (sdktypes.MessageMutationSyncResult, error)
}

type sendStatusClient interface {
	CheckPendingSendStatus(ctx context.Context, conversationID string, clientMsgIDs []string) (sdktypes.PendingSendStatusResponse, error)
}

type extendedControlClient interface {
	SetConversationSettings(ctx context.Context, req sdktypes.ConversationSettingsUpdate) error
	ListBlacklist(ctx context.Context) ([]string, error)
	BlockUser(ctx context.Context, targetUserID string) error
	UnblockUser(ctx context.Context, targetUserID string) error
	GetUserSettings(ctx context.Context) (sdktypes.UserSettings, error)
	UpdateUserSettings(ctx context.Context, receiveOpt int) error
	KickoffDevice(ctx context.Context, deviceID string) error
	KickoffAll(ctx context.Context) error
}

type remoteLogoutClient interface {
	Logout(ctx context.Context) error
}

const (
	defaultEngineMaxReliablePending = 256
	defaultEngineMaxTypingPending   = 64
	maxTextMessageBytes             = 16 * 1024
	exactClientMsgIDLen             = 16
	maxPendingSendStatusBatch       = 100
)

// SDKClient 定义 Engine 依赖的通用 IM SDK 能力边界，由 *client.Client 直接满足。
type SDKClient interface {
	Events() <-chan sdktypes.Event
	CurrentUserID() string
	LoginWithToken(ctx context.Context, imToken string) (sdktypes.BootstrapData, error)
	Reconnect(ctx context.Context) (sdktypes.BootstrapData, error)
	Close() error

	GetConversationCursor() sdktypes.ConversationSyncCursor
	UpdateConversationCursor(cursor sdktypes.ConversationSyncCursor)
	SyncConversations(ctx context.Context) (sdktypes.ConversationSyncResult, error)
	DeleteConversation(ctx context.Context, conversationID string) error

	PullMessages(ctx context.Context, ranges []sdktypes.SeqRange, limitPerConversation int64) ([]sdktypes.PulledConversationMessages, error)
	GetSyncedMaxSeq(conversationID string) int64
	GetServerMaxSeq(conversationID string) int64
	UpdateSyncedMaxSeq(conversationID string, seq int64)

	SendText(requestID, conversationID, text string) (sdktypes.Message, error)
	MarkRead(ctx context.Context, conversationID string, readSeq int64) error
	AckDeliveredWithOperationID(opID, conversationID string, deliveredSeq int64) error
	RevokeMessage(conversationID, serverMsgID, reason string) error
	SendTyping(conversationID string, action sdktypes.TypingAction) error

	AddFriend(ctx context.Context, friendUserID, message string) error
	ListFriends(ctx context.Context) ([]sdktypes.Friend, error)
	ListGroups(ctx context.Context) ([]sdktypes.Group, error)
	ListIncomingFriendRequests(ctx context.Context) ([]sdktypes.FriendRequest, error)
	ListOutgoingFriendRequests(ctx context.Context) ([]sdktypes.FriendRequest, error)
	AcceptFriendRequest(ctx context.Context, friendUserID string) error
	RejectFriendRequest(ctx context.Context, friendUserID string) error
	CancelFriendRequest(ctx context.Context, friendUserID string) error
}

// Config 定义通用客户端引擎运行配置。
type Config struct {
	// StoreFactory 为每个登录账号打开用户隔离的持久化存储；为空时回退到内存 Store。
	StoreFactory StoreFactory
	// TypingThrottle 限制同一会话连续发送 Typing START 的最小间隔，默认 2s。
	TypingThrottle time.Duration
	// EventBufferSize 为上层订阅事件缓冲大小，默认 128。
	EventBufferSize int
	// DeviceID 用于区分自身设备送达回执与对端设备送达通知。
	DeviceID string
	// Now 便于测试注入时钟，默认 time.Now。
	Now func() time.Time
}

// Engine 封装跨客户端（TUI / Desktop）通用的 IM 会话状态机、可靠送达确认、
// 撤回 Tombstone 与纯内存输入中管理。
type Engine struct {
	sdk            SDKClient
	storeFactory   StoreFactory
	typingThrottle time.Duration
	deviceID       string
	now            func() time.Time

	mu                sync.RWMutex
	state             ConnectionState
	localOnly         bool
	userID            string
	store             Store
	roster            RosterSnapshot
	typing            map[string]TypingIndicator
	lastTypingStartAt map[string]time.Time
	lastRosterSyncAt  time.Time
	mutationCursors   map[string]sdktypes.MessageMutationSyncCursor
	activeConvID      string
	loopStop          chan struct{}

	events             chan Event
	maxReliablePending int
	qmu                sync.Mutex
	reliable           []Event
	typingPending      map[string]Event
	typingOrder        []string
	pendingForceLogout *Event
	resyncPending      bool
	notify             chan struct{}
	pumpRunning        bool
	pumpStop           chan struct{}
	pumpDone           chan struct{}

	opCounter       atomic.Uint64
	goawayMigrating atomic.Bool
}

// New 创建通用 IM 客户端引擎实例。
func New(sdk SDKClient, cfg Config) *Engine {
	typingThrottle := cfg.TypingThrottle
	if typingThrottle <= 0 {
		typingThrottle = 2 * time.Second
	}
	bufSize := cfg.EventBufferSize
	if bufSize <= 0 {
		bufSize = 128
	}
	nowFn := cfg.Now
	if nowFn == nil {
		nowFn = time.Now
	}
	factory := cfg.StoreFactory
	if factory == nil {
		factory = func(string) (Store, error) {
			return NewMemoryStore(), nil
		}
	}
	return &Engine{
		sdk:                sdk,
		storeFactory:       factory,
		typingThrottle:     typingThrottle,
		deviceID:             cfg.DeviceID,
		now:                  nowFn,
		state:                ConnectionLoggedOut,
		typing:               make(map[string]TypingIndicator),
		lastTypingStartAt:    make(map[string]time.Time),
		mutationCursors:      make(map[string]sdktypes.MessageMutationSyncCursor),
		events:               make(chan Event, bufSize),
		maxReliablePending:   defaultEngineMaxReliablePending,
		typingPending:        make(map[string]Event),
		notify:               make(chan struct{}, 1),
	}
}

// Events 返回引擎向上层发布的事件通道。
func (e *Engine) Events() <-chan Event {
	return e.events
}

// Session 返回当前连接状态与登录用户快照。
func (e *Engine) Session() SessionSnapshot {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return SessionSnapshot{
		State:  e.state,
		UserID: e.userID,
	}
}

// Store 返回当前登录账号对应的本地持久化存储，未登录时返回 nil。
func (e *Engine) Store() Store {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.store
}

// SetActiveConversation 记录当前前台激活会话，用于新消息未读数判断。
func (e *Engine) SetActiveConversation(conversationID string) {
	e.mu.Lock()
	e.activeConvID = conversationID
	e.mu.Unlock()
}

// OpenLocal 仅按 storeFactory 打开并持有指定账号的本地库，不触发网络认证并保持 ConnectionDisconnected。
// 调用后可读取缓存会话/消息并通过 EnqueueText 离线入队；联网前禁止发包与回执。
func (e *Engine) OpenLocal(userID string) error {
	trimmed := strings.TrimSpace(userID)
	if trimmed == "" {
		return fmt.Errorf("%w: userID required", ErrInvalidArgument)
	}
	if err := e.ensureUserStore(trimmed); err != nil {
		return err
	}
	e.mu.Lock()
	e.localOnly = true
	e.mu.Unlock()
	e.setState(ConnectionDisconnected)
	return nil
}

func (e *Engine) isLocalOnly() bool {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.localOnly
}

// GetConversationMaxSeqsPage 分页拉取服务端最新会话 maxSeq 快照并单调推进本地 ServerMaxSeq。
func (e *Engine) GetConversationMaxSeqsPage(ctx context.Context, conversationIDs []string, cursor string, limit int) (sdktypes.ReadSnapshotPage, error) {
	refresher, ok := e.sdk.(maxSeqPageRefresher)
	if !ok {
		return sdktypes.ReadSnapshotPage{}, fmt.Errorf("sdk client does not support max-seqs paging")
	}
	page, err := refresher.GetConversationMaxSeqsPage(ctx, conversationIDs, cursor, limit)
	if err != nil {
		return sdktypes.ReadSnapshotPage{}, err
	}
	if st := e.Store(); st != nil && len(page.Items) > 0 {
		maxSeqs := make(map[string]int64, len(page.Items))
		for _, item := range page.Items {
			if item.ConversationID != "" && item.MaxSeq > maxSeqs[item.ConversationID] {
				maxSeqs[item.ConversationID] = item.MaxSeq
			}
		}
		if err := e.mergeWatermarkConversations(st, maxSeqs, nil); err != nil {
			return page, err
		}
	}
	return page, nil
}

// LoginWithToken 使用业务后端签发的 IM Token 建立长连接，并完成用户隔离存储打开、会话与控制事件同步以及待确认送达重放。
func (e *Engine) LoginWithToken(ctx context.Context, imToken string) (SessionSnapshot, error) {
	if imToken == "" {
		return SessionSnapshot{}, fmt.Errorf("%w: imToken required", ErrInvalidArgument)
	}
	e.setState(ConnectionConnecting)
	data, err := e.sdk.LoginWithToken(ctx, imToken)
	if err != nil {
		if !errors.Is(err, tcpim.ErrConnectSuperseded) {
			e.setState(ConnectionLoggedOut)
		}
		return e.Session(), err
	}
	return e.finishSessionSetup(ctx, data)
}

// Reconnect 在普通断线后手工重连，恢复会话与控制事件增量并重放待确认送达。
func (e *Engine) Reconnect(ctx context.Context) (SessionSnapshot, error) {
	e.setState(ConnectionConnecting)
	data, err := e.sdk.Reconnect(ctx)
	if err != nil {
		if !errors.Is(err, tcpim.ErrConnectSuperseded) {
			e.setState(ConnectionDisconnected)
		}
		return e.Session(), err
	}
	return e.finishSessionSetup(ctx, data)
}

// Logout 主动退出当前账号，通知服务端吊销当前 Token，关闭连接与本地存储句柄，但保留磁盘历史供下次登录恢复。
func (e *Engine) Logout() error {
	e.stopLoops()
	var closeErr error
	if remote, ok := e.sdk.(remoteLogoutClient); ok {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		closeErr = remote.Logout(ctx)
		cancel()
	} else {
		closeErr = e.sdk.Close()
	}
	e.stopEventPump()
	e.drainEvents()
	storeErr := e.resetMemorySession(ConnectionLoggedOut)
	if closeErr != nil {
		return closeErr
	}
	return storeErr
}

// Conversations 返回本地持久化的会话列表。
func (e *Engine) Conversations() ([]ConversationRecord, error) {
	st := e.Store()
	if st == nil {
		return nil, ErrStoreUnavailable
	}
	return st.ListConversations()
}

// Conversation 返回单个会话的本地持久化快照。
func (e *Engine) Conversation(conversationID string) (ConversationRecord, bool, error) {
	st := e.Store()
	if st == nil {
		return ConversationRecord{}, false, ErrStoreUnavailable
	}
	return st.GetConversation(conversationID)
}

// Messages 直接从本地持久化存储读取指定会话的消息页，不触发网络拉取。
func (e *Engine) Messages(conversationID string, beforeSeq int64, limit int) ([]MessageRecord, error) {
	st := e.Store()
	if st == nil {
		return nil, ErrStoreUnavailable
	}
	msgs, err := st.ListMessages(conversationID, beforeSeq, limit)
	if err != nil {
		return nil, err
	}
	return e.enrichMessageSenderLabels(msgs), nil
}

// Roster 返回当前内存中的好友、好友申请与群列表快照。
func (e *Engine) Roster() RosterSnapshot {
	e.mu.RLock()
	defer e.mu.RUnlock()
	return RosterSnapshot{
		Friends:          append([]sdktypes.Friend(nil), e.roster.Friends...),
		IncomingRequests: append([]sdktypes.FriendRequest(nil), e.roster.IncomingRequests...),
		OutgoingRequests: append([]sdktypes.FriendRequest(nil), e.roster.OutgoingRequests...),
		Groups:           append([]sdktypes.Group(nil), e.roster.Groups...),
	}
}

// RefreshRoster 从服务端拉取最新好友、好友申请与群列表。
func (e *Engine) RefreshRoster(ctx context.Context) (RosterSnapshot, error) {
	if e.Session().UserID == "" {
		return RosterSnapshot{}, ErrNotLoggedIn
	}
	friends, err := e.sdk.ListFriends(ctx)
	if err != nil {
		return RosterSnapshot{}, err
	}
	incoming, err := e.sdk.ListIncomingFriendRequests(ctx)
	if err != nil {
		return RosterSnapshot{}, err
	}
	outgoing, err := e.sdk.ListOutgoingFriendRequests(ctx)
	if err != nil {
		return RosterSnapshot{}, err
	}
	groups, err := e.sdk.ListGroups(ctx)
	if err != nil {
		return RosterSnapshot{}, err
	}
	snapshot := RosterSnapshot{
		Friends:          friends,
		IncomingRequests: incoming,
		OutgoingRequests: outgoing,
		Groups:           groups,
	}
	e.mu.Lock()
	e.roster = snapshot
	e.mu.Unlock()
	if st := e.Store(); st != nil {
		e.reconcileConversationTitles(st, true)
	}
	e.emit(Event{Kind: EventRosterUpdated, Roster: &snapshot})
	return snapshot, nil
}

// OpenConversation 打开会话并返回最新一页消息；按覆盖区间补齐目标窗口内所有缺口并落盘。
func (e *Engine) OpenConversation(ctx context.Context, conversationID string, limit int) ([]MessageRecord, error) {
	if conversationID == "" {
		return nil, fmt.Errorf("%w: conversationID required", ErrInvalidArgument)
	}
	if limit <= 0 {
		limit = 50
	}
	st := e.Store()
	if st == nil {
		return nil, ErrStoreUnavailable
	}
	serverMax := e.sdk.GetServerMaxSeq(conversationID)
	if conv, ok, err := st.GetConversation(conversationID); err == nil && ok && conv.ServerMaxSeq > serverMax {
		serverMax = conv.ServerMaxSeq
	}
	if localMax, err := st.GetMaxMessageSeq(conversationID); err == nil && localMax > serverMax {
		serverMax = localMax
	}
	if serverMax > 0 {
		beginSeq := serverMax - int64(limit) + 1
		if beginSeq < 1 {
			beginSeq = 1
		}
		if _, _, err := e.catchUpRange(ctx, st, conversationID, beginSeq, serverMax, int64(limit)); err != nil {
			return nil, err
		}
	}
	// 即使会话 maxSeq 未变化，打开会话时也主动同步增量 mutations 以收敛离线撤回。
	_ = e.syncConversationMutations(ctx, st, conversationID)
	msgs, err := st.ListMessages(conversationID, 0, limit)
	if err != nil {
		return nil, err
	}
	// 若本地仍存在已受理但尚未回填正式 seq 的自发消息（历史写入晚于早先覆盖游标推进），直接按窗口补拉一次以修复。
	if serverMax > 0 && hasUnsequencedAcceptedSelf(msgs) {
		beginSeq := serverMax - int64(limit) + 1
		if beginSeq < 1 {
			beginSeq = 1
		}
		if _, healed := e.pullAndMergeWithoutHolePoison(ctx, st, conversationID, beginSeq, serverMax, int64(limit)); healed {
			if refreshed, lerr := st.ListMessages(conversationID, 0, limit); lerr == nil {
				msgs = refreshed
			}
		}
	}
	if covered, supported, err := getCoveredRanges(st, conversationID); err == nil && supported {
		if contiguous := imsync.ContiguousEndFrom(covered, 1); contiguous > 0 {
			e.sdk.UpdateSyncedMaxSeq(conversationID, contiguous)
		}
	} else if localMax, err := st.GetMaxMessageSeq(conversationID); err == nil && localMax > 0 {
		e.sdk.UpdateSyncedMaxSeq(conversationID, localMax)
	}
	return e.enrichMessageSenderLabels(msgs), nil
}

// LoadOlderMessages 向上翻页加载 beforeSeq 之前的历史消息；按覆盖区间多页补拉缺口并识别合法空洞。
func (e *Engine) LoadOlderMessages(ctx context.Context, conversationID string, beforeSeq int64, limit int) ([]MessageRecord, error) {
	if conversationID == "" {
		return nil, fmt.Errorf("%w: conversationID required", ErrInvalidArgument)
	}
	if limit <= 0 {
		limit = 50
	}
	st := e.Store()
	if st == nil {
		return nil, ErrStoreUnavailable
	}
	if beforeSeq > 1 {
		endSeq := beforeSeq - 1
		beginSeq := endSeq - int64(limit) + 1
		if beginSeq < 1 {
			beginSeq = 1
		}
		if _, _, err := e.catchUpRange(ctx, st, conversationID, beginSeq, endSeq, int64(limit)); err != nil {
			return nil, err
		}
	}
	msgs, err := st.ListMessages(conversationID, beforeSeq, limit)
	if err != nil {
		return nil, err
	}
	return e.enrichMessageSenderLabels(msgs), nil
}

// SendText 发送文本消息，先以 sending 状态落盘并回推前端，等待服务端 BROKER_ACCEPTED 回执。
func (e *Engine) SendText(conversationID, text string) (MessageRecord, error) {
	if conversationID == "" || text == "" {
		return MessageRecord{}, fmt.Errorf("%w: conversationID and text required", ErrInvalidArgument)
	}
	if e.isLocalOnly() {
		return MessageRecord{}, ErrOfflineLocalOnly
	}
	st := e.Store()
	if st == nil {
		return MessageRecord{}, ErrStoreUnavailable
	}
	userID := e.Session().UserID
	if userID == "" {
		return MessageRecord{}, ErrNotLoggedIn
	}
	requestID := e.nextOpID("m")
	sent, err := e.sdk.SendText(requestID, conversationID, text)
	if err != nil {
		return MessageRecord{}, err
	}
	record := e.toMessageRecord(conversationID, sent, userID)
	record.Self = true
	record.DeliveryState = string(sdktypes.MessageDeliverySending)
	saved, err := st.UpsertMessages(conversationID, []MessageRecord{record})
	if err != nil {
		return MessageRecord{}, err
	}
	if len(saved) > 0 {
		record = saved[0]
	}
	conv := e.touchConversationPreview(st, conversationID, record, false)
	e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conversationID, Messages: []MessageRecord{record}})
	e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})
	_ = e.SendTyping(conversationID, sdktypes.TypingActionStop)
	return record, nil
}

// EnqueueText 校验正文与 intentID，原子写入本地消息与 Outbox 后在在线态尝试发送；离线或本地仅打开模式下保持 queued 留队。
func (e *Engine) EnqueueText(_ context.Context, conversationID, text, intentID string) (MessageRecord, error) {
	if conversationID == "" || text == "" {
		return MessageRecord{}, fmt.Errorf("%w: conversationID and text required", ErrInvalidArgument)
	}
	if !utf8.ValidString(text) {
		return MessageRecord{}, fmt.Errorf("%w: text must be valid UTF-8", ErrInvalidArgument)
	}
	if len(text) > maxTextMessageBytes {
		return MessageRecord{}, fmt.Errorf("%w: text exceeds %d bytes", ErrInvalidArgument, maxTextMessageBytes)
	}
	st := e.Store()
	if st == nil {
		return MessageRecord{}, ErrStoreUnavailable
	}
	userID := e.Session().UserID
	if userID == "" {
		return MessageRecord{}, ErrNotLoggedIn
	}
	intentID = strings.TrimSpace(intentID)
	if intentID == "" {
		intentID = e.nextOpID("i")
	}

	obs, hasOutbox := st.(OutboxStore)
	if hasOutbox {
		existing, found, err := obs.GetOutboxByIntent(intentID)
		if err != nil {
			return MessageRecord{}, err
		}
		if found {
			if existing.Content != text || existing.ConversationID != conversationID {
				return MessageRecord{}, fmt.Errorf("%w: intentId %q already bound to different payload", ErrInvalidArgument, intentID)
			}
			if msgs, lerr := st.ListMessages(conversationID, 0, 200); lerr == nil {
				for _, m := range msgs {
					if m.ClientMsgID == existing.ClientMsgID {
						return m, nil
					}
				}
			}
			return MessageRecord{
				ID:             existing.LocalID,
				ConversationID: existing.ConversationID,
				ClientMsgID:    existing.ClientMsgID,
				ServerMsgID:    existing.ServerMsgID,
				SenderID:       existing.SenderID,
				ContentType:    existing.ContentType,
				Content:        existing.Content,
				Self:           true,
				SendTime:       existing.CreatedAt,
				CreateTime:     existing.CreatedAt,
				DeliveryState:  string(existing.State),
			}, nil
		}
	}

	clientMsgID := e.nextOpID("m")
	if !isExactASCIIClientMsgID(clientMsgID) {
		return MessageRecord{}, fmt.Errorf("%w: generated clientMsgId must be %d ASCII bytes", ErrInvalidArgument, exactClientMsgIDLen)
	}
	nowMs := e.now().UnixMilli()
	record := MessageRecord{
		ID:             clientMsgID,
		ConversationID: conversationID,
		ClientMsgID:    clientMsgID,
		SenderID:       userID,
		ContentType:    101,
		Content:        text,
		Self:           true,
		SendTime:       nowMs,
		CreateTime:     nowMs,
		DeliveryState:  string(OutboxQueued),
	}
	entry := OutboxEntry{
		LocalID:        clientMsgID,
		IntentID:       intentID,
		ConversationID: conversationID,
		SenderID:       userID,
		ClientMsgID:    clientMsgID,
		ContentType:    101,
		Content:        text,
		State:          OutboxQueued,
		CreatedAt:      nowMs,
		UpdatedAt:      nowMs,
	}

	if hasOutbox {
		var err error
		record, entry, err = obs.EnqueueOutboxAtomic(record, entry, true)
		if err != nil {
			return MessageRecord{}, err
		}
	} else {
		saved, err := st.UpsertMessages(conversationID, []MessageRecord{record})
		if err != nil {
			return MessageRecord{}, err
		}
		if len(saved) > 0 {
			record = saved[0]
		}
	}

	conv := e.touchConversationPreview(st, conversationID, record, false)
	e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conversationID, Messages: []MessageRecord{record}})
	e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})

	if e.isLocalOnly() || e.Session().State != ConnectionConnected {
		return record, nil
	}
	if hasOutbox {
		_ = obs.UpdateOutboxState(entry.LocalID, OutboxSending, "", 1, 0, 0, "")
	}
	if _, err := e.sdk.SendText(clientMsgID, conversationID, text); err != nil {
		if hasOutbox {
			_ = obs.UpdateOutboxState(entry.LocalID, OutboxQueued, "", 0, 0, 0, err.Error())
		}
		return record, err
	}
	return record, nil
}

func isExactASCIIClientMsgID(id string) bool {
	if len(id) != exactClientMsgIDLen {
		return false
	}
	for i := 0; i < len(id); i++ {
		if id[i] < 0x20 || id[i] > 0x7e {
			return false
		}
	}
	return true
}

// MarkRead 提交会话已读高水位并推进本地 ReadSeq；仅当 readSeq 覆盖已知 maxSeq 时清零未读计数。
func (e *Engine) MarkRead(ctx context.Context, conversationID string, readSeq int64) error {
	if conversationID == "" || readSeq <= 0 {
		return fmt.Errorf("%w: conversationID and positive readSeq required", ErrInvalidArgument)
	}
	if e.isLocalOnly() {
		return ErrOfflineLocalOnly
	}
	if err := e.sdk.MarkRead(ctx, conversationID, readSeq); err != nil {
		return err
	}
	st := e.Store()
	if st == nil {
		return nil
	}
	if conv, ok, err := st.GetConversation(conversationID); err == nil && ok {
		if readSeq > conv.ReadSeq {
			conv.ReadSeq = readSeq
		}
		maxSeq := conv.ServerMaxSeq
		if conv.SyncedMaxSeq > maxSeq {
			maxSeq = conv.SyncedMaxSeq
		}
		if sdkMax := e.sdk.GetServerMaxSeq(conversationID); sdkMax > maxSeq {
			maxSeq = sdkMax
		}
		if localMax, lerr := st.GetMaxMessageSeq(conversationID); lerr == nil && localMax > maxSeq {
			maxSeq = localMax
		}
		if maxSeq <= 0 || readSeq >= maxSeq {
			conv.UnreadCount = 0
		}
		if err := st.UpsertConversations([]ConversationRecord{conv}); err != nil {
			return err
		}
		e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})
	}
	return nil
}

// RevokeMessage 请求撤回服务端消息，实际展示覆盖由服务端撤回通知幂等驱动。
func (e *Engine) RevokeMessage(conversationID, serverMsgID, reason string) error {
	if e.isLocalOnly() {
		return ErrOfflineLocalOnly
	}
	return e.sdk.RevokeMessage(conversationID, serverMsgID, reason)
}

// SendTyping 发送瞬时输入中信号；START 在节流窗口内自动去重，STOP 立即尽力发送。
func (e *Engine) SendTyping(conversationID string, action sdktypes.TypingAction) error {
	if conversationID == "" {
		return fmt.Errorf("%w: conversationID required", ErrInvalidArgument)
	}
	if e.isLocalOnly() {
		return ErrOfflineLocalOnly
	}
	if action == sdktypes.TypingActionStart {
		now := e.now()
		e.mu.Lock()
		last := e.lastTypingStartAt[conversationID]
		if !last.IsZero() && now.Sub(last) < e.typingThrottle {
			e.mu.Unlock()
			return nil
		}
		e.lastTypingStartAt[conversationID] = now
		e.mu.Unlock()
	} else if action == sdktypes.TypingActionStop {
		e.mu.Lock()
		delete(e.lastTypingStartAt, conversationID)
		e.mu.Unlock()
	}
	return e.sdk.SendTyping(conversationID, action)
}

// ActiveTyping 返回会话当前未过期的输入中提示。
func (e *Engine) ActiveTyping(conversationID string) (TypingIndicator, bool) {
	nowMs := e.now().UnixMilli()
	e.mu.RLock()
	defer e.mu.RUnlock()
	indicator, ok := e.typing[conversationID]
	if !ok || indicator.ExpiresAt <= nowMs {
		return TypingIndicator{}, false
	}
	return indicator, true
}

// DeleteConversation 先经服务端确认删除当前用户维度会话元数据，成功后才清理本地缓存。
func (e *Engine) DeleteConversation(ctx context.Context, conversationID string) error {
	if conversationID == "" {
		return fmt.Errorf("%w: conversationID required", ErrInvalidArgument)
	}
	if err := e.sdk.DeleteConversation(ctx, conversationID); err != nil {
		return err
	}
	st := e.Store()
	if st != nil {
		if err := st.DeleteConversation(conversationID); err != nil {
			return err
		}
	}
	e.mu.Lock()
	delete(e.typing, conversationID)
	delete(e.mutationCursors, conversationID)
	if e.activeConvID == conversationID {
		e.activeConvID = ""
	}
	e.mu.Unlock()
	e.emit(Event{Kind: EventConversationRemoved, ConversationID: conversationID})
	return nil
}

// AddFriend 发起好友申请。
func (e *Engine) AddFriend(ctx context.Context, friendUserID, message string) error {
	if err := e.sdk.AddFriend(ctx, friendUserID, message); err != nil {
		return err
	}
	_, _ = e.RefreshRoster(ctx)
	return nil
}

// AcceptFriendRequest 同意好友申请并刷新本地社交快照。
func (e *Engine) AcceptFriendRequest(ctx context.Context, friendUserID string) error {
	if err := e.sdk.AcceptFriendRequest(ctx, friendUserID); err != nil {
		return err
	}
	_, _ = e.RefreshRoster(ctx)
	return nil
}

// RejectFriendRequest 拒绝好友申请并刷新本地社交快照。
func (e *Engine) RejectFriendRequest(ctx context.Context, friendUserID string) error {
	if err := e.sdk.RejectFriendRequest(ctx, friendUserID); err != nil {
		return err
	}
	_, _ = e.RefreshRoster(ctx)
	return nil
}

// CancelFriendRequest 撤回发出的好友申请并刷新本地社交快照。
func (e *Engine) CancelFriendRequest(ctx context.Context, friendUserID string) error {
	if err := e.sdk.CancelFriendRequest(ctx, friendUserID); err != nil {
		return err
	}
	_, _ = e.RefreshRoster(ctx)
	return nil
}

// UpdateConversationSettings 更新会话置顶或消息接收策略，并同步更新本地持久化快照。
func (e *Engine) UpdateConversationSettings(ctx context.Context, req sdktypes.ConversationSettingsUpdate) error {
	if req.ConversationID == "" {
		return fmt.Errorf("%w: conversationID required", ErrInvalidArgument)
	}
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return fmt.Errorf("sdk client does not support conversation settings")
	}
	if err := ext.SetConversationSettings(ctx, req); err != nil {
		return err
	}
	if st := e.Store(); st != nil {
		if conv, found, err := st.GetConversation(req.ConversationID); err == nil && found {
			if req.Pinned != nil {
				conv.Pinned = *req.Pinned
			}
			if req.ReceiveOpt != nil {
				conv.ReceiveOpt = *req.ReceiveOpt
				conv.NotNotify = *req.ReceiveOpt != 0
			}
			_ = st.UpsertConversations([]ConversationRecord{conv})
			e.emit(Event{Kind: EventConversationUpdated, ConversationID: req.ConversationID, Conversation: &conv})
		}
	}
	return nil
}

// ListBlacklist 查询黑名单用户 ID 列表。
func (e *Engine) ListBlacklist(ctx context.Context) ([]string, error) {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return nil, fmt.Errorf("sdk client does not support blacklist")
	}
	return ext.ListBlacklist(ctx)
}

// BlockUser 将目标用户加入黑名单。
func (e *Engine) BlockUser(ctx context.Context, targetUserID string) error {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return fmt.Errorf("sdk client does not support blacklist")
	}
	return ext.BlockUser(ctx, targetUserID)
}

// UnblockUser 将目标用户移出黑名单。
func (e *Engine) UnblockUser(ctx context.Context, targetUserID string) error {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return fmt.Errorf("sdk client does not support blacklist")
	}
	return ext.UnblockUser(ctx, targetUserID)
}

// GetUserSettings 获取当前用户全局消息接收选项。
func (e *Engine) GetUserSettings(ctx context.Context) (sdktypes.UserSettings, error) {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return sdktypes.UserSettings{}, fmt.Errorf("sdk client does not support user settings")
	}
	return ext.GetUserSettings(ctx)
}

// UpdateUserSettings 更新当前用户全局消息接收选项。
func (e *Engine) UpdateUserSettings(ctx context.Context, receiveOpt int) error {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return fmt.Errorf("sdk client does not support user settings")
	}
	return ext.UpdateUserSettings(ctx, receiveOpt)
}

// KickoffDevice 踢下线指定设备。
func (e *Engine) KickoffDevice(ctx context.Context, deviceID string) error {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return fmt.Errorf("sdk client does not support device kickoff")
	}
	return ext.KickoffDevice(ctx, deviceID)
}

// KickoffAll 强制当前用户全端下线。
func (e *Engine) KickoffAll(ctx context.Context) error {
	ext, ok := e.sdk.(extendedControlClient)
	if !ok {
		return fmt.Errorf("sdk client does not support kickoff-all")
	}
	return ext.KickoffAll(ctx)
}

func (e *Engine) finishSessionSetup(ctx context.Context, data sdktypes.BootstrapData) (SessionSnapshot, error) {
	userID := e.sdk.CurrentUserID()
	if userID == "" {
		e.setState(ConnectionDisconnected)
		return e.Session(), ErrNotLoggedIn
	}
	if err := e.ensureUserStore(userID); err != nil {
		e.setState(ConnectionDisconnected)
		return e.Session(), err
	}
	e.setState(ConnectionSyncing)

	st := e.Store()
	if savedCursor, err := st.GetConversationCursor(); err == nil {
		e.sdk.UpdateConversationCursor(savedCursor)
	}

	if err := e.applyBootstrapData(ctx, st, data); err != nil {
		e.setState(ConnectionDisconnected)
		return e.Session(), err
	}
	if err := e.syncIncrementalConversations(ctx, st); err != nil {
		e.setState(ConnectionDisconnected)
		return e.Session(), err
	}
	// 无持久化会话视图的超级大群仅通过 max-seqs/read-snapshots 暴露，须在全量会话同步后补齐水位会话。
	if err := e.mergeWatermarkConversations(st, data.MaxSeqs, data.ReadSnapshots); err != nil {
		e.setState(ConnectionDisconnected)
		return e.Session(), err
	}
	e.seedSyncFromStore(st)
	e.syncAllConversationMutations(ctx, st)
	e.reconcilePendingSendStatus(ctx, st)
	e.replayPendingDeliveryAcks(st)
	e.mu.Lock()
	e.localOnly = false
	e.mu.Unlock()
	e.startLoops()
	e.setState(ConnectionConnected)

	roster := e.Roster()
	e.emit(Event{Kind: EventBootstrapCompleted, UserID: userID, Roster: &roster})
	return e.Session(), nil
}

func (e *Engine) seedSyncFromStore(st Store) {
	if st == nil {
		return
	}
	convs, err := st.ListConversations()
	if err != nil {
		return
	}
	for _, conv := range convs {
		covered, supported, err := getCoveredRanges(st, conv.ConversationID)
		if err == nil && supported {
			if contiguous := imsync.ContiguousEndFrom(covered, 1); contiguous > 0 {
				e.sdk.UpdateSyncedMaxSeq(conv.ConversationID, contiguous)
			}
			continue
		}
		if conv.SyncedMaxSeq > 0 {
			e.sdk.UpdateSyncedMaxSeq(conv.ConversationID, conv.SyncedMaxSeq)
		} else if localMax, err := st.GetMaxMessageSeq(conv.ConversationID); err == nil && localMax > 0 {
			e.sdk.UpdateSyncedMaxSeq(conv.ConversationID, localMax)
		}
	}
}

func (e *Engine) ensureUserStore(userID string) error {
	e.mu.Lock()
	if e.store != nil && e.userID == userID {
		e.mu.Unlock()
		return nil
	}
	prevStore := e.store
	e.store = nil
	e.userID = userID
	e.typing = make(map[string]TypingIndicator)
	e.lastTypingStartAt = make(map[string]time.Time)
	e.mutationCursors = make(map[string]sdktypes.MessageMutationSyncCursor)
	e.mu.Unlock()

	if prevStore != nil {
		_ = prevStore.Close()
	}
	newStore, err := e.storeFactory(userID)
	if err != nil {
		return err
	}
	e.mu.Lock()
	e.store = newStore
	e.mu.Unlock()
	return nil
}

func (e *Engine) applyBootstrapData(ctx context.Context, st Store, data sdktypes.BootstrapData) error {
	incoming, _ := e.sdk.ListIncomingFriendRequests(ctx)
	outgoing, _ := e.sdk.ListOutgoingFriendRequests(ctx)
	e.mu.Lock()
	e.roster = RosterSnapshot{
		Friends:          append([]sdktypes.Friend(nil), data.Friends...),
		IncomingRequests: incoming,
		OutgoingRequests: outgoing,
		Groups:           append([]sdktypes.Group(nil), data.Groups...),
	}
	e.mu.Unlock()

	convs := make([]ConversationRecord, 0, len(data.Conversations))
	for _, conv := range data.Conversations {
		record := e.toConversationRecord(conv, data.MaxSeqs[conv.ConversationID], data.ReadSnapshots[conv.ConversationID])
		convs = append(convs, record)
	}
	if len(convs) > 0 {
		if err := st.UpsertConversations(convs); err != nil {
			return err
		}
	}
	e.reconcileConversationTitles(st, false)
	if data.ConversationCursor.VersionID != "" || data.ConversationCursor.Version > 0 {
		if err := st.SetConversationCursor(data.ConversationCursor); err != nil {
			return err
		}
	}
	return nil
}

// mergeWatermarkConversations 将服务端 max-seqs/read-snapshots 返回的已授权会话（含无持久化视图的超级大群）
// 补齐或合入本地会话列表，确保禁提示与全量会话同步后仍可发现并补拉末条消息。
func (e *Engine) mergeWatermarkConversations(
	st Store,
	maxSeqs map[string]int64,
	readSnapshots map[string]sdktypes.ReadSnapshot,
) error {
	if st == nil || (len(maxSeqs) == 0 && len(readSnapshots) == 0) {
		return nil
	}
	seen := make(map[string]struct{}, len(maxSeqs)+len(readSnapshots))
	convIDs := make([]string, 0, len(maxSeqs)+len(readSnapshots))
	for convID := range readSnapshots {
		if convID == "" {
			continue
		}
		if _, ok := seen[convID]; !ok {
			seen[convID] = struct{}{}
			convIDs = append(convIDs, convID)
		}
	}
	for convID := range maxSeqs {
		if convID == "" {
			continue
		}
		if _, ok := seen[convID]; !ok {
			seen[convID] = struct{}{}
			convIDs = append(convIDs, convID)
		}
	}
	sort.Strings(convIDs)

	upserts := make([]ConversationRecord, 0, len(convIDs))
	var peerDeliveredUpdates []struct {
		convID string
		seq    int64
	}
	var peerReadUpdates []struct {
		convID string
		seq    int64
	}
	for _, convID := range convIDs {
		snap, hasSnap := readSnapshots[convID]
		targetMax := maxSeqs[convID]
		if hasSnap && snap.MaxSeq > targetMax {
			targetMax = snap.MaxSeq
		}
		if hasSnap && snap.PeerDeliveredSeq > 0 {
			peerDeliveredUpdates = append(peerDeliveredUpdates, struct {
				convID string
				seq    int64
			}{convID: convID, seq: snap.PeerDeliveredSeq})
		}
		if hasSnap && snap.PeerReadSeq > 0 {
			peerReadUpdates = append(peerReadUpdates, struct {
				convID string
				seq    int64
			}{convID: convID, seq: snap.PeerReadSeq})
		}
		existing, exists, err := st.GetConversation(convID)
		if err != nil {
			return err
		}
		if !exists {
			kind := inferConversationKind(convID)
			title := e.resolveConversationTitle(convID, "", "", kind)
			existing = ConversationRecord{
				ConversationID:   convID,
				Title:            title,
				Kind:             kind,
				ReadSeq:          snap.ReadSeq,
				ServerMaxSeq:     targetMax,
				UnreadCount:      int(snap.UnreadCount),
				PeerDeliveredSeq: snap.PeerDeliveredSeq,
				PeerReadSeq:      snap.PeerReadSeq,
			}
			upserts = append(upserts, existing)
			e.maybeScheduleGroupTitleRefresh(convID, title, kind)
			continue
		}
		changed := false
		if hasSnap && snap.ReadSeq > existing.ReadSeq {
			existing.ReadSeq = snap.ReadSeq
			changed = true
		}
		if targetMax > existing.ServerMaxSeq {
			existing.ServerMaxSeq = targetMax
			changed = true
		}
		if hasSnap && int(snap.UnreadCount) != existing.UnreadCount {
			existing.UnreadCount = int(snap.UnreadCount)
			changed = true
		}
		if hasSnap && snap.PeerDeliveredSeq > existing.PeerDeliveredSeq {
			existing.PeerDeliveredSeq = snap.PeerDeliveredSeq
			changed = true
		}
		if hasSnap && snap.PeerReadSeq > existing.PeerReadSeq {
			existing.PeerReadSeq = snap.PeerReadSeq
			changed = true
		}
		if changed {
			upserts = append(upserts, existing)
		}
	}
	if len(upserts) > 0 {
		if err := st.UpsertConversations(upserts); err != nil {
			return err
		}
	}
	for _, upd := range peerDeliveredUpdates {
		if err := st.UpdatePeerDelivered(upd.convID, upd.seq); err != nil {
			return err
		}
	}
	for _, upd := range peerReadUpdates {
		if err := st.UpdatePeerRead(upd.convID, upd.seq); err != nil {
			return err
		}
	}
	return nil
}

func (e *Engine) syncIncrementalConversations(ctx context.Context, st Store) error {
	result, err := e.sdk.SyncConversations(ctx)
	if err != nil {
		return err
	}
	if result.Full {
		existing, _ := st.ListConversations()
		keep := make(map[string]struct{}, len(result.Insert)+len(result.Update))
		for _, conv := range result.Insert {
			keep[conv.ConversationID] = struct{}{}
		}
		for _, conv := range result.Update {
			keep[conv.ConversationID] = struct{}{}
		}
		for _, conv := range existing {
			if _, ok := keep[conv.ConversationID]; !ok {
				_ = st.DeleteConversation(conv.ConversationID)
			}
		}
	}
	upserts := make([]ConversationRecord, 0, len(result.Insert)+len(result.Update))
	for _, conv := range result.Insert {
		upserts = append(upserts, e.toConversationRecord(conv, e.sdk.GetServerMaxSeq(conv.ConversationID), sdktypes.ReadSnapshot{}))
	}
	for _, conv := range result.Update {
		upserts = append(upserts, e.toConversationRecord(conv, e.sdk.GetServerMaxSeq(conv.ConversationID), sdktypes.ReadSnapshot{}))
	}
	if len(upserts) > 0 {
		if err := st.UpsertConversations(upserts); err != nil {
			return err
		}
	}
	for _, deletedID := range result.Delete {
		if err := st.DeleteConversation(deletedID); err != nil {
			return err
		}
	}
	return st.SetConversationCursor(result.ConversationSyncCursor)
}

func (e *Engine) getMutationCursor(st Store, conversationID string) sdktypes.MessageMutationSyncCursor {
	if mcs, ok := st.(MutationCursorStore); ok {
		if cursor, err := mcs.GetMutationCursor(conversationID); err == nil {
			return cursor
		}
	}
	e.mu.RLock()
	defer e.mu.RUnlock()
	return e.mutationCursors[conversationID]
}

func isMutationCursorAfter(next, prev sdktypes.MessageMutationSyncCursor) bool {
	if next.AfterCreatedAt > prev.AfterCreatedAt {
		return true
	}
	if next.AfterCreatedAt < prev.AfterCreatedAt {
		return false
	}
	return next.AfterMutationID != "" && next.AfterMutationID > prev.AfterMutationID
}

func (e *Engine) setMutationCursor(st Store, conversationID string, cursor sdktypes.MessageMutationSyncCursor) error {
	if mcs, ok := st.(MutationCursorStore); ok {
		if prev, err := mcs.GetMutationCursor(conversationID); err != nil || isMutationCursorAfter(cursor, prev) {
			if err := mcs.SetMutationCursor(conversationID, cursor); err != nil {
				return err
			}
		}
	}
	e.mu.Lock()
	if e.store == st {
		if prev, ok := e.mutationCursors[conversationID]; !ok || isMutationCursorAfter(cursor, prev) {
			e.mutationCursors[conversationID] = cursor
		}
	}
	e.mu.Unlock()
	return nil
}

func (e *Engine) syncAllConversationMutations(ctx context.Context, st Store) {
	if _, ok := e.sdk.(mutationSyncClient); !ok || st == nil {
		return
	}
	convs, err := st.ListConversations()
	if err != nil {
		return
	}
	for _, conv := range convs {
		if conv.ConversationID == "" {
			continue
		}
		if err := e.syncConversationMutations(ctx, st, conv.ConversationID); err != nil {
			e.emit(Event{Kind: EventError, ConversationID: conv.ConversationID, Err: err})
		}
	}
}

func (e *Engine) syncConversationMutations(ctx context.Context, st Store, conversationID string) error {
	mc, ok := e.sdk.(mutationSyncClient)
	if !ok || st == nil || conversationID == "" {
		return nil
	}
	cursor := e.getMutationCursor(st, conversationID)
	for guard := 0; guard < 20; guard++ {
		page, err := mc.SyncConversationMutations(ctx, conversationID, cursor, 100)
		if err != nil {
			return err
		}
		if e.Store() != st {
			return nil
		}
		for _, m := range page.Mutations {
			if m.ServerMsgID == "" {
				continue
			}
			convID := firstNonEmpty(m.ConversationID, conversationID)
			tombstone := RevokeTombstone{
				ConversationID:  convID,
				ServerMsgID:     m.ServerMsgID,
				MutationVersion: m.MutationVersion,
				RevokedBy:       firstNonEmpty(m.OperatorName, m.OperatorUserID),
				RevokedAt:       m.RevokedAt,
			}
			msg, updated, applyErr := st.ApplyRevoke(tombstone)
			if applyErr != nil {
				return applyErr
			}
			if updated {
				e.emit(Event{Kind: EventMessagesUpserted, ConversationID: convID, Messages: []MessageRecord{msg}})
			}
			rev := sdktypes.RevokeUpdate{
				ConversationID:   convID,
				ServerMsgID:      m.ServerMsgID,
				OperatorUserID:   m.OperatorUserID,
				OperatorName:     m.OperatorName,
				TargetSenderID:   m.TargetSenderID,
				TargetSenderName: m.TargetSenderName,
				RevokedAt:        m.RevokedAt,
				MutationVersion:  m.MutationVersion,
			}
			e.emit(Event{Kind: EventRevokeUpdated, ConversationID: convID, Revoke: &rev})
		}
		nextCursor := sdktypes.MessageMutationSyncCursor{
			AfterCreatedAt:  page.NextCreatedAt,
			AfterMutationID: page.NextMutationID,
		}
		advanced := isMutationCursorAfter(nextCursor, cursor)
		if advanced {
			if err := e.setMutationCursor(st, conversationID, nextCursor); err != nil {
				return err
			}
			cursor = nextCursor
		}
		if !page.HasMore || !advanced {
			return nil
		}
	}
	return nil
}

func (e *Engine) reconcilePendingSendStatus(ctx context.Context, st Store) {
	ssc, ok := e.sdk.(sendStatusClient)
	if !ok || st == nil {
		return
	}
	userID := e.Session().UserID
	obs, hasOutbox := st.(OutboxStore)

	pendingByConv := make(map[string]map[string]MessageRecord)
	clientIDsByConv := make(map[string][]string)
	outboxByClientID := make(map[string]OutboxEntry)
	addPending := func(convID, clientMsgID string, msg MessageRecord) {
		if convID == "" || clientMsgID == "" {
			return
		}
		m := pendingByConv[convID]
		if m == nil {
			m = make(map[string]MessageRecord)
			pendingByConv[convID] = m
		}
		if _, exists := m[clientMsgID]; exists {
			return
		}
		m[clientMsgID] = msg
		clientIDsByConv[convID] = append(clientIDsByConv[convID], clientMsgID)
	}

	if hasOutbox {
		entries, err := obs.ListPendingOutbox(0)
		if err == nil {
			for _, entry := range entries {
				if (entry.State != OutboxBrokerAccepted && entry.State != OutboxPendingConfirm) || entry.ClientMsgID == "" {
					continue
				}
				outboxByClientID[entry.ClientMsgID] = entry
				addPending(entry.ConversationID, entry.ClientMsgID, MessageRecord{
					ID:             entry.LocalID,
					ConversationID: entry.ConversationID,
					ClientMsgID:    entry.ClientMsgID,
					ServerMsgID:    entry.ServerMsgID,
					SenderID:       entry.SenderID,
					ContentType:    entry.ContentType,
					Content:        entry.Content,
					Self:           true,
					SendTime:       entry.CreatedAt,
					CreateTime:     entry.CreatedAt,
					DeliveryState:  string(entry.State),
				})
			}
		}
	}

	if convs, err := st.ListConversations(); err == nil {
		for _, conv := range convs {
			if conv.ConversationID == "" {
				continue
			}
			msgs, lerr := st.ListMessages(conv.ConversationID, 0, 200)
			if lerr != nil || len(msgs) == 0 {
				continue
			}
			for _, m := range msgs {
				if m.Self && m.DeliveryState == string(sdktypes.MessageDeliveryBrokerAccepted) && m.ClientMsgID != "" {
					addPending(conv.ConversationID, m.ClientMsgID, m)
				}
			}
		}
	}

	convIDs := make([]string, 0, len(clientIDsByConv))
	for convID := range clientIDsByConv {
		convIDs = append(convIDs, convID)
	}
	sort.Strings(convIDs)

	for _, convID := range convIDs {
		clientIDs := clientIDsByConv[convID]
		pendingByClientID := pendingByConv[convID]
		for start := 0; start < len(clientIDs); start += maxPendingSendStatusBatch {
			end := start + maxPendingSendStatusBatch
			if end > len(clientIDs) {
				end = len(clientIDs)
			}
			resp, err := ssc.CheckPendingSendStatus(ctx, convID, clientIDs[start:end])
			if err != nil {
				e.emit(Event{Kind: EventError, ConversationID: convID, Err: err})
				continue
			}
			if e.Store() != st {
				return
			}
			for _, item := range resp.Items {
				local, found := pendingByClientID[item.ClientMsgID]
				if !found {
					continue
				}
				entry, hasEntry := outboxByClientID[item.ClientMsgID]
				switch item.Status {
				case sdktypes.PendingSendStatusCommitted:
					var (
						saved []MessageRecord
						uerr  error
					)
					if hasOutbox && hasEntry {
						resolved, rok, rerr := obs.ResolveOutboxCommitted(item.ClientMsgID, item.ServerMsgID, item.Seq)
						if rerr == nil && rok {
							saved = []MessageRecord{resolved}
						} else {
							uerr = rerr
						}
					} else {
						if item.ServerMsgID != "" {
							local.ServerMsgID = item.ServerMsgID
						}
						if item.Seq > local.Sequence {
							local.Sequence = item.Seq
						}
						local.DeliveryState = string(sdktypes.MessageDeliveryCommitted)
						local.Status = sdktypes.MessageStatusDelivered
						saved, uerr = st.UpsertMessages(convID, []MessageRecord{local})
					}
					if uerr == nil && len(saved) > 0 {
						if saved[0].Sequence > 0 {
							updatedCovered, _ := recordCoveredSeq(st, convID, saved[0].Sequence)
							if _, isCoverage := st.(CoverageStore); isCoverage {
								if contiguous := imsync.ContiguousEndFrom(updatedCovered, 1); contiguous > 0 {
									e.sdk.UpdateSyncedMaxSeq(convID, contiguous)
								}
							} else {
								e.sdk.UpdateSyncedMaxSeq(convID, saved[0].Sequence)
							}
						}
						e.emit(Event{Kind: EventMessagesUpserted, ConversationID: convID, Messages: saved})
					}
				case sdktypes.PendingSendStatusRejected:
					if hasOutbox && hasEntry {
						_ = obs.UpdateOutboxState(entry.LocalID, OutboxFailed, firstNonEmpty(item.ServerMsgID, entry.ServerMsgID), 0, 0, item.ErrorCode, "")
					}
					_ = e.applyMessageSendRejected(st, sdktypes.MessageSendRejectedUpdate{
						ConversationID: convID,
						ServerMsgID:    firstNonEmpty(item.ServerMsgID, local.ServerMsgID),
						ClientMsgID:    item.ClientMsgID,
						SenderID:       userID,
						Code:           item.ErrorCode,
						RejectedAt:     item.RejectedAt,
					})
				case sdktypes.PendingSendStatusPending:
					if hasOutbox && hasEntry && entry.State != OutboxPendingConfirm {
						_ = obs.UpdateOutboxState(entry.LocalID, OutboxPendingConfirm, firstNonEmpty(item.ServerMsgID, entry.ServerMsgID), 0, 0, 0, "")
					}
				}
			}
		}
	}
}

func (e *Engine) replayPendingDeliveryAcks(st Store) {
	acks, err := st.PendingDeliveryAcks()
	if err != nil {
		return
	}
	userID := e.Session().UserID
	for _, ack := range acks {
		if ack.OperationID == "" || ack.DeliveredSeq <= 0 || !isCanonicalDirectConversationID(ack.ConversationID, userID) {
			continue
		}
		_ = e.sdk.AckDeliveredWithOperationID(ack.OperationID, ack.ConversationID, ack.DeliveredSeq)
	}
}

func (e *Engine) startLoops() {
	e.stopLoops()
	stop := make(chan struct{})
	e.mu.Lock()
	e.loopStop = stop
	e.mu.Unlock()

	go e.eventDrainLoop(stop)
	go e.typingSweeperLoop(stop)
}

func (e *Engine) stopLoops() {
	e.mu.Lock()
	stop := e.loopStop
	e.loopStop = nil
	e.mu.Unlock()
	if stop != nil {
		close(stop)
	}
}

func (e *Engine) eventDrainLoop(stop <-chan struct{}) {
	events := e.sdk.Events()
	if events == nil {
		return
	}
	for {
		select {
		case <-stop:
			return
		case ev, ok := <-events:
			if !ok {
				e.setState(ConnectionDisconnected)
				return
			}
			e.handleSDKEvent(ev, stop)
		}
	}
}

func (e *Engine) typingSweeperLoop(stop <-chan struct{}) {
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-stop:
			return
		case <-ticker.C:
			e.sweepExpiredTyping()
		}
	}
}

func (e *Engine) sweepExpiredTyping() {
	nowMs := e.now().UnixMilli()
	var expired []string
	e.mu.Lock()
	for convID, indicator := range e.typing {
		if indicator.ExpiresAt <= nowMs {
			delete(e.typing, convID)
			expired = append(expired, convID)
		}
	}
	e.mu.Unlock()
	for _, convID := range expired {
		e.emit(Event{Kind: EventTypingUpdated, ConversationID: convID, TypingCleared: true})
	}
}

func (e *Engine) handleSDKEvent(ev sdktypes.Event, stop <-chan struct{}) {
	switch ev.Kind {
	case sdktypes.EventKindRealtime:
		if ev.Message != nil {
			e.handleRealtimeMessageWithStop(ev.ConversationID, *ev.Message, stop)
		}
	case sdktypes.EventKindAck:
		if ev.SendAck != nil {
			e.handleSendAck(*ev.SendAck)
		}
	case sdktypes.EventKindDeliveryUpdated:
		if ev.Delivery != nil {
			e.handleDeliveryUpdate(ev.RequestID, *ev.Delivery)
		}
	case sdktypes.EventKindReadUpdated:
		if ev.Read != nil {
			e.handleReadUpdate(*ev.Read)
		}
	case sdktypes.EventKindRevokeUpdated:
		if ev.Revoke != nil {
			e.handleRevokeUpdate(*ev.Revoke)
		}
	case sdktypes.EventKindTypingUpdated:
		if ev.Typing != nil {
			e.handleTypingUpdate(*ev.Typing)
		}
	case sdktypes.EventKindRosterUpdated:
		go func() {
			ctx, cancel := ctxWithStop(stop, 10*time.Second)
			defer cancel()
			_, _ = e.RefreshRoster(ctx)
		}()
	case sdktypes.EventKindOverflow:
		e.handleEventOverflow(stop)
	case sdktypes.EventKindForcedLogout:
		e.handleForcedLogout(ev.ForceLogout)
	case sdktypes.EventKindServerGoaway:
		if ev.ServerGoaway != nil {
			e.handleServerGoaway(stop, *ev.ServerGoaway)
		}
	case sdktypes.EventKindDisconnected:
		if e.Session().State != ConnectionLoggedOut {
			e.setState(ConnectionDisconnected)
		}
	case sdktypes.EventKindError:
		e.emit(Event{Kind: EventError, RequestID: ev.RequestID, Err: ev.Err})
	}
}

func (e *Engine) handleServerGoaway(stop <-chan struct{}, goaway sdktypes.ServerGoaway) {
	if !e.goawayMigrating.CompareAndSwap(false, true) {
		return
	}
	notify := &tcpim.ServerGoawayNotify{
		Reason:              goaway.Reason,
		ReconnectDelayMinMs: goaway.ReconnectDelayMinMs,
		ReconnectDelayMaxMs: goaway.ReconnectDelayMaxMs,
		DeadlineInMs:        goaway.DeadlineInMs,
		EndpointHints:       goaway.EndpointHints,
	}
	delay := tcpim.ComputeGoawayDelay(notify, nil)
	go func() {
		defer e.goawayMigrating.Store(false)
		ctx, cancel := ctxWithStop(stop, delay+30*time.Second)
		defer cancel()
		if err := sleepWithContext(ctx, delay); err != nil {
			return
		}
		if e.isReconnectAborted() {
			return
		}
		if _, err := e.ReconnectWithBackoff(ctx, ReconnectBackoffConfig{
			BaseDelay:   200 * time.Millisecond,
			MaxDelay:    5 * time.Second,
			MaxAttempts: 5,
		}); err != nil && !errors.Is(err, ErrReconnectAborted) && !errors.Is(err, context.Canceled) {
			e.emit(Event{Kind: EventError, Err: err})
		}
	}()
}

func (e *Engine) handleEventOverflow(stop <-chan struct{}) {
	st := e.Store()
	if st == nil {
		return
	}
	ctx, cancel := ctxWithStop(stop, 15*time.Second)
	defer cancel()

	if err := e.syncIncrementalConversations(ctx, st); err != nil {
		e.emit(Event{Kind: EventError, Err: err})
	}
	// 刷新服务端各会话最新 maxSeq，确保无后续 seq 到达的尾消息也能被收敛补拉。
	if refresher, ok := e.sdk.(maxSeqRefresher); ok {
		snapshots, err := refresher.GetConversationMaxSeqs(ctx)
		if err != nil {
			e.emit(Event{Kind: EventError, Err: err})
		} else {
			for _, snap := range snapshots {
				if snap.ConversationID == "" || snap.MaxSeq <= 0 {
					continue
				}
				conv, exists, _ := st.GetConversation(snap.ConversationID)
				if !exists {
					kind := inferConversationKind(snap.ConversationID)
					conv = ConversationRecord{
						ConversationID: snap.ConversationID,
						Kind:           kind,
						Title:          e.resolveConversationTitle(snap.ConversationID, "", "", kind),
					}
				}
				if snap.MaxSeq > conv.ServerMaxSeq {
					conv.ServerMaxSeq = snap.MaxSeq
					_ = st.UpsertConversations([]ConversationRecord{conv})
				}
			}
		}
	}

	e.mu.RLock()
	activeConvID := e.activeConvID
	e.mu.RUnlock()

	if convs, err := st.ListConversations(); err == nil {
		for _, conv := range convs {
			serverMax := e.sdk.GetServerMaxSeq(conv.ConversationID)
			if conv.ServerMaxSeq > serverMax {
				serverMax = conv.ServerMaxSeq
			}
			if serverMax <= 0 {
				continue
			}
			covered, supported, _ := getCoveredRanges(st, conv.ConversationID)
			highest := imsync.HighestCoveredEnd(covered)
			if !supported && highest == 0 {
				highest, _ = st.GetMaxMessageSeq(conv.ConversationID)
			}
			var beginSeq int64
			if highest > 0 && serverMax > highest {
				beginSeq = highest + 1
			} else if highest == 0 {
				beginSeq = serverMax - 49
				if beginSeq < 1 {
					beginSeq = 1
				}
			}
			if conv.ConversationID == activeConvID {
				winStart := serverMax - 49
				if winStart < 1 {
					winStart = 1
				}
				if beginSeq == 0 || winStart < beginSeq {
					beginSeq = winStart
				}
			}
			if beginSeq <= 0 || beginSeq > serverMax {
				continue
			}
			res, upserted, err := e.catchUpRange(ctx, st, conv.ConversationID, beginSeq, serverMax, imsync.DefaultCatchUpPageLimit)
			if err != nil {
				e.emit(Event{Kind: EventError, ConversationID: conv.ConversationID, Err: err})
				continue
			}
			if len(upserted) > 0 {
				latest := upserted[len(upserted)-1]
				updatedConv := e.touchConversationPreview(st, conv.ConversationID, latest, false)
				e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conv.ConversationID, Messages: upserted})
				e.emit(Event{Kind: EventConversationUpdated, ConversationID: conv.ConversationID, Conversation: &updatedConv})
			} else if len(res.Messages) > 0 {
				userID := e.Session().UserID
				recs := make([]MessageRecord, 0, len(res.Messages))
				for _, m := range res.Messages {
					recs = append(recs, e.toMessageRecord(conv.ConversationID, m, userID))
				}
				latest := recs[len(recs)-1]
				updatedConv := e.touchConversationPreview(st, conv.ConversationID, latest, false)
				e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conv.ConversationID, Messages: recs})
				e.emit(Event{Kind: EventConversationUpdated, ConversationID: conv.ConversationID, Conversation: &updatedConv})
			}
		}
	}

	e.syncAllConversationMutations(ctx, st)
	e.reconcilePendingSendStatus(ctx, st)
	e.replayPendingDeliveryAcks(st)
	e.emit(Event{Kind: EventResyncRequired})
}

func (e *Engine) handleRealtimeMessage(conversationID string, msg sdktypes.Message) {
	e.handleRealtimeMessageWithStop(conversationID, msg, nil)
}

func (e *Engine) handleRealtimeMessageWithStop(conversationID string, msg sdktypes.Message, stop <-chan struct{}) {
	st := e.Store()
	if st == nil {
		return
	}
	// ContentType=7004 为 post-ACK 异步拒收控制通知：绝不落盘为聊天消息，绝不推进 syncedMaxSeq 或未读数。
	if msg.ContentType == sdktypes.ContentTypeMessageSendRejected {
		e.handleRealtimeMessageSendRejected(st, conversationID, msg)
		return
	}
	if conversationID == "" {
		return
	}
	userID := e.Session().UserID

	// 基于覆盖区间检测并补齐 [highestCovered+1, msg.Sequence-1] 空洞；未完成补拉不提前标记覆盖。
	covered, supported, _ := getCoveredRanges(st, conversationID)
	highestCovered := imsync.HighestCoveredEnd(covered)
	if !supported && highestCovered == 0 {
		highestCovered, _ = st.GetMaxMessageSeq(conversationID)
	}
	var repaired []MessageRecord
	if msg.Sequence > 0 && highestCovered > 0 && msg.Sequence > highestCovered+1 {
		var (
			ctx    context.Context
			cancel context.CancelFunc
		)
		if stop != nil {
			ctx, cancel = ctxWithStop(stop, 10*time.Second)
		} else {
			ctx, cancel = context.WithTimeout(context.Background(), 10*time.Second)
		}
		_, upserted, _ := e.catchUpRange(ctx, st, conversationID, highestCovered+1, msg.Sequence-1, imsync.DefaultCatchUpPageLimit)
		cancel()
		repaired = upserted
	}

	record := e.toMessageRecord(conversationID, msg, userID)
	var pendingAck *PendingDeliveryAck
	if !record.Self && record.Sequence > 0 && isCanonicalDirectConversationID(conversationID, userID) {
		pendingAck = &PendingDeliveryAck{
			OperationID:    e.nextOpID("d"),
			ConversationID: conversationID,
			DeliveredSeq:   record.Sequence,
		}
	}
	saved, err := st.SaveIncomingWithDeliveryAck(record, pendingAck)
	if err != nil {
		e.emit(Event{Kind: EventError, ConversationID: conversationID, Err: err})
		return
	}
	if saved.Sequence > 0 {
		if supported {
			updatedCovered, _ := recordCoveredSeq(st, conversationID, saved.Sequence)
			if contiguous := imsync.ContiguousEndFrom(updatedCovered, 1); contiguous > 0 {
				e.sdk.UpdateSyncedMaxSeq(conversationID, contiguous)
			}
		} else {
			e.sdk.UpdateSyncedMaxSeq(conversationID, saved.Sequence)
		}
	}
	// 只有在消息与待确认高水位原子落盘成功后，才向服务端提交设备送达 ACK。
	if pendingAck != nil {
		_ = e.sdk.AckDeliveredWithOperationID(pendingAck.OperationID, pendingAck.ConversationID, pendingAck.DeliveredSeq)
	}

	e.mu.RLock()
	incrementUnread := !saved.Self && e.activeConvID != conversationID
	e.mu.RUnlock()
	conv := e.touchConversationPreview(st, conversationID, saved, incrementUnread)
	emitted := make([]MessageRecord, 0, len(repaired)+1)
	emitted = append(emitted, repaired...)
	emitted = append(emitted, saved)
	e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conversationID, Messages: emitted})
	e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})
}

func (e *Engine) handleSendAck(ack sdktypes.SendAck) {
	st := e.Store()
	if st == nil {
		return
	}
	updated, ok, err := st.ApplySendAck(ack.ClientMsgID, ack.ServerMsgID)
	if err != nil || !ok {
		return
	}
	if obs, hasOutbox := st.(OutboxStore); hasOutbox && ack.ClientMsgID != "" {
		_ = obs.UpdateOutboxState(ack.ClientMsgID, OutboxBrokerAccepted, ack.ServerMsgID, 0, 0, 0, "")
	}
	e.emit(Event{Kind: EventMessagesUpserted, ConversationID: updated.ConversationID, Messages: []MessageRecord{updated}})
	if updated.Self && updated.Sequence == 0 && updated.ServerMsgID != "" {
		e.scheduleSelfSeqReconcile(st, updated.ConversationID)
	}
}

// scheduleSelfSeqReconcile 在 SEND_ACK 受理后短延迟补拉一次尾部窗口，为尚未收到正式 seq 的自发消息回填 seq（覆盖群聊与对端离线场景）。
func (e *Engine) scheduleSelfSeqReconcile(st Store, conversationID string) {
	if st == nil || conversationID == "" {
		return
	}
	e.mu.RLock()
	stop := e.loopStop
	e.mu.RUnlock()
	if stop == nil {
		return
	}
	go func() {
		for _, delay := range []time.Duration{250 * time.Millisecond, 800 * time.Millisecond} {
			select {
			case <-stop:
				return
			case <-time.After(delay):
			}
			if e.Store() != st {
				return
			}
			recent, _ := st.ListMessages(conversationID, 0, 50)
			if !hasUnsequencedAcceptedSelf(recent) {
				return
			}
			localMax, _ := st.GetMaxMessageSeq(conversationID)
			beginSeq := localMax - 15
			if beginSeq < 1 {
				beginSeq = 1
			}
			endSeq := localMax + 25
			ctx, cancel := ctxWithStop(stop, 6*time.Second)
			upserted, _ := e.pullAndMergeWithoutHolePoison(ctx, st, conversationID, beginSeq, endSeq, 40)
			cancel()
			if len(upserted) > 0 {
				if latest, lerr := st.GetMaxMessageSeq(conversationID); lerr == nil && latest > 0 {
					e.sdk.UpdateSyncedMaxSeq(conversationID, latest)
				}
				if conv, ok, cerr := st.GetConversation(conversationID); cerr == nil && ok {
					e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})
				}
				e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conversationID, Messages: upserted})
			}
			after, _ := st.ListMessages(conversationID, 0, 50)
			if !hasUnsequencedAcceptedSelf(after) {
				return
			}
		}
	}()
}

func (e *Engine) handleDeliveryUpdate(requestID string, update sdktypes.DeliveryUpdate) {
	st := e.Store()
	if st == nil {
		return
	}
	if requestID != "" {
		_ = st.CompleteDeliveryAck(requestID)
	}
	// 若收到的送达回执对应本账号设备且覆盖了本地 pending 高水位，也完成对应 pending。
	if update.RecipientID == e.Session().UserID {
		if pendings, err := st.PendingDeliveryAcks(); err == nil {
			for _, p := range pendings {
				if p.ConversationID == update.ConversationID && p.DeliveredSeq <= update.DeliveredSeq {
					_ = st.CompleteDeliveryAck(p.OperationID)
				}
			}
		}
		return
	}
	if err := st.UpdatePeerDelivered(update.ConversationID, update.DeliveredSeq); err != nil {
		e.emit(Event{Kind: EventError, ConversationID: update.ConversationID, Err: err})
		return
	}
	e.reconcileWatermarkSeq(st, update.ConversationID, update.DeliveredSeq)
	e.emit(Event{Kind: EventDeliveryUpdated, ConversationID: update.ConversationID, Delivery: &update})
}

func (e *Engine) handleReadUpdate(update sdktypes.ReadUpdate) {
	st := e.Store()
	if st == nil {
		return
	}
	if update.ReaderID != "" && update.ReaderID != e.Session().UserID {
		if err := st.UpdatePeerRead(update.ConversationID, update.ReadSeq); err != nil {
			e.emit(Event{Kind: EventError, ConversationID: update.ConversationID, Err: err})
			return
		}
		e.reconcileWatermarkSeq(st, update.ConversationID, update.ReadSeq)
	}
	e.emit(Event{Kind: EventReadUpdated, ConversationID: update.ConversationID, Read: &update})
}

// reconcileWatermarkSeq 当对端送达/已读水位高于本地已知最大 seq 或本地仍有未回填 seq 的自发消息时，
// 直接拉取对应窗口回填正式 seq 并应用送达/已读态；绝不因 HISTORY 异步落盘延迟而把空结果写入覆盖区间造成永久空洞。
func (e *Engine) reconcileWatermarkSeq(st Store, conversationID string, watermarkSeq int64) {
	if st == nil || conversationID == "" || watermarkSeq <= 0 {
		return
	}
	localMax, err := st.GetMaxMessageSeq(conversationID)
	if err != nil {
		return
	}
	recent, _ := st.ListMessages(conversationID, 0, 50)
	hasPendingSelf := hasUnsequencedAcceptedSelf(recent)
	if watermarkSeq <= localMax && !hasPendingSelf {
		return
	}

	targetEnd := watermarkSeq
	if localMax > targetEnd {
		targetEnd = localMax
	}
	beginSeq := localMax + 1
	if hasPendingSelf {
		// 存在更早未回填 seq 的自发消息时，向前多覆盖最近 30 条窗口以一并修复。
		windowStart := targetEnd - 30
		if windowStart < 1 {
			windowStart = 1
		}
		if windowStart < beginSeq {
			beginSeq = windowStart
		}
	}
	if beginSeq < 1 {
		beginSeq = 1
	}

	e.mu.RLock()
	stop := e.loopStop
	e.mu.RUnlock()

	runOnce := func() bool {
		var ctx context.Context
		var cancel context.CancelFunc
		if stop != nil {
			ctx, cancel = ctxWithStop(stop, 8*time.Second)
		} else {
			ctx, cancel = context.WithTimeout(context.Background(), 8*time.Second)
		}
		defer cancel()

		upserted, _ := e.pullAndMergeWithoutHolePoison(ctx, st, conversationID, beginSeq, targetEnd, imsync.DefaultCatchUpPageLimit)
		if len(upserted) > 0 {
			if latest, lerr := st.GetMaxMessageSeq(conversationID); lerr == nil && latest > 0 {
				e.sdk.UpdateSyncedMaxSeq(conversationID, latest)
			}
			if conv, ok, cerr := st.GetConversation(conversationID); cerr == nil && ok {
				if targetEnd > conv.ServerMaxSeq {
					conv.ServerMaxSeq = targetEnd
					_ = st.UpsertConversations([]ConversationRecord{conv})
				}
				e.emit(Event{Kind: EventConversationUpdated, ConversationID: conversationID, Conversation: &conv})
			}
			e.emit(Event{Kind: EventMessagesUpserted, ConversationID: conversationID, Messages: upserted})
		}

		// 检查目标水位与本地待回填自发消息是否均已收敛
		latestAfter, _ := st.GetMaxMessageSeq(conversationID)
		recentAfter, _ := st.ListMessages(conversationID, 0, 50)
		return latestAfter >= watermarkSeq && !hasUnsequencedAcceptedSelf(recentAfter)
	}

	if runOnce() {
		return
	}
	// postmaster HISTORY 异步落盘可能晚于 DELIVERY/READ 回执几十毫秒；后台短退避重试而不阻塞读循环。
	go func() {
		for _, delay := range []time.Duration{150 * time.Millisecond, 450 * time.Millisecond, 1200 * time.Millisecond} {
			if stop != nil {
				select {
				case <-stop:
					return
				case <-time.After(delay):
				}
			} else {
				time.Sleep(delay)
			}
			if e.Store() != st {
				return
			}
			if runOnce() {
				return
			}
		}
	}()
}

func (e *Engine) handleRealtimeMessageSendRejected(st Store, conversationID string, msg sdktypes.Message) {
	if len(msg.Content) == 0 {
		return
	}
	var update sdktypes.MessageSendRejectedUpdate
	if err := json.Unmarshal(msg.Content, &update); err != nil {
		e.emit(Event{Kind: EventError, ConversationID: conversationID, Err: fmt.Errorf("decode message_send_rejected: %w", err)})
		return
	}
	if update.ConversationID == "" {
		update.ConversationID = conversationID
	}
	if err := e.applyMessageSendRejected(st, update); err != nil {
		e.emit(Event{Kind: EventError, ConversationID: update.ConversationID, Err: err})
	}
}

func (e *Engine) applyMessageSendRejected(st Store, update sdktypes.MessageSendRejectedUpdate) error {
	if st == nil {
		return nil
	}
	currentUserID := e.Session().UserID
	if update.SenderID != "" && currentUserID != "" && update.SenderID != currentUserID {
		return nil
	}
	if update.ServerMsgID == "" && update.ClientMsgID == "" {
		return nil
	}

	var (
		updated MessageRecord
		changed bool
		err     error
	)
	if rs, ok := st.(SendRejectionStore); ok {
		updated, changed, err = rs.ApplySendRejected(update, currentUserID)
		if err != nil {
			return err
		}
	} else {
		updated, changed, err = applySendRejectedFallback(st, update, currentUserID)
		if err != nil {
			return err
		}
	}
	if !changed {
		return nil
	}
	convID := firstNonEmpty(updated.ConversationID, update.ConversationID)
	e.emit(Event{Kind: EventMessagesUpserted, ConversationID: convID, Messages: []MessageRecord{updated}})
	copyUpdate := update
	copyUpdate.ConversationID = convID
	e.emit(Event{Kind: EventMessageSendRejected, ConversationID: convID, SendRejected: &copyUpdate})
	return nil
}

func applySendRejectedFallback(st Store, update sdktypes.MessageSendRejectedUpdate, currentUserID string) (MessageRecord, bool, error) {
	convIDs := []string{}
	if update.ConversationID != "" {
		convIDs = append(convIDs, update.ConversationID)
	} else if convs, err := st.ListConversations(); err == nil {
		for _, conv := range convs {
			convIDs = append(convIDs, conv.ConversationID)
		}
	}
	for _, convID := range convIDs {
		msgs, err := st.ListMessages(convID, 0, 200)
		if err != nil {
			return MessageRecord{}, false, err
		}
		idx := findRejectedSelfMessage(msgs, update, currentUserID)
		if idx < 0 {
			continue
		}
		next, changed := transitionMessageToRejected(msgs[idx], update)
		if !changed {
			return msgs[idx], false, nil
		}
		saved, err := st.UpsertMessages(convID, []MessageRecord{next})
		if err != nil {
			return MessageRecord{}, false, err
		}
		if len(saved) > 0 {
			return saved[0], true, nil
		}
		return next, true, nil
	}
	return MessageRecord{}, false, nil
}

func hasUnsequencedAcceptedSelf(msgs []MessageRecord) bool {
	for _, m := range msgs {
		if m.Self && m.Sequence == 0 && m.ServerMsgID != "" && m.DeliveryState != string(sdktypes.MessageDeliveryFailed) {
			return true
		}
	}
	return false
}

// pullAndMergeWithoutHolePoison 直接向服务端拉取指定 seq 窗口并合并已返回的消息，
// 只把实际拉到的消息 seq 合并入覆盖区间，绝不对未返回消息的区间做永久空洞标记。
func (e *Engine) pullAndMergeWithoutHolePoison(
	ctx context.Context,
	st Store,
	conversationID string,
	beginSeq, endSeq, limit int64,
) ([]MessageRecord, bool) {
	if st == nil || beginSeq > endSeq || endSeq <= 0 {
		return nil, false
	}
	pulledList, err := e.sdk.PullMessages(ctx, []sdktypes.SeqRange{{
		ConversationID: conversationID,
		BeginSeq:       beginSeq,
		EndSeq:         endSeq,
	}}, limit)
	if err != nil {
		return nil, false
	}
	userID := e.Session().UserID
	var records []MessageRecord
	for _, item := range pulledList {
		if item.ConversationID != conversationID {
			continue
		}
		for _, m := range item.Messages {
			records = append(records, e.toMessageRecord(conversationID, m, userID))
		}
	}
	if len(records) == 0 {
		return nil, false
	}
	saved, err := st.UpsertMessages(conversationID, records)
	if err != nil {
		return nil, false
	}
	for _, rec := range saved {
		if rec.Sequence > 0 {
			_, _ = recordCoveredSeq(st, conversationID, rec.Sequence)
		}
	}
	return saved, len(saved) > 0
}

func (e *Engine) handleRevokeUpdate(update sdktypes.RevokeUpdate) {
	st := e.Store()
	if st == nil {
		return
	}
	tombstone := RevokeTombstone{
		ConversationID:  update.ConversationID,
		ServerMsgID:     update.ServerMsgID,
		MutationVersion: update.MutationVersion,
		RevokedBy:       firstNonEmpty(update.OperatorName, update.OperatorUserID),
		RevokedAt:       update.RevokedAt,
	}
	msg, updated, err := st.ApplyRevoke(tombstone)
	if err != nil {
		e.emit(Event{Kind: EventError, ConversationID: update.ConversationID, Err: err})
		return
	}
	if updated {
		e.emit(Event{Kind: EventMessagesUpserted, ConversationID: update.ConversationID, Messages: []MessageRecord{msg}})
	}
	e.emit(Event{Kind: EventRevokeUpdated, ConversationID: update.ConversationID, Revoke: &update})
}

func (e *Engine) handleTypingUpdate(update sdktypes.TypingUpdate) {
	if update.ConversationID == "" || update.SenderID == "" {
		return
	}
	// 忽略本账号发出的 CHAT_TYPING 回执，避免自己打字时在本地展示「正在输入」
	e.mu.RLock()
	selfID := e.userID
	e.mu.RUnlock()
	if selfID != "" && update.SenderID == selfID {
		return
	}
	nowMs := e.now().UnixMilli()
	if update.Action == sdktypes.TypingActionStop || update.ExpiresAt <= nowMs {
		e.mu.Lock()
		if current, ok := e.typing[update.ConversationID]; ok && current.SenderID == update.SenderID {
			delete(e.typing, update.ConversationID)
		}
		e.mu.Unlock()
		e.emit(Event{Kind: EventTypingUpdated, ConversationID: update.ConversationID, TypingCleared: true})
		return
	}
	indicator := TypingIndicator{
		ConversationID: update.ConversationID,
		SenderID:       update.SenderID,
		SenderLabel:    e.resolveSenderLabel(update.SenderID, ""),
		ExpiresAt:      update.ExpiresAt,
	}
	e.mu.Lock()
	e.typing[update.ConversationID] = indicator
	e.mu.Unlock()
	e.emit(Event{Kind: EventTypingUpdated, ConversationID: update.ConversationID, Typing: &indicator})
}

func (e *Engine) handleForcedLogout(fl *sdktypes.ForceLogout) {
	e.stopLoops()
	if e.sdk != nil {
		_ = e.sdk.Close()
	}
	_ = e.resetMemorySession(ConnectionLoggedOut)
	e.emit(Event{Kind: EventForcedLogout, State: ConnectionLoggedOut, ForceLogout: fl})
}

func (e *Engine) drainEvents() {
	for {
		select {
		case <-e.events:
		default:
			return
		}
	}
}

func (e *Engine) resetMemorySession(nextState ConnectionState) error {
	e.mu.Lock()
	st := e.store
	e.store = nil
	e.localOnly = false
	e.userID = ""
	e.activeConvID = ""
	e.roster = RosterSnapshot{}
	e.typing = make(map[string]TypingIndicator)
	e.lastTypingStartAt = make(map[string]time.Time)
	e.mutationCursors = make(map[string]sdktypes.MessageMutationSyncCursor)
	changed := e.state != nextState
	e.state = nextState
	e.mu.Unlock()

	var closeErr error
	if st != nil {
		closeErr = st.Close()
	}
	if changed {
		e.emit(Event{Kind: EventSessionStateChanged, State: nextState})
	}
	return closeErr
}

type engineCatchUpAdapter struct {
	engine   *Engine
	store    Store
	userID   string
	upserted []MessageRecord
}

func (a *engineCatchUpAdapter) GetCoveredRanges(conversationID string) ([]imsync.SeqInterval, error) {
	ranges, _, err := getCoveredRanges(a.store, conversationID)
	return ranges, err
}

func (a *engineCatchUpAdapter) SaveCoveredRanges(conversationID string, ranges []imsync.SeqInterval) error {
	if cs, ok := a.store.(CoverageStore); ok {
		return cs.SaveCoveredRanges(conversationID, ranges)
	}
	return nil
}

func (a *engineCatchUpAdapter) UpsertPulledMessages(conversationID string, messages []sdktypes.Message) error {
	if len(messages) == 0 {
		return nil
	}
	records := make([]MessageRecord, 0, len(messages))
	for _, m := range messages {
		records = append(records, a.engine.toMessageRecord(conversationID, m, a.userID))
	}
	saved, err := a.store.UpsertMessages(conversationID, records)
	if err != nil {
		return err
	}
	a.upserted = append(a.upserted, saved...)
	return nil
}

func (e *Engine) catchUpRange(ctx context.Context, st Store, conversationID string, beginSeq, endSeq, limit int64) (imsync.CatchUpResult, []MessageRecord, error) {
	adapter := &engineCatchUpAdapter{
		engine: e,
		store:  st,
		userID: e.Session().UserID,
	}
	res, err := imsync.CatchUpRange(ctx, e.sdk, adapter, conversationID, beginSeq, endSeq, limit)
	if contiguous := imsync.ContiguousEndFrom(res.CoveredRanges, 1); contiguous > 0 {
		e.sdk.UpdateSyncedMaxSeq(conversationID, contiguous)
	}
	return res, adapter.upserted, err
}

func getCoveredRanges(st Store, conversationID string) ([]imsync.SeqInterval, bool, error) {
	if cs, ok := st.(CoverageStore); ok {
		ranges, err := cs.GetCoveredRanges(conversationID)
		return imsync.NormalizeIntervals(ranges), true, err
	}
	return nil, false, nil
}

func recordCoveredSeq(st Store, conversationID string, seq int64) ([]imsync.SeqInterval, error) {
	if seq <= 0 {
		return nil, nil
	}
	cs, ok := st.(CoverageStore)
	if !ok {
		return nil, nil
	}
	existing, err := cs.GetCoveredRanges(conversationID)
	if err != nil {
		return nil, err
	}
	merged := imsync.MergeInterval(existing, seq, seq)
	if err := cs.SaveCoveredRanges(conversationID, merged); err != nil {
		return existing, err
	}
	return merged, nil
}

func ctxWithStop(stop <-chan struct{}, timeout time.Duration) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	if stop == nil {
		return ctx, cancel
	}
	done := make(chan struct{})
	go func() {
		select {
		case <-stop:
			cancel()
		case <-done:
		}
	}()
	return ctx, func() {
		close(done)
		cancel()
	}
}

func (e *Engine) touchConversationPreview(st Store, conversationID string, msg MessageRecord, incrementUnread bool) ConversationRecord {
	conv, ok, _ := st.GetConversation(conversationID)
	if !ok {
		kind := inferConversationKind(conversationID)
		title := e.resolveConversationTitle(conversationID, "", "", kind)
		conv = ConversationRecord{
			ConversationID: conversationID,
			Kind:           kind,
			Title:          title,
		}
		e.maybeScheduleGroupTitleRefresh(conversationID, title, kind)
	} else {
		if conv.Kind == 0 && strings.HasPrefix(conversationID, "g:") {
			conv.Kind = int(sdktypes.ConversationKindGroup)
		}
		if resolved := e.resolveConversationTitle(conversationID, conv.Title, "", conv.Kind); resolved != "" {
			conv.Title = resolved
		}
		e.maybeScheduleGroupTitleRefresh(conversationID, conv.Title, conv.Kind)
	}
	preview := sdktypes.FormatMediaPreview(msg.ContentType, msg.Content)
	if msg.Revoked {
		preview = RevokedPlaceholder
	}
	msgTime := msg.SendTime
	if msgTime == 0 {
		msgTime = msg.CreateTime
	}
	if msgTime >= conv.LastMessageTime {
		conv.LastMessagePreview = preview
		conv.LastMessageTime = msgTime
	}
	if covered, supported, err := getCoveredRanges(st, conversationID); err == nil && supported {
		conv.CoveredRanges = covered
		if contiguous := imsync.ContiguousEndFrom(covered, 1); contiguous > conv.SyncedMaxSeq {
			conv.SyncedMaxSeq = contiguous
		}
	} else if msg.Sequence > conv.SyncedMaxSeq {
		conv.SyncedMaxSeq = msg.Sequence
	}
	if msg.Sequence > conv.ServerMaxSeq {
		conv.ServerMaxSeq = msg.Sequence
	}
	if incrementUnread {
		conv.UnreadCount++
	}
	_ = st.UpsertConversations([]ConversationRecord{conv})
	return conv
}

func (e *Engine) toMessageRecord(conversationID string, msg sdktypes.Message, currentUserID string) MessageRecord {
	id := firstNonEmpty(msg.ServerMsgID, msg.ClientMsgID)
	if id == "" && msg.Sequence > 0 {
		id = fmt.Sprintf("%s:%d", conversationID, msg.Sequence)
	}
	self := currentUserID != "" && msg.SenderID == currentUserID
	deliveryState := ""
	if self && msg.Sequence > 0 {
		deliveryState = string(sdktypes.MessageDeliveryCommitted)
	}
	return MessageRecord{
		ID:             id,
		ConversationID: conversationID,
		Sequence:       msg.Sequence,
		ClientMsgID:    msg.ClientMsgID,
		ServerMsgID:    msg.ServerMsgID,
		SenderID:       msg.SenderID,
		SenderLabel:    e.resolveSenderLabel(msg.SenderID, msg.SenderName),
		ContentType:    msg.ContentType,
		Content:        string(msg.Content),
		Self:           self,
		SendTime:       msg.SendTime,
		CreateTime:     msg.CreateTime,
		Status:         msg.Status,
		DeliveryState:  deliveryState,
	}
}

func (e *Engine) resolveSenderLabel(senderID, fallbackName string) string {
	if fallbackName != "" {
		return fallbackName
	}
	e.mu.RLock()
	defer e.mu.RUnlock()
	for _, f := range e.roster.Friends {
		if f.UserID == senderID && f.DisplayName != "" {
			return f.DisplayName
		}
	}
	return senderID
}

func (e *Engine) setState(next ConnectionState) {
	e.mu.Lock()
	changed := e.state != next
	userID := e.userID
	e.state = next
	e.mu.Unlock()
	if changed {
		e.emit(Event{Kind: EventSessionStateChanged, State: next, UserID: userID})
	}
}

func (e *Engine) emit(ev Event) {
	e.qmu.Lock()
	if !e.hasPendingLocked() {
		select {
		case e.events <- ev:
			e.qmu.Unlock()
			return
		default:
		}
	}
	switch ev.Kind {
	case EventTypingUpdated:
		key := ev.ConversationID
		if _, exists := e.typingPending[key]; !exists {
			if len(e.typingOrder) >= defaultEngineMaxTypingPending {
				oldest := e.typingOrder[0]
				e.typingOrder = e.typingOrder[1:]
				delete(e.typingPending, oldest)
			}
			e.typingOrder = append(e.typingOrder, key)
		}
		e.typingPending[key] = ev
	case EventForcedLogout:
		copyEv := ev
		e.pendingForceLogout = &copyEv
	case EventResyncRequired:
		e.resyncPending = true
	default:
		if len(e.reliable) >= e.maxReliablePending {
			e.reliable = e.reliable[1:]
			e.resyncPending = true
		}
		e.reliable = append(e.reliable, ev)
	}
	e.ensureEventPumpLocked()
	e.qmu.Unlock()
	e.signalPump()
}

func (e *Engine) hasPendingLocked() bool {
	return e.pendingForceLogout != nil || len(e.reliable) > 0 || e.resyncPending || len(e.typingOrder) > 0
}

func (e *Engine) ensureEventPumpLocked() {
	if e.pumpRunning {
		return
	}
	stop := make(chan struct{})
	done := make(chan struct{})
	e.pumpRunning = true
	e.pumpStop = stop
	e.pumpDone = done
	go e.eventPumpLoop(stop, done)
}

func (e *Engine) stopEventPump() {
	e.qmu.Lock()
	if !e.pumpRunning {
		e.reliable = nil
		e.typingPending = make(map[string]Event)
		e.typingOrder = nil
		e.pendingForceLogout = nil
		e.resyncPending = false
		e.qmu.Unlock()
		return
	}
	stop := e.pumpStop
	done := e.pumpDone
	e.pumpRunning = false
	e.pumpStop = nil
	e.pumpDone = nil
	e.reliable = nil
	e.typingPending = make(map[string]Event)
	e.typingOrder = nil
	e.pendingForceLogout = nil
	e.resyncPending = false
	e.qmu.Unlock()

	close(stop)
	<-done
}

func (e *Engine) signalPump() {
	select {
	case e.notify <- struct{}{}:
	default:
	}
}

func (e *Engine) popNextEventLocked() (Event, bool) {
	if e.pendingForceLogout != nil {
		ev := *e.pendingForceLogout
		e.pendingForceLogout = nil
		return ev, true
	}
	if len(e.reliable) > 0 {
		ev := e.reliable[0]
		e.reliable = e.reliable[1:]
		return ev, true
	}
	if e.resyncPending {
		e.resyncPending = false
		return Event{Kind: EventResyncRequired}, true
	}
	if len(e.typingOrder) > 0 {
		key := e.typingOrder[0]
		e.typingOrder = e.typingOrder[1:]
		ev := e.typingPending[key]
		delete(e.typingPending, key)
		return ev, true
	}
	return Event{}, false
}

func (e *Engine) eventPumpLoop(stop <-chan struct{}, done chan struct{}) {
	defer close(done)
	for {
		e.qmu.Lock()
		ev, ok := e.popNextEventLocked()
		e.qmu.Unlock()
		if !ok {
			select {
			case <-stop:
				return
			case <-e.notify:
				continue
			}
		}
		select {
		case <-stop:
			return
		case e.events <- ev:
		}
	}
}

func (e *Engine) nextOpID(prefix string) string {
	seq := e.opCounter.Add(1)
	return fmt.Sprintf("%s%012x%03x", prefix, e.now().UnixNano()&0xffffffffffff, seq&0xfff)
}

func (e *Engine) toConversationRecord(conv sdktypes.Conversation, serverMaxSeq int64, readSnapshot sdktypes.ReadSnapshot) ConversationRecord {
	unread := conv.UnreadCount
	if readSnapshot.UnreadCount > 0 {
		unread = int(readSnapshot.UnreadCount)
	}
	maxSeq := serverMaxSeq
	if readSnapshot.MaxSeq > maxSeq {
		maxSeq = readSnapshot.MaxSeq
	}
	kind := int(conv.Kind)
	if kind == 0 && strings.HasPrefix(conv.ConversationID, "g:") {
		kind = int(sdktypes.ConversationKindGroup)
	}
	return ConversationRecord{
		ConversationID:     conv.ConversationID,
		Title:              e.resolveConversationTitle(conv.ConversationID, conv.Title, conv.TargetID, kind),
		Subtitle:           conv.Subtitle,
		Kind:               kind,
		LastMessagePreview: conv.LastMessagePreview,
		LastMessageTime:    conv.LastMessageTime,
		UnreadCount:        unread,
		ReadSeq:            readSnapshot.ReadSeq,
		ServerMaxSeq:       maxSeq,
		PeerDeliveredSeq:   readSnapshot.PeerDeliveredSeq,
		PeerReadSeq:        readSnapshot.PeerReadSeq,
		Pinned:             conv.Pinned,
		NotNotify:          conv.ReceiveOpt != 0,
		ReceiveOpt:         conv.ReceiveOpt,
	}
}

func isRawConversationID(value string) bool {
	v := strings.TrimSpace(value)
	return v == "" || strings.HasPrefix(v, "s:") || strings.HasPrefix(v, "g:") ||
		strings.HasPrefix(v, "n:") || strings.HasPrefix(v, "ng:")
}

func inferConversationKind(conversationID string) int {
	if strings.HasPrefix(conversationID, "g:") {
		return int(sdktypes.ConversationKindGroup)
	}
	return int(sdktypes.ConversationKindDirect)
}

// isCanonicalDirectConversationID 判断会话 ID 是否为规范单聊会话（s:<min>:<max>）。
func isCanonicalDirectConversationID(conversationID, selfUserID string) bool {
	if !strings.HasPrefix(conversationID, "s:") {
		return false
	}
	parts := strings.Split(conversationID, ":")
	if len(parts) != 3 {
		return false
	}
	a, b := parts[1], parts[2]
	if a == "" || b == "" || strings.TrimSpace(a) != a || strings.TrimSpace(b) != b {
		return false
	}
	if a > b {
		return false
	}
	if selfUserID != "" && a != selfUserID && b != selfUserID {
		return false
	}
	return true
}

func deriveDirectPeerID(conversationID, selfUserID string) string {
	if !strings.HasPrefix(conversationID, "s:") {
		return ""
	}
	parts := strings.Split(conversationID, ":")
	if len(parts) != 3 {
		return ""
	}
	if selfUserID != "" {
		if parts[1] == selfUserID {
			return parts[2]
		}
		if parts[2] == selfUserID {
			return parts[1]
		}
	}
	return parts[2]
}

// resolveConversationTitle 将会话标题收敛为可读名称（群名 / 好友备注或昵称 / 对端 userId），避免落盘原始 s:/g: 会话 ID。
func (e *Engine) resolveConversationTitle(conversationID, rawTitle, targetID string, kind int) string {
	raw := strings.TrimSpace(rawTitle)
	if isRawConversationID(raw) || raw == conversationID {
		raw = ""
	}

	e.mu.RLock()
	selfID := e.userID
	friends := e.roster.Friends
	groups := e.roster.Groups
	e.mu.RUnlock()

	if kind == int(sdktypes.ConversationKindGroup) || strings.HasPrefix(conversationID, "g:") {
		groupID := strings.TrimSpace(targetID)
		if isRawConversationID(groupID) {
			groupID = strings.TrimPrefix(conversationID, "g:")
		}
		for _, g := range groups {
			if g.GroupID == groupID && strings.TrimSpace(g.GroupName) != "" {
				return strings.TrimSpace(g.GroupName)
			}
		}
		if raw != "" {
			return raw
		}
		return firstNonEmpty(groupID, conversationID)
	}

	peerID := strings.TrimSpace(targetID)
	if isRawConversationID(peerID) {
		peerID = deriveDirectPeerID(conversationID, selfID)
	}
	if peerID != "" {
		for _, f := range friends {
			name := strings.TrimSpace(f.DisplayName)
			if f.UserID == peerID && name != "" && !isRawConversationID(name) {
				if name != peerID || raw == "" || raw == peerID {
					return name
				}
			}
		}
	}
	if raw != "" {
		return raw
	}
	return firstNonEmpty(peerID, conversationID)
}

// maybeScheduleGroupTitleRefresh 在收到未落入本地群列表的新群会话时异步刷新通讯录并回填真实群名（5 秒去抖）。
func (e *Engine) maybeScheduleGroupTitleRefresh(conversationID, title string, kind int) {
	if kind != int(sdktypes.ConversationKindGroup) && !strings.HasPrefix(conversationID, "g:") {
		return
	}
	groupID := strings.TrimPrefix(conversationID, "g:")
	if groupID == "" {
		return
	}
	cleanTitle := strings.TrimSpace(title)
	if cleanTitle != "" && cleanTitle != groupID && cleanTitle != conversationID {
		return
	}
	now := e.now()
	e.mu.Lock()
	if e.userID == "" || e.state == ConnectionDisconnected || (!e.lastRosterSyncAt.IsZero() && now.Sub(e.lastRosterSyncAt) < 5*time.Second) {
		e.mu.Unlock()
		return
	}
	e.lastRosterSyncAt = now
	e.mu.Unlock()
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_, _ = e.RefreshRoster(ctx)
	}()
}

// applyGroupDisplayName 将接口返回的最新群名称写入内存群列表并立即回填对应群会话标题。
func (e *Engine) applyGroupDisplayName(groupID, groupName string) {
	gid := strings.TrimSpace(groupID)
	name := strings.TrimSpace(groupName)
	if gid == "" || name == "" {
		return
	}
	e.mu.Lock()
	st := e.store
	updated := false
	for i := range e.roster.Groups {
		if e.roster.Groups[i].GroupID == gid {
			if strings.TrimSpace(e.roster.Groups[i].GroupName) != name {
				e.roster.Groups[i].GroupName = name
			}
			updated = true
			break
		}
	}
	if !updated {
		e.roster.Groups = append(e.roster.Groups, sdktypes.Group{
			GroupID:   gid,
			GroupName: name,
		})
	}
	e.mu.Unlock()
	if st != nil {
		e.reconcileConversationTitles(st, true)
	}
}

// reconcileConversationTitles 在好友/群列表刷新后回填本地已缓存会话的展示名称，修复历史落盘的原始会话 ID 或裸账号。
func (e *Engine) reconcileConversationTitles(st Store, emitUpdates bool) {
	convs, err := st.ListConversations()
	if err != nil || len(convs) == 0 {
		return
	}
	var changed []ConversationRecord
	for _, conv := range convs {
		kind := conv.Kind
		if kind == 0 && strings.HasPrefix(conv.ConversationID, "g:") {
			kind = int(sdktypes.ConversationKindGroup)
		}
		resolved := e.resolveConversationTitle(conv.ConversationID, conv.Title, "", kind)
		if resolved != "" && (resolved != conv.Title || kind != conv.Kind) {
			conv.Kind = kind
			conv.Title = resolved
			changed = append(changed, conv)
		}
	}
	if len(changed) == 0 {
		return
	}
	_ = st.UpsertConversations(changed)
	if emitUpdates {
		for i := range changed {
			c := changed[i]
			e.emit(Event{Kind: EventConversationUpdated, ConversationID: c.ConversationID, Conversation: &c})
		}
	}
}

func (e *Engine) enrichMessageSenderLabels(msgs []MessageRecord) []MessageRecord {
	if len(msgs) == 0 {
		return msgs
	}
	for i := range msgs {
		if msgs[i].SenderID == "" {
			continue
		}
		if msgs[i].SenderLabel == "" || msgs[i].SenderLabel == msgs[i].SenderID {
			if resolved := e.resolveSenderLabel(msgs[i].SenderID, ""); resolved != "" {
				msgs[i].SenderLabel = resolved
			}
		}
	}
	return msgs
}

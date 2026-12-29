package core

import (
	"context"
	"strings"
	"sync"
	"time"

	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/store"
	sdkclient "github.com/cheeseim/cheeseim-go-sdk/client"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// IncomingNotification 封装需由宿主外壳展示的收到消息通知摘要。
type IncomingNotification struct {
	ConversationID string
	ConvTitle      string
	SenderLabel    string
	Body           string
}

// Runtime 持有桌面端共享的纯 Go IM 运行时（SDK/Engine、SQLite FTS5、偏好配置与事件合批循环），不依赖任何 UI 框架。
type Runtime struct {
	authMu               sync.Mutex
	mu                   sync.RWMutex
	cfg                  config.Config
	sdk                  *sdkclient.Client
	eng                  *engine.Engine
	sqliteStore          *store.SQLiteStore
	preferences          config.Preferences
	mockBackend          *bizauth.MockBackend
	bizUserID            string
	lastIMToken          string
	activeConversationID string
	forwardStop          chan struct{}
	closed               bool

	subMu       sync.RWMutex
	nextSubID   uint64
	subscribers map[uint64]chan Event
	notifyHook  func(IncomingNotification)
}

// New 创建并启动共享 IM 核心运行时。
func New(cfg config.Config) *Runtime {
	prefs := config.LoadPreferences(cfg.DataDir)
	rt := &Runtime{
		cfg:         cfg,
		preferences: prefs,
		mockBackend: bizauth.NewMockBackend(nil),
		subscribers: make(map[uint64]chan Event),
	}
	rt.rebuildEngineLocked(cfg.APIBaseURL, cfg.TCPAddr)
	rt.restartForwarder()
	return rt
}

// SetIncomingNotificationHook 注册新消息桌面通知钩子，供不同宿主壳对接系统通知中心。
func (r *Runtime) SetIncomingNotificationHook(fn func(IncomingNotification)) {
	r.subMu.Lock()
	r.notifyHook = fn
	r.subMu.Unlock()
}

// Subscribe 订阅合批后的核心事件流；返回事件通道与取消订阅函数。
func (r *Runtime) Subscribe(bufferSize int) (<-chan Event, func()) {
	if bufferSize <= 0 {
		bufferSize = 128
	}
	ch := make(chan Event, bufferSize)
	r.subMu.Lock()
	r.nextSubID++
	id := r.nextSubID
	r.subscribers[id] = ch
	r.subMu.Unlock()

	cancel := func() {
		r.subMu.Lock()
		if existing, ok := r.subscribers[id]; ok {
			delete(r.subscribers, id)
			close(existing)
		}
		r.subMu.Unlock()
	}
	return ch, cancel
}

// Close 停止事件转发并优雅断开底层 IM 引擎。
func (r *Runtime) Close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	eng := r.eng
	stop := r.forwardStop
	r.forwardStop = nil
	r.mu.Unlock()

	if stop != nil {
		close(stop)
	}
	if eng != nil {
		_ = eng.Logout()
	}
}

// Config 返回当前运行时配置快照。
func (r *Runtime) Config() config.Config {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.cfg
}

// Engine 返回当前通用 IM 客户端引擎。
func (r *Runtime) Engine() *engine.Engine {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.eng
}

// SQLiteStore 返回当前登录用户的 SQLite 存储句柄（用于 FTS5 搜索）。
func (r *Runtime) SQLiteStore() *store.SQLiteStore {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.sqliteStore
}

// MockBackend 返回进程内模拟业务后端实例。
func (r *Runtime) MockBackend() *bizauth.MockBackend {
	return r.mockBackend
}

// Preferences 返回当前桌面偏好配置快照。
func (r *Runtime) Preferences() config.Preferences {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.preferences
}

// SavePreferences 持久化桌面偏好配置。
func (r *Runtime) SavePreferences(prefs config.Preferences) (config.Preferences, error) {
	saved, err := config.SavePreferences(r.cfg.DataDir, prefs)
	if err != nil {
		return saved, err
	}
	r.mu.Lock()
	r.preferences = saved
	r.mu.Unlock()
	return saved, nil
}

// SetReleaseWebViewOnClose 更新关闭主窗口释放渲染进程策略并落盘。
func (r *Runtime) SetReleaseWebViewOnClose(enabled bool) {
	r.mu.Lock()
	r.preferences.ReleaseWebViewOnClose = enabled
	prefs := r.preferences
	dataDir := r.cfg.DataDir
	r.mu.Unlock()
	_, _ = config.SavePreferences(dataDir, prefs)
}

// ReleaseWebViewOnClose 返回当前关闭窗口释放渲染进程策略。
func (r *Runtime) ReleaseWebViewOnClose() bool {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.preferences.ReleaseWebViewOnClose
}

// SetAuthSession 记录当前已登录业务用户与最近 IM Token，供断线重连时自动续期。
func (r *Runtime) SetAuthSession(bizUserID, imToken string) {
	r.mu.Lock()
	r.bizUserID = strings.TrimSpace(bizUserID)
	r.lastIMToken = strings.TrimSpace(imToken)
	r.mu.Unlock()
}

// ClearAuthSession 清空登录态缓存与当前活跃会话。
func (r *Runtime) ClearAuthSession() {
	r.mu.Lock()
	r.bizUserID = ""
	r.lastIMToken = ""
	r.activeConversationID = ""
	r.mu.Unlock()
}

// SetActiveConversationID 记录当前宿主窗口聚焦的会话 ID。
func (r *Runtime) SetActiveConversationID(convID string) {
	r.mu.Lock()
	r.activeConversationID = strings.TrimSpace(convID)
	r.mu.Unlock()
}

// ActiveConversationID 返回当前聚焦的会话 ID。
func (r *Runtime) ActiveConversationID() string {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.activeConversationID
}

// ReconfigureEndpoints 在登录地址变更时重建 SDK 与 Engine。
func (r *Runtime) ReconfigureEndpoints(apiBaseURL, tcpAddr string) {
	r.mu.Lock()
	if apiBaseURL == "" {
		apiBaseURL = r.cfg.APIBaseURL
	}
	if tcpAddr == "" {
		tcpAddr = r.cfg.TCPAddr
	}
	same := apiBaseURL == r.cfg.APIBaseURL && tcpAddr == r.cfg.TCPAddr && r.eng != nil
	if same {
		r.mu.Unlock()
		return
	}
	oldEng := r.eng
	r.cfg.APIBaseURL = apiBaseURL
	r.cfg.TCPAddr = tcpAddr
	r.rebuildEngineLocked(apiBaseURL, tcpAddr)
	r.mu.Unlock()

	if oldEng != nil {
		_ = oldEng.Logout()
	}
	r.restartForwarder()
}

func (r *Runtime) clearSQLiteStore() {
	r.mu.Lock()
	r.sqliteStore = nil
	r.mu.Unlock()
}

func (r *Runtime) fetchIMTokenForReconnect(ctx context.Context) (string, error) {
	r.mu.RLock()
	userID := r.bizUserID
	fallback := r.lastIMToken
	apiBase := r.cfg.APIBaseURL
	secret := r.cfg.ServerAPISecret
	deviceID := r.cfg.DeviceID
	platform := r.cfg.Platform
	r.mu.RUnlock()

	if userID == "" {
		return fallback, nil
	}
	token, _, err := r.mockBackend.IssueIMToken(ctx, apiBase, secret, userID, deviceID, bizauth.PlatformCode(platform))
	if err != nil {
		return "", err
	}
	r.mu.Lock()
	r.lastIMToken = token
	r.mu.Unlock()
	return token, nil
}

func (r *Runtime) rebuildEngineLocked(apiBaseURL, tcpAddr string) {
	sdk := sdkclient.New(sdkclient.Config{
		APIBaseURL:    apiBaseURL,
		TCPAddr:       tcpAddr,
		DeviceID:      r.cfg.DeviceID,
		Platform:      r.cfg.Platform,
		Timeout:       r.cfg.Timeout,
		TokenProvider: r.fetchIMTokenForReconnect,
	})
	eng := engine.New(sdk, engine.Config{
		DeviceID: r.cfg.DeviceID,
		StoreFactory: func(userID string) (engine.Store, error) {
			st, err := store.OpenForUser(r.cfg.DataDir, userID)
			if err != nil {
				return nil, err
			}
			r.mu.Lock()
			r.sqliteStore = st
			r.mu.Unlock()
			return st, nil
		},
	})
	r.sdk = sdk
	r.eng = eng
	r.sqliteStore = nil
}

func (r *Runtime) restartForwarder() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	prev := r.forwardStop
	stop := make(chan struct{})
	r.forwardStop = stop
	eng := r.eng
	r.mu.Unlock()

	if prev != nil {
		close(prev)
	}
	if eng == nil {
		return
	}
	go r.forwardEngineEvents(stop, eng)
}

func (r *Runtime) publish(eventType string, payload any) {
	ev := Event{Type: eventType, Data: payload}
	r.subMu.RLock()
	for _, ch := range r.subscribers {
		select {
		case ch <- ev:
		default:
			// 慢消费者满队列时跳过当前帧，避免阻塞底层引擎事件循环。
		}
	}
	r.subMu.RUnlock()
}

// forwardEngineEvents 在 24ms 窗口内合批高频消息与会话摘要变更，降低跨进程 IPC 与 UI 重绘压力。
func (r *Runtime) forwardEngineEvents(stop <-chan struct{}, eng *engine.Engine) {
	ticker := time.NewTicker(24 * time.Millisecond)
	defer ticker.Stop()

	var pending ChatBatchEvent
	dirty := false

	flush := func() {
		if !dirty {
			return
		}
		r.publish(EventChatBatch, pending)
		pending = ChatBatchEvent{}
		dirty = false
	}

	for {
		select {
		case <-stop:
			return
		case <-ticker.C:
			flush()
		case ev, ok := <-eng.Events():
			if !ok {
				flush()
				return
			}
			switch ev.Kind {
			case engine.EventSessionStateChanged:
				flush()
				r.publish(EventSessionState, SessionStateEvent{
					State:  string(ev.State),
					UserID: ev.UserID,
				})
			case engine.EventBootstrapCompleted:
				flush()
				if ev.Roster != nil {
					r.publish(EventRosterUpdated, *ev.Roster)
				}
				r.publish(EventSessionState, SessionStateEvent{
					State:  string(engine.ConnectionConnected),
					UserID: ev.UserID,
				})
			case engine.EventMessagesUpserted:
				if pending.MessagesByConv == nil {
					pending.MessagesByConv = make(map[string][]engine.MessageRecord)
				}
				pending.MessagesByConv[ev.ConversationID] = append(pending.MessagesByConv[ev.ConversationID], ev.Messages...)
				dirty = true
				r.maybeNotifyIncoming(eng, ev.ConversationID, ev.Messages)
			case engine.EventConversationUpdated:
				if ev.Conversation != nil {
					pending.Conversations = upsertConversationSlice(pending.Conversations, *ev.Conversation)
					dirty = true
				}
			case engine.EventConversationRemoved:
				pending.RemovedConversations = append(pending.RemovedConversations, ev.ConversationID)
				dirty = true
			case engine.EventDeliveryUpdated:
				if ev.Delivery != nil {
					pending.DeliveryUpdates = append(pending.DeliveryUpdates, *ev.Delivery)
					dirty = true
				}
			case engine.EventReadUpdated:
				if ev.Read != nil {
					pending.ReadUpdates = append(pending.ReadUpdates, *ev.Read)
					dirty = true
				}
			case engine.EventRevokeUpdated:
				if ev.Revoke != nil {
					pending.RevokeUpdates = append(pending.RevokeUpdates, *ev.Revoke)
					dirty = true
				}
	case engine.EventMessageSendRejected:
				if ev.SendRejected != nil {
					pending.SendRejections = append(pending.SendRejections, *ev.SendRejected)
					dirty = true
				}
			case engine.EventTypingUpdated:
				if ev.TypingCleared || ev.Typing == nil {
					r.publish(EventChatTyping, TypingEvent{
						ConversationID: ev.ConversationID,
						Cleared:        true,
					})
				} else {
					r.publish(EventChatTyping, TypingEvent{
						ConversationID: ev.ConversationID,
						SenderID:       ev.Typing.SenderID,
						SenderLabel:    ev.Typing.SenderLabel,
						ExpiresAt:      ev.Typing.ExpiresAt,
						Cleared:        false,
					})
				}
			case engine.EventRosterUpdated:
				if ev.Roster != nil {
					r.publish(EventRosterUpdated, *ev.Roster)
				}
			case engine.EventForcedLogout:
				flush()
				r.clearSQLiteStore()
				payload := ForceLogoutEvent{Reason: "forced_logout"}
				if ev.ForceLogout != nil {
					payload = ForceLogoutEvent{
						Reason:     ev.ForceLogout.Reason,
						SessionID:  ev.ForceLogout.SessionID,
						DeviceID:   ev.ForceLogout.DeviceID,
						OccurredAt: ev.ForceLogout.OccurredAt,
					}
				}
				r.publish(EventForceLogout, payload)
			case engine.EventResyncRequired:
				flush()
				if convs, err := eng.Conversations(); err == nil && len(convs) > 0 {
					r.publish(EventChatBatch, ChatBatchEvent{Conversations: convs})
				}
				r.publish(EventRosterUpdated, eng.Roster())
			case engine.EventError:
				if ev.Err != nil {
					bridgeErr := ExtractBridgeError(ev.Err)
					if bridgeErr.RequestID == "" && ev.RequestID != "" {
						bridgeErr.RequestID = ev.RequestID
					}
					msg := bridgeErr.Message
					if msg == "" {
						msg = ev.Err.Error()
					}
					r.publish(EventAppError, AppErrorEvent{
						ConversationID: ev.ConversationID,
						Code:           bridgeErr.Code,
						ErrorName:      bridgeErr.ErrorName,
						RequestID:      bridgeErr.RequestID,
						HTTPStatus:     bridgeErr.HTTPStatus,
						Kind:           bridgeErr.Kind,
						Message:        msg,
					})
				}
			}
		}
	}
}

func (r *Runtime) maybeNotifyIncoming(eng *engine.Engine, convID string, msgs []engine.MessageRecord) {
	if len(msgs) == 0 {
		return
	}
	r.subMu.RLock()
	hook := r.notifyHook
	r.subMu.RUnlock()
	if hook == nil {
		return
	}
	var latest *engine.MessageRecord
	for i := range msgs {
		if !msgs[i].Self && !msgs[i].Revoked && strings.TrimSpace(msgs[i].Content) != "" {
			latest = &msgs[i]
		}
	}
	if latest == nil {
		return
	}
	convTitle := convID
	if conv, ok, err := eng.Conversation(convID); err == nil && ok {
		if conv.NotNotify || conv.ReceiveOpt != 0 {
			return
		}
		if conv.Title != "" {
			convTitle = conv.Title
		}
	}
	sender := latest.SenderLabel
	if sender == "" {
		sender = latest.SenderID
	}
	hook(IncomingNotification{
		ConversationID: convID,
		ConvTitle:      convTitle,
		SenderLabel:    sender,
		Body:           latest.Content,
	})
}

func upsertConversationSlice(items []engine.ConversationRecord, next engine.ConversationRecord) []engine.ConversationRecord {
	for i := range items {
		if items[i].ConversationID == next.ConversationID {
			items[i] = next
			return items
		}
	}
	return append(items, next)
}

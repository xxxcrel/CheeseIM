package service

import (
	"context"
	"fmt"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/cheeseim/cheesedesk/internal/bizauth"
	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/store"
	sdkclient "github.com/cheeseim/cheeseim-go-sdk/client"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
	"github.com/wailsapp/wails/v3/pkg/services/dock"
	"github.com/wailsapp/wails/v3/pkg/services/notifications"
)

// DeskRuntime 持有桌面端唯一共享的 SDK/Engine 运行时、当前 SQLite 存储及 Wails 窗口状态。
type DeskRuntime struct {
	mu                    sync.RWMutex
	cfg                   config.Config
	app                   *application.App
	sdk                   *sdkclient.Client
	eng                   *engine.Engine
	sqliteStore           *store.SQLiteStore
	mainWindow            *application.WebviewWindow
	dockSvc               *dock.DockService
	notifySvc             *notifications.NotificationService
	ctxMenuMu             sync.Mutex
	convCtxMenu           *application.ContextMenu
	msgCtxMenu            *application.ContextMenu
	preferences           config.Preferences
	releaseWebViewOnClose bool
	quitting              bool
	forwardStop           chan struct{}
	mockBackend           *bizauth.MockBackend
	bizUserID             string
	lastIMToken           string
	activeConversationID  string
}

// NewDeskRuntime 创建桌面端共享运行时。
func NewDeskRuntime(cfg config.Config) *DeskRuntime {
	prefs := config.LoadPreferences(cfg.DataDir)
	rt := &DeskRuntime{
		cfg:                   cfg,
		preferences:           prefs,
		releaseWebViewOnClose: prefs.ReleaseWebViewOnClose,
		mockBackend:           bizauth.NewMockBackend(nil),
	}
	rt.rebuildEngineLocked(cfg.APIBaseURL, cfg.TCPAddr)
	return rt
}

// Preferences 返回当前桌面偏好配置快照。
func (r *DeskRuntime) Preferences() config.Preferences {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.preferences
}

// SavePreferences 持久化桌面偏好配置并同步托盘省内存策略。
func (r *DeskRuntime) SavePreferences(prefs config.Preferences) (config.Preferences, error) {
	saved, err := config.SavePreferences(r.cfg.DataDir, prefs)
	if err != nil {
		return saved, err
	}
	r.mu.Lock()
	r.preferences = saved
	r.releaseWebViewOnClose = saved.ReleaseWebViewOnClose
	r.mu.Unlock()
	return saved, nil
}

// MockBackend 返回进程内模拟业务后端实例。
func (r *DeskRuntime) MockBackend() *bizauth.MockBackend {
	return r.mockBackend
}

// SetAuthSession 记录当前已登录业务用户与最近 IM Token，供断线重连时自动续期。
func (r *DeskRuntime) SetAuthSession(bizUserID, imToken string) {
	r.mu.Lock()
	r.bizUserID = strings.TrimSpace(bizUserID)
	r.lastIMToken = strings.TrimSpace(imToken)
	r.mu.Unlock()
}

// SetActiveConversationID 记录当前主窗口聚焦的会话 ID，供前台静默过滤系统通知使用。
func (r *DeskRuntime) SetActiveConversationID(convID string) {
	r.mu.Lock()
	r.activeConversationID = strings.TrimSpace(convID)
	r.mu.Unlock()
}

// ClearAuthSession 清空登录态缓存。
func (r *DeskRuntime) ClearAuthSession() {
	r.mu.Lock()
	r.bizUserID = ""
	r.lastIMToken = ""
	r.activeConversationID = ""
	r.mu.Unlock()
}

// fetchIMTokenForReconnect 在断线重连时通过模拟业务后端重新向 CheeseIM 申请 IM Token；直连 Token 模式复用原 Token。
func (r *DeskRuntime) fetchIMTokenForReconnect(ctx context.Context) (string, error) {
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

// AttachApp 绑定 Wails 应用实例并启动引擎事件合批转发循环。
func (r *DeskRuntime) AttachApp(app *application.App) {
	r.mu.Lock()
	r.app = app
	r.mu.Unlock()
	r.restartForwarder()
}

// Config 返回当前运行时配置快照。
func (r *DeskRuntime) Config() config.Config {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.cfg
}

// Engine 返回当前通用 IM 客户端引擎。
func (r *DeskRuntime) Engine() *engine.Engine {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.eng
}

// SQLiteStore 返回当前登录用户的 SQLite 存储句柄（用于 FTS5 搜索）。
func (r *DeskRuntime) SQLiteStore() *store.SQLiteStore {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.sqliteStore
}

// ReconfigureEndpoints 在登录地址变更时重建 SDK 与 Engine。
func (r *DeskRuntime) ReconfigureEndpoints(apiBaseURL, tcpAddr string) {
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

// MarkQuitting 标记应用进入真正退出流程，关闭窗口时不再拦截到托盘。
func (r *DeskRuntime) MarkQuitting() {
	r.mu.Lock()
	r.quitting = true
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

// SetReleaseWebViewOnClose 控制关闭主窗口时是否销毁 WebView 以将常驻内存压低到托盘模式。
func (r *DeskRuntime) SetReleaseWebViewOnClose(enabled bool) {
	r.mu.Lock()
	r.releaseWebViewOnClose = enabled
	r.preferences.ReleaseWebViewOnClose = enabled
	prefs := r.preferences
	dataDir := r.cfg.DataDir
	r.mu.Unlock()
	_, _ = config.SavePreferences(dataDir, prefs)
}

// ReleaseWebViewOnClose 返回当前关闭窗口释放 WebView 策略。
func (r *DeskRuntime) ReleaseWebViewOnClose() bool {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.releaseWebViewOnClose
}

// ShowOrCreateMainWindow 唤醒已有主窗；若主窗已在托盘省内存模式下销毁，则瞬间重建并由 SQLite 恢复视图。
func (r *DeskRuntime) ShowOrCreateMainWindow() *application.WebviewWindow {
	r.mu.Lock()
	app := r.app
	win := r.mainWindow
	r.mu.Unlock()
	if app == nil {
		return nil
	}
	if win != nil {
		win.Show()
		win.Focus()
		return win
	}

	win = app.Window.NewWithOptions(application.WebviewWindowOptions{
		Name:             "main",
		Title:            "CheeseDesk",
		Width:            1200,
		Height:           760,
		MinWidth:         920,
		MinHeight:        600,
		BackgroundType:   application.BackgroundTypeTranslucent,
		BackgroundColour: application.NewRGBA(14, 18, 28, 0),
		Mac: application.MacWindow{
			InvisibleTitleBarHeight: 46,
			Backdrop:                application.MacBackdropLiquidGlass,
			TitleBar:                application.MacTitleBarHiddenInset,
			LiquidGlass: application.MacLiquidGlass{
				Style:    application.LiquidGlassStyleAutomatic,
				Material: application.NSVisualEffectMaterialAuto,
			},
		},
		URL: "/",
	})

	win.RegisterHook(events.Common.WindowClosing, func(e *application.WindowEvent) {
		r.mu.RLock()
		quitting := r.quitting
		release := r.releaseWebViewOnClose
		r.mu.RUnlock()
		if quitting {
			return
		}
		if !release {
			win.Hide()
			e.Cancel()
			return
		}
		// 允许窗口销毁以释放 WebView 内存，Go 引擎继续在托盘中保持 TCP 长连接。
		r.mu.Lock()
		if r.mainWindow == win {
			r.mainWindow = nil
		}
		r.mu.Unlock()
	})

	r.mu.Lock()
	r.mainWindow = win
	r.mu.Unlock()
	return win
}

// OpenPopoutConversation 为指定会话打开独立轻量副窗，关闭即销毁不留后台内存。
func (r *DeskRuntime) OpenPopoutConversation(conversationID, title string) {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	if app == nil || conversationID == "" {
		return
	}
	if title == "" {
		title = conversationID
	}
	windowURL := fmt.Sprintf("/#/popout/%s", url.PathEscape(conversationID))
	app.Window.NewWithOptions(application.WebviewWindowOptions{
		Title:            "CheeseDesk · " + title,
		Width:            580,
		Height:           700,
		MinWidth:         440,
		MinHeight:        500,
		BackgroundType:   application.BackgroundTypeTranslucent,
		BackgroundColour: application.NewRGBA(14, 18, 28, 0),
		Mac: application.MacWindow{
			InvisibleTitleBarHeight: 40,
			Backdrop:                application.MacBackdropLiquidGlass,
			TitleBar:                application.MacTitleBarHiddenInset,
			LiquidGlass: application.MacLiquidGlass{
				Style:    application.LiquidGlassStyleAutomatic,
				Material: application.NSVisualEffectMaterialAuto,
			},
		},
		URL: windowURL,
	})
}

func (r *DeskRuntime) rebuildEngineLocked(apiBaseURL, tcpAddr string) {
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

func (r *DeskRuntime) restartForwarder() {
	r.mu.Lock()
	prev := r.forwardStop
	stop := make(chan struct{})
	r.forwardStop = stop
	eng := r.eng
	app := r.app
	r.mu.Unlock()

	if prev != nil {
		close(prev)
	}
	if eng == nil || app == nil {
		return
	}
	go r.forwardEngineEvents(stop, eng, app)
}

// forwardEngineEvents 在 24ms 窗口内合批高频消息与会话摘要变更，降低 WebView IPC 与重绘压力。
func (r *DeskRuntime) forwardEngineEvents(stop <-chan struct{}, eng *engine.Engine, app *application.App) {
	ticker := time.NewTicker(24 * time.Millisecond)
	defer ticker.Stop()

	var pending ChatBatchEvent
	dirty := false

	flush := func() {
		if !dirty {
			return
		}
		app.Event.Emit(EventChatBatch, pending)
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
				app.Event.Emit(EventSessionState, SessionStateEvent{
					State:  string(ev.State),
					UserID: ev.UserID,
				})
			case engine.EventBootstrapCompleted:
				flush()
				if ev.Roster != nil {
					app.Event.Emit(EventRosterUpdated, *ev.Roster)
				}
				app.Event.Emit(EventSessionState, SessionStateEvent{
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
			case engine.EventTypingUpdated:
				if ev.TypingCleared || ev.Typing == nil {
					app.Event.Emit(EventChatTyping, TypingEvent{
						ConversationID: ev.ConversationID,
						Cleared:        true,
					})
				} else {
					app.Event.Emit(EventChatTyping, TypingEvent{
						ConversationID: ev.ConversationID,
						SenderID:       ev.Typing.SenderID,
						SenderLabel:    ev.Typing.SenderLabel,
						ExpiresAt:      ev.Typing.ExpiresAt,
						Cleared:        false,
					})
				}
			case engine.EventRosterUpdated:
				if ev.Roster != nil {
					app.Event.Emit(EventRosterUpdated, *ev.Roster)
				}
			case engine.EventForcedLogout:
				flush()
				r.SetDockBadge(0)
				r.mu.Lock()
				r.sqliteStore = nil
				r.mu.Unlock()
				payload := ForceLogoutEvent{Reason: "forced_logout"}
				if ev.ForceLogout != nil {
					payload = ForceLogoutEvent{
						Reason:     ev.ForceLogout.Reason,
						SessionID:  ev.ForceLogout.SessionID,
						DeviceID:   ev.ForceLogout.DeviceID,
						OccurredAt: ev.ForceLogout.OccurredAt,
					}
				}
				app.Event.Emit(EventForceLogout, payload)
			case engine.EventResyncRequired:
				flush()
				if convs, err := eng.Conversations(); err == nil && len(convs) > 0 {
					app.Event.Emit(EventChatBatch, ChatBatchEvent{Conversations: convs})
				}
				app.Event.Emit(EventRosterUpdated, eng.Roster())
			case engine.EventError:
				if ev.Err != nil {
					app.Event.Emit(EventAppError, AppErrorEvent{
						ConversationID: ev.ConversationID,
						Message:        ev.Err.Error(),
					})
				}
			}
		}
	}
}

func (r *DeskRuntime) maybeNotifyIncoming(eng *engine.Engine, convID string, msgs []engine.MessageRecord) {
	if len(msgs) == 0 {
		return
	}
	r.mu.RLock()
	win := r.mainWindow
	activeConv := r.activeConversationID
	r.mu.RUnlock()
	if win != nil && win.IsFocused() && activeConv == convID {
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
	r.SendIncomingMessageNotification(convID, convTitle, sender, latest.Content)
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

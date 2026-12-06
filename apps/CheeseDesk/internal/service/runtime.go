package service

import (
	"fmt"
	"net/url"
	"sync"

	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/core"
	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
	"github.com/wailsapp/wails/v3/pkg/services/dock"
	"github.com/wailsapp/wails/v3/pkg/services/notifications"
)

// DeskRuntime 作为 Wails v3 桌面壳的薄运行时适配器，核心状态与业务逻辑统一委托给 internal/core.Runtime。
type DeskRuntime struct {
	mu          sync.RWMutex
	core        *core.Runtime
	app         *application.App
	mainWindow  *application.WebviewWindow
	dockSvc     *dock.DockService
	notifySvc   *notifications.NotificationService
	ctxMenuMu   sync.Mutex
	convCtxMenu *application.ContextMenu
	msgCtxMenu  *application.ContextMenu
	quitting    bool
	unsubCore   func()
}

// NewDeskRuntime 创建持有共享 core.Runtime 的 Wails 桌面运行时。
func NewDeskRuntime(cfg config.Config) *DeskRuntime {
	c := core.New(cfg)
	rt := &DeskRuntime{core: c}
	c.SetIncomingNotificationHook(func(n core.IncomingNotification) {
		rt.mu.RLock()
		win := rt.mainWindow
		rt.mu.RUnlock()
		if win != nil && win.IsFocused() && c.ActiveConversationID() == n.ConversationID {
			return
		}
		rt.SendIncomingMessageNotification(n.ConversationID, n.ConvTitle, n.SenderLabel, n.Body)
	})
	return rt
}

// Core 返回底层纯 Go 共享运行时。
func (r *DeskRuntime) Core() *core.Runtime {
	return r.core
}

// AttachApp 绑定 Wails 应用实例并将 core 事件流桥接到 Wails 前端事件。
func (r *DeskRuntime) AttachApp(app *application.App) {
	r.mu.Lock()
	r.app = app
	if r.unsubCore != nil {
		r.unsubCore()
		r.unsubCore = nil
	}
	ch, cancel := r.core.Subscribe(256)
	r.unsubCore = cancel
	r.mu.Unlock()

	go r.bridgeCoreEvents(ch, app)
}

func (r *DeskRuntime) bridgeCoreEvents(ch <-chan core.Event, app *application.App) {
	for ev := range ch {
		switch ev.Type {
		case core.EventSessionState:
			if p, ok := ev.Data.(core.SessionStateEvent); ok {
				app.Event.Emit(EventSessionState, SessionStateEvent{State: p.State, UserID: p.UserID})
			}
		case core.EventChatBatch:
			if p, ok := ev.Data.(core.ChatBatchEvent); ok {
				app.Event.Emit(EventChatBatch, ChatBatchEvent{
					Conversations:        p.Conversations,
					RemovedConversations: p.RemovedConversations,
					MessagesByConv:       p.MessagesByConv,
					DeliveryUpdates:      p.DeliveryUpdates,
					ReadUpdates:          p.ReadUpdates,
					RevokeUpdates:        p.RevokeUpdates,
				})
			}
		case core.EventChatTyping:
			if p, ok := ev.Data.(core.TypingEvent); ok {
				app.Event.Emit(EventChatTyping, TypingEvent{
					ConversationID: p.ConversationID,
					SenderID:       p.SenderID,
					SenderLabel:    p.SenderLabel,
					ExpiresAt:      p.ExpiresAt,
					Cleared:        p.Cleared,
				})
			}
		case core.EventRosterUpdated:
			app.Event.Emit(EventRosterUpdated, ev.Data)
		case core.EventForceLogout:
			r.SetDockBadge(0)
			if p, ok := ev.Data.(core.ForceLogoutEvent); ok {
				app.Event.Emit(EventForceLogout, ForceLogoutEvent{
					Reason:     p.Reason,
					SessionID:  p.SessionID,
					DeviceID:   p.DeviceID,
					OccurredAt: p.OccurredAt,
				})
			}
		case core.EventAppError:
			if p, ok := ev.Data.(core.AppErrorEvent); ok {
				app.Event.Emit(EventAppError, AppErrorEvent{
					ConversationID: p.ConversationID,
					Message:        p.Message,
				})
			}
		}
	}
}

// Preferences 返回当前桌面偏好配置快照。
func (r *DeskRuntime) Preferences() config.Preferences {
	return r.core.Preferences()
}

// SavePreferences 持久化桌面偏好配置。
func (r *DeskRuntime) SavePreferences(prefs config.Preferences) (config.Preferences, error) {
	return r.core.SavePreferences(prefs)
}

// SetReleaseWebViewOnClose 控制关闭主窗口时是否销毁 WebView 以压低托盘内存占用。
func (r *DeskRuntime) SetReleaseWebViewOnClose(enabled bool) {
	r.core.SetReleaseWebViewOnClose(enabled)
}

// ReleaseWebViewOnClose 返回当前关闭窗口释放 WebView 策略。
func (r *DeskRuntime) ReleaseWebViewOnClose() bool {
	return r.core.ReleaseWebViewOnClose()
}

// MarkQuitting 标记应用进入真正退出流程，关闭窗口时不再拦截到托盘。
func (r *DeskRuntime) MarkQuitting() {
	r.mu.Lock()
	r.quitting = true
	unsub := r.unsubCore
	r.unsubCore = nil
	r.mu.Unlock()
	if unsub != nil {
		unsub()
	}
	r.core.Close()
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
		r.mu.RUnlock()
		release := r.core.ReleaseWebViewOnClose()
		if quitting {
			return
		}
		if !release {
			win.Hide()
			e.Cancel()
			return
		}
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

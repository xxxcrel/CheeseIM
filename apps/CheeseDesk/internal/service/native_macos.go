package service

import (
	"fmt"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/services/dock"
	"github.com/wailsapp/wails/v3/pkg/services/notifications"
)

const (
	contextMenuConversationID = "cheesedesk-conv-menu"
	contextMenuMessageID      = "cheesedesk-msg-menu"
)

// AttachNativeServices 挂载 Wails v3 原生 Dock 角标与系统通知服务，并注册点击通知跳转会话回调。
func (r *DeskRuntime) AttachNativeServices(dockSvc *dock.DockService, notifySvc *notifications.NotificationService) {
	r.mu.Lock()
	r.dockSvc = dockSvc
	r.notifySvc = notifySvc
	r.mu.Unlock()

	if notifySvc != nil {
		go func() {
			_, _ = notifySvc.RequestNotificationAuthorization()
		}()
		notifySvc.OnNotificationResponse(func(result notifications.NotificationResult) {
			if result.Error != nil {
				return
			}
			r.ShowOrCreateMainWindow()
			if raw, ok := result.Response.UserInfo["conversationId"]; ok {
				if convID, ok := raw.(string); ok && strings.TrimSpace(convID) != "" {
					r.emitNativeAction("open_conversation", convID, "")
				}
			}
		})
	}
}

// SetupApplicationMenu 构建原生 macOS 顶部菜单栏（NSMenu），统一接入系统级快捷键与原生编辑能力。
func (r *DeskRuntime) SetupApplicationMenu() {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	if app == nil {
		return
	}

	rootMenu := app.Menu.New()

	// 1. 应用菜单（macOS 顶部左侧加粗主菜单）
	appSub := rootMenu.AddSubmenu("CheeseDesk")
	appSub.AddRole(application.About)
	appSub.AddSeparator()
	appSub.Add("偏好设置...").SetAccelerator("CmdOrCtrl+,").OnClick(func(_ *application.Context) {
		r.ShowOrCreateMainWindow()
		r.emitNativeAction("open_settings", "", "")
	})
	appSub.AddSeparator()
	appSub.AddRole(application.Hide)
	appSub.AddRole(application.HideOthers)
	appSub.AddRole(application.UnHide)
	appSub.AddSeparator()
	appSub.Add("退出 CheeseDesk").SetAccelerator("CmdOrCtrl+Q").OnClick(func(_ *application.Context) {
		r.MarkQuitting()
		app.Quit()
	})

	// 2. 会话菜单
	chatSub := rootMenu.AddSubmenu("会话")
	chatSub.Add("全局搜索...").SetAccelerator("CmdOrCtrl+K").OnClick(func(_ *application.Context) {
		r.ShowOrCreateMainWindow()
		r.emitNativeAction("open_search", "", "")
	})
	chatSub.Add("发起群聊...").SetAccelerator("CmdOrCtrl+N").OnClick(func(_ *application.Context) {
		r.ShowOrCreateMainWindow()
		r.emitNativeAction("open_create_group", "", "")
	})
	chatSub.AddSeparator()
	chatSub.Add("消息会话").SetAccelerator("CmdOrCtrl+1").OnClick(func(_ *application.Context) {
		r.emitNativeAction("switch_tab", "chats", "")
	})
	chatSub.Add("联系人与黑名单").SetAccelerator("CmdOrCtrl+2").OnClick(func(_ *application.Context) {
		r.emitNativeAction("switch_tab", "contacts", "")
	})
	chatSub.Add("我的群组").SetAccelerator("CmdOrCtrl+3").OnClick(func(_ *application.Context) {
		r.emitNativeAction("switch_tab", "groups", "")
	})
	chatSub.Add("桌面设置").SetAccelerator("CmdOrCtrl+4").OnClick(func(_ *application.Context) {
		r.emitNativeAction("switch_tab", "settings", "")
	})
	chatSub.AddSeparator()
	chatSub.Add("重新连接网关").SetAccelerator("CmdOrCtrl+R").OnClick(func(_ *application.Context) {
		r.emitNativeAction("reconnect", "", "")
	})

	// 3. 显示菜单
	viewSub := rootMenu.AddSubmenu("显示")
	viewSub.Add("切换会话详情栏").SetAccelerator("CmdOrCtrl+I").OnClick(func(_ *application.Context) {
		r.ShowOrCreateMainWindow()
		r.emitNativeAction("toggle_inspector", "", "")
	})
	viewSub.Add("切换深色 / 浅色玻璃").SetAccelerator("CmdOrCtrl+Shift+T").OnClick(func(_ *application.Context) {
		r.emitNativeAction("toggle_theme", "", "")
	})
	viewSub.AddSeparator()
	viewSub.AddRole(application.ToggleFullscreen)

	// 4. 系统原生编辑与窗口菜单
	rootMenu.AddRole(application.EditMenu)
	rootMenu.AddRole(application.WindowMenu)

	app.Menu.SetApplicationMenu(rootMenu)
}

func (r *DeskRuntime) activeWindow() application.Window {
	r.mu.RLock()
	app := r.app
	mainWin := r.mainWindow
	r.mu.RUnlock()
	if app != nil {
		if cur := app.Window.Current(); cur != nil {
			return cur
		}
	}
	return mainWin
}

// SetDockBadge 同步未读消息总数到 macOS Dock 图标角标。
func (r *DeskRuntime) SetDockBadge(unreadCount int) {
	r.mu.RLock()
	dockSvc := r.dockSvc
	r.mu.RUnlock()
	if dockSvc == nil {
		return
	}
	if unreadCount <= 0 {
		_ = dockSvc.RemoveBadge()
		return
	}
	label := strconv.Itoa(unreadCount)
	if unreadCount > 99 {
		label = "99+"
	}
	_ = dockSvc.SetBadge(label)
}

// SendIncomingMessageNotification 发送原生 macOS 系统通知横幅，点击可唤醒窗口并跳转至对应会话。
func (r *DeskRuntime) SendIncomingMessageNotification(conversationID, convTitle, senderLabel, body string) {
	r.mu.RLock()
	notifySvc := r.notifySvc
	r.mu.RUnlock()
	prefs := r.core.Preferences()
	if notifySvc == nil || !prefs.DesktopNotifications {
		return
	}
	title := strings.TrimSpace(senderLabel)
	if title == "" {
		title = convTitle
	}
	if title == "" {
		title = "新消息"
	}
	subtitle := ""
	if convTitle != "" && convTitle != title {
		subtitle = convTitle
	}
	opts := notifications.NotificationOptions{
		ID:       fmt.Sprintf("im-%d", time.Now().UnixNano()),
		Title:    title,
		Subtitle: subtitle,
		Body:     strings.TrimSpace(body),
		ThreadID: conversationID,
		Data: map[string]interface{}{
			"conversationId": conversationID,
		},
	}
	if !prefs.SoundEnabled {
		opts.Sound = &notifications.NotificationSound{Silent: true}
	}
	_ = notifySvc.SendNotification(opts)
}

// ShowConversationContextMenu 在鼠标位置弹出原生 macOS NSMenu 会话右键菜单。
func (r *DeskRuntime) ShowConversationContextMenu(x, y int, convID, title string, pinned, muted bool, unreadCount int) {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	win := r.activeWindow()
	if app == nil || win == nil || convID == "" {
		return
	}

	r.ctxMenuMu.Lock()
	menu := r.convCtxMenu
	if menu == nil {
		menu = app.ContextMenu.New()
		app.ContextMenu.Add(contextMenuConversationID, menu)
		r.convCtxMenu = menu
	}
	menu.Clear()

	if unreadCount > 0 {
		menu.Add("标为已读").OnClick(func(_ *application.Context) {
			r.emitNativeAction("mark_read", convID, "")
		})
	}

	pinLabel := "置顶会话"
	if pinned {
		pinLabel = "取消置顶"
	}
	menu.Add(pinLabel).OnClick(func(_ *application.Context) {
		next := "true"
		if pinned {
			next = "false"
		}
		r.emitNativeAction("toggle_pin", convID, next)
	})

	muteLabel := "开启免打扰"
	if muted {
		muteLabel = "恢复消息提醒"
	}
	menu.Add(muteLabel).OnClick(func(_ *application.Context) {
		next := "2"
		if muted {
			next = "0"
		}
		r.emitNativeAction("set_receive_opt", convID, next)
	})

	menu.Add("在独立窗口打开").OnClick(func(_ *application.Context) {
		r.OpenPopoutConversation(convID, title)
	})

	menu.Add("复制会话 ID").OnClick(func(_ *application.Context) {
		app.Clipboard.SetText(convID)
		r.emitNativeAction("toast_info", "已复制会话 ID", "")
	})

	menu.AddSeparator()
	menu.Add("删除会话...").OnClick(func(_ *application.Context) {
		r.emitNativeAction("delete_conversation", convID, title)
	})
	menu.Update()
	r.ctxMenuMu.Unlock()

	win.OpenContextMenu(&application.ContextMenuData{
		Id:   contextMenuConversationID,
		X:    x,
		Y:    y,
		Data: convID,
	})
}

// ShowMessageContextMenu 在鼠标位置弹出原生 macOS NSMenu 消息气泡右键菜单。
func (r *DeskRuntime) ShowMessageContextMenu(x, y int, convID, serverMsgID, content string, canRevoke bool) {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	win := r.activeWindow()
	if app == nil || win == nil {
		return
	}

	r.ctxMenuMu.Lock()
	menu := r.msgCtxMenu
	if menu == nil {
		menu = app.ContextMenu.New()
		app.ContextMenu.Add(contextMenuMessageID, menu)
		r.msgCtxMenu = menu
	}
	menu.Clear()

	menu.Add("复制文本").OnClick(func(_ *application.Context) {
		app.Clipboard.SetText(content)
		r.emitNativeAction("toast_info", "已复制到系统剪贴板", "")
	})

	if serverMsgID != "" {
		menu.Add("复制消息 ID").OnClick(func(_ *application.Context) {
			app.Clipboard.SetText(serverMsgID)
			r.emitNativeAction("toast_info", "已复制消息 ID", "")
		})
	}

	if canRevoke && serverMsgID != "" {
		menu.AddSeparator()
		menu.Add("撤回消息").OnClick(func(_ *application.Context) {
			r.emitNativeAction("revoke_message", convID, serverMsgID)
		})
	}
	menu.Update()
	r.ctxMenuMu.Unlock()

	win.OpenContextMenu(&application.ContextMenuData{
		Id:   contextMenuMessageID,
		X:    x,
		Y:    y,
		Data: serverMsgID,
	})
}

// ConfirmAction 弹出原生 macOS NSAlert 确认对话框并等待用户选择。
func (r *DeskRuntime) ConfirmAction(title, message, confirmLabel, cancelLabel string, warning bool) bool {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	win := r.activeWindow()
	if app == nil {
		return true
	}
	if strings.TrimSpace(confirmLabel) == "" {
		confirmLabel = "确认"
	}
	if strings.TrimSpace(cancelLabel) == "" {
		cancelLabel = "取消"
	}

	var dialog *application.MessageDialog
	if warning {
		dialog = app.Dialog.Warning()
	} else {
		dialog = app.Dialog.Question()
	}
	dialog.SetTitle(title).SetMessage(message)
	if win != nil {
		dialog.AttachToWindow(win)
	}

	resultCh := make(chan bool, 1)
	var once sync.Once
	finish := func(v bool) {
		once.Do(func() {
			resultCh <- v
		})
	}

	cancelBtn := dialog.AddButton(cancelLabel).OnClick(func() { finish(false) })
	confirmBtn := dialog.AddButton(confirmLabel).OnClick(func() { finish(true) })
	dialog.SetCancelButton(cancelBtn)
	if warning {
		dialog.SetDefaultButton(cancelBtn)
	} else {
		dialog.SetDefaultButton(confirmBtn)
	}
	dialog.Show()

	select {
	case confirmed := <-resultCh:
		return confirmed
	case <-time.After(60 * time.Second):
		return false
	}
}

// CopyText 写入系统原生剪贴板。
func (r *DeskRuntime) CopyText(text string) bool {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	if app == nil {
		return false
	}
	return app.Clipboard.SetText(text)
}

func (r *DeskRuntime) emitNativeAction(action, payload, extra string) {
	r.mu.RLock()
	app := r.app
	r.mu.RUnlock()
	if app == nil {
		return
	}
	app.Event.Emit(EventNativeAction, NativeActionEvent{
		Action:  action,
		Payload: payload,
		Extra:   extra,
	})
}

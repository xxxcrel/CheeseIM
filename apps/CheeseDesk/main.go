package main

import (
	"context"
	"embed"
	"log"
	"net/http"
	"path/filepath"
	"strings"

	"github.com/cheeseim/cheesedesk/internal/appicon"
	"github.com/cheeseim/cheesedesk/internal/config"
	"github.com/cheeseim/cheesedesk/internal/service"
	"github.com/wailsapp/wails/v3/pkg/application"
	"github.com/wailsapp/wails/v3/pkg/events"
	"github.com/wailsapp/wails/v3/pkg/services/dock"
	"github.com/wailsapp/wails/v3/pkg/services/notifications"
)

//go:embed all:frontend/dist
var assets embed.FS

func init() {
	service.RegisterEvents()
}

func main() {
	cfg := config.Load()
	rt := service.NewDeskRuntime(cfg)

	mediaDir := filepath.Join(cfg.DataDir, "media-cache")
	mediaServer := http.StripPrefix("/local-media/", http.FileServer(http.Dir(mediaDir)))
	appIconServer := http.StripPrefix("/app-icons/", appicon.Handler())

	dockSvc := dock.New()
	notifySvc := notifications.New()
	agentSvc := service.NewAgentService()
	if err := agentSvc.Start(context.Background()); err != nil {
		log.Printf("agent-core embedded start skipped: %v", err)
	}

	app := application.New(application.Options{
		Name:         "CheeseDesk",
		Description:  "CheeseIM Lightweight Desktop Client",
		MarshalError: service.MarshalWailsError,
		Services: []application.Service{
			application.NewService(dockSvc),
			application.NewService(notifySvc),
			application.NewService(agentSvc),
			application.NewService(service.NewAuthService(rt)),
			application.NewService(service.NewChatService(rt)),
			application.NewService(service.NewRosterService(rt)),
			application.NewService(service.NewSearchService(rt)),
			application.NewService(service.NewSettingsService(rt)),
			application.NewService(service.NewWindowService(rt)),
		},
		Assets: application.AssetOptions{
			Handler: application.AssetFileServerFS(assets),
			Middleware: func(next http.Handler) http.Handler {
				return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					if strings.HasPrefix(r.URL.Path, "/local-media/") {
						mediaServer.ServeHTTP(w, r)
						return
					}
					if strings.HasPrefix(r.URL.Path, "/app-icons/") {
						appIconServer.ServeHTTP(w, r)
						return
					}
					next.ServeHTTP(w, r)
				})
			},
		},
		Mac: application.MacOptions{
			// 关闭主窗后允许应用继续驻留系统托盘维持 TCP 长连接，释放 WebView 内存。
			ApplicationShouldTerminateAfterLastWindowClosed: false,
		},
		OnShutdown: func() {
			agentSvc.Stop()
			rt.MarkQuitting()
		},
	})

	rt.AttachApp(app)
	rt.AttachNativeServices(dockSvc, notifySvc)
	rt.SetupApplicationMenu()

	tray := app.SystemTray.New()
	tray.SetLabel("CheeseIM")
	tray.SetTooltip("CheeseDesk — 轻内存桌面客户端")
	trayMenu := app.NewMenu()
	trayMenu.Add("打开 CheeseDesk").OnClick(func(_ *application.Context) {
		rt.ShowOrCreateMainWindow()
	})
	trayMenu.AddSeparator()
	trayMenu.Add("退出 CheeseDesk").OnClick(func(_ *application.Context) {
		rt.MarkQuitting()
		app.Quit()
	})
	tray.SetMenu(trayMenu)
	tray.OnClick(func() {
		rt.ShowOrCreateMainWindow()
	})
	rt.AttachTray(tray)
	rt.ApplyAppIcon(rt.Preferences().AppIcon)

	app.Event.OnApplicationEvent(events.Common.ApplicationStarted, func(_ *application.ApplicationEvent) {
		rt.ApplyAppIcon(rt.Preferences().AppIcon)
	})
	app.Event.OnApplicationEvent(events.Mac.ApplicationShouldHandleReopen, func(_ *application.ApplicationEvent) {
		rt.ShowOrCreateMainWindow()
	})

	rt.ShowOrCreateMainWindow()

	if err := app.Run(); err != nil {
		log.Fatal(err)
	}
}

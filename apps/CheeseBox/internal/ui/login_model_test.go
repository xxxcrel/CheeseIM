package ui

import (
	"strings"
	"testing"

	tea "github.com/charmbracelet/bubbletea"

	"github.com/cheeseim/cheesebox/internal/config"
)

func TestLoginModelDefaultsAndSubmit(t *testing.T) {
	model := NewLoginModel()

	values := model.Values()
	if values[0] != "" || values[1] != "" {
		t.Fatalf("unexpected values = %#v", values)
	}
	if model.Mode() != LoginModeQuickDev {
		t.Fatalf("mode = %v, want LoginModeQuickDev", model.Mode())
	}

	_, cmd := model.Update(tea.KeyMsg{Type: tea.KeyEnter})
	msg := cmd()
	if _, ok := msg.(LoginSubmittedMsg); !ok {
		t.Fatalf("msg = %#v, want LoginSubmittedMsg", msg)
	}
}

func TestLoginModelTabCyclesFocusAndModeToggle(t *testing.T) {
	model := NewLoginModel()
	updated, _ := model.Update(tea.KeyMsg{Type: tea.KeyTab})
	model = updated.(LoginModel)
	if model.Focus() != 1 {
		t.Fatalf("focus = %d, want 1", model.Focus())
	}

	updated, _ = model.Update(tea.KeyMsg{Type: tea.KeyF2})
	model = updated.(LoginModel)
	if model.Mode() != LoginModeToken {
		t.Fatalf("mode = %v, want LoginModeToken", model.Mode())
	}
}

func TestLoginModelViewHidesSubtitleAndEndpointsByDefault(t *testing.T) {
	model := NewLoginModel()
	model.SetConfig(config.RuntimeConfig{
		APIBaseURL:      "http://127.0.0.1:18079",
		TCPAddr:         "127.0.0.1:5148",
		DeviceID:        "cheesebox-dev",
		ServerAPISecret: config.DefaultServerAPISecret,
	})
	model.SetError("invalid token")
	view := model.View()
	if !strings.Contains(view, "CheeseBox") || !strings.Contains(view, "Quick Dev") || !strings.Contains(view, "IM Token") {
		t.Fatalf("view = %q", view)
	}
	if !strings.Contains(view, "连接设置") {
		t.Fatalf("expected connection settings option in view, got %q", view)
	}
	if strings.Contains(view, "终端工作台") || strings.Contains(view, "Terminal Workspace") {
		t.Fatalf("login subtitle should be removed, got %q", view)
	}
	if strings.Contains(view, "http://127.0.0.1:18079") || strings.Contains(view, "127.0.0.1:5148") {
		t.Fatalf("endpoints should stay inside connection settings panel, got %q", view)
	}
	if !strings.Contains(view, "invalid token") {
		t.Fatalf("expected inline error in view, got %q", view)
	}
}

func TestLoginModelConnectionSettingsEditAndSave(t *testing.T) {
	model := NewLoginModel()
	model.SetConfig(config.RuntimeConfig{
		APIBaseURL:      config.DefaultAPIBaseURL,
		TCPAddr:         config.DefaultTCPAddr,
		DeviceID:        config.DefaultDeviceID,
		Platform:        config.DefaultPlatform,
		ServerAPISecret: config.DefaultServerAPISecret,
	})

	// F3 打开连接设置面板
	u, _ := model.Update(tea.KeyMsg{Type: tea.KeyF3})
	model = u.(LoginModel)
	if !model.SettingsOpen() {
		t.Fatal("expected settings panel to open on F3")
	}
	if !strings.Contains(model.View(), "http://127.0.0.1:18079") {
		t.Fatalf("expected endpoint input in settings view, got %q", model.View())
	}

	model.settingInputs[0].SetValue("http://10.0.0.8:18079")
	model.settingInputs[1].SetValue("10.0.0.8:5148")
	model.settingInputs[2].SetValue("box-custom")
	model.settingInputs[3].SetValue("custom-s2s-secret")

	u, cmd := model.Update(tea.KeyMsg{Type: tea.KeyEnter})
	model = u.(LoginModel)
	if model.SettingsOpen() {
		t.Fatal("expected Enter to save and close settings panel")
	}
	msg, ok := cmd().(LoginConfigUpdatedMsg)
	if !ok {
		t.Fatalf("expected LoginConfigUpdatedMsg, got %T", cmd())
	}
	if msg.Config.APIBaseURL != "http://10.0.0.8:18079" || msg.Config.TCPAddr != "10.0.0.8:5148" || msg.Config.DeviceID != "box-custom" || msg.Config.ServerAPISecret != "custom-s2s-secret" {
		t.Fatalf("unexpected updated config: %+v", msg.Config)
	}
}

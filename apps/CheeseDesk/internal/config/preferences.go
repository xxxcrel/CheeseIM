package config

import (
	"encoding/json"
	"os"
	"path/filepath"

	"github.com/cheeseim/cheesedesk/internal/appicon"
)

// Preferences 描述 CheeseDesk 桌面端持久化的外观、交互、通知与内存偏好设置。
type Preferences struct {
	// Theme 支持 light / dark / system。
	Theme string `json:"theme"`
	// Locale 支持 zh-CN / en-US。
	Locale string `json:"locale"`
	// AppIcon 控制桌面端应用图标预设标识（默认 obsidian）。
	AppIcon string `json:"appIcon"`
	// Wallpaper 控制登录页与聊天画布背景（none / mist / dune / forest / stone / fjord / arch / alpine / ocean / dyn-* / solid-*）。
	Wallpaper string `json:"wallpaper"`
	// LiquidGlass 控制是否启用 WebGL2 液态玻璃交互控件（默认关闭）。
	LiquidGlass bool `json:"liquidGlass"`
	// Density 支持 comfortable / compact。
	Density string `json:"density"`
	// FontSize 支持 sm / md / lg。
	FontSize string `json:"fontSize"`
	// SendKey 支持 enter / mod_enter。
	SendKey string `json:"sendKey"`
	// SoundEnabled 控制新消息提示音。
	SoundEnabled bool `json:"soundEnabled"`
	// DesktopNotifications 控制新消息提醒。
	DesktopNotifications bool `json:"desktopNotifications"`
	// ReleaseWebViewOnClose 控制关闭主窗时是否销毁 WebView 释放内存。
	ReleaseWebViewOnClose bool `json:"releaseWebViewOnClose"`
}

// DefaultPreferences 返回默认桌面偏好设置。
func DefaultPreferences() Preferences {
	return Preferences{
		Theme:                 "dark",
		Locale:                "zh-CN",
		AppIcon:               appicon.DefaultID,
		Wallpaper:             "mist",
		LiquidGlass:           false,
		Density:               "comfortable",
		FontSize:              "md",
		SendKey:               "enter",
		SoundEnabled:          true,
		DesktopNotifications:  true,
		ReleaseWebViewOnClose: true,
	}
}

// Normalize 规范化异常或缺失字段为合法默认值。
func (p Preferences) Normalize() Preferences {
	d := DefaultPreferences()
	switch p.Theme {
	case "dark", "light", "system":
	default:
		p.Theme = d.Theme
	}
	switch p.Locale {
	case "zh-CN", "en-US":
	default:
		p.Locale = d.Locale
	}
	p.AppIcon = appicon.Normalize(p.AppIcon)
	if p.Wallpaper == "" {
		p.Wallpaper = d.Wallpaper
	}
	switch p.Density {
	case "comfortable", "compact":
	default:
		p.Density = d.Density
	}
	switch p.FontSize {
	case "sm", "md", "lg":
	default:
		p.FontSize = d.FontSize
	}
	switch p.SendKey {
	case "enter", "mod_enter":
	default:
		p.SendKey = d.SendKey
	}
	return p
}

// LoadPreferences 从 DataDir/preferences.json 读取用户偏好；不存在时返回默认值。
func LoadPreferences(dataDir string) Preferences {
	path := filepath.Join(dataDir, "preferences.json")
	raw, err := os.ReadFile(path)
	if err != nil {
		return DefaultPreferences()
	}
	prefs := DefaultPreferences()
	if err := json.Unmarshal(raw, &prefs); err != nil {
		return DefaultPreferences()
	}
	return prefs.Normalize()
}

// SavePreferences 将用户偏好原子写入 DataDir/preferences.json。
func SavePreferences(dataDir string, prefs Preferences) (Preferences, error) {
	normalized := prefs.Normalize()
	if err := os.MkdirAll(dataDir, 0755); err != nil {
		return normalized, err
	}
	raw, err := json.MarshalIndent(normalized, "", "  ")
	if err != nil {
		return normalized, err
	}
	path := filepath.Join(dataDir, "preferences.json")
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0600); err != nil {
		return normalized, err
	}
	if err := os.Rename(tmp, path); err != nil {
		return normalized, err
	}
	return normalized, nil
}

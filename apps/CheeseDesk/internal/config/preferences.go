package config

import (
	"encoding/json"
	"os"
	"path/filepath"
)

// Preferences 描述 CheeseDesk 桌面端持久化的外观、交互、通知与内存偏好设置。
type Preferences struct {
	// Theme 支持 dark / light / system。
	Theme string `json:"theme"`
	// GlassIntensity 支持 subtle / standard / vivid，控制 Liquid Glass 玻璃通透度与高光强度。
	GlassIntensity string `json:"glassIntensity"`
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

// DefaultPreferences 返回默认 Liquid Glass 桌面偏好设置。
func DefaultPreferences() Preferences {
	return Preferences{
		Theme:                 "dark",
		GlassIntensity:        "standard",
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
	switch p.GlassIntensity {
	case "subtle", "standard", "vivid":
	default:
		p.GlassIntensity = d.GlassIntensity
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

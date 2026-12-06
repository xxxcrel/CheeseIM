package service

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/cheeseim/cheesedesk/internal/config"
)

// DiagnosticsInfo 汇总桌面客户端本地存储、连接与设备诊断信息。
type DiagnosticsInfo struct {
	UserID          string `json:"userId"`
	DeviceID        string `json:"deviceId"`
	Platform        string `json:"platform"`
	ConnectionState string `json:"connectionState"`
	APIBaseURL      string `json:"apiBaseUrl"`
	TCPAddr         string `json:"tcpAddr"`
	DataDir         string `json:"dataDir"`
	SQLiteSizeBytes int64  `json:"sqliteSizeBytes"`
	AppVersion      string `json:"appVersion"`
}

// SettingsService 暴露桌面基础偏好、全局消息接收设置、个人昵称与多端安全踢线能力给前端。
type SettingsService struct {
	rt *DeskRuntime
}

// NewSettingsService 创建设置中心 Wails Service。
func NewSettingsService(rt *DeskRuntime) *SettingsService {
	return &SettingsService{rt: rt}
}

func (s *SettingsService) GetPreferences() config.Preferences {
	return s.rt.Preferences()
}

func (s *SettingsService) SavePreferences(prefs config.Preferences) (config.Preferences, error) {
	return s.rt.SavePreferences(prefs)
}

func (s *SettingsService) GetUserReceiveOption() (int, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	res, err := s.rt.Engine().GetUserSettings(ctx)
	if err != nil {
		return 0, err
	}
	return res.ReceiveOpt, nil
}

func (s *SettingsService) UpdateUserReceiveOption(receiveOpt int) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().UpdateUserSettings(ctx, receiveOpt)
}

func (s *SettingsService) UpdateNickname(nickname string) error {
	userID := s.rt.Engine().Session().UserID
	if userID == "" {
		return fmt.Errorf("未登录")
	}
	clean := strings.TrimSpace(nickname)
	if clean == "" {
		return fmt.Errorf("昵称不能为空")
	}
	cfg := s.rt.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.MockBackend().UpdateUserNickname(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, userID, clean)
}

func (s *SettingsService) KickoffAllDevices() error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().KickoffAll(ctx)
}

func (s *SettingsService) KickoffDevice(deviceID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return s.rt.Engine().KickoffDevice(ctx, strings.TrimSpace(deviceID))
}

func (s *SettingsService) GetDiagnostics() DiagnosticsInfo {
	cfg := s.rt.Config()
	session := s.rt.Engine().Session()
	var sqliteSize int64
	if entries, err := filepath.Glob(filepath.Join(cfg.DataDir, "*.db*")); err == nil {
		for _, p := range entries {
			if info, err := os.Stat(p); err == nil {
				sqliteSize += info.Size()
			}
		}
	}
	if entries, err := filepath.Glob(filepath.Join(cfg.DataDir, "users", "*", "*.db*")); err == nil {
		for _, p := range entries {
			if info, err := os.Stat(p); err == nil {
				sqliteSize += info.Size()
			}
		}
	}
	return DiagnosticsInfo{
		UserID:          session.UserID,
		DeviceID:        cfg.DeviceID,
		Platform:        cfg.Platform,
		ConnectionState: string(session.State),
		APIBaseURL:      cfg.APIBaseURL,
		TCPAddr:         cfg.TCPAddr,
		DataDir:         cfg.DataDir,
		SQLiteSizeBytes: sqliteSize,
		AppVersion:      "1.0.0-liquid-glass",
	}
}

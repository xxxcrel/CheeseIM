package core

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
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

// GetUserReceiveOption 查询服务端全局消息接收策略。
func (r *Runtime) GetUserReceiveOption() (int, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	res, err := r.Engine().GetUserSettings(ctx)
	if err != nil {
		return 0, err
	}
	return res.ReceiveOpt, nil
}

// UpdateUserReceiveOption 更新服务端全局消息接收策略。
func (r *Runtime) UpdateUserReceiveOption(receiveOpt int) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UpdateUserSettings(ctx, receiveOpt)
}

// UpdateNickname 通过 S2S 接口同步更新当前用户昵称。
func (r *Runtime) UpdateNickname(nickname string) error {
	userID := r.Engine().Session().UserID
	if userID == "" {
		return fmt.Errorf("未登录")
	}
	clean := strings.TrimSpace(nickname)
	if clean == "" {
		return fmt.Errorf("昵称不能为空")
	}
	cfg := r.Config()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.MockBackend().UpdateUserNickname(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, userID, clean)
}

// KickoffAllDevices 强制全端下线。
func (r *Runtime) KickoffAllDevices() error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().KickoffAll(ctx)
}

// KickoffDevice 踢出指定设备。
func (r *Runtime) KickoffDevice(deviceID string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().KickoffDevice(ctx, strings.TrimSpace(deviceID))
}

// GetDiagnostics 收集当前连接、设备与本地 SQLite 磁盘占用诊断信息。
func (r *Runtime) GetDiagnostics() DiagnosticsInfo {
	cfg := r.Config()
	session := r.Engine().Session()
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

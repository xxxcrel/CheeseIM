package core

import (
	"context"
	"encoding/base64"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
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

// GetMyProfile 查询当前登录用户基础资料。
func (r *Runtime) GetMyProfile() (sdktypes.UserProfile, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().GetMyProfile(ctx)
}

// UpdateProfile 经用户态 C 端接口更新当前用户昵称与头像。
func (r *Runtime) UpdateProfile(input sdktypes.UpdateUserProfileInput) (sdktypes.UserProfile, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().UpdateMyProfile(ctx, input)
}

// UpdateNickname 更新当前用户昵称。
func (r *Runtime) UpdateNickname(nickname string) error {
	clean := strings.TrimSpace(nickname)
	if clean == "" {
		return fmt.Errorf("昵称不能为空")
	}
	_, err := r.UpdateProfile(sdktypes.UpdateUserProfileInput{Nickname: &clean})
	return err
}

// UploadAvatarBytes 直传头像图片至 postdepot 对象存储并返回 media:{mediaId} 引用。
func (r *Runtime) UploadAvatarBytes(fileName, mimeType, dataBase64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(dataBase64))
	if err != nil {
		return "", fmt.Errorf("解码头像数据失败: %w", err)
	}
	if len(raw) == 0 {
		return "", fmt.Errorf("头像文件内容不能为空")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	completed, err := r.Engine().UploadMedia(ctx, sdktypes.MediaUploadInput{
		MediaType: sdktypes.MediaTypeAvatar,
		FileName:  fileName,
		MimeType:  mimeType,
		Data:      raw,
	})
	if err != nil {
		return "", err
	}
	if strings.TrimSpace(completed.Media.MediaID) == "" {
		return "", fmt.Errorf("头像上传未返回媒体标识")
	}
	return "media:" + strings.TrimSpace(completed.Media.MediaID), nil
}

// ListOnlineDevices 查询当前用户所有在线终端设备。
func (r *Runtime) ListOnlineDevices() ([]sdktypes.OnlineDevice, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return r.Engine().ListOnlineDevices(ctx)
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
		AppVersion:      "1.0.0",
	}
}

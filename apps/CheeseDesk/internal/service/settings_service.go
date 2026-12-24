package service

import (
	"github.com/cheeseim/cheesedesk/internal/appicon"
	"github.com/cheeseim/cheesedesk/internal/config"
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

// SettingsService 暴露桌面基础偏好、全局消息接收设置、个人昵称与多端安全踢线能力给 Wails 前端。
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

func (s *SettingsService) ListAppIcons() []appicon.Preset {
	return appicon.List()
}

func (s *SettingsService) GetUserReceiveOption() (int, error) {
	return s.rt.Core().GetUserReceiveOption()
}

func (s *SettingsService) UpdateUserReceiveOption(receiveOpt int) error {
	return s.rt.Core().UpdateUserReceiveOption(receiveOpt)
}

func (s *SettingsService) UpdateNickname(nickname string) error {
	return s.rt.Core().UpdateNickname(nickname)
}

func (s *SettingsService) GetMyProfile() (sdktypes.UserProfile, error) {
	return s.rt.Core().GetMyProfile()
}

func (s *SettingsService) UpdateProfile(input sdktypes.UpdateUserProfileInput) (sdktypes.UserProfile, error) {
	return s.rt.Core().UpdateProfile(input)
}

func (s *SettingsService) UploadAvatarBytes(fileName, mimeType, dataBase64 string) (string, error) {
	return s.rt.Core().UploadAvatarBytes(fileName, mimeType, dataBase64)
}

func (s *SettingsService) ListOnlineDevices() ([]sdktypes.OnlineDevice, error) {
	return s.rt.Core().ListOnlineDevices()
}

func (s *SettingsService) KickoffAllDevices() error {
	return s.rt.Core().KickoffAllDevices()
}

func (s *SettingsService) KickoffDevice(deviceID string) error {
	return s.rt.Core().KickoffDevice(deviceID)
}

func (s *SettingsService) GetDiagnostics() DiagnosticsInfo {
	d := s.rt.Core().GetDiagnostics()
	return DiagnosticsInfo{
		UserID:          d.UserID,
		DeviceID:        d.DeviceID,
		Platform:        d.Platform,
		ConnectionState: d.ConnectionState,
		APIBaseURL:      d.APIBaseURL,
		TCPAddr:         d.TCPAddr,
		DataDir:         d.DataDir,
		SQLiteSizeBytes: d.SQLiteSizeBytes,
		AppVersion:      d.AppVersion,
	}
}

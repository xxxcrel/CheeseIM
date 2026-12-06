package service

import (
	"github.com/cheeseim/cheesedesk/internal/core"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// AuthDefaults 提供登录页默认展示的连接参数。
type AuthDefaults struct {
	APIBaseURL string `json:"apiBaseUrl"`
	TCPAddr    string `json:"tcpAddr"`
	DeviceID   string `json:"deviceId"`
	Platform   string `json:"platform"`
}

// PhoneLoginRequest 表示常规 App 手机号 + 密码登录入参。
type PhoneLoginRequest struct {
	Phone      string `json:"phone"`
	Password   string `json:"password"`
	APIBaseURL string `json:"apiBaseUrl,omitempty"`
	TCPAddr    string `json:"tcpAddr,omitempty"`
}

// TokenLoginRequest 表示使用业务后端已签发 IM Token 直连的调试入参。
type TokenLoginRequest struct {
	IMToken    string `json:"imToken"`
	APIBaseURL string `json:"apiBaseUrl,omitempty"`
	TCPAddr    string `json:"tcpAddr,omitempty"`
}

// AuthService 暴露认证与连接生命周期控制能力给 Wails 前端。
type AuthService struct {
	rt *DeskRuntime
}

// NewAuthService 创建认证 Wails Service。
func NewAuthService(rt *DeskRuntime) *AuthService {
	return &AuthService{rt: rt}
}

func (s *AuthService) GetDefaults() AuthDefaults {
	d := s.rt.Core().GetAuthDefaults()
	return AuthDefaults{
		APIBaseURL: d.APIBaseURL,
		TCPAddr:    d.TCPAddr,
		DeviceID:   d.DeviceID,
		Platform:   d.Platform,
	}
}

func (s *AuthService) GetSession() engine.SessionSnapshot {
	return s.rt.Core().GetSession()
}

func (s *AuthService) LoginWithPhone(req PhoneLoginRequest) (engine.SessionSnapshot, error) {
	return s.rt.Core().LoginWithPhone(core.PhoneLoginRequest{
		Phone:      req.Phone,
		Password:   req.Password,
		APIBaseURL: req.APIBaseURL,
		TCPAddr:    req.TCPAddr,
	})
}

func (s *AuthService) LoginWithToken(req TokenLoginRequest) (engine.SessionSnapshot, error) {
	return s.rt.Core().LoginWithToken(core.TokenLoginRequest{
		IMToken:    req.IMToken,
		APIBaseURL: req.APIBaseURL,
		TCPAddr:    req.TCPAddr,
	})
}

func (s *AuthService) Reconnect() (engine.SessionSnapshot, error) {
	return s.rt.Core().Reconnect()
}

func (s *AuthService) Logout() error {
	s.rt.SetDockBadge(0)
	return s.rt.Core().Logout()
}

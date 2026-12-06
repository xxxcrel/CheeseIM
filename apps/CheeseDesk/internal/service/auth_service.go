package service

import (
	"context"
	"fmt"
	"strings"
	"time"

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

// AuthService 暴露认证与连接生命周期控制能力给前端。
type AuthService struct {
	rt *DeskRuntime
}

// NewAuthService 创建认证 Wails Service。
func NewAuthService(rt *DeskRuntime) *AuthService {
	return &AuthService{rt: rt}
}

func (s *AuthService) GetDefaults() AuthDefaults {
	cfg := s.rt.Config()
	return AuthDefaults{
		APIBaseURL: cfg.APIBaseURL,
		TCPAddr:    cfg.TCPAddr,
		DeviceID:   cfg.DeviceID,
		Platform:   cfg.Platform,
	}
}

func (s *AuthService) GetSession() engine.SessionSnapshot {
	return s.rt.Engine().Session()
}

// LoginWithPhone 通过进程内模拟业务后端校验手机号与后 6 位默认密码，同步用户资料并向 CheeseIM 申请 IM Token 后建连。
func (s *AuthService) LoginWithPhone(req PhoneLoginRequest) (engine.SessionSnapshot, error) {
	phone := strings.TrimSpace(req.Phone)
	password := strings.TrimSpace(req.Password)
	if phone == "" || password == "" {
		return engine.SessionSnapshot{}, fmt.Errorf("手机号和密码不能为空")
	}

	s.rt.ReconfigureEndpoints(strings.TrimSpace(req.APIBaseURL), strings.TrimSpace(req.TCPAddr))
	cfg := s.rt.Config()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	res, err := s.rt.MockBackend().LoginWithPhone(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, phone, password, cfg.DeviceID, cfg.Platform)
	if err != nil {
		return engine.SessionSnapshot{}, err
	}

	s.rt.SetAuthSession(res.UserID, res.IMToken)
	return s.rt.Engine().LoginWithToken(ctx, res.IMToken)
}

// LoginWithToken 使用已有 IM Token 直接建连 CheeseIM。
func (s *AuthService) LoginWithToken(req TokenLoginRequest) (engine.SessionSnapshot, error) {
	token := strings.TrimSpace(req.IMToken)
	if token == "" {
		return engine.SessionSnapshot{}, fmt.Errorf("IM Token 不能为空")
	}
	s.rt.SetAuthSession("", token)
	s.rt.ReconfigureEndpoints(strings.TrimSpace(req.APIBaseURL), strings.TrimSpace(req.TCPAddr))

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return s.rt.Engine().LoginWithToken(ctx, token)
}

func (s *AuthService) Reconnect() (engine.SessionSnapshot, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return s.rt.Engine().Reconnect(ctx)
}

func (s *AuthService) Logout() error {
	s.rt.ClearAuthSession()
	s.rt.SetDockBadge(0)
	s.rt.mu.Lock()
	s.rt.sqliteStore = nil
	s.rt.mu.Unlock()
	return s.rt.Engine().Logout()
}

package service

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/cheeseim/cheesedesk/internal/devauth"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

// AuthDefaults 提供登录页默认展示的连接参数。
type AuthDefaults struct {
	APIBaseURL   string `json:"apiBaseUrl"`
	TCPAddr      string `json:"tcpAddr"`
	DeviceID     string `json:"deviceId"`
	Platform     string `json:"platform"`
	HasDevSecret bool   `json:"hasDevSecret"`
}

// LoginRequest 表示账号与身份断言登录入参。
type LoginRequest struct {
	UserID            string `json:"userId"`
	IdentityAssertion string `json:"identityAssertion"`
	DevSecret         string `json:"devSecret,omitempty"`
	APIBaseURL        string `json:"apiBaseUrl,omitempty"`
	TCPAddr           string `json:"tcpAddr,omitempty"`
}

// TokenLoginRequest 表示使用已有 accessToken 登录入参。
type TokenLoginRequest struct {
	AccessToken string `json:"accessToken"`
	APIBaseURL  string `json:"apiBaseUrl,omitempty"`
	TCPAddr     string `json:"tcpAddr,omitempty"`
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
		APIBaseURL:   cfg.APIBaseURL,
		TCPAddr:      cfg.TCPAddr,
		DeviceID:     cfg.DeviceID,
		Platform:     cfg.Platform,
		HasDevSecret: cfg.DevAssertionSecret != "",
	}
}

func (s *AuthService) GetSession() engine.SessionSnapshot {
	return s.rt.Engine().Session()
}

func (s *AuthService) Login(req LoginRequest) (engine.SessionSnapshot, error) {
	userID := strings.TrimSpace(req.UserID)
	if userID == "" {
		return engine.SessionSnapshot{}, fmt.Errorf("userId 不能为空")
	}
	s.rt.ReconfigureEndpoints(strings.TrimSpace(req.APIBaseURL), strings.TrimSpace(req.TCPAddr))

	token := strings.TrimSpace(req.IdentityAssertion)
	if token == "" {
		cfg := s.rt.Config()
		secret := strings.TrimSpace(req.DevSecret)
		if secret == "" {
			secret = cfg.DevAssertionSecret
		}
		if secret == "" {
			return engine.SessionSnapshot{}, fmt.Errorf("请提供 IM Token，或在本地联调环境配置 CHEESEDESK_DEV_TOKEN_SECRET")
		}
		var err error
		jti := fmt.Sprintf("desk-%d", time.Now().UnixNano())
		token, err = devauth.GenerateIMToken(userID, cfg.DeviceID, platformCode(cfg.Platform), secret, jti, time.Now(), 24*time.Hour)
		if err != nil {
			return engine.SessionSnapshot{}, err
		}
	}

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return s.rt.Engine().LoginWithToken(ctx, token)
}

func platformCode(platform string) int {
	switch strings.ToLower(strings.TrimSpace(platform)) {
	case "ios":
		return 1
	case "android":
		return 2
	case "windows":
		return 3
	case "osx", "mac", "macos":
		return 4
	case "web":
		return 5
	case "miniweb", "mini_web":
		return 6
	case "linux":
		return 7
	case "cli":
		return 8
	default:
		return 4
	}
}

func (s *AuthService) LoginWithToken(req TokenLoginRequest) (engine.SessionSnapshot, error) {
	token := strings.TrimSpace(req.AccessToken)
	if token == "" {
		return engine.SessionSnapshot{}, fmt.Errorf("accessToken 不能为空")
	}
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
	s.rt.mu.Lock()
	s.rt.sqliteStore = nil
	s.rt.mu.Unlock()
	return s.rt.Engine().Logout()
}

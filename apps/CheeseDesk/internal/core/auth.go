package core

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

// PhoneLoginRequest 表示手机号 + 密码登录入参。
type PhoneLoginRequest struct {
	Phone      string `json:"phone"`
	Password   string `json:"password"`
	APIBaseURL string `json:"apiBaseUrl,omitempty"`
	TCPAddr    string `json:"tcpAddr,omitempty"`
}

// TokenLoginRequest 表示直连 IM Token 调试登录入参。
type TokenLoginRequest struct {
	IMToken    string `json:"imToken"`
	APIBaseURL string `json:"apiBaseUrl,omitempty"`
	TCPAddr    string `json:"tcpAddr,omitempty"`
}

// GetAuthDefaults 返回默认连接参数与设备标识。
func (r *Runtime) GetAuthDefaults() AuthDefaults {
	cfg := r.Config()
	return AuthDefaults{
		APIBaseURL: cfg.APIBaseURL,
		TCPAddr:    cfg.TCPAddr,
		DeviceID:   cfg.DeviceID,
		Platform:   cfg.Platform,
	}
}

// GetSession 返回当前连接会话快照。
func (r *Runtime) GetSession() engine.SessionSnapshot {
	return r.Engine().Session()
}

// LoginWithPhone 经进程内模拟业务后端校验手机号与密码，通过 S2S 同步用户并签发 IM Token 后建连。
func (r *Runtime) LoginWithPhone(req PhoneLoginRequest) (engine.SessionSnapshot, error) {
	r.authMu.Lock()
	defer r.authMu.Unlock()

	phone := strings.TrimSpace(req.Phone)
	password := strings.TrimSpace(req.Password)
	if phone == "" || password == "" {
		return engine.SessionSnapshot{}, fmt.Errorf("手机号和密码不能为空")
	}

	r.ReconfigureEndpoints(strings.TrimSpace(req.APIBaseURL), strings.TrimSpace(req.TCPAddr))
	cfg := r.Config()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	res, err := r.MockBackend().LoginWithPhone(ctx, cfg.APIBaseURL, cfg.ServerAPISecret, phone, password, cfg.DeviceID, cfg.Platform)
	if err != nil {
		return engine.SessionSnapshot{}, err
	}

	r.SetAuthSession(res.UserID, res.IMToken)
	return r.Engine().LoginWithToken(ctx, res.IMToken)
}

// LoginWithToken 使用已有 IM Token 直接建连 CheeseIM。
func (r *Runtime) LoginWithToken(req TokenLoginRequest) (engine.SessionSnapshot, error) {
	r.authMu.Lock()
	defer r.authMu.Unlock()

	token := strings.TrimSpace(req.IMToken)
	if token == "" {
		return engine.SessionSnapshot{}, fmt.Errorf("IM Token 不能为空")
	}
	r.SetAuthSession("", token)
	r.ReconfigureEndpoints(strings.TrimSpace(req.APIBaseURL), strings.TrimSpace(req.TCPAddr))

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return r.Engine().LoginWithToken(ctx, token)
}

// Reconnect 主动触发断线重连与增量同步。
func (r *Runtime) Reconnect() (engine.SessionSnapshot, error) {
	r.authMu.Lock()
	defer r.authMu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	return r.Engine().Reconnect(ctx)
}

// Logout 清空本地会话状态并向服务端吊销当前设备连接。
func (r *Runtime) Logout() error {
	r.authMu.Lock()
	defer r.authMu.Unlock()

	r.ClearAuthSession()
	r.clearSQLiteStore()
	return r.Engine().Logout()
}

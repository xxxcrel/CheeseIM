package auth

import (
	"context"
	"errors"
	"strings"

	"github.com/cheeseim/cheeseim-go-sdk/transport/tcpim"
)

// AuthConnector 定义直连网关执行首帧 IM Token 认证的传输抽象。
type AuthConnector interface {
	Connect(ctx context.Context, address, token string) (string, error)
}

// AuthSession 保存单次成功认证后的 IM Token 与服务端确认的用户 ID。
type AuthSession struct {
	AccessToken string
	UserID      string
}

type RealtimeEventSource interface {
	Events() <-chan tcpim.Event
}

// AuthService 仅负责使用业务侧签发的 IM Token 直接完成网关首帧 AUTH，无登录/换票 RPC。
type AuthService struct {
	tcp AuthConnector
}

func NewAuthService(tcp AuthConnector) *AuthService {
	return &AuthService{tcp: tcp}
}

func (s *AuthService) LoginWithToken(ctx context.Context, imToken, tcpAddr string) (AuthSession, error) {
	token := strings.TrimSpace(imToken)
	if token == "" {
		return AuthSession{}, errors.New("auth: im token is empty")
	}
	if s.tcp == nil {
		return AuthSession{}, errors.New("auth: tcp connector is nil")
	}
	userID, err := s.tcp.Connect(ctx, tcpAddr, token)
	if err != nil {
		return AuthSession{}, err
	}
	return AuthSession{AccessToken: token, UserID: userID}, nil
}

func (s *AuthService) Reconnect(ctx context.Context, imToken, tcpAddr string) (AuthSession, error) {
	return s.LoginWithToken(ctx, imToken, tcpAddr)
}

func (s *AuthService) Events() <-chan tcpim.Event {
	source, ok := s.tcp.(RealtimeEventSource)
	if !ok {
		return nil
	}
	return source.Events()
}

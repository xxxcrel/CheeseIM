package auth

import (
	"context"
	"errors"
	"testing"
)

func TestAuthServiceLoginWithToken(t *testing.T) {
	connector := &fakeAuthConnector{userID: "user-1"}
	service := NewAuthService(connector)

	session, err := service.LoginWithToken(context.Background(), "im-token-1", "127.0.0.1:5148")
	if err != nil {
		t.Fatalf("LoginWithToken() error = %v", err)
	}
	if session.AccessToken != "im-token-1" || session.UserID != "user-1" {
		t.Fatalf("session = %#v", session)
	}
	if connector.token != "im-token-1" || connector.address != "127.0.0.1:5148" {
		t.Fatalf("connector = %#v", connector)
	}
}

func TestAuthServiceRejectsEmptyTokenAndPropagatesConnectError(t *testing.T) {
	service := NewAuthService(&fakeAuthConnector{err: errors.New("dial failed")})
	if _, err := service.LoginWithToken(context.Background(), "   ", "127.0.0.1:5148"); err == nil {
		t.Fatal("expected error for blank token")
	}
	if _, err := service.LoginWithToken(context.Background(), "im-token-1", "127.0.0.1:5148"); err == nil {
		t.Fatal("expected connect error")
	}
}

type fakeAuthConnector struct {
	address string
	token   string
	userID  string
	err     error
}

func (f *fakeAuthConnector) Connect(_ context.Context, address, token string) (string, error) {
	f.address = address
	f.token = token
	return f.userID, f.err
}

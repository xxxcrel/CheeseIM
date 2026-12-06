package engine

import (
	"context"
	"errors"
	"testing"
	"time"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

type flakyReconnectSDK struct {
	*fakeSDK
	reconnectFn func(context.Context) (sdktypes.BootstrapData, error)
}

func (f *flakyReconnectSDK) Reconnect(ctx context.Context) (sdktypes.BootstrapData, error) {
	if f.reconnectFn != nil {
		return f.reconnectFn(ctx)
	}
	return f.fakeSDK.Reconnect(ctx)
}

func TestReconnectWithBackoffRetriesWithFullJitterAndRecovers(t *testing.T) {
	base := newFakeSDK("u1")
	base.bootstrap = sdktypes.BootstrapData{}
	sdk := &flakyReconnectSDK{fakeSDK: base}
	eng := New(sdk, Config{})
	defer func() { _ = eng.Logout() }()

	if _, err := eng.LoginWithToken(context.Background(), "tok-1"); err != nil {
		t.Fatalf("LoginWithToken: %v", err)
	}

	attempts := 0
	sdk.reconnectFn = func(ctx context.Context) (sdktypes.BootstrapData, error) {
		attempts++
		if attempts < 3 {
			return sdktypes.BootstrapData{}, errors.New("429 auth rate limited")
		}
		return sdktypes.BootstrapData{}, nil
	}

	var slept []time.Duration
	snap, err := eng.ReconnectWithBackoff(context.Background(), ReconnectBackoffConfig{
		BaseDelay:   100 * time.Millisecond,
		MaxDelay:    500 * time.Millisecond,
		MaxAttempts: 5,
		RandFrac:    func() float64 { return 0.5 },
		Sleep: func(ctx context.Context, d time.Duration) error {
			slept = append(slept, d)
			return nil
		},
	})
	if err != nil {
		t.Fatalf("ReconnectWithBackoff failed: %v", err)
	}
	if attempts != 3 {
		t.Fatalf("expected 3 attempts, got %d", attempts)
	}
	if snap.State != ConnectionConnected {
		t.Fatalf("expected connected, got %s", snap.State)
	}
	// retry 0 cap=100ms * 0.5 = 50ms; retry 1 cap=200ms * 0.5 = 100ms
	if len(slept) != 2 || slept[0] != 50*time.Millisecond || slept[1] != 100*time.Millisecond {
		t.Fatalf("unexpected backoff delays: %v", slept)
	}
}

func TestReconnectWithBackoffAbortsOnLoggedOutAndContextCancel(t *testing.T) {
	sdk := &flakyReconnectSDK{fakeSDK: newFakeSDK("u1")}
	eng := New(sdk, Config{})
	defer func() { _ = eng.Logout() }()

	// 未登录或强踢后状态为 ConnectionLoggedOut，应立即中止重连。
	eng.setState(ConnectionLoggedOut)
	if _, err := eng.ReconnectWithBackoff(context.Background(), ReconnectBackoffConfig{
		BaseDelay:   10 * time.Millisecond,
		MaxAttempts: 3,
	}); !errors.Is(err, ErrReconnectAborted) {
		t.Fatalf("expected ErrReconnectAborted, got %v", err)
	}

	eng.setState(ConnectionDisconnected)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := eng.ReconnectWithBackoff(ctx, ReconnectBackoffConfig{
		BaseDelay:   10 * time.Millisecond,
		MaxAttempts: 3,
	}); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}
}

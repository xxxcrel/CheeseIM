package engine

import (
	"context"
	"errors"
	"testing"
	"time"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestEnginePropagatesRequestIDAndIMErrorToEvents(t *testing.T) {
	sdk := newFakeSDK("u1")
	eng := New(sdk, Config{})
	defer func() { _ = eng.Logout() }()

	if _, err := eng.LoginWithToken(context.Background(), "tok-1"); err != nil {
		t.Fatalf("LoginWithToken: %v", err)
	}

	err := sdktypes.NewIMError(sdktypes.ErrorCodeServiceMaintenance, "read only", "m-req-1901", 0)
	sdk.events <- sdktypes.Event{
		Kind:      sdktypes.EventKindError,
		RequestID: "m-req-1901",
		Err:       err,
	}

	deadline := time.After(2 * time.Second)
	for {
		select {
		case ev := <-eng.Events():
			if ev.Kind != EventError {
				continue
			}
			if ev.RequestID != "m-req-1901" {
				t.Fatalf("ev.RequestID = %q, want m-req-1901", ev.RequestID)
			}
			var imErr *IMError
			if !errors.As(ev.Err, &imErr) {
				t.Fatalf("errors.As(ev.Err, &imErr) = false, got %T", ev.Err)
			}
			if imErr.Code != 1901 || imErr.Action != sdktypes.ErrorActionBackoff {
				t.Fatalf("imErr = %+v", imErr)
			}
			return
		case <-deadline:
			t.Fatal("timed out waiting for EventError")
		}
	}
}

func TestReconnectWithBackoffRespectsIMErrorActions(t *testing.T) {
	t.Run("stops immediately on REJECT and UNKNOWN", func(t *testing.T) {
		for _, code := range []int{sdktypes.ErrorCodeAuthenticationFailed, sdktypes.ErrorCodeUserBanned, sdktypes.ErrorCodeInternalError, 9999} {
			base := newFakeSDK("u1")
			sdk := &flakyReconnectSDK{fakeSDK: base}
			eng := New(sdk, Config{})
			if _, err := eng.LoginWithToken(context.Background(), "tok-1"); err != nil {
				t.Fatalf("LoginWithToken: %v", err)
			}

			attempts := 0
			sdk.reconnectFn = func(ctx context.Context) (sdktypes.BootstrapData, error) {
				attempts++
				return sdktypes.BootstrapData{}, sdktypes.NewIMError(code, "fail", "auth-1", 0)
			}
			_, err := eng.ReconnectWithBackoff(context.Background(), ReconnectBackoffConfig{
				BaseDelay:   10 * time.Millisecond,
				MaxAttempts: 5,
				Sleep:       func(context.Context, time.Duration) error { return nil },
			})
			var imErr *sdktypes.IMError
			if !errors.As(err, &imErr) || imErr.Code != code {
				t.Fatalf("code=%d err = %v", code, err)
			}
			if attempts != 1 {
				t.Fatalf("code=%d attempts = %d, want 1 (no retry loop)", code, attempts)
			}
			_ = eng.Logout()
		}
	})

	t.Run("allows single reauth attempt on REAUTHENTICATE then stops", func(t *testing.T) {
		base := newFakeSDK("u1")
		sdk := &flakyReconnectSDK{fakeSDK: base}
		eng := New(sdk, Config{})
		defer func() { _ = eng.Logout() }()
		if _, err := eng.LoginWithToken(context.Background(), "tok-1"); err != nil {
			t.Fatalf("LoginWithToken: %v", err)
		}

		attempts := 0
		sdk.reconnectFn = func(ctx context.Context) (sdktypes.BootstrapData, error) {
			attempts++
			return sdktypes.BootstrapData{}, sdktypes.NewIMError(sdktypes.ErrorCodeTokenInvalid, "expired", "auth-2", 401)
		}
		_, err := eng.ReconnectWithBackoff(context.Background(), ReconnectBackoffConfig{
			BaseDelay:   10 * time.Millisecond,
			MaxAttempts: 5,
			Sleep:       func(context.Context, time.Duration) error { return nil },
		})
		var imErr *sdktypes.IMError
		if !errors.As(err, &imErr) || imErr.Code != sdktypes.ErrorCodeTokenInvalid {
			t.Fatalf("err = %v", err)
		}
		if attempts != 2 {
			t.Fatalf("attempts = %d, want 2 (1 initial + 1 reauth retry)", attempts)
		}
	})

	t.Run("retries BACKOFF and respects HTTP Retry-After", func(t *testing.T) {
		base := newFakeSDK("u1")
		sdk := &flakyReconnectSDK{fakeSDK: base}
		eng := New(sdk, Config{})
		defer func() { _ = eng.Logout() }()
		if _, err := eng.LoginWithToken(context.Background(), "tok-1"); err != nil {
			t.Fatalf("LoginWithToken: %v", err)
		}

		attempts := 0
		sdk.reconnectFn = func(ctx context.Context) (sdktypes.BootstrapData, error) {
			attempts++
			if attempts == 1 {
				imErr := sdktypes.NewIMError(sdktypes.ErrorCodeRateLimited, "too many", "auth-3", 429)
				imErr.RetryAfter = 3
				return sdktypes.BootstrapData{}, imErr
			}
			return sdktypes.BootstrapData{}, nil
		}
		var slept []time.Duration
		_, err := eng.ReconnectWithBackoff(context.Background(), ReconnectBackoffConfig{
			BaseDelay:   10 * time.Millisecond,
			MaxDelay:    100 * time.Millisecond,
			MaxAttempts: 3,
			RandFrac:    func() float64 { return 1.0 },
			Sleep: func(_ context.Context, d time.Duration) error {
				slept = append(slept, d)
				return nil
			},
		})
		if err != nil {
			t.Fatalf("ReconnectWithBackoff failed: %v", err)
		}
		if len(slept) != 1 || slept[0] != 3*time.Second {
			t.Fatalf("slept = %v, want [3s]", slept)
		}
	})
}

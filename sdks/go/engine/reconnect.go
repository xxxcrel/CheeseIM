package engine

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"time"

	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

const (
	defaultReconnectBaseDelay = 500 * time.Millisecond
	defaultReconnectMaxDelay  = 30 * time.Second
)

// ErrReconnectAborted 表示因强踢/主动登出等不可恢复状态中止自动重连。
var ErrReconnectAborted = errors.New("reconnect aborted due to logged-out or force-logout state")

// ReconnectBackoffConfig 控制指数退避 + 全抖动（Full Jitter）重连策略，防止大规模断网后的惊群风暴。
type ReconnectBackoffConfig struct {
	BaseDelay   time.Duration
	MaxDelay    time.Duration
	MaxAttempts int // <=0 表示持续重试直至 ctx 取消或命中不可恢复状态
	// Sleep 与 RandInt63n 允许单测注入确定性时钟与随机数，生产默认使用 time.NewTimer 与 crypto/rand。
	Sleep    func(context.Context, time.Duration) error
	RandFrac func() float64
}

// ReconnectWithBackoff 使用 Full Jitter 指数退避执行重连，自动避开惊群并尊重 ctx 取消与强踢状态。
func (e *Engine) ReconnectWithBackoff(ctx context.Context, cfg ReconnectBackoffConfig) (SessionSnapshot, error) {
	baseDelay := cfg.BaseDelay
	if baseDelay <= 0 {
		baseDelay = defaultReconnectBaseDelay
	}
	maxDelay := cfg.MaxDelay
	if maxDelay <= 0 {
		maxDelay = defaultReconnectMaxDelay
	}
	if maxDelay < baseDelay {
		maxDelay = baseDelay
	}
	sleepFn := cfg.Sleep
	if sleepFn == nil {
		sleepFn = sleepWithContext
	}
	randFrac := cfg.RandFrac
	if randFrac == nil {
		randFrac = cryptoRandFloat64
	}

	var lastErr error
	var pendingRetryAfter time.Duration
	reauthAttempted := false
	for attempt := 0; cfg.MaxAttempts <= 0 || attempt < cfg.MaxAttempts; attempt++ {
		if err := ctx.Err(); err != nil {
			return e.Session(), err
		}
		if e.isReconnectAborted() {
			return e.Session(), ErrReconnectAborted
		}
		if attempt > 0 {
			delay := fullJitterBackoffDelay(attempt-1, baseDelay, maxDelay, randFrac())
			if pendingRetryAfter > delay {
				delay = pendingRetryAfter
			}
			pendingRetryAfter = 0
			if err := sleepFn(ctx, delay); err != nil {
				return e.Session(), err
			}
			if e.isReconnectAborted() {
				return e.Session(), ErrReconnectAborted
			}
		}

		snap, err := e.Reconnect(ctx)
		if err == nil {
			return snap, nil
		}
		lastErr = err
		if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
			return e.Session(), err
		}
		var imErr *sdktypes.IMError
		if errors.As(err, &imErr) {
			switch imErr.Action {
			case sdktypes.ErrorActionReject, sdktypes.ErrorActionUnknown:
				return e.Session(), err
			case sdktypes.ErrorActionReauthenticate:
				if reauthAttempted {
					return e.Session(), err
				}
				reauthAttempted = true
			}
			if imErr.RetryAfter > 0 {
				pendingRetryAfter = time.Duration(imErr.RetryAfter) * time.Second
			}
		}
	}
	if lastErr == nil {
		lastErr = context.Canceled
	}
	return e.Session(), lastErr
}

func (e *Engine) isReconnectAborted() bool {
	return e.Session().State == ConnectionLoggedOut
}

func fullJitterBackoffDelay(retryIndex int, baseDelay, maxDelay time.Duration, frac float64) time.Duration {
	if retryIndex < 0 {
		retryIndex = 0
	}
	capDelay := baseDelay
	for i := 0; i < retryIndex; i++ {
		if capDelay >= maxDelay/2 {
			capDelay = maxDelay
			break
		}
		capDelay *= 2
	}
	if capDelay > maxDelay {
		capDelay = maxDelay
	}
	if frac < 0 {
		frac = 0
	} else if frac > 1 {
		frac = 1
	}
	return time.Duration(float64(capDelay) * frac)
}

func sleepWithContext(ctx context.Context, d time.Duration) error {
	if d <= 0 {
		return ctx.Err()
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

func cryptoRandFloat64() float64 {
	var buf [8]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return 0.5
	}
	// 取高 53 位构造 [0, 1) 均匀分布浮点数。
	v := binary.BigEndian.Uint64(buf[:]) >> 11
	return float64(v) / float64(uint64(1)<<53)
}

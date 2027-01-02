package binding

import (
	"encoding/json"
	"fmt"
	"sync"
	"sync/atomic"
)

// EventSink 是 gomobile 唯一暴露的事件回调接口，仅传递序列化字节数组。
type EventSink interface {
	OnEvent(eventJSON []byte)
}

var (
	registryMu sync.RWMutex
	sessions   = make(map[int64]*bindingSession)
	nextID     atomic.Int64
)

// Start 创建并启动一个独立的绑定会话句柄。
func Start(configJSON []byte, sink EventSink) (int64, error) {
	var cfg Config
	if len(configJSON) > 0 {
		if err := json.Unmarshal(configJSON, &cfg); err != nil {
			return 0, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
		}
	}
	if cfg.BaseDir == "" {
		return 0, fmt.Errorf("%w: baseDir required", ErrInvalidRequest)
	}
	id := nextID.Add(1)
	sess := newBindingSession(id, cfg, sink)
	registryMu.Lock()
	sessions[id] = sess
	registryMu.Unlock()
	return id, nil
}

// Submit 异步提交一条协议信封请求；仅确认入队，队列满时同步返回忙错误。
func Submit(handle int64, reqJSON []byte) error {
	sess := lookupSession(handle)
	if sess == nil {
		return ErrInvalidHandle
	}
	var env RequestEnvelope
	if err := json.Unmarshal(reqJSON, &env); err != nil {
		return fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	return sess.submit(env)
}

// Cancel 取消指定 requestID 的未完成请求；已入队意图若已开始写入则保留并丢弃迟到结果。
func Cancel(handle int64, requestID string) error {
	sess := lookupSession(handle)
	if sess == nil {
		return ErrInvalidHandle
	}
	return sess.cancel(requestID)
}

// Close 幂等停止接单、取消在途任务、等待写入与回调完全退出后释放句柄。
func Close(handle int64) error {
	registryMu.Lock()
	sess, ok := sessions[handle]
	if ok {
		delete(sessions, handle)
	}
	registryMu.Unlock()
	if !ok {
		return nil
	}
	sess.close()
	return nil
}

// ActiveHandleCount 返回当前注册表内活跃句柄数，供泄漏回归测试断言。
func ActiveHandleCount() int {
	registryMu.RLock()
	defer registryMu.RUnlock()
	return len(sessions)
}

func lookupSession(handle int64) *bindingSession {
	registryMu.RLock()
	defer registryMu.RUnlock()
	return sessions[handle]
}

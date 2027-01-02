package daemon

import (
	"context"
	"encoding/json"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
)

type wsSubscriber struct {
	ch chan []byte
}

// eventHub 负责单调递增 seq 并向所有已连接 WS 客户端广播事件信封。
type eventHub struct {
	mu          sync.RWMutex
	subscribers map[*wsSubscriber]struct{}
	seq         atomic.Int64
}

func newEventHub() *eventHub {
	return &eventHub{
		subscribers: make(map[*wsSubscriber]struct{}),
	}
}

func (h *eventHub) broadcast(eventType, conversationID, taskID string, payload any) EventEnvelope {
	env := EventEnvelope{
		Type:           eventType,
		ConversationID: conversationID,
		TaskID:         taskID,
		Seq:            h.seq.Add(1),
		Payload:        payload,
		TS:             time.Now().UnixMilli(),
	}
	data, err := json.Marshal(env)
	if err != nil {
		return env
	}

	h.mu.RLock()
	defer h.mu.RUnlock()
	for sub := range h.subscribers {
		select {
		case sub.ch <- data:
		default:
			// 慢消费端丢弃最旧事件避免阻塞主链路。
		}
	}
	return env
}

func (h *eventHub) serveConn(ctx context.Context, conn *websocket.Conn) {
	sub := &wsSubscriber{ch: make(chan []byte, 256)}
	h.mu.Lock()
	h.subscribers[sub] = struct{}{}
	h.mu.Unlock()

	defer func() {
		h.mu.Lock()
		delete(h.subscribers, sub)
		h.mu.Unlock()
	}()

	readCtx, cancel := context.WithCancel(ctx)
	defer cancel()

	// 监听对端关闭或 ping/pong
	go func() {
		defer cancel()
		for {
			if _, _, err := conn.Read(readCtx); err != nil {
				return
			}
		}
	}()

	for {
		select {
		case <-readCtx.Done():
			return
		case data := <-sub.ch:
			writeCtx, writeCancel := context.WithTimeout(readCtx, 5*time.Second)
			err := conn.Write(writeCtx, websocket.MessageText, data)
			writeCancel()
			if err != nil {
				return
			}
		}
	}
}

package tcpim

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
)

type delayedCloseConn struct {
	net.Conn
	readUnblock chan struct{}
	closeOnce   sync.Once
}

func newDelayedCloseConn(c net.Conn) *delayedCloseConn {
	return &delayedCloseConn{
		Conn:        c,
		readUnblock: make(chan struct{}),
	}
}

func (d *delayedCloseConn) Read(b []byte) (int, error) {
	n, err := d.Conn.Read(b)
	if err != nil {
		<-d.readUnblock
	}
	return n, err
}

func (d *delayedCloseConn) releaseRead() {
	d.closeOnce.Do(func() {
		close(d.readUnblock)
	})
}

func TestClientReconnectIsolatesDelayedOldSessionExit(t *testing.T) {
	c1Raw, s1 := net.Pipe()
	c1 := newDelayedCloseConn(c1Raw)
	defer s1.Close()

	c2, s2 := net.Pipe()
	defer s2.Close()

	var dialCount atomic.Int32
	client := NewClient(func(context.Context, string, string) (net.Conn, error) {
		if dialCount.Add(1) == 1 {
			return c1, nil
		}
		return c2, nil
	}, 20*time.Millisecond)
	defer client.Close()

	go func() {
		_ = mustReadFrame(t, s1)
		writeFrame(t, s1, TCPAuthSuccess, "auth-1", mustMarshal(t, &pb.ProtoAuthResponse{UserId: "u1"}))
	}()
	if _, err := client.Connect(context.Background(), "ignored", "ticket-1"); err != nil {
		t.Fatalf("first Connect() error = %v", err)
	}
	if ev := waitEvent(t, client.Events()); ev.Kind != EventAuthSuccess {
		t.Fatalf("first event = %#v, want EventAuthSuccess", ev)
	}

	// 建立新代际连接；旧连接 readLoop 仍阻塞在 delayedCloseConn 中延迟退出。
	go func() {
		_ = mustReadFrame(t, s2)
		writeFrame(t, s2, TCPAuthSuccess, "auth-2", mustMarshal(t, &pb.ProtoAuthResponse{UserId: "u1"}))
		// 持续消费新连接的心跳帧，同时发送新连接上的业务消息验证新连接存活。
		writeFrame(t, s2, TCPRecvMsgNotify, "msg-new", mustMarshal(t, &pb.ProtoMessage{
			ServerMsgId: "srv-new",
			SenderId:    "u2",
			ReceiverId:  "u1",
			Content:     []byte("alive"),
		}))
		for {
			buf := make([]byte, 1024)
			if _, err := s2.Read(buf); err != nil {
				return
			}
		}
	}()
	if _, err := client.Connect(context.Background(), "ignored", "ticket-2"); err != nil {
		t.Fatalf("second Connect() error = %v", err)
	}
	if ev := waitEvent(t, client.Events()); ev.Kind != EventAuthSuccess {
		t.Fatalf("second auth event = %#v, want EventAuthSuccess", ev)
	}

	// 释放旧连接读错误，让旧 readLoop / heartbeatLoop 延迟退出。
	c1.releaseRead()
	time.Sleep(50 * time.Millisecond)

	// 验证未误发 EventDisconnect，且新连接仍然正常接收与发送。
	gotNewMsg := false
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) && !gotNewMsg {
		select {
		case ev := <-client.Events():
			if ev.Kind == EventDisconnect {
				t.Fatalf("unexpected stale EventDisconnect emitted for old generation: %#v", ev)
			}
			if ev.Kind == EventMessage && ev.Message.GetServerMsgId() == "srv-new" {
				gotNewMsg = true
			}
		case <-time.After(10 * time.Millisecond):
		}
	}
	if !gotNewMsg {
		t.Fatal("new generation connection did not deliver inbound message")
	}
	if err := client.SendChatMessage("req-new-ok", &pb.ProtoMessage{ClientMsgId: "c1", Content: []byte("ok")}); err != nil {
		t.Fatalf("SendChatMessage() on new generation failed after old exit: %v", err)
	}
}

func TestClientConcurrentConnectAndCloseRaceFree(t *testing.T) {
	var dialCount atomic.Int32
	client := NewClient(func(context.Context, string, string) (net.Conn, error) {
		c, s := net.Pipe()
		n := dialCount.Add(1)
		go func(id int32, srv net.Conn) {
			defer srv.Close()
			buf := make([]byte, HeaderLength)
			if _, err := srv.Read(buf); err != nil {
				return
			}
			// 读取 auth payload 并快速回包或直接关闭模拟并发竞争。
			payloadLen := int(uint32(buf[4])<<24 | uint32(buf[5])<<16 | uint32(buf[6])<<8 | uint32(buf[7]))
			if payloadLen > 0 {
				p := make([]byte, payloadLen)
				_, _ = srv.Read(p)
			}
			resp, _ := EncodeFrame(TCPAuthSuccess, "auth", time.Now().UnixMilli(), mustMarshal(t, &pb.ProtoAuthResponse{UserId: "u1"}))
			_, _ = srv.Write(resp)
			if id%2 == 0 {
				time.Sleep(5 * time.Millisecond)
				return
			}
			time.Sleep(25 * time.Millisecond)
		}(n, s)
		return c, nil
	}, 15*time.Millisecond)

	var wg sync.WaitGroup
	for i := 0; i < 6; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
			defer cancel()
			if idx%2 == 0 {
				_, _ = client.Connect(ctx, "ignored", "ticket")
			} else {
				_ = client.Close()
			}
		}(i)
	}
	wg.Wait()
	if err := client.Close(); err != nil {
		t.Fatalf("final Close() error = %v", err)
	}
}

func TestClientReliableEventsNotSilentlyDroppedAndTypingCoalesced(t *testing.T) {
	c := NewClient(nil, time.Hour)
	c.maxReliablePending = 4
	defer c.Close()

	// 填满 events channel (cap=64) 与可靠队列之前，先注入大量瞬时 typing 洪峰。
	for i := 0; i < 64; i++ {
		c.emit(Event{Kind: EventMessage, RequestID: "fill"})
	}
	for i := 0; i < 100; i++ {
		c.emit(Event{
			Kind: EventTyping,
			Typing: &pb.ProtoChatTypingNotify{
				ConversationId: "s:u1:u2",
				SenderId:       "u2",
				Action:         1,
				ExpiresAt:      int64(i + 1),
			},
		})
	}
	// 注入 6 条可靠消息（超过 maxReliablePending=4）与 1 条强制踢线。
	for i := 0; i < 6; i++ {
		c.emit(Event{
			Kind:      EventRevoke,
			RequestID: "rev",
			Revoke:    &pb.ProtoChatRevokeNotify{ServerMsgId: "srv"},
		})
	}
	c.emit(Event{
		Kind:        EventForceLogout,
		ForceLogout: &pb.ProtoForceLogoutNotify{Reason: "kicked"},
	})

	// 消费全部事件，验证存在显式 EventOverflow、ForceLogout 必达、且 typing 被合并为最新 1 条。
	var gotOverflow bool
	var gotForceLogout bool
	var typingEvents []Event
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case ev := <-c.Events():
			switch ev.Kind {
			case EventOverflow:
				gotOverflow = true
				if ev.DroppedCount <= 0 {
					t.Fatalf("EventOverflow DroppedCount = %d, want > 0", ev.DroppedCount)
				}
			case EventForceLogout:
				gotForceLogout = true
			case EventTyping:
				typingEvents = append(typingEvents, ev)
			}
		case <-time.After(100 * time.Millisecond):
			goto done
		}
	}
done:
	if !gotOverflow {
		t.Fatal("expected explicit EventOverflow when reliable queue saturated")
	}
	if !gotForceLogout {
		t.Fatal("expected sticky EventForceLogout to be delivered")
	}
	if len(typingEvents) != 1 || typingEvents[0].Typing.GetExpiresAt() != 100 {
		t.Fatalf("typing events = %d (last=%+v), want coalesced single latest event", len(typingEvents), typingEvents)
	}
}

func TestClientCloseNeverDeadlocksWhenConsumerStopped(t *testing.T) {
	c := NewClient(nil, time.Hour)
	for i := 0; i < 200; i++ {
		c.emit(Event{Kind: EventMessage, RequestID: "flood"})
	}
	done := make(chan error, 1)
	go func() {
		done <- c.Close()
	}()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Close() error = %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Close() deadlocked while event consumer was stopped")
	}
}

package client

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	"github.com/cheeseim/cheeseim-go-sdk/transport/tcpim"
	"github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestClientCurrentUserID(t *testing.T) {
	client := New(Config{
		APIBaseURL: "https://example.invalid",
		TCPAddr:    "127.0.0.1:9000",
		DeviceID:   "device-1",
		Platform:   "desktop",
		Timeout:    time.Second,
	})
	if client.CurrentUserID() != "" {
		t.Fatalf("CurrentUserID() = %q, want empty", client.CurrentUserID())
	}
}

func TestClientDeleteConversationRequiresInitializedSession(t *testing.T) {
	client := New(Config{})

	if err := client.DeleteConversation(context.Background(), "s:user-1:user-2"); err == nil {
		t.Fatal("DeleteConversation() error = nil, want initialized session error")
	}
}

func TestClientForceLogoutClearsSessionAndEmitsTypedEvent(t *testing.T) {
	client := New(Config{})
	client.accessToken = "access-token"
	client.currentUser = "user-1"
	client.sync = imsync.NewService(client.social)
	client.sync.SetAccessToken("access-token")

	client.handleTransportEvent(tcpim.Event{
		Kind:      tcpim.EventForceLogout,
		RequestID: "force-1",
		ForceLogout: &pb.ProtoForceLogoutNotify{
			Reason: "session replaced", SessionId: "session-1", DeviceId: "device-1", OccurredAt: 123,
		},
	})

	if client.CurrentUserID() != "" || client.accessTokenSnapshot() != "" {
		t.Fatalf("session was not cleared: user=%q token=%q", client.CurrentUserID(), client.accessTokenSnapshot())
	}
	event := <-client.Events()
	if event.Kind != types.EventKindForcedLogout || event.ForceLogout == nil || event.ForceLogout.SessionID != "session-1" {
		t.Fatalf("event = %#v, want typed forced logout", event)
	}
}

func TestResolveChatTarget(t *testing.T) {
	receiverID, groupID, sessionType, err := resolveChatTarget("s:u100:u200", "u100")
	if err != nil {
		t.Fatalf("resolveChatTarget() error = %v", err)
	}
	if receiverID != "u200" || groupID != "" || sessionType != 1 {
		t.Fatalf("unexpected target = %q %q %d", receiverID, groupID, sessionType)
	}
}

func TestResolveChatTargetGroup(t *testing.T) {
	receiverID, groupID, sessionType, err := resolveChatTarget("g:g123", "u100")
	if err != nil {
		t.Fatalf("resolveChatTarget() error = %v", err)
	}
	if receiverID != "" || groupID != "g123" || sessionType != 2 {
		t.Fatalf("unexpected target = %q %q %d", receiverID, groupID, sessionType)
	}
}

func TestResolveConversationID(t *testing.T) {
	tests := []struct {
		name     string
		message  types.Message
		expected string
	}{
		{
			name: "private chat sender < receiver",
			message: types.Message{
				SenderID: "a", ReceiverID: "b", ChatType: 1,
			},
			expected: "s:a:b",
		},
		{
			name: "private chat sender > receiver",
			message: types.Message{
				SenderID: "z", ReceiverID: "a", ChatType: 1,
			},
			expected: "s:a:z",
		},
		{
			name: "group chat",
			message: types.Message{
				GroupID: "g123", ChatType: 2,
			},
			expected: "g:g123",
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			result := resolveConversationID(tt.message)
			if result != tt.expected {
				t.Errorf("resolveConversationID() = %q, want %q", result, tt.expected)
			}
		})
	}
}

func TestClientTwoLevelQueueSaturationEmitsOverflowAndCoalescesTyping(t *testing.T) {
	c := New(Config{})
	c.maxReliablePending = 4
	defer c.Close()

	// 填满 client Level 2 channel (cap=64)。
	for i := 0; i < 64; i++ {
		c.handleTransportEvent(tcpim.Event{
			Kind: tcpim.EventMessage,
			Message: &pb.ProtoMessage{
				Seq:        int64(i + 1),
				ServerMsgId: "srv",
				SenderId:    "u2",
				ReceiverId:  "u1",
				ChatType:    1,
				Content:     []byte("hi"),
			},
		})
	}
	// 注入 typing 洪峰。
	for i := 0; i < 50; i++ {
		c.handleTransportEvent(tcpim.Event{
			Kind: tcpim.EventTyping,
			Typing: &pb.ProtoChatTypingNotify{
				ConversationId: "s:u1:u2",
				SenderId:       "u2",
				Action:         1,
				ExpiresAt:      int64(i + 1),
			},
		})
	}
	// 注入来自 Level 1 tcpim 的显式溢出事件与超过 maxReliablePending 的可靠事件。
	c.handleTransportEvent(tcpim.Event{Kind: tcpim.EventOverflow, DroppedCount: 3})
	for i := 0; i < 6; i++ {
		c.handleTransportEvent(tcpim.Event{
			Kind:   tcpim.EventRevoke,
			Revoke: &pb.ProtoChatRevokeNotify{ConversationId: "s:u1:u2", ServerMsgId: "srv"},
		})
	}
	c.handleTransportEvent(tcpim.Event{
		Kind:        tcpim.EventForceLogout,
		ForceLogout: &pb.ProtoForceLogoutNotify{Reason: "kicked"},
	})

	var overflowDropped int
	var gotForceLogout bool
	var typingCount int
	var lastTypingExp int64
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		select {
		case ev := <-c.Events():
			switch ev.Kind {
			case types.EventKindOverflow:
				overflowDropped += ev.DroppedCount
			case types.EventKindForcedLogout:
				gotForceLogout = true
			case types.EventKindTypingUpdated:
				typingCount++
				if ev.Typing != nil {
					lastTypingExp = ev.Typing.ExpiresAt
				}
			}
		case <-time.After(100 * time.Millisecond):
			goto done
		}
	}
done:
	if overflowDropped <= 3 {
		t.Fatalf("overflowDropped = %d, want > 3 (merged Level 1 + Level 2 overflow)", overflowDropped)
	}
	if !gotForceLogout {
		t.Fatal("expected sticky EventKindForcedLogout to be delivered")
	}
	if typingCount != 1 || lastTypingExp != 50 {
		t.Fatalf("typingCount=%d lastTypingExp=%d, want 1 and 50", typingCount, lastTypingExp)
	}
}

func TestClientCloseNeverDeadlocksWhenEventsFull(t *testing.T) {
	c := New(Config{})
	for i := 0; i < 200; i++ {
		c.handleTransportEvent(tcpim.Event{
			Kind: tcpim.EventMessage,
			Message: &pb.ProtoMessage{
				Seq:        int64(i + 1),
				SenderId:   "u2",
				ReceiverId: "u1",
				ChatType:   1,
			},
		})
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
		t.Fatal("client.Close() deadlocked while Events() channel was full and unread")
	}
}

func TestClientLogoutDrainsBufferedForceLogoutAndClosesBeforeRemoteRevoke(t *testing.T) {
	var sawLogoutHTTP bool
	var sessionClearedBeforeHTTP bool
	var c *Client
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/auth/logout" {
			sawLogoutHTTP = true
			sessionClearedBeforeHTTP = c.accessTokenSnapshot() == ""
			w.WriteHeader(http.StatusOK)
			return
		}
		http.NotFound(w, r)
	}))
	defer srv.Close()

	c = New(Config{APIBaseURL: srv.URL, Timeout: time.Second})
	c.accessToken = "tok-1"
	c.currentUser = "user-1"
	// 模拟退出前已有未消费的 FORCE_LOGOUT 残留在缓冲通道中
	c.emit(types.Event{
		Kind: types.EventKindForcedLogout,
		ForceLogout: &types.ForceLogout{
			Reason: "LOGOUT",
		},
	})

	if err := c.Logout(context.Background()); err != nil {
		t.Fatalf("Logout() error = %v", err)
	}
	if !sawLogoutHTTP {
		t.Fatal("expected HTTP /api/im/auth/logout to be called")
	}
	if !sessionClearedBeforeHTTP {
		t.Fatal("expected local session and transport to close before remote logout HTTP call")
	}
	select {
	case ev := <-c.Events():
		t.Fatalf("expected residual events to be drained after Logout, got %#v", ev)
	default:
	}
}



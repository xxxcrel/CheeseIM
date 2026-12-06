package store

import (
	"testing"
	"time"

	"github.com/cheeseim/cheesebox/internal/domain"
	"github.com/cheeseim/cheeseim-go-sdk/engine"
)

func TestAppStoreUpsertConversationOrdersByLastMessageTime(t *testing.T) {
	s := New()
	s.UpsertConversation(domain.ConversationSummary{ConversationID: "c1", LastMessageTime: 1})
	s.UpsertConversation(domain.ConversationSummary{ConversationID: "c2", LastMessageTime: 2})

	if len(s.ConversationOrder) != 2 || s.ConversationOrder[0] != "c2" {
		t.Fatalf("unexpected order = %#v", s.ConversationOrder)
	}
}

func TestAppStoreAppendMessageAndToast(t *testing.T) {
	s := New()
	s.SetFriends([]domain.FriendSummary{{UserID: "user-1"}})
	s.SetGroups([]domain.GroupSummary{{GroupID: "group-1"}})
	s.AppendMessage("c1", domain.MessageItem{ID: "m1"})
	s.PushToast(domain.ToastKindError, "boom")

	if len(s.Friends) != 1 || len(s.Groups) != 1 {
		t.Fatalf("roster = %#v %#v", s.Friends, s.Groups)
	}
	if len(s.MessagesByConv["c1"]) != 1 {
		t.Fatalf("messages = %#v", s.MessagesByConv)
	}
	if s.Toast.Message != "boom" || s.Toast.Kind != domain.ToastKindError {
		t.Fatalf("toast = %#v", s.Toast)
	}
}

func TestAppStoreRemoveConversationClearsViewProjection(t *testing.T) {
	s := New()
	s.UpsertConversation(domain.ConversationSummary{ConversationID: "c1"})
	s.SetActiveConversation("c1")
	s.SetMessages("c1", []domain.MessageItem{{ID: "m1"}})
	s.SetTyping(engine.TypingIndicator{ConversationID: "c1", SenderID: "u2", ExpiresAt: time.Now().Add(time.Minute).UnixMilli()})

	s.RemoveConversation("c1")

	if s.ActiveConversation != "" || len(s.Conversations) != 0 || len(s.MessagesByConv) != 0 || len(s.TypingByConv) != 0 {
		t.Fatalf("conversation view projection retained: active=%q conversations=%#v messages=%#v typing=%#v",
			s.ActiveConversation, s.Conversations, s.MessagesByConv, s.TypingByConv)
	}
}

func TestAppStoreAppendMessageDeduplicatesAndSortsBySeq(t *testing.T) {
	s := New()
	s.AppendMessage("c1", domain.MessageItem{ID: "server-2", ServerMsgID: "server-2", Sequence: 8, Content: "second"})
	s.AppendMessage("c1", domain.MessageItem{ID: "server-1", ServerMsgID: "server-1", Sequence: 7, Content: "first"})
	s.AppendMessage("c1", domain.MessageItem{ID: "server-1", ServerMsgID: "server-1", Sequence: 7, Content: "first-updated"})

	items := s.MessagesByConv["c1"]
	if len(items) != 2 {
		t.Fatalf("messages = %#v, want 2 deduped items", items)
	}
	if items[0].Sequence != 7 || items[0].Content != "first-updated" || items[1].Sequence != 8 {
		t.Fatalf("unexpected sorted messages = %#v", items)
	}
}

func TestAppStoreTypingProjectionAndExpiry(t *testing.T) {
	s := New()
	now := time.Now().UnixMilli()
	s.SetTyping(engine.TypingIndicator{
		ConversationID: "s:u1:u2",
		SenderID:       "u2",
		SenderLabel:    "Bob",
		ExpiresAt:      now + 4000,
	})
	indicator, ok := s.ActiveTyping("s:u1:u2", now)
	if !ok || indicator.SenderLabel != "Bob" {
		t.Fatalf("indicator = %#v ok=%v", indicator, ok)
	}
	if _, ok := s.ActiveTyping("s:u1:u2", now+5000); ok {
		t.Fatal("expired typing indicator should not be active")
	}
	s.ClearTyping("s:u1:u2")
	if _, ok := s.ActiveTyping("s:u1:u2", now); ok {
		t.Fatal("typing indicator should be cleared")
	}
}

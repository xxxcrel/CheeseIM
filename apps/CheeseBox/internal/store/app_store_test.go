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

func TestAppStoreConversationWatermarksReconcileMessagesAndProtectAuthoritativeHistory(t *testing.T) {
	s := New()
	const convID = "s:u1:u2"

	// 本地先有草稿，再合入权威历史，再收到迟到草稿。
	s.AppendMessage(convID, domain.MessageItem{
		ID:            "cli-1",
		ConversationID: convID,
		Sequence:      0,
		ClientMsgID:   "cli-1",
		SenderID:      "u1",
		Self:          true,
		Content:       "draft",
		SendTime:      100,
		DeliveryState: "sending",
	})
	s.AppendMessage(convID, domain.MessageItem{
		ID:            "srv-1",
		ConversationID: convID,
		Sequence:      1,
		ClientMsgID:   "cli-1",
		ServerMsgID:   "srv-1",
		SenderID:      "u1",
		Self:          true,
		Content:       "authoritative",
		SendTime:      120,
		DeliveryState: "sent",
	})
	s.AppendMessage(convID, domain.MessageItem{
		ID:            "cli-1",
		ConversationID: convID,
		Sequence:      0,
		ClientMsgID:   "cli-1",
		SenderID:      "u1",
		Self:          true,
		Content:       "late-draft",
		SendTime:      90,
		DeliveryState: "broker_accepted",
	})
	s.AppendMessage(convID, domain.MessageItem{
		ID:            "srv-2",
		ConversationID: convID,
		Sequence:      2,
		ClientMsgID:   "cli-2",
		ServerMsgID:   "srv-2",
		SenderID:      "u1",
		Self:          true,
		Content:       "second",
		SendTime:      200,
		DeliveryState: "committed",
	})

	// ApplyConversations 推进 PeerReadSeq=1, PeerDeliveredSeq=2，联动刷新本地缓存消息状态。
	s.ApplyConversations([]engine.ConversationRecord{{
		ConversationID:   convID,
		Title:            "u2",
		PeerReadSeq:      1,
		PeerDeliveredSeq: 2,
	}})

	items := s.MessagesByConv[convID]
	if len(items) != 2 {
		t.Fatalf("len(items) = %d, want 2: %+v", len(items), items)
	}
	if items[0].Content != "authoritative" || items[0].DeliveryState != "read" {
		t.Fatalf("items[0] = %+v, want authoritative & read", items[0])
	}
	if items[1].DeliveryState != "delivered" {
		t.Fatalf("items[1] = %+v, want delivered", items[1])
	}
}

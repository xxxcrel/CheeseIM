package store

import (
	"path/filepath"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestSQLiteStoreAtomicDeliveryAckAndRevokeSearch(t *testing.T) {
	dir := t.TempDir()
	st, err := OpenForUser(dir, "user-1")
	if err != nil {
		t.Fatalf("OpenForUser() error = %v", err)
	}
	defer st.Close()

	// 1. 原子落盘消息与待确认送达高水位
	saved, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
		ID:             "srv-1",
		ConversationID: "s:user-1:user-2",
		Sequence:       1,
		ServerMsgID:    "srv-1",
		SenderID:       "user-2",
		SenderLabel:    "Bob",
		Content:        "你好 CheeseIM 桌面客户端",
		SendTime:       1000,
	}, &engine.PendingDeliveryAck{
		OperationID:    "op-1",
		ConversationID: "s:user-1:user-2",
		DeliveredSeq:   1,
	})
	if err != nil {
		t.Fatalf("SaveIncomingWithDeliveryAck() error = %v", err)
	}
	if saved.Sequence != 1 {
		t.Fatalf("saved.Sequence = %d, want 1", saved.Sequence)
	}

	acks, err := st.PendingDeliveryAcks()
	if err != nil || len(acks) != 1 || acks[0].OperationID != "op-1" {
		t.Fatalf("PendingDeliveryAcks() = %+v, err=%v", acks, err)
	}

	// 2. 全文搜索（中英文 trigram 与短词）
	hits, err := st.SearchMessages("CheeseIM", "", 10)
	if err != nil || len(hits) != 1 {
		t.Fatalf("SearchMessages(CheeseIM) = %+v, err=%v", hits, err)
	}
	shortHits, err := st.SearchMessages("你好", "s:user-1:user-2", 10)
	if err != nil || len(shortHits) != 1 {
		t.Fatalf("SearchMessages(你好) = %+v, err=%v", shortHits, err)
	}

	// 3. 撤回消息后原内容隐藏且不再被搜索命中
	revoked, updated, err := st.ApplyRevoke(engine.RevokeTombstone{
		ConversationID:  "s:user-1:user-2",
		ServerMsgID:     "srv-1",
		MutationVersion: 1,
		RevokedBy:       "Bob",
		RevokedAt:       2000,
	})
	if err != nil || !updated || !revoked.Revoked || revoked.Content != engine.RevokedPlaceholder {
		t.Fatalf("ApplyRevoke() = %+v, updated=%v, err=%v", revoked, updated, err)
	}
	afterRevokeHits, err := st.SearchMessages("CheeseIM", "", 10)
	if err != nil || len(afterRevokeHits) != 0 {
		t.Fatalf("revoked message must be removed from search index: %+v, err=%v", afterRevokeHits, err)
	}

	// 4. 先到 tombstone 后到消息仍保持撤回隐藏
	if _, _, err := st.ApplyRevoke(engine.RevokeTombstone{
		ConversationID:  "s:user-1:user-2",
		ServerMsgID:     "srv-2",
		MutationVersion: 3,
		RevokedBy:       "Bob",
		RevokedAt:       3000,
	}); err != nil {
		t.Fatalf("ApplyRevoke(tombstone) error = %v", err)
	}
	late, err := st.UpsertMessages("s:user-1:user-2", []engine.MessageRecord{{
		ID:             "srv-2",
		ConversationID: "s:user-1:user-2",
		Sequence:       2,
		ServerMsgID:    "srv-2",
		SenderID:       "user-2",
		Content:        "late secret",
		SendTime:       2500,
	}})
	if err != nil || len(late) != 1 || !late[0].Revoked || late[0].Content != engine.RevokedPlaceholder {
		t.Fatalf("late message must respect tombstone: %+v, err=%v", late, err)
	}

	// 5. 离线控制事件页原子推进游标并更新发送消息已读态
	_, err = st.UpsertMessages("s:user-1:user-2", []engine.MessageRecord{{
		ID:             "c-3",
		ConversationID: "s:user-1:user-2",
		Sequence:       3,
		ClientMsgID:    "c-3",
		ServerMsgID:    "srv-3",
		SenderID:       "user-1",
		Self:           true,
		Content:        "mine",
		SendTime:       3500,
		DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
	}})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}
	if err := st.ApplyControlEventPage(
		42,
		[]sdktypes.ReadUpdate{{ConversationID: "s:user-1:user-2", ReaderID: "user-2", ReadSeq: 3}},
		nil,
		nil,
	); err != nil {
		t.Fatalf("ApplyControlEventPage() error = %v", err)
	}
	cursor, _ := st.GetControlEventCursor()
	if cursor != 42 {
		t.Fatalf("control cursor = %d, want 42", cursor)
	}
	msgs, _ := st.ListMessages("s:user-1:user-2", 0, 10)
	if len(msgs) != 3 || msgs[2].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("expected message seq=3 to be read, got %+v", msgs)
	}

	// 6. 验证按 userID 隔离数据库路径
	other, err := OpenForUser(dir, "user-2")
	if err != nil {
		t.Fatalf("OpenForUser(user-2) error = %v", err)
	}
	defer other.Close()
	if filepath.Clean(st.path) == filepath.Clean(other.path) {
		t.Fatal("different users must not share the same sqlite file")
	}
}

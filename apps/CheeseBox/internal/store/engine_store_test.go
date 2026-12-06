package store

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestJSONEngineStoreControlWatermarksAndRevokePersistAcrossRestartAndDelete(t *testing.T) {
	dir := t.TempDir()
	st, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("NewJSONEngineStore() error = %v", err)
	}

	if err := st.ApplyControlEventPage(
		12,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 5}},
		[]sdktypes.DeliveryUpdate{{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 8}},
		[]sdktypes.RevokeUpdate{{ConversationID: "s:u1:u2", ServerMsgID: "srv-6", OperatorUserID: "u1", MutationVersion: 2}},
	); err != nil {
		t.Fatalf("ApplyControlEventPage() error = %v", err)
	}
	if err := st.SaveCoveredRanges("s:u1:u2", []imsync.SeqInterval{{Start: 1, End: 8}}); err != nil {
		t.Fatalf("SaveCoveredRanges() error = %v", err)
	}

	// 模拟重启重新打开同一个 JSON 文件，验证控制游标、控制水位、撤回 tombstone 与覆盖区间全部恢复。
	reopened, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("reopen NewJSONEngineStore() error = %v", err)
	}
	cursor, err := reopened.GetControlEventCursor()
	if err != nil || cursor != 12 {
		t.Fatalf("controlCursor = %d err=%v, want 12", cursor, err)
	}
	covered, err := reopened.GetCoveredRanges("s:u1:u2")
	if err != nil || len(covered) != 1 || covered[0] != (imsync.SeqInterval{Start: 1, End: 8}) {
		t.Fatalf("covered = %+v err=%v", covered, err)
	}

	// 删除会话后，独立控制水位与撤回 tombstone 仍对晚到消息生效。
	if err := reopened.DeleteConversation("s:u1:u2"); err != nil {
		t.Fatalf("DeleteConversation() error = %v", err)
	}
	saved, err := reopened.UpsertMessages("s:u1:u2", []engine.MessageRecord{
		{ConversationID: "s:u1:u2", Sequence: 5, ServerMsgID: "srv-5", Self: true, Content: "read"},
		{ConversationID: "s:u1:u2", Sequence: 6, ServerMsgID: "srv-6", Self: true, Content: "secret"},
		{ConversationID: "s:u1:u2", Sequence: 8, ServerMsgID: "srv-8", Self: true, Content: "delivered"},
	})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}
	if saved[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq=5 state = %q, want read", saved[0].DeliveryState)
	}
	if !saved[1].Revoked || saved[1].Content != engine.RevokedPlaceholder {
		t.Fatalf("seq=6 revoked = %v content = %q, want tombstone", saved[1].Revoked, saved[1].Content)
	}
	if saved[2].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq=8 state = %q, want delivered", saved[2].DeliveryState)
	}
}

func TestJSONEngineStoreSaveIncomingWithDeliveryAckRollsBackOnDiskFailure(t *testing.T) {
	dir := t.TempDir()
	st, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("NewJSONEngineStore() error = %v", err)
	}

	// 将临时文件路径占为目录以制造落盘失败。
	if err := os.Mkdir(filepath.Join(dir, storeFileName+".tmp"), 0755); err != nil {
		t.Fatalf("mkdir tmp blocker failed: %v", err)
	}

	_, err = st.SaveIncomingWithDeliveryAck(
		engine.MessageRecord{
			ID:             "srv-1",
			ConversationID: "s:u1:u2",
			Sequence:       1,
			ServerMsgID:    "srv-1",
			SenderID:       "u2",
			Content:        "hello",
		},
		&engine.PendingDeliveryAck{
			OperationID:    "op-1",
			ConversationID: "s:u1:u2",
			DeliveredSeq:   1,
		},
	)
	if err == nil {
		t.Fatal("expected SaveIncomingWithDeliveryAck to fail when atomic save is blocked")
	}
	msgs, _ := st.ListMessages("s:u1:u2", 0, 10)
	acks, _ := st.PendingDeliveryAcks()
	if len(msgs) != 0 || len(acks) != 0 {
		t.Fatalf("state not rolled back on save failure: msgs=%d acks=%d", len(msgs), len(acks))
	}
}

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

func TestJSONEngineStoreUpsertConversationsAdvancesWatermarksAndProtectsAuthoritativePayload(t *testing.T) {
	dir := t.TempDir()
	st, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("NewJSONEngineStore() error = %v", err)
	}

	const convID = "s:u1:u2"
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{
		{
			ID:             "cli-1",
			ConversationID: convID,
			Sequence:       0,
			ClientMsgID:    "cli-1",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "draft-1",
			SendTime:       1000,
			DeliveryState:  string(sdktypes.MessageDeliverySending),
		},
		{
			ID:             "srv-2",
			ConversationID: convID,
			Sequence:       2,
			ClientMsgID:    "cli-2",
			ServerMsgID:    "srv-2",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "committed-2",
			SendTime:       1200,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
		{
			ID:             "srv-3",
			ConversationID: convID,
			Sequence:       3,
			ClientMsgID:    "cli-3",
			ServerMsgID:    "srv-3",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "committed-3",
			SendTime:       1300,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	// 权威历史 seq=1 覆盖本地草稿 cli-1，随后迟到草稿 seq=0 不得反盖权威内容。
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{
		{
			ID:             "srv-1",
			ConversationID: convID,
			Sequence:       1,
			ClientMsgID:    "cli-1",
			ServerMsgID:    "srv-1",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "authoritative-1",
			SendTime:       1050,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
		{
			ID:             "cli-1",
			ConversationID: convID,
			Sequence:       0,
			ClientMsgID:    "cli-1",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "stale-draft-1",
			SendTime:       999,
			DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages(merge) error = %v", err)
	}

	// UpsertConversations 推进 PeerReadSeq=1, PeerDeliveredSeq=2，并持久化到磁盘后重开验证。
	if err := st.UpsertConversations([]engine.ConversationRecord{{
		ConversationID:   convID,
		Title:            "u2",
		ServerMaxSeq:     3,
		PeerReadSeq:      1,
		PeerDeliveredSeq: 2,
	}}); err != nil {
		t.Fatalf("UpsertConversations() error = %v", err)
	}

	reopened, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("reopen NewJSONEngineStore() error = %v", err)
	}
	msgs, err := reopened.ListMessages(convID, 0, 10)
	if err != nil || len(msgs) != 3 {
		t.Fatalf("ListMessages() = %+v, err=%v", msgs, err)
	}
	if msgs[0].Content != "authoritative-1" || msgs[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq=1 = %+v, want authoritative-1 & read", msgs[0])
	}
	if msgs[1].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq=2 = %+v, want delivered", msgs[1])
	}
	if msgs[2].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("seq=3 = %+v, want committed", msgs[2])
	}
}

func TestJSONEngineStoreApplySendRejectedPersistsAndProtectsCommitted(t *testing.T) {
	dir := t.TempDir()
	st, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("NewJSONEngineStore() error = %v", err)
	}

	const convID = "g:box-grp"
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{{
		ID:             "cli-rej",
		ConversationID: convID,
		Sequence:       0,
		ClientMsgID:    "cli-rej",
		ServerMsgID:    "srv-rej",
		SenderID:       "u1",
		Self:           true,
		ContentType:    101,
		Content:        "blocked msg",
		SendTime:       1000,
		DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
	}}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	updated, changed, err := st.ApplySendRejected(sdktypes.MessageSendRejectedUpdate{
		ConversationID: convID,
		ServerMsgID:    "srv-rej",
		ClientMsgID:    "cli-rej",
		SenderID:       "u1",
		Code:           1103,
		Permission:     "GROUP_NOT_MEMBER",
		Reason:         "not a group member",
	}, "u1")
	if err != nil || !changed {
		t.Fatalf("ApplySendRejected() changed=%v err=%v", changed, err)
	}
	if updated.DeliveryState != string(sdktypes.MessageDeliveryFailed) || updated.ErrorCode != 1103 {
		t.Fatalf("updated = %+v, want failed code=1103", updated)
	}

	reopened, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("reopen error = %v", err)
	}
	msgs, _ := reopened.ListMessages(convID, 0, 10)
	if len(msgs) != 1 || msgs[0].DeliveryState != string(sdktypes.MessageDeliveryFailed) || msgs[0].ErrorReason != "not a group member" {
		t.Fatalf("persisted rejected msg = %+v", msgs)
	}
}

func TestJSONEngineStoreSaveIncomingWithDeliveryAckDirectVsGroupAndNotification(t *testing.T) {
	dir := t.TempDir()
	st, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("NewJSONEngineStore() error = %v", err)
	}

	for _, tc := range []struct {
		convID string
		seq    int64
		ack    *engine.PendingDeliveryAck
	}{
		{convID: "g:crew", seq: 1, ack: nil},
		{convID: "g:mega-100k", seq: 2, ack: &engine.PendingDeliveryAck{}},
		{convID: "n:u1", seq: 1, ack: nil},
		{convID: "ng:crew", seq: 1, ack: &engine.PendingDeliveryAck{}},
	} {
		saved, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
			ID:             tc.convID + "-srv",
			ConversationID: tc.convID,
			Sequence:       tc.seq,
			ServerMsgID:    tc.convID + "-srv",
			SenderID:       "u2",
			Content:        "msg-" + tc.convID,
			SendTime:       1000 + tc.seq,
		}, tc.ack)
		if err != nil {
			t.Fatalf("SaveIncomingWithDeliveryAck(%s) error = %v", tc.convID, err)
		}
		if saved.Sequence != tc.seq {
			t.Fatalf("saved(%s).Sequence = %d, want %d", tc.convID, saved.Sequence, tc.seq)
		}
	}

	if _, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
		ID:             "s-srv-2",
		ConversationID: "s:u1:u2",
		Sequence:       2,
		ServerMsgID:    "s-srv-2",
		SenderID:       "u2",
		Content:        "direct-2",
		SendTime:       2000,
	}, &engine.PendingDeliveryAck{
		OperationID:    "op-s-2",
		ConversationID: "s:u1:u2",
		DeliveredSeq:   2,
	}); err != nil {
		t.Fatalf("SaveIncomingWithDeliveryAck(s: seq=2) error = %v", err)
	}
	if _, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
		ID:             "s-srv-1",
		ConversationID: "s:u1:u2",
		Sequence:       1,
		ServerMsgID:    "s-srv-1",
		SenderID:       "u2",
		Content:        "direct-1",
		SendTime:       1900,
	}, &engine.PendingDeliveryAck{
		OperationID:    "op-s-1",
		ConversationID: "s:u1:u2",
		DeliveredSeq:   1,
	}); err != nil {
		t.Fatalf("SaveIncomingWithDeliveryAck(s: seq=1) error = %v", err)
	}

	reopened, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("reopen NewJSONEngineStore() error = %v", err)
	}
	for _, convID := range []string{"g:crew", "g:mega-100k", "n:u1", "ng:crew"} {
		msgs, err := reopened.ListMessages(convID, 0, 10)
		if err != nil || len(msgs) != 1 {
			t.Fatalf("reopened.ListMessages(%s) = %+v, err=%v", convID, msgs, err)
		}
	}
	acks, err := reopened.PendingDeliveryAcks()
	if err != nil || len(acks) != 1 || acks[0].OperationID != "op-s-2" || acks[0].DeliveredSeq != 2 {
		t.Fatalf("reopened.PendingDeliveryAcks() = %+v, err=%v, want only op-s-2@2", acks, err)
	}
}

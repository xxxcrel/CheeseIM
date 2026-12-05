package store

import (
	"database/sql"
	"path/filepath"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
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

func TestSQLiteStoreControlSnapshotRestoredAcrossRestartAndDelete(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "im.db")

	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open() error = %v", err)
	}
	// 控制事件先于原消息到达，并原子推进游标。
	if err := st.ApplyControlEventPage(
		100,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 5}},
		[]sdktypes.DeliveryUpdate{{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 8}},
		[]sdktypes.RevokeUpdate{{
			ConversationID:  "s:u1:u2",
			ServerMsgID:     "srv-6",
			OperatorUserID:  "u2",
			OperatorName:    "Bob",
			RevokedAt:       9999,
			MutationVersion: 4,
		}},
	); err != nil {
		t.Fatalf("ApplyControlEventPage() error = %v", err)
	}
	if err := st.SaveCoveredRanges("s:u1:u2", []imsync.SeqInterval{{Start: 101, End: 101}}); err != nil {
		t.Fatalf("SaveCoveredRanges() error = %v", err)
	}
	// 即使发生全量会话重建删除，独立控制水位与撤回 tombstone 也不得丢失。
	if err := st.DeleteConversation("s:u1:u2"); err != nil {
		t.Fatalf("DeleteConversation() error = %v", err)
	}
	if err := st.Close(); err != nil {
		t.Fatalf("Close() error = %v", err)
	}

	// 模拟进程重启。
	reopened, err := Open(dbPath)
	if err != nil {
		t.Fatalf("re-Open() error = %v", err)
	}
	defer reopened.Close()

	cursor, err := reopened.GetControlEventCursor()
	if err != nil || cursor != 100 {
		t.Fatalf("control cursor after restart = %d, err=%v, want 100", cursor, err)
	}

	// 原消息滞后到达，已读/送达/撤回三种效果必须全部恢复。
	saved, err := reopened.UpsertMessages("s:u1:u2", []engine.MessageRecord{
		{ID: "srv-5", ConversationID: "s:u1:u2", Sequence: 5, ServerMsgID: "srv-5", Self: true, Content: "msg-5"},
		{ID: "srv-6", ConversationID: "s:u1:u2", Sequence: 6, ServerMsgID: "srv-6", Self: true, Content: "secret-6"},
		{ID: "srv-8", ConversationID: "s:u1:u2", Sequence: 8, ServerMsgID: "srv-8", Self: true, Content: "msg-8"},
		{ID: "srv-9", ConversationID: "s:u1:u2", Sequence: 9, ServerMsgID: "srv-9", Self: true, Content: "msg-9", DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted)},
	})
	if err != nil {
		t.Fatalf("UpsertMessages() after restart error = %v", err)
	}
	if saved[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq=5 state = %q, want read", saved[0].DeliveryState)
	}
	if !saved[1].Revoked || saved[1].Content != engine.RevokedPlaceholder || saved[1].RevokedBy != "Bob" {
		t.Fatalf("seq=6 should be revoked after restart, got %+v", saved[1])
	}
	if saved[2].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq=8 state = %q, want delivered", saved[2].DeliveryState)
	}
	if saved[3].DeliveryState != string(sdktypes.MessageDeliveryBrokerAccepted) {
		t.Fatalf("seq=9 state = %q, want broker_accepted", saved[3].DeliveryState)
	}
}

func TestSQLiteStoreControlSnapshotFailureDoesNotCommitCursor(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "im.db")
	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open() error = %v", err)
	}
	defer st.Close()

	// 注入写控制快照失败触发器，验证原子事务回滚且 control_cursor 不会提前推进。
	if _, err := st.db.Exec(`
		CREATE TRIGGER fail_revoke_write BEFORE INSERT ON revoke_tombstones
		BEGIN
			SELECT RAISE(ABORT, 'injected snapshot write failure');
		END;
	`); err != nil {
		t.Fatalf("create trigger error = %v", err)
	}

	err = st.ApplyControlEventPage(
		77,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 12}},
		nil,
		[]sdktypes.RevokeUpdate{{ConversationID: "s:u1:u2", ServerMsgID: "srv-12", MutationVersion: 1}},
	)
	if err == nil {
		t.Fatal("ApplyControlEventPage() expected error on injected write failure")
	}
	cursor, _ := st.GetControlEventCursor()
	if cursor != 0 {
		t.Fatalf("control cursor = %d after failed snapshot write, want 0", cursor)
	}
	// 同页的 read 水位也必须随事务回滚。
	saved, _ := st.UpsertMessages("s:u1:u2", []engine.MessageRecord{
		{ID: "srv-12", ConversationID: "s:u1:u2", Sequence: 12, ServerMsgID: "srv-12", Self: true, DeliveryState: string(sdktypes.MessageDeliveryBrokerAccepted)},
	})
	if saved[0].DeliveryState != string(sdktypes.MessageDeliveryBrokerAccepted) {
		t.Fatalf("rolled-back read watermark leaked into message state: %+v", saved[0])
	}
}

func TestSQLiteStoreMigratesLegacySchemaV0(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "legacy.db")

	rawDB, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatalf("sql.Open() error = %v", err)
	}
	legacyDDL := `
		CREATE TABLE conversations (
			conversation_id    TEXT PRIMARY KEY,
			title              TEXT NOT NULL DEFAULT '',
			subtitle           TEXT NOT NULL DEFAULT '',
			kind               INTEGER NOT NULL DEFAULT 0,
			last_msg_preview   TEXT NOT NULL DEFAULT '',
			last_msg_time      INTEGER NOT NULL DEFAULT 0,
			unread_count       INTEGER NOT NULL DEFAULT 0,
			synced_max_seq     INTEGER NOT NULL DEFAULT 0,
			server_max_seq     INTEGER NOT NULL DEFAULT 0,
			peer_delivered_seq INTEGER NOT NULL DEFAULT 0,
			peer_read_seq      INTEGER NOT NULL DEFAULT 0,
			pinned             INTEGER NOT NULL DEFAULT 0,
			not_notify         INTEGER NOT NULL DEFAULT 0
		);
		INSERT INTO conversations(conversation_id, title, synced_max_seq, server_max_seq, peer_delivered_seq, peer_read_seq)
		VALUES ('s:u1:u2', 'Bob', 20, 25, 15, 10);
	`
	if _, err := rawDB.Exec(legacyDDL); err != nil {
		rawDB.Close()
		t.Fatalf("legacy DDL error = %v", err)
	}
	_ = rawDB.Close()

	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open(legacy) error = %v", err)
	}
	defer st.Close()

	covered, err := st.GetCoveredRanges("s:u1:u2")
	if err != nil || len(covered) != 1 || covered[0] != (imsync.SeqInterval{Start: 1, End: 20}) {
		t.Fatalf("migrated covered ranges = %+v, err=%v, want [{1 20}]", covered, err)
	}
	// 删除 conversations 后仍能从回填的 control_watermarks 恢复旧版水位。
	_ = st.DeleteConversation("s:u1:u2")
	saved, err := st.UpsertMessages("s:u1:u2", []engine.MessageRecord{
		{ID: "srv-10", ConversationID: "s:u1:u2", Sequence: 10, ServerMsgID: "srv-10", Self: true},
		{ID: "srv-15", ConversationID: "s:u1:u2", Sequence: 15, ServerMsgID: "srv-15", Self: true},
	})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}
	if saved[0].DeliveryState != string(sdktypes.MessageDeliveryRead) || saved[1].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("migrated watermarks not applied: %+v", saved)
	}
}


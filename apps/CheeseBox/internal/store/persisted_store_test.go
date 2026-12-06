package store

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func TestPersistedStoreDeliveryAckSurvivesReloadAndCompletes(t *testing.T) {
	dir := t.TempDir()
	first, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("NewPersistedStore() error = %v", err)
	}
	first.AppendMessage("s:u1:u2", MessageRecord{ServerMsgID: "m1", Sequence: 7})
	if err := first.StageDeliveryAck(PendingDeliveryAck{OperationID: "op-1", ConversationID: "s:u1:u2", DeliveredSeq: 7}); err != nil {
		t.Fatalf("StageDeliveryAck() error = %v", err)
	}
	reloaded, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("reload error = %v", err)
	}
	want := []PendingDeliveryAck{{OperationID: "op-1", ConversationID: "s:u1:u2", DeliveredSeq: 7}}
	if got := reloaded.PendingDeliveryAcks(); !reflect.DeepEqual(got, want) {
		t.Fatalf("PendingDeliveryAcks() = %#v, want %#v", got, want)
	}
	if len(reloaded.GetMessages("s:u1:u2")) != 1 {
		t.Fatal("message and pending ack were not persisted together")
	}
	if err := reloaded.CompleteDeliveryAck("op-1"); err != nil {
		t.Fatalf("CompleteDeliveryAck() error = %v", err)
	}
	again, err := NewPersistedStore(dir)
	if err != nil || len(again.PendingDeliveryAcks()) != 0 {
		t.Fatalf("completed ack survived reload: %#v, err=%v", again.PendingDeliveryAcks(), err)
	}
}

func TestPersistedStoreCoalescesDeliveryAckByConversation(t *testing.T) {
	persisted, err := NewPersistedStore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	_ = persisted.StageDeliveryAck(PendingDeliveryAck{OperationID: "op-1", ConversationID: "g:1", DeliveredSeq: 7})
	_ = persisted.StageDeliveryAck(PendingDeliveryAck{OperationID: "op-2", ConversationID: "g:1", DeliveredSeq: 9})
	got := persisted.PendingDeliveryAcks()
	if len(got) != 1 || got[0].OperationID != "op-2" || got[0].DeliveredSeq != 9 {
		t.Fatalf("PendingDeliveryAcks() = %#v", got)
	}
}

func TestNewPersistedStoreForUserUsesSeparateNamespacePerUser(t *testing.T) {
	baseDir := t.TempDir()

	first, err := NewPersistedStoreForUser(baseDir, "user-1")
	if err != nil {
		t.Fatalf("NewPersistedStoreForUser() error = %v", err)
	}
	second, err := NewPersistedStoreForUser(baseDir, "user/2")
	if err != nil {
		t.Fatalf("NewPersistedStoreForUser() error = %v", err)
	}

	if first.path() == second.path() {
		t.Fatalf("paths should differ, got %q", first.path())
	}
	if filepath.Dir(filepath.Dir(first.path())) != filepath.Join(baseDir, "users") {
		t.Fatalf("first path = %q, want under users namespace", first.path())
	}
}

func TestPersistedStoreControlEventCursorSurvivesReloadAndNeverRegresses(t *testing.T) {
	dir := t.TempDir()
	first, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("NewPersistedStore() error = %v", err)
	}
	if err := first.SetControlEventCursor(42); err != nil {
		t.Fatalf("SetControlEventCursor() error = %v", err)
	}
	if err := first.SetControlEventCursor(41); err != nil {
		t.Fatalf("regressing SetControlEventCursor() error = %v", err)
	}

	reloaded, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("reload NewPersistedStore() error = %v", err)
	}
	if got := reloaded.GetControlEventCursor(); got != 42 {
		t.Fatalf("control cursor = %d, want 42", got)
	}
}

func TestPersistedStoreControlSnapshotsSurviveReloadAndDeleteForLateMessages(t *testing.T) {
	dir := t.TempDir()
	first, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("NewJSONEngineStore() error = %v", err)
	}
	// 控制事件早于消息体到达并随游标原子落盘。
	err = first.ApplyControlEventPage(
		55,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 7}},
		[]sdktypes.DeliveryUpdate{{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 9}},
		[]sdktypes.RevokeUpdate{{ConversationID: "s:u1:u2", ServerMsgID: "srv-8", OperatorUserID: "u1", MutationVersion: 3}},
	)
	if err != nil {
		t.Fatalf("ApplyControlEventPage() error = %v", err)
	}
	// 删除会话后持久化层仍需保留控制快照，避免重启后已推进游标对应的效果丢失。
	if err := first.DeleteConversation("s:u1:u2"); err != nil {
		t.Fatalf("DeleteConversation() error = %v", err)
	}

	reloaded, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatalf("reload error = %v", err)
	}
	cursor, err := reloaded.GetControlEventCursor()
	if err != nil || cursor != 55 {
		t.Fatalf("ControlEventCursor = %d err=%v, want 55", cursor, err)
	}

	items, err := reloaded.UpsertMessages("s:u1:u2", []engine.MessageRecord{
		{ConversationID: "s:u1:u2", ServerMsgID: "srv-7", Sequence: 7, Self: true, Content: "read-me"},
		{ConversationID: "s:u1:u2", ServerMsgID: "srv-8", Sequence: 8, Self: true, Content: "secret"},
		{ConversationID: "s:u1:u2", ServerMsgID: "srv-9", Sequence: 9, Self: true, Content: "delivered-me"},
	})
	if err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}
	if len(items) != 3 {
		t.Fatalf("messages = %#v", items)
	}
	if items[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq 7 DeliveryState = %q, want read", items[0].DeliveryState)
	}
	if !items[1].Revoked || items[1].Content != engine.RevokedPlaceholder || items[1].MutationVersion != 3 {
		t.Fatalf("seq 8 revoke state = %#v", items[1])
	}
	if items[2].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq 9 DeliveryState = %q, want delivered", items[2].DeliveryState)
	}
}

func TestJSONEngineStoreControlSnapshotWriteFailureDoesNotAdvanceCursorOrMemory(t *testing.T) {
	dir := t.TempDir()
	st, err := NewJSONEngineStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(dir, storeFileName+".tmp"), 0755); err != nil {
		t.Fatal(err)
	}

	err = st.ApplyControlEventPage(
		99,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 12}},
		[]sdktypes.DeliveryUpdate{{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 15}},
		[]sdktypes.RevokeUpdate{{ConversationID: "s:u1:u2", ServerMsgID: "srv-1", MutationVersion: 1}},
	)
	if err == nil {
		t.Fatal("expected ApplyControlEventPage() error")
	}
	if cur, _ := st.GetControlEventCursor(); cur != 0 {
		t.Fatalf("cursor advanced on failure: %d", cur)
	}
	deliv, read, revokes := st.ps.GetControlSnapshots()
	if len(deliv) != 0 || len(read) != 0 || len(revokes) != 0 {
		t.Fatalf("in-memory control snapshots mutated on failure: deliv=%#v read=%#v revokes=%#v",
			deliv, read, revokes)
	}
}

func TestPersistedStoreMigratesLegacyV0AndRejectsCorruptJSON(t *testing.T) {
	dir := t.TempDir()
	legacyJSON := `{
		"messages": {
			"s:u1:u2": [
				{"id": "srv-1", "conversation_id": "s:u1:u2", "seq": 1, "server_msg_id": "srv-1", "content": "hi"},
				{"id": "srv-3", "conversation_id": "s:u1:u2", "seq": 3, "server_msg_id": "srv-3", "content": "yo"}
			]
		},
		"conversations": {
			"s:u1:u2": {"conversation_id": "s:u1:u2", "title": "u2"}
		},
		"control_event_cursor": 10
	}`
	if err := os.WriteFile(filepath.Join(dir, storeFileName), []byte(legacyJSON), 0o600); err != nil {
		t.Fatal(err)
	}

	ps, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("NewPersistedStore(legacy v0) error = %v", err)
	}
	if ps.schemaVersion != CurrentStoreSchemaVersion {
		t.Fatalf("schemaVersion = %d, want %d", ps.schemaVersion, CurrentStoreSchemaVersion)
	}
	wantCovered := []imsync.SeqInterval{{Start: 1, End: 1}, {Start: 3, End: 3}}
	if got := ps.GetCoveredRanges("s:u1:u2"); !reflect.DeepEqual(got, wantCovered) {
		t.Fatalf("migrated covered ranges = %#v, want %#v", got, wantCovered)
	}
	// 通过唯一存储入口 JSONEngineStore 应真实读取历史消息与覆盖区间。
	engStore := WrapPersistedStore(ps)
	msgs, err := engStore.ListMessages("s:u1:u2", 0, 10)
	if err != nil || len(msgs) != 2 {
		t.Fatalf("imported messages = %#v err=%v, want 2", msgs, err)
	}
	if got, _ := engStore.GetCoveredRanges("s:u1:u2"); !reflect.DeepEqual(got, wantCovered) {
		t.Fatalf("imported covered = %#v, want %#v", got, wantCovered)
	}

	// 损坏文件必须显式报错，不得静默清空。
	corruptDir := t.TempDir()
	if err := os.WriteFile(filepath.Join(corruptDir, storeFileName), []byte("{corrupt"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := NewPersistedStore(corruptDir); err == nil {
		t.Fatal("expected error for corrupt store.json")
	}
}

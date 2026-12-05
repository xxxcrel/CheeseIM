package store

import (
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/cheeseim/cheesebox/internal/domain"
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
	first, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("NewPersistedStore() error = %v", err)
	}
	app := New()
	app.UsePersister(first)
	// 控制事件早于消息体到达并随游标原子落盘。
	err = app.ApplyControlEventPage(
		55,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 7}},
		[]sdktypes.DeliveryUpdate{{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 9}},
		[]sdktypes.RevokeUpdate{{ConversationID: "s:u1:u2", ServerMsgID: "srv-8", OperatorUserID: "u1", MutationVersion: 3}},
	)
	if err != nil {
		t.Fatalf("ApplyControlEventPage() error = %v", err)
	}
	// 删除会话后持久化层仍需保留控制快照，避免重启后已推进游标对应的效果丢失。
	first.DeleteConversation("s:u1:u2")

	reloaded, err := NewPersistedStore(dir)
	if err != nil {
		t.Fatalf("reload error = %v", err)
	}
	restored := New()
	restored.UsePersister(reloaded)
	if restored.ControlEventCursor != 55 {
		t.Fatalf("ControlEventCursor = %d, want 55", restored.ControlEventCursor)
	}

	restored.SetMessages("s:u1:u2", []domain.MessageItem{
		{ServerMsgID: "srv-7", Sequence: 7, Self: true, Content: "read-me"},
		{ServerMsgID: "srv-8", Sequence: 8, Self: true, Content: "secret"},
		{ServerMsgID: "srv-9", Sequence: 9, Self: true, Content: "delivered-me"},
	})
	items := restored.MessagesByConv["s:u1:u2"]
	if len(items) != 3 {
		t.Fatalf("messages = %#v", items)
	}
	if items[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq 7 DeliveryState = %q, want read", items[0].DeliveryState)
	}
	if !items[1].Revoked || items[1].Content != "[message revoked]" || items[1].MutationVersion != 3 {
		t.Fatalf("seq 8 revoke state = %#v", items[1])
	}
	if items[2].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq 9 DeliveryState = %q, want delivered", items[2].DeliveryState)
	}
}

type failingSnapshotPersister struct {
	*PersistedStore
	failErr error
}

func (f *failingSnapshotPersister) ApplyControlSnapshotAndCursor(
	int64,
	map[string]int64,
	map[string]int64,
	map[string]domain.RevokeInfo,
	map[string][]MessageRecord,
) error {
	return f.failErr
}

func TestAppStoreControlSnapshotWriteFailureDoesNotAdvanceCursorOrMemory(t *testing.T) {
	base, err := NewPersistedStore(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	failing := &failingSnapshotPersister{PersistedStore: base, failErr: errors.New("disk full")}
	app := New()
	app.UsePersister(failing)

	err = app.ApplyControlEventPage(
		99,
		[]sdktypes.ReadUpdate{{ConversationID: "s:u1:u2", ReaderID: "u2", ReadSeq: 12}},
		[]sdktypes.DeliveryUpdate{{ConversationID: "s:u1:u2", RecipientID: "u2", DeliveredSeq: 15}},
		[]sdktypes.RevokeUpdate{{ConversationID: "s:u1:u2", ServerMsgID: "srv-1", MutationVersion: 1}},
	)
	if err == nil {
		t.Fatal("expected ApplyControlEventPage() error")
	}
	if app.ControlEventCursor != 0 || base.GetControlEventCursor() != 0 {
		t.Fatalf("cursor advanced on failure: mem=%d disk=%d", app.ControlEventCursor, base.GetControlEventCursor())
	}
	if len(app.DeliveredSeqByConv) != 0 || len(app.ReadSeqByConv) != 0 || len(app.RevokesByServerID) != 0 {
		t.Fatalf("in-memory control snapshots mutated on failure: deliv=%#v read=%#v revokes=%#v",
			app.DeliveredSeqByConv, app.ReadSeqByConv, app.RevokesByServerID)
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
	// 启动导入时 AppStore 应真实导入历史消息与覆盖区间。
	app := New()
	app.UsePersister(ps)
	if len(app.MessagesByConv["s:u1:u2"]) != 2 {
		t.Fatalf("imported messages = %#v, want 2", app.MessagesByConv["s:u1:u2"])
	}
	if !reflect.DeepEqual(app.GetCoveredRanges("s:u1:u2"), wantCovered) {
		t.Fatalf("imported covered = %#v, want %#v", app.GetCoveredRanges("s:u1:u2"), wantCovered)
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

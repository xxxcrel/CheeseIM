package store

import (
	"database/sql"
	"errors"
	"fmt"
	"path/filepath"
	"testing"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	sdktypes "github.com/cheeseim/cheeseim-go-sdk/types"
)

func testMeta() AccountMeta {
	return AccountMeta{
		Env:       "test",
		AppID:     "cheese-mobile",
		UserID:    "user-a",
		InstallID: "install-001",
	}
}

func openTestStore(t *testing.T) (*MobileSQLiteStore, string) {
	t.Helper()
	dbPath := filepath.Join(t.TempDir(), "im.db")
	st, err := Open(dbPath, testMeta())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st, dbPath
}

// TestR13_OwnershipMismatch 覆盖账号归属错配拒绝打开（R07、R13）。
func TestR13_OwnershipMismatch(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "im.db")
	st, err := Open(dbPath, testMeta())
	if err != nil {
		t.Fatalf("initial open: %v", err)
	}
	_ = st.Close()

	badCases := []AccountMeta{
		{Env: "prod", AppID: "cheese-mobile", UserID: "user-a", InstallID: "install-001"},
		{Env: "test", AppID: "other-app", UserID: "user-a", InstallID: "install-001"},
		{Env: "test", AppID: "cheese-mobile", UserID: "user-b", InstallID: "install-001"},
		{Env: "test", AppID: "cheese-mobile", UserID: "user-a", InstallID: "install-999"},
	}
	for i, bad := range badCases {
		if _, err := Open(dbPath, bad); !errors.Is(err, ErrOwnershipMismatch) {
			t.Fatalf("case %d: expected ErrOwnershipMismatch, got %v", i, err)
		}
	}
}

// TestR11_SchemaVersionTooNew 覆盖高于当前支持的 schema 版本拒绝降级写入（R11）。
func TestR11_SchemaVersionTooNew(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "im.db")
	st, err := Open(dbPath, testMeta())
	if err != nil {
		t.Fatalf("initial open: %v", err)
	}
	_ = st.Close()

	raw, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatalf("open raw sqlite: %v", err)
	}
	if _, err := raw.Exec(`PRAGMA user_version = 99`); err != nil {
		_ = raw.Close()
		t.Fatalf("bump user_version: %v", err)
	}
	_ = raw.Close()

	if _, err := Open(dbPath, testMeta()); !errors.Is(err, ErrSchemaVersionTooNew) {
		t.Fatalf("expected ErrSchemaVersionTooNew, got %v", err)
	}
}

// TestR01_R02_R12_OutboxReliability 覆盖入队失败保护、断网重开找回、16/17字节与同ID改载荷拒绝、101批切分。
func TestR01_R02_R12_OutboxReliability(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "im.db")
	st, err := Open(dbPath, testMeta())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}

	const convID = "s:user-a:user-b"
	if err := st.SetDraft(convID, "unsent draft"); err != nil {
		t.Fatalf("set draft: %v", err)
	}

	// R01 + R12: 17 字节请求号拒绝入队，草稿保留。
	_, _, _, err = st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "intent-17",
		ClientMsgID:    "12345678901234567",
		Content:        "too long id",
	})
	if !errors.Is(err, ErrClientMsgIDTooLong) {
		t.Fatalf("expected ErrClientMsgIDTooLong, got %v", err)
	}
	if d, ok, _ := st.GetDraft(convID); !ok || d.Content != "unsent draft" {
		t.Fatalf("expected draft preserved after failed enqueue, got ok=%v content=%q", ok, d.Content)
	}

	// 16 字节请求号允许入队并清空草稿。
	msg, entry, created, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "intent-16",
		ClientMsgID:    "1234567890123456",
		Content:        "hello offline",
		SendTime:       1000,
	})
	if err != nil || !created {
		t.Fatalf("enqueue 16B: created=%v err=%v", created, err)
	}
	if _, ok, _ := st.GetDraft(convID); ok {
		t.Fatalf("expected draft cleared after successful enqueue")
	}

	// R12: 重复点击同一 intentID 返回原 localID 且 created=false。
	msgDup, _, createdDup, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "intent-16",
		ClientMsgID:    "1234567890123456",
		Content:        "hello offline",
	})
	if err != nil || createdDup || msgDup.LocalID != msg.LocalID {
		t.Fatalf("expected idempotent hit: localID=%s want=%s created=%v err=%v", msgDup.LocalID, msg.LocalID, createdDup, err)
	}

	// R12: 同 ID 改载荷拒绝。
	if _, _, _, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "intent-16",
		ClientMsgID:    "1234567890123456",
		Content:        "tampered body",
	}); !errors.Is(err, ErrPayloadConflict) {
		t.Fatalf("expected ErrPayloadConflict, got %v", err)
	}

	// R02: 关闭重开（模拟杀进程），仍可找回原待发记录且列表只有一行。
	_ = st.Close()
	st, err = Open(dbPath, testMeta())
	if err != nil {
		t.Fatalf("reopen store: %v", err)
	}
	defer st.Close()

	pending, err := st.ListPendingOutbox(0)
	if err != nil || len(pending) != 1 || pending[0].LocalID != entry.LocalID {
		t.Fatalf("expected 1 pending entry after reopen, got %+v err=%v", pending, err)
	}

	// 恢复连接后正式回显到达，与原 local_id 合并为单行。
	if err := st.MarkOutboxSending(entry.LocalID, 2000); err != nil {
		t.Fatalf("mark sending: %v", err)
	}
	if err := st.MarkOutboxBrokerAccepted(entry.LocalID, "srv-1", 3000); err != nil {
		t.Fatalf("mark accepted: %v", err)
	}
	if err := st.MarkOutboxCommitted(entry.LocalID, "srv-1", 42); err != nil {
		t.Fatalf("mark committed: %v", err)
	}

	msgs, err := st.ListMessages(convID, 0, 50)
	if err != nil || len(msgs) != 1 {
		t.Fatalf("expected single merged message, got %d err=%v", len(msgs), err)
	}
	if msgs[0].Sequence != 42 || msgs[0].ServerMsgID != "srv-1" {
		t.Fatalf("unexpected merged message: %+v", msgs[0])
	}

	// 终态清理 Outbox 后仍能通过 intent_id 幂等防重（§6）。
	msgAfter, _, createdAfter, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "intent-16",
		ClientMsgID:    "1234567890123456",
		Content:        "hello offline",
	})
	if err != nil || createdAfter || msgAfter.LocalID != msg.LocalID {
		t.Fatalf("expected post-commit intent dedup: got localID=%s created=%v err=%v", msgAfter.LocalID, createdAfter, err)
	}

	// R12: 101 个待核对 ID 切分为 100 + 1。
	const convBatch = "g:batch-101"
	for i := 0; i < 101; i++ {
		cid := fmt.Sprintf("cid-%012d", i)
		if _, _, _, err := st.EnqueueText(EnqueueTextRequest{
			ConversationID: convBatch,
			SenderID:       "user-a",
			IntentID:       fmt.Sprintf("batch-%d", i),
			ClientMsgID:    cid,
			Content:        "msg",
		}); err != nil {
			t.Fatalf("enqueue batch %d: %v", i, err)
		}
	}
	batches, err := st.BatchSendStatusIDs(convBatch)
	if err != nil {
		t.Fatalf("batch send status ids: %v", err)
	}
	if len(batches) != 2 || len(batches[0]) != 100 || len(batches[1]) != 1 {
		t.Fatalf("expected 100+1 batches, got lengths [%d, ...]", len(batches))
	}
}

// TestR03_PendingOutboxBeyond200Messages 覆盖丢 ACK 后新增 300 条消息仍可按待发索引找回旧记录。
func TestR03_PendingOutboxBeyond200Messages(t *testing.T) {
	st, _ := openTestStore(t)
	const convID = "g:r03"

	_, entry, _, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "r03-old",
		ClientMsgID:    "r03client0000001",
		Content:        "old pending",
		SendTime:       100,
	})
	if err != nil {
		t.Fatalf("enqueue old: %v", err)
	}
	if err := st.MarkOutboxPendingConfirm(entry.LocalID, 0, "timeout", 200); err != nil {
		t.Fatalf("mark pending confirm: %v", err)
	}

	batch := make([]engine.MessageRecord, 0, 300)
	for i := 1; i <= 300; i++ {
		batch = append(batch, engine.MessageRecord{
			ConversationID: convID,
			Sequence:       int64(i),
			ServerMsgID:    fmt.Sprintf("srv-%d", i),
			SenderID:       "user-b",
			Content:        fmt.Sprintf("m-%d", i),
			SendTime:       int64(1000 + i),
		})
	}
	if _, err := st.UpsertMessages(convID, batch); err != nil {
		t.Fatalf("upsert 300 messages: %v", err)
	}

	pending, err := st.ListPendingOutbox(0)
	if err != nil || len(pending) != 1 || pending[0].ClientMsgID != "r03client0000001" {
		t.Fatalf("expected old pending entry found via index, got %+v err=%v", pending, err)
	}
}

// TestR04_RejectionCannotOverwriteCommitted 覆盖受理后拒收与迟到拒收不覆盖已提交消息。
func TestR04_RejectionCannotOverwriteCommitted(t *testing.T) {
	st, _ := openTestStore(t)
	const convID = "g:r04"

	// 用例 1：受理后异步拒收 -> 失败态。
	m1, e1, _, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "r04-rej",
		ClientMsgID:    "r04rej0000000001",
		Content:        "will reject",
	})
	if err != nil {
		t.Fatalf("enqueue m1: %v", err)
	}
	_ = st.MarkOutboxBrokerAccepted(e1.LocalID, "srv-rej-1", 100)
	updated, applied, err := st.ApplySendRejected(sdktypes.MessageSendRejectedUpdate{
		ConversationID: convID,
		ClientMsgID:    "r04rej0000000001",
		ServerMsgID:    "srv-rej-1",
		Code:           7004,
		Reason:         "forbidden",
	}, "user-a")
	if err != nil || !applied || updated.DeliveryState != string(sdktypes.MessageDeliveryFailed) {
		t.Fatalf("expected rejection applied, got applied=%v state=%s err=%v", applied, updated.DeliveryState, err)
	}

	// 用例 2：已提交消息遇到迟到拒收 -> 拒绝覆盖。
	_, e2, _, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "r04-ok",
		ClientMsgID:    "r04ok00000000002",
		Content:        "already committed",
	})
	if err != nil {
		t.Fatalf("enqueue m2: %v", err)
	}
	_ = st.MarkOutboxCommitted(e2.LocalID, "srv-ok-2", 10)
	_, applied2, err := st.ApplySendRejected(sdktypes.MessageSendRejectedUpdate{
		ConversationID: convID,
		ClientMsgID:    "r04ok00000000002",
		ServerMsgID:    "srv-ok-2",
		Code:           7004,
		Reason:         "late reject",
	}, "user-a")
	if err != nil || applied2 {
		t.Fatalf("expected late rejection ignored, got applied=%v err=%v", applied2, err)
	}
	_ = m1
}

// TestR05_R16_DeliveryAckAtomicityAndDeviceGuard 覆盖原子送达回执登记与 deviceId 校验。
func TestR05_R16_DeliveryAckAtomicityAndDeviceGuard(t *testing.T) {
	st, _ := openTestStore(t)
	const convID = "s:user-a:user-b"

	// 非法 ack（seq <= 0）拒绝写入。
	if _, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
		ConversationID: convID,
		Sequence:       1,
		ServerMsgID:    "srv-1",
		SenderID:       "user-b",
		Content:        "hi",
	}, &engine.PendingDeliveryAck{OperationID: "op-bad", ConversationID: convID, DeliveredSeq: 0}); err == nil {
		t.Fatalf("expected error for invalid ack")
	}

	// 原子写入并记录 deviceId。
	if _, err := st.SaveIncomingWithDeliveryAckForDevice(engine.MessageRecord{
		ConversationID: convID,
		Sequence:       1,
		ServerMsgID:    "srv-1",
		SenderID:       "user-b",
		Content:        "hi",
	}, &engine.PendingDeliveryAck{OperationID: "op-1", ConversationID: convID, DeliveredSeq: 1}, "dev-ios-1"); err != nil {
		t.Fatalf("save incoming with ack: %v", err)
	}

	// 错误 deviceId 不得完成确认（R16）。
	ok, err := st.CompleteDeliveryAckForDevice("op-1", "dev-other")
	if err != nil || ok {
		t.Fatalf("expected wrong deviceId rejected, got ok=%v err=%v", ok, err)
	}
	pending, _ := st.PendingDeliveryAcks()
	if len(pending) != 1 {
		t.Fatalf("expected pending ack retained, got %d", len(pending))
	}

	// 正确 deviceId 完成确认。
	ok, err = st.CompleteDeliveryAckForDevice("op-1", "dev-ios-1")
	if err != nil || !ok {
		t.Fatalf("expected matching deviceId completed, got ok=%v err=%v", ok, err)
	}
}

// TestR06_RevokeBeforeMessage 覆盖撤回早于原消息到达及重复历史页不复活正文（R06）。
func TestR06_RevokeBeforeMessage(t *testing.T) {
	st, _ := openTestStore(t)
	const convID = "s:user-a:user-b"

	// 撤回先到，消息后到。
	if _, _, err := st.ApplyRevoke(engine.RevokeTombstone{
		ConversationID:  convID,
		ServerMsgID:     "srv-revoked",
		MutationVersion: 5,
		RevokedBy:       "user-b",
		RevokedAt:       2000,
	}); err != nil {
		t.Fatalf("apply revoke tombstone: %v", err)
	}

	// 原消息及重复历史页到达时不得复活正文。
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{
		{
			ConversationID: convID,
			Sequence:       7,
			ServerMsgID:    "srv-revoked",
			SenderID:       "user-b",
			Content:        "secret original body",
		},
	}); err != nil {
		t.Fatalf("upsert revoked message: %v", err)
	}

	msgs, err := st.ListMessages(convID, 0, 10)
	if err != nil || len(msgs) != 1 {
		t.Fatalf("expected 1 message, got %d err=%v", len(msgs), err)
	}
	if !msgs[0].Revoked || msgs[0].Content != engine.RevokedPlaceholder {
		t.Fatalf("expected revoked placeholder, got %+v", msgs[0])
	}
}

// TestR17_R18_CoverageReadAndMutationCursor 覆盖独立覆盖区间、部分已读保留后续未读、撤回游标与删会话保护。
func TestR17_R18_CoverageReadAndMutationCursor(t *testing.T) {
	st, _ := openTestStore(t)
	const convID = "s:user-a:user-b"

	// 独立保存覆盖区间 [101, 103] 和 [106, 106]，保留 [104, 105] 缺口。
	if err := st.SaveCoveredRanges(convID, []imsync.SeqInterval{{Start: 101, End: 103}, {Start: 106, End: 106}}); err != nil {
		t.Fatalf("save covered ranges: %v", err)
	}
	gotRanges, err := st.GetCoveredRanges(convID)
	if err != nil || len(gotRanges) != 2 {
		t.Fatalf("expected 2 disjoint ranges, got %+v err=%v", gotRanges, err)
	}

	// R18: 读到 50 时 51 到达 -> 51 保持未读。
	if err := st.UpsertConversations([]engine.ConversationRecord{
		{ConversationID: convID, Title: "B", ServerMaxSeq: 51, UnreadCount: 2},
	}); err != nil {
		t.Fatalf("upsert conv: %v", err)
	}
	_, _ = st.UpsertMessages(convID, []engine.MessageRecord{
		{ConversationID: convID, Sequence: 50, ServerMsgID: "srv-50", SenderID: "user-b", Content: "m50"},
		{ConversationID: convID, Sequence: 51, ServerMsgID: "srv-51", SenderID: "user-b", Content: "m51"},
	})
	view, err := st.MarkConversationRead(convID, 50)
	if err != nil {
		t.Fatalf("mark read: %v", err)
	}
	if view.ReadSeq != 50 || view.UnreadCount != 1 {
		t.Fatalf("expected readSeq=50 unread=1, got readSeq=%d unread=%d", view.ReadSeq, view.UnreadCount)
	}

	// 撤回游标读写。
	cur := sdktypes.MessageMutationSyncCursor{AfterCreatedAt: 12345, AfterMutationID: "mut-99"}
	if err := st.SetMutationCursor(convID, cur); err != nil {
		t.Fatalf("set mutation cursor: %v", err)
	}
	gotCur, err := st.GetMutationCursor(convID)
	if err != nil || gotCur != cur {
		t.Fatalf("expected cursor %+v, got %+v err=%v", cur, gotCur, err)
	}

	// 删会话时保留未终结待发记录供核对。
	_, pendingEntry, _, err := st.EnqueueText(EnqueueTextRequest{
		ConversationID: convID,
		SenderID:       "user-a",
		IntentID:       "survive-delete",
		ClientMsgID:    "survivedel000001",
		Content:        "pending before delete",
	})
	if err != nil {
		t.Fatalf("enqueue pending: %v", err)
	}
	if err := st.DeleteConversation(convID); err != nil {
		t.Fatalf("delete conversation: %v", err)
	}
	if _, ok, _ := st.GetOutboxEntry(pendingEntry.LocalID); !ok {
		t.Fatalf("expected pending outbox entry preserved across DeleteConversation")
	}
}

// TestCompositeCursorAndMessageWindows 覆盖复合游标会话分页与消息四模式窗口查询。
func TestCompositeCursorAndMessageWindows(t *testing.T) {
	st, _ := openTestStore(t)
	convs := []engine.ConversationRecord{
		{ConversationID: "c1", Title: "C1", Pinned: false, LastMessageTime: 100},
		{ConversationID: "c2", Title: "C2", Pinned: true, LastMessageTime: 50},
		{ConversationID: "c3", Title: "C3", Pinned: false, LastMessageTime: 200},
		{ConversationID: "c4", Title: "C4", Pinned: false, LastMessageTime: 200},
	}
	if err := st.UpsertConversations(convs); err != nil {
		t.Fatalf("upsert convs: %v", err)
	}
	p1, err := st.ListConversationsPage("", 2)
	if err != nil || !p1.HasMore || len(p1.Items) != 2 {
		t.Fatalf("page 1 unexpected: %+v err=%v", p1, err)
	}
	if p1.Items[0].ConversationID != "c2" || p1.Items[1].ConversationID != "c3" {
		t.Fatalf("expected order [c2, c3], got [%s, %s]", p1.Items[0].ConversationID, p1.Items[1].ConversationID)
	}
	p2, err := st.ListConversationsPage(p1.NextCursor, 2)
	if err != nil || p2.HasMore || len(p2.Items) != 2 {
		t.Fatalf("page 2 unexpected: %+v err=%v", p2, err)
	}
	if p2.Items[0].ConversationID != "c4" || p2.Items[1].ConversationID != "c1" {
		t.Fatalf("expected order [c4, c1], got [%s, %s]", p2.Items[0].ConversationID, p2.Items[1].ConversationID)
	}

	// 消息窗口查询：latest / before / after / around。
	const convID = "c1"
	var msgs []engine.MessageRecord
	for i := 1; i <= 10; i++ {
		msgs = append(msgs, engine.MessageRecord{
			ConversationID: convID,
			Sequence:       int64(i),
			ServerMsgID:    fmt.Sprintf("s-%d", i),
			SenderID:       "user-b",
			Content:        fmt.Sprintf("msg-%d", i),
		})
	}
	if _, err := st.UpsertMessages(convID, msgs); err != nil {
		t.Fatalf("upsert msgs: %v", err)
	}
	latest, _ := st.ListMessagesWindow(convID, MessageWindow{Mode: MessageWindowLatest, Limit: 3})
	if len(latest.Items) != 3 || latest.Items[0].Sequence != 8 || !latest.HasBefore {
		t.Fatalf("unexpected latest window: %+v", latest)
	}
	before, _ := st.ListMessagesWindow(convID, MessageWindow{Mode: MessageWindowBefore, Seq: 6, Limit: 2})
	if len(before.Items) != 2 || before.Items[0].Sequence != 4 || before.Items[1].Sequence != 5 {
		t.Fatalf("unexpected before window: %+v", before)
	}
	after, _ := st.ListMessagesWindow(convID, MessageWindow{Mode: MessageWindowAfter, Seq: 6, Limit: 2})
	if len(after.Items) != 2 || after.Items[0].Sequence != 6 || after.Items[1].Sequence != 7 || !after.HasAfter {
		t.Fatalf("unexpected after window: %+v", after)
	}
	around, _ := st.ListMessagesWindow(convID, MessageWindow{Mode: MessageWindowAround, Target: 5, Limit: 4})
	if len(around.Items) != 4 || around.MinSeq != 3 || around.MaxSeq != 6 || !around.HasBefore || !around.HasAfter {
		t.Fatalf("unexpected around window: %+v", around)
	}
}

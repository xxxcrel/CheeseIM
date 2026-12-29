package store

import (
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
	if saved[3].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("seq=9 state = %q, want committed", saved[3].DeliveryState)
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
	if saved[0].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("rolled-back read watermark leaked into message state: %+v", saved[0])
	}
}

func TestSQLiteStoreKeepsDistinctSendersWithSameClientMsgID(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(filepath.Join(dir, "im.db"))
	if err != nil {
		t.Fatalf("Open() error = %v", err)
	}
	defer st.Close()

	convID := "g:team-sql"
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{
		{
			ID:             "srv-peer-1",
			ConversationID: convID,
			Sequence:       20,
			ClientMsgID:    "dup-cid",
			ServerMsgID:    "srv-peer-1",
			SenderID:       "u2",
			Self:           false,
			Content:        "peer text",
		},
		{
			ID:             "dup-cid",
			ConversationID: convID,
			ClientMsgID:    "dup-cid",
			SenderID:       "u1",
			Self:           true,
			Content:        "self text",
			DeliveryState:  string(sdktypes.MessageDeliverySending),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	acked, ok, err := st.ApplySendAck("dup-cid", "srv-self-1")
	if err != nil || !ok {
		t.Fatalf("ApplySendAck() ok=%v err=%v", ok, err)
	}
	if !acked.Self || acked.ServerMsgID != "srv-self-1" {
		t.Fatalf("ApplySendAck() updated wrong row: %+v", acked)
	}

	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{{
		ID:             "srv-self-1",
		ConversationID: convID,
		Sequence:       21,
		ClientMsgID:    "dup-cid",
		ServerMsgID:    "srv-self-1",
		SenderID:       "u1",
		Self:           true,
		Content:        "self text",
		DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
	}}); err != nil {
		t.Fatalf("UpsertMessages(echo) error = %v", err)
	}

	list, err := st.ListMessages(convID, 0, 10)
	if err != nil {
		t.Fatalf("ListMessages() error = %v", err)
	}
	if len(list) != 2 {
		t.Fatalf("ListMessages() len = %d, want 2: %+v", len(list), list)
	}
	if list[0].ServerMsgID != "srv-peer-1" || list[1].ServerMsgID != "srv-self-1" {
		t.Fatalf("unexpected rows: %+v", list)
	}
}

func TestSQLiteStoreUpsertConversationsAdvancesOutgoingStatesAndProtectsAuthoritativeHistory(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(filepath.Join(dir, "im.db"))
	if err != nil {
		t.Fatalf("Open() error = %v", err)
	}
	defer st.Close()

	const convID = "s:u1:u2"
	// 1. 先落盘三条已定序自发消息（seq=11, 12, 13），模拟离线期间未收到在线 CHAT_DELIVERY / CHAT_READ。
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{
		{
			ID:             "srv-11",
			ConversationID: convID,
			Sequence:       11,
			ClientMsgID:    "cli-11",
			ServerMsgID:    "srv-11",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "msg-11",
			SendTime:       1100,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
		{
			ID:             "srv-12",
			ConversationID: convID,
			Sequence:       12,
			ClientMsgID:    "cli-12",
			ServerMsgID:    "srv-12",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "msg-12",
			SendTime:       1200,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
		{
			ID:             "srv-13",
			ConversationID: convID,
			Sequence:       13,
			ClientMsgID:    "cli-13",
			ServerMsgID:    "srv-13",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "msg-13",
			SendTime:       1300,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	// 2. 重连经 /read-snapshots -> UpsertConversations 推进 PeerReadSeq=11, PeerDeliveredSeq=12。
	if err := st.UpsertConversations([]engine.ConversationRecord{{
		ConversationID:   convID,
		Title:            "u2",
		ServerMaxSeq:     13,
		PeerDeliveredSeq: 12,
		PeerReadSeq:      11,
	}}); err != nil {
		t.Fatalf("UpsertConversations() error = %v", err)
	}

	msgs, err := st.ListMessages(convID, 0, 10)
	if err != nil || len(msgs) != 3 {
		t.Fatalf("ListMessages() = %+v, err=%v", msgs, err)
	}
	if msgs[0].DeliveryState != string(sdktypes.MessageDeliveryRead) {
		t.Fatalf("seq=11 state = %q, want read", msgs[0].DeliveryState)
	}
	if msgs[1].DeliveryState != string(sdktypes.MessageDeliveryDelivered) {
		t.Fatalf("seq=12 state = %q, want delivered", msgs[1].DeliveryState)
	}
	if msgs[2].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("seq=13 state = %q, want committed", msgs[2].DeliveryState)
	}

	// 3. 权威历史（seq > 0）覆盖本地未定序乐观草稿，且迟到的乐观草稿（seq == 0）不得反盖权威载荷。
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{{
		ID:             "cli-14",
		ConversationID: convID,
		Sequence:       0,
		ClientMsgID:    "cli-14",
		SenderID:       "u1",
		Self:           true,
		ContentType:    101,
		Content:        "optimistic draft",
		SendTime:       1400,
		DeliveryState:  string(sdktypes.MessageDeliverySending),
	}}); err != nil {
		t.Fatalf("UpsertMessages(draft) error = %v", err)
	}
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{{
		ID:             "srv-14",
		ConversationID: convID,
		Sequence:       14,
		ClientMsgID:    "cli-14",
		ServerMsgID:    "srv-14",
		SenderID:       "u1",
		Self:           true,
		ContentType:    101,
		Content:        "authoritative server text",
		SendTime:       1450,
		CreateTime:     1455,
		DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
	}}); err != nil {
		t.Fatalf("UpsertMessages(authoritative) error = %v", err)
	}
	// 迟到的 seq=0 乐观记录再次写入，不得覆盖权威正文和时间。
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{{
		ID:             "cli-14",
		ConversationID: convID,
		Sequence:       0,
		ClientMsgID:    "cli-14",
		SenderID:       "u1",
		Self:           true,
		ContentType:    101,
		Content:        "stale draft overwrite attempt",
		SendTime:       1399,
		DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
	}}); err != nil {
		t.Fatalf("UpsertMessages(stale draft) error = %v", err)
	}

	msgsAfter, err := st.ListMessages(convID, 0, 10)
	if err != nil || len(msgsAfter) != 4 {
		t.Fatalf("ListMessages() after merge = %+v, err=%v", msgsAfter, err)
	}
	m14 := msgsAfter[3]
	if m14.Sequence != 14 || m14.ServerMsgID != "srv-14" || m14.Content != "authoritative server text" || m14.SendTime != 1450 {
		t.Fatalf("authoritative payload corrupted: %+v", m14)
	}
}

func TestSQLiteStoreApplySendRejectedConvergesAndProtectsCommitted(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(filepath.Join(dir, "im.db"))
	if err != nil {
		t.Fatalf("Open() error = %v", err)
	}
	defer st.Close()

	const convID = "g:grp-reject"
	if _, err := st.UpsertMessages(convID, []engine.MessageRecord{
		{
			ID:             "cli-pending",
			ConversationID: convID,
			Sequence:       0,
			ClientMsgID:    "cli-pending",
			ServerMsgID:    "srv-pending",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "muted attempt",
			SendTime:       1000,
			Status:         sdktypes.MessageStatusAccepted,
			DeliveryState:  string(sdktypes.MessageDeliveryBrokerAccepted),
		},
		{
			ID:             "srv-committed",
			ConversationID: convID,
			Sequence:       25,
			ClientMsgID:    "cli-committed",
			ServerMsgID:    "srv-committed",
			SenderID:       "u1",
			Self:           true,
			ContentType:    101,
			Content:        "already committed",
			SendTime:       900,
			Status:         sdktypes.MessageStatusDelivered,
			DeliveryState:  string(sdktypes.MessageDeliveryCommitted),
		},
	}); err != nil {
		t.Fatalf("UpsertMessages() error = %v", err)
	}

	rej, changed, err := st.ApplySendRejected(sdktypes.MessageSendRejectedUpdate{
		ConversationID: convID,
		ServerMsgID:    "srv-pending",
		ClientMsgID:    "cli-pending",
		SenderID:       "u1",
		Code:           1104,
		Permission:     "GROUP_MEMBER_MUTED",
		Reason:         "member is muted",
	}, "u1")
	if err != nil || !changed {
		t.Fatalf("ApplySendRejected() changed=%v err=%v", changed, err)
	}
	if rej.DeliveryState != string(sdktypes.MessageDeliveryFailed) ||
		rej.Status != sdktypes.MessageStatusFailed ||
		rej.ErrorCode != 1104 ||
		rej.ErrorReason != "member is muted" {
		t.Fatalf("rejected record = %+v", rej)
	}

	// 幂等重放返回 changed=false
	if _, changedAgain, err := st.ApplySendRejected(sdktypes.MessageSendRejectedUpdate{
		ConversationID: convID,
		ServerMsgID:    "srv-pending",
		ClientMsgID:    "cli-pending",
		SenderID:       "u1",
		Code:           1104,
		Reason:         "member is muted",
	}, "u1"); err != nil || changedAgain {
		t.Fatalf("duplicate ApplySendRejected() changed=%v err=%v, want false,nil", changedAgain, err)
	}

	// 已定序消息绝不因过时拒收通知降级，且后续 UpsertConversations 推进水位也不得把 failed 误改为 delivered/read。
	if _, changedCommitted, err := st.ApplySendRejected(sdktypes.MessageSendRejectedUpdate{
		ConversationID: convID,
		ServerMsgID:    "srv-committed",
		ClientMsgID:    "cli-committed",
		SenderID:       "u1",
		Code:           1103,
		Reason:         "stale rejection",
	}, "u1"); err != nil || changedCommitted {
		t.Fatalf("committed msg downgraded: changed=%v err=%v", changedCommitted, err)
	}

	msgs, err := st.ListMessages(convID, 0, 10)
	if err != nil || len(msgs) != 2 {
		t.Fatalf("ListMessages() = %+v, err=%v", msgs, err)
	}
	if msgs[0].Sequence != 25 || msgs[0].DeliveryState != string(sdktypes.MessageDeliveryCommitted) {
		t.Fatalf("committed msg unexpected: %+v", msgs[0])
	}
	if msgs[1].DeliveryState != string(sdktypes.MessageDeliveryFailed) || msgs[1].ErrorCode != 1104 || msgs[1].ErrorReason != "member is muted" {
		t.Fatalf("failed msg unexpected after reload: %+v", msgs[1])
	}
}

func TestSQLiteStoreSaveIncomingWithDeliveryAckDirectVsGroupAndNotification(t *testing.T) {
	dir := t.TempDir()
	st, err := OpenForUser(dir, "user-1")
	if err != nil {
		t.Fatalf("OpenForUser() error = %v", err)
	}
	defer st.Close()

	// 非单聊（普通群、超级群、通知）传 nil 或空 pending ACK 必须原子写入消息且不产生 pending 记录。
	for _, tc := range []struct {
		convID string
		seq    int64
		ack    *engine.PendingDeliveryAck
	}{
		{convID: "g:crew", seq: 1, ack: nil},
		{convID: "g:mega-100k", seq: 2, ack: &engine.PendingDeliveryAck{}},
		{convID: "n:user-1", seq: 1, ack: nil},
		{convID: "ng:crew", seq: 1, ack: &engine.PendingDeliveryAck{}},
	} {
		saved, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
			ID:             tc.convID + "-srv",
			ConversationID: tc.convID,
			Sequence:       tc.seq,
			ServerMsgID:    tc.convID + "-srv",
			SenderID:       "user-2",
			Content:        "group-or-notif-" + tc.convID,
			SendTime:       1000 + tc.seq,
		}, tc.ack)
		if err != nil {
			t.Fatalf("SaveIncomingWithDeliveryAck(%s) error = %v", tc.convID, err)
		}
		if saved.Sequence != tc.seq {
			t.Fatalf("saved(%s).Sequence = %d, want %d", tc.convID, saved.Sequence, tc.seq)
		}
		msgs, err := st.ListMessages(tc.convID, 0, 10)
		if err != nil || len(msgs) != 1 {
			t.Fatalf("ListMessages(%s) = %+v, err=%v", tc.convID, msgs, err)
		}
	}
	if acks, err := st.PendingDeliveryAcks(); err != nil || len(acks) != 0 {
		t.Fatalf("PendingDeliveryAcks() after non-direct = %+v, err=%v, want empty", acks, err)
	}

	// 单聊 s:user-1:user-2 保留原子 pending 登记，且旧 seq 不覆盖新 seq。
	if _, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
		ID:             "s-srv-2",
		ConversationID: "s:user-1:user-2",
		Sequence:       2,
		ServerMsgID:    "s-srv-2",
		SenderID:       "user-2",
		Content:        "direct-2",
		SendTime:       2000,
	}, &engine.PendingDeliveryAck{
		OperationID:    "op-s-2",
		ConversationID: "s:user-1:user-2",
		DeliveredSeq:   2,
	}); err != nil {
		t.Fatalf("SaveIncomingWithDeliveryAck(s: seq=2) error = %v", err)
	}
	if _, err := st.SaveIncomingWithDeliveryAck(engine.MessageRecord{
		ID:             "s-srv-1",
		ConversationID: "s:user-1:user-2",
		Sequence:       1,
		ServerMsgID:    "s-srv-1",
		SenderID:       "user-2",
		Content:        "direct-1",
		SendTime:       1900,
	}, &engine.PendingDeliveryAck{
		OperationID:    "op-s-1",
		ConversationID: "s:user-1:user-2",
		DeliveredSeq:   1,
	}); err != nil {
		t.Fatalf("SaveIncomingWithDeliveryAck(s: seq=1) error = %v", err)
	}
	acks, err := st.PendingDeliveryAcks()
	if err != nil || len(acks) != 1 || acks[0].OperationID != "op-s-2" || acks[0].DeliveredSeq != 2 {
		t.Fatalf("PendingDeliveryAcks() = %+v, err=%v, want op-s-2@2", acks, err)
	}
}


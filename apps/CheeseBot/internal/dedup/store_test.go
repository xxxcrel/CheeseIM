package dedup

import (
	"path/filepath"
	"testing"

	"github.com/cheeseim/cheesebot/internal/protocol"
)

func TestStoreDedupRecoveryAndOutOfOrder(t *testing.T) {
	statePath := filepath.Join(t.TempDir(), "state.json")
	store, err := Open(statePath)
	if err != nil {
		t.Fatalf("Open failed: %v", err)
	}

	// 1. version=4 failed 首次发送
	v4 := protocol.CIEvent{
		Source:   protocol.SourceGitHubActions,
		Project:  "github.com/team/order",
		Pipeline: "build-81",
		Status:   protocol.StatusFailed,
		RunID:    "run-81",
		Version:  4,
	}
	ev1, id1, send1 := store.PrepareEvent(v4)
	if !send1 || ev1.Status != protocol.StatusFailed {
		t.Fatalf("expected v4 failed to send, got send=%v status=%s", send1, ev1.Status)
	}
	if err := store.MarkSent(ev1, id1); err != nil {
		t.Fatalf("MarkSent v4 failed: %v", err)
	}

	// 2. 重投 2 次，clientMsgId 相同且跳过发送
	for range 2 {
		_, dupID, sendDup := store.PrepareEvent(v4)
		if sendDup || dupID != id1 {
			t.Fatalf("expected duplicate skip with %s, got send=%v id=%s", id1, sendDup, dupID)
		}
	}

	// 3. version=5 succeeded -> 自动映射为 recovered
	v5 := v4
	v5.Status = protocol.StatusSucceeded
	v5.RunID = "run-82"
	v5.Version = 5
	ev2, id2, send2 := store.PrepareEvent(v5)
	if !send2 || ev2.Status != protocol.StatusRecovered || id2 == id1 {
		t.Fatalf("expected v5 recovered with new id, got send=%v status=%s id=%s", send2, ev2.Status, id2)
	}
	if err := store.MarkSent(ev2, id2); err != nil {
		t.Fatalf("MarkSent v5 failed: %v", err)
	}

	// 4. 迟到 version=3 running -> 独立 clientMsgId 发送，但不回退最新状态
	v3 := v4
	v3.Status = protocol.StatusRunning
	v3.RunID = "run-80"
	v3.Version = 3
	ev3, id3, send3 := store.PrepareEvent(v3)
	if !send3 || ev3.Status != protocol.StatusRunning || id3 == id1 || id3 == id2 {
		t.Fatalf("expected late v3 running to send with distinct id, got send=%v status=%s id=%s", send3, ev3.Status, id3)
	}
	if err := store.MarkSent(ev3, id3); err != nil {
		t.Fatalf("MarkSent v3 failed: %v", err)
	}

	latest, ok := store.LatestState(v4.Project, v4.Pipeline)
	if !ok || latest.Version != 5 || latest.Status != protocol.StatusRecovered {
		t.Fatalf("latest state regressed: ok=%v state=%+v", ok, latest)
	}

	// 5. 重启从磁盘加载仍保持去重与最新状态
	reloaded, err := Open(statePath)
	if err != nil {
		t.Fatalf("reopen state failed: %v", err)
	}
	if _, _, sendAgain := reloaded.PrepareEvent(v4); sendAgain {
		t.Fatalf("expected reloaded store to deduplicate v4")
	}
	latestAfter, ok := reloaded.LatestState(v4.Project, v4.Pipeline)
	if !ok || latestAfter.Version != 5 || latestAfter.Status != protocol.StatusRecovered {
		t.Fatalf("reloaded latest state mismatch: ok=%v state=%+v", ok, latestAfter)
	}
}

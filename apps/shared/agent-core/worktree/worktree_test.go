package worktree

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

func initTestRepo(t *testing.T) string {
	t.Helper()
	repo := t.TempDir()
	cmds := [][]string{
		{"init", "-b", "main"},
		{"config", "user.name", "CheeseTest"},
		{"config", "user.email", "test@cheeseim.local"},
	}
	for _, args := range cmds {
		cmd := exec.Command("git", args...)
		cmd.Dir = repo
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v failed: %v %s", args, err, string(out))
		}
	}
	if err := os.WriteFile(filepath.Join(repo, "hello.txt"), []byte("line1\n"), 0o644); err != nil {
		t.Fatalf("write hello.txt: %v", err)
	}
	for _, args := range [][]string{{"add", "."}, {"commit", "-m", "initial"}} {
		cmd := exec.Command("git", args...)
		cmd.Dir = repo
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v failed: %v %s", args, err, string(out))
		}
	}
	return repo
}

func TestWorktreeFullLifecycle(t *testing.T) {
	ctx := context.Background()
	repo := initTestRepo(t)
	mgr, err := NewManager(t.TempDir())
	if err != nil {
		t.Fatalf("NewManager failed: %v", err)
	}

	info, err := mgr.Create(ctx, repo, "g:thread-1", "feat-demo")
	if err != nil {
		t.Fatalf("Create failed: %v", err)
	}
	if info.BranchName != "cheese/feat-demo" {
		t.Fatalf("unexpected branch: %s", info.BranchName)
	}

	// 编辑文件并检查 diff
	target := filepath.Join(info.WorktreePath, "hello.txt")
	if err := os.WriteFile(target, []byte("line1\nline2\n"), 0o644); err != nil {
		t.Fatalf("edit hello.txt: %v", err)
	}
	files, err := mgr.DiffNumstat(ctx, info.WorktreePath, info.BaseRev)
	if err != nil {
		t.Fatalf("DiffNumstat failed: %v", err)
	}
	if len(files) != 1 || files[0].Path != "hello.txt" || files[0].Additions != 1 {
		t.Fatalf("unexpected numstat: %+v", files)
	}
	patch, err := mgr.DiffPatch(ctx, info.WorktreePath, info.BaseRev)
	if err != nil || !strings.Contains(patch, "+line2") {
		t.Fatalf("unexpected patch: %q err=%v", patch, err)
	}

	// 未提交改动时 !force 拒绝删除
	if err := mgr.Remove(ctx, repo, info.WorktreePath, false); err == nil {
		t.Fatalf("expected non-force remove to fail on dirty worktree")
	}

	// 提交
	sha, err := mgr.Commit(ctx, info.WorktreePath, "add line2")
	if err != nil || sha == "" {
		t.Fatalf("Commit failed: %v sha=%q", err, sha)
	}

	// 主工作区脏时拒绝合并
	mainFile := filepath.Join(repo, "hello.txt")
	if err := os.WriteFile(mainFile, []byte("dirty\n"), 0o644); err != nil {
		t.Fatalf("dirty main: %v", err)
	}
	if err := mgr.MergeToMain(ctx, repo, info.BranchName); err == nil {
		t.Fatalf("expected merge to fail when main is dirty")
	}
	if err := os.WriteFile(mainFile, []byte("line1\n"), 0o644); err != nil {
		t.Fatalf("restore main: %v", err)
	}

	// 干净合并成功
	if err := mgr.MergeToMain(ctx, repo, info.BranchName); err != nil {
		t.Fatalf("MergeToMain failed: %v", err)
	}
	content, _ := os.ReadFile(mainFile)
	if string(content) != "line1\nline2\n" {
		t.Fatalf("unexpected merged content: %q", string(content))
	}

	// 干净 worktree 可直接移除
	if err := mgr.Remove(ctx, repo, info.WorktreePath, false); err != nil {
		t.Fatalf("Remove failed: %v", err)
	}
}

func TestWorktreeMergeConflictAborts(t *testing.T) {
	ctx := context.Background()
	repo := initTestRepo(t)
	mgr, err := NewManager(t.TempDir())
	if err != nil {
		t.Fatalf("NewManager failed: %v", err)
	}
	info, err := mgr.Create(ctx, repo, "g:conflict", "conflict-branch")
	if err != nil {
		t.Fatalf("Create failed: %v", err)
	}

	if err := os.WriteFile(filepath.Join(info.WorktreePath, "hello.txt"), []byte("from-worktree\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := mgr.Commit(ctx, info.WorktreePath, "wt change"); err != nil {
		t.Fatal(err)
	}

	if err := os.WriteFile(filepath.Join(repo, "hello.txt"), []byte("from-main\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	for _, args := range [][]string{{"add", "."}, {"commit", "-m", "main change"}} {
		cmd := exec.Command("git", args...)
		cmd.Dir = repo
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v failed: %v %s", args, err, string(out))
		}
	}

	if err := mgr.MergeToMain(ctx, repo, info.BranchName); err == nil {
		t.Fatalf("expected merge conflict error")
	}
	// 主工作区未被强行覆盖，且无残留冲突标记
	content, _ := os.ReadFile(filepath.Join(repo, "hello.txt"))
	if string(content) != "from-main\n" {
		t.Fatalf("main worktree corrupted after conflict abort: %q", string(content))
	}
}

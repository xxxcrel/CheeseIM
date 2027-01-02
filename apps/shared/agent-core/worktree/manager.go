package worktree

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
)

var slugSanitizer = regexp.MustCompile(`[^a-zA-Z0-9._-]+`)

// DiffFile 描述单个文件的增删行数统计。
type DiffFile struct {
	Path      string `json:"path"`
	Additions int    `json:"additions"`
	Deletions int    `json:"deletions"`
}

// WorktreeInfo 描述已创建并受托管的 Git Worktree 元数据。
type WorktreeInfo struct {
	RepoRoot     string `json:"repoRoot"`
	WorktreePath string `json:"worktreePath"`
	BranchName   string `json:"branchName"`
	BaseRev      string `json:"baseRev"`
}

// Manager 负责托管 `~/.cheeseim/worktrees/<repoSlug>/<threadId>` 生命周期。
type Manager struct {
	baseDir string
}

// DefaultBaseDir 返回默认 Worktree 根目录 ~/.cheeseim/worktrees。
func DefaultBaseDir() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return "", fmt.Errorf("resolve home dir: %w", err)
	}
	return filepath.Join(home, ".cheeseim", "worktrees"), nil
}

// NewManager 创建 Worktree 管理器；baseDir 为空时使用 ~/.cheeseim/worktrees。
func NewManager(baseDir string) (*Manager, error) {
	if strings.TrimSpace(baseDir) == "" {
		var err error
		baseDir, err = DefaultBaseDir()
		if err != nil {
			return nil, err
		}
	}
	if err := os.MkdirAll(baseDir, 0o700); err != nil {
		return nil, fmt.Errorf("create worktrees base dir: %w", err)
	}
	return &Manager{baseDir: baseDir}, nil
}

// Create 基于主仓库当前 HEAD 创建隔离 Worktree 与 cheese/<slug> 分支。
func (m *Manager) Create(ctx context.Context, repoRoot, threadID, slug string) (WorktreeInfo, error) {
	if strings.TrimSpace(repoRoot) == "" {
		return WorktreeInfo{}, errors.New("repoRoot is required")
	}
	if strings.TrimSpace(threadID) == "" {
		return WorktreeInfo{}, errors.New("threadId is required")
	}
	absRepo, err := filepath.Abs(repoRoot)
	if err != nil {
		return WorktreeInfo{}, err
	}
	topLevel, err := runGit(ctx, absRepo, "rev-parse", "--show-toplevel")
	if err != nil {
		return WorktreeInfo{}, fmt.Errorf("not a git repository: %w", err)
	}
	absRepo = strings.TrimSpace(topLevel)

	baseRev, err := runGit(ctx, absRepo, "rev-parse", "HEAD")
	if err != nil {
		return WorktreeInfo{}, fmt.Errorf("resolve HEAD: %w", err)
	}
	baseRev = strings.TrimSpace(baseRev)

	repoSlug := sanitizeSlug(filepath.Base(absRepo))
	threadSlug := sanitizeSlug(threadID)
	if strings.TrimSpace(slug) == "" {
		slug = threadSlug
	}
	branchName := "cheese/" + sanitizeSlug(slug)
	wtPath := filepath.Join(m.baseDir, repoSlug, threadSlug)

	if err := os.MkdirAll(filepath.Dir(wtPath), 0o700); err != nil {
		return WorktreeInfo{}, fmt.Errorf("create worktree parent dir: %w", err)
	}

	if _, err := runGit(ctx, absRepo, "worktree", "add", "-b", branchName, wtPath, baseRev); err != nil {
		return WorktreeInfo{}, fmt.Errorf("git worktree add: %w", err)
	}

	return WorktreeInfo{
		RepoRoot:     absRepo,
		WorktreePath: wtPath,
		BranchName:   branchName,
		BaseRev:      baseRev,
	}, nil
}

// DiffNumstat 计算 Worktree 相对于 baseRev 的文件增删统计。
func (m *Manager) DiffNumstat(ctx context.Context, worktreePath, baseRev string) ([]DiffFile, error) {
	if strings.TrimSpace(worktreePath) == "" {
		return nil, errors.New("worktreePath is required")
	}
	if strings.TrimSpace(baseRev) == "" {
		baseRev = "HEAD"
	}
	out, err := runGit(ctx, worktreePath, "diff", "--numstat", baseRev)
	if err != nil {
		return nil, fmt.Errorf("git diff --numstat: %w", err)
	}
	files := make([]DiffFile, 0)
	for _, line := range strings.Split(strings.TrimSpace(out), "\n") {
		if strings.TrimSpace(line) == "" {
			continue
		}
		parts := strings.SplitN(line, "\t", 3)
		if len(parts) != 3 {
			continue
		}
		adds, _ := strconv.Atoi(parts[0])
		dels, _ := strconv.Atoi(parts[1])
		files = append(files, DiffFile{
			Path:      parts[2],
			Additions: adds,
			Deletions: dels,
		})
	}
	return files, nil
}

// DiffPatch 返回 Worktree 相对于 baseRev 的完整 unified diff 文本。
func (m *Manager) DiffPatch(ctx context.Context, worktreePath, baseRev string) (string, error) {
	if strings.TrimSpace(worktreePath) == "" {
		return "", errors.New("worktreePath is required")
	}
	if strings.TrimSpace(baseRev) == "" {
		baseRev = "HEAD"
	}
	out, err := runGit(ctx, worktreePath, "diff", baseRev)
	if err != nil {
		return "", fmt.Errorf("git diff: %w", err)
	}
	return out, nil
}

// Commit 暂存 Worktree 中全部改动并按指定消息提交，返回新 commit SHA。
func (m *Manager) Commit(ctx context.Context, worktreePath, message string) (string, error) {
	if strings.TrimSpace(worktreePath) == "" {
		return "", errors.New("worktreePath is required")
	}
	msg := strings.TrimSpace(message)
	if msg == "" {
		return "", errors.New("commit message is required")
	}
	if _, err := runGit(ctx, worktreePath, "add", "-A"); err != nil {
		return "", fmt.Errorf("git add: %w", err)
	}
	status, err := runGit(ctx, worktreePath, "status", "--porcelain")
	if err != nil {
		return "", fmt.Errorf("git status: %w", err)
	}
	if strings.TrimSpace(status) == "" {
		return "", errors.New("no changes to commit in worktree")
	}
	if _, err := runGit(ctx, worktreePath, "commit", "-m", msg); err != nil {
		return "", fmt.Errorf("git commit: %w", err)
	}
	sha, err := runGit(ctx, worktreePath, "rev-parse", "HEAD")
	if err != nil {
		return "", fmt.Errorf("resolve commit sha: %w", err)
	}
	return strings.TrimSpace(sha), nil
}

// MergeToMain 先检查主工作区干净度，再受控合并分支；遇冲突时中止合并并报错。
func (m *Manager) MergeToMain(ctx context.Context, repoRoot, branchName string) error {
	if strings.TrimSpace(repoRoot) == "" || strings.TrimSpace(branchName) == "" {
		return errors.New("repoRoot and branchName are required")
	}
	status, err := runGit(ctx, repoRoot, "status", "--porcelain")
	if err != nil {
		return fmt.Errorf("check main worktree status: %w", err)
	}
	if strings.TrimSpace(status) != "" {
		return errors.New("main worktree has uncommitted changes; aborting merge")
	}
	if _, err := runGit(ctx, repoRoot, "merge", "--no-ff", branchName); err != nil {
		// 发生冲突时立即中止合并，绝不强行覆盖主工作区。
		_, _ = runGit(ctx, repoRoot, "merge", "--abort")
		return fmt.Errorf("merge conflict or failure for %s (aborted): %w", branchName, err)
	}
	return nil
}

// Remove 移除指定 Worktree；存在未提交改动且 !force 时拒绝执行。
func (m *Manager) Remove(ctx context.Context, repoRoot, worktreePath string, force bool) error {
	if strings.TrimSpace(repoRoot) == "" || strings.TrimSpace(worktreePath) == "" {
		return errors.New("repoRoot and worktreePath are required")
	}
	if !force {
		status, err := runGit(ctx, worktreePath, "status", "--porcelain")
		if err != nil {
			return fmt.Errorf("check worktree cleanliness: %w", err)
		}
		if strings.TrimSpace(status) != "" {
			return errors.New("worktree has uncommitted changes; pass force=true to remove")
		}
	}
	args := []string{"worktree", "remove"}
	if force {
		args = append(args, "--force")
	}
	args = append(args, worktreePath)
	if _, err := runGit(ctx, repoRoot, args...); err != nil {
		return fmt.Errorf("git worktree remove: %w", err)
	}
	return nil
}

func sanitizeSlug(raw string) string {
	s := strings.TrimSpace(raw)
	s = strings.ReplaceAll(s, ":", "-")
	s = slugSanitizer.ReplaceAllString(s, "-")
	s = strings.Trim(s, "-.")
	if s == "" {
		return "default"
	}
	return strings.ToLower(s)
}

func runGit(ctx context.Context, dir string, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = dir
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	err := cmd.Run()
	if err != nil {
		errMsg := strings.TrimSpace(stderr.String())
		if errMsg == "" {
			errMsg = strings.TrimSpace(stdout.String())
		}
		if errMsg != "" {
			return "", fmt.Errorf("%w: %s", err, errMsg)
		}
		return "", err
	}
	return stdout.String(), nil
}

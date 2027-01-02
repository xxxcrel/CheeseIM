package store

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"syscall"
	"time"
)

// RuntimeFileName 为本机双宿主共享注册文件名。
const RuntimeFileName = "runtime.json"

// RuntimeFilePath 返回指定数据目录下的 runtime.json 绝对路径。
func RuntimeFilePath(dataDir string) string {
	return filepath.Join(dataDir, RuntimeFileName)
}

// WriteRuntimeInfo 以 0600 权限原子写入 runtime.json。
func WriteRuntimeInfo(dataDir string, info RuntimeInfo) error {
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return fmt.Errorf("create data dir for runtime.json: %w", err)
	}
	now := time.Now().UnixMilli()
	if info.StartedAt == 0 {
		info.StartedAt = now
	}
	info.HeartbeatAt = now

	data, err := json.MarshalIndent(info, "", "  ")
	if err != nil {
		return fmt.Errorf("marshal runtime.json: %w", err)
	}
	target := RuntimeFilePath(dataDir)
	tmp := target + fmt.Sprintf(".tmp.%d", os.Getpid())
	if err := os.WriteFile(tmp, data, 0o600); err != nil {
		return fmt.Errorf("write runtime temp file: %w", err)
	}
	if err := os.Rename(tmp, target); err != nil {
		_ = os.Remove(tmp)
		return fmt.Errorf("rename runtime.json: %w", err)
	}
	_ = os.Chmod(target, 0o600)
	return nil
}

// ReadRuntimeInfo 读取 runtime.json；不存在时返回 os.ErrNotExist。
func ReadRuntimeInfo(dataDir string) (RuntimeInfo, error) {
	data, err := os.ReadFile(RuntimeFilePath(dataDir))
	if err != nil {
		return RuntimeInfo{}, err
	}
	var info RuntimeInfo
	if err := json.Unmarshal(data, &info); err != nil {
		return RuntimeInfo{}, fmt.Errorf("decode runtime.json: %w", err)
	}
	return info, nil
}

// RemoveRuntimeInfoIfOwner 仅当 runtime.json 归属于指定 PID 时删除。
func RemoveRuntimeInfoIfOwner(dataDir string, pid int) error {
	info, err := ReadRuntimeInfo(dataDir)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	if info.PID != pid {
		return nil
	}
	err = os.Remove(RuntimeFilePath(dataDir))
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}

// IsProcessAlive 探测指定 PID 的本机进程是否仍存活。
func IsProcessAlive(pid int) bool {
	if pid <= 0 {
		return false
	}
	proc, err := os.FindProcess(pid)
	if err != nil {
		return false
	}
	err = proc.Signal(syscall.Signal(0))
	return err == nil || errors.Is(err, syscall.EPERM)
}

// AcquireOrTakeover 在启动新宿主前接管 runtime.json。
// 当 CheeseDesk 启动检测到旧 cheeseagentd 时，会调用其 POST /v1/runtime/yield 通知优雅让渡。
func AcquireOrTakeover(ctx context.Context, dataDir string, next RuntimeInfo) error {
	existing, err := ReadRuntimeInfo(dataDir)
	if err == nil && existing.PID != 0 && existing.PID != next.PID {
		if existing.HostKind == HostCheeseAgentD && next.HostKind == HostCheeseDesk && existing.Addr != "" {
			_ = RequestRuntimeYield(ctx, existing)
			waitForYield(ctx, dataDir, existing.PID, 2*time.Second)
		} else if existing.HostKind == HostCheeseDesk && next.HostKind == HostCheeseAgentD && IsProcessAlive(existing.PID) {
			return fmt.Errorf("cheesedesk host (pid=%d) already holds runtime", existing.PID)
		}
	}
	return WriteRuntimeInfo(dataDir, next)
}

// RequestRuntimeYield 向既有守护进程发送优雅让渡指令。
func RequestRuntimeYield(ctx context.Context, target RuntimeInfo) error {
	if target.Addr == "" {
		return errors.New("target runtime addr is empty")
	}
	reqCtx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, "http://"+target.Addr+"/v1/runtime/yield", nil)
	if err != nil {
		return err
	}
	if target.AuthToken != "" {
		req.Header.Set("Authorization", "Bearer "+target.AuthToken)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	if resp.StatusCode >= 300 {
		return fmt.Errorf("runtime yield returned status %d", resp.StatusCode)
	}
	return nil
}

func waitForYield(ctx context.Context, dataDir string, oldPID int, timeout time.Duration) {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		select {
		case <-ctx.Done():
			return
		default:
		}
		info, err := ReadRuntimeInfo(dataDir)
		if errors.Is(err, os.ErrNotExist) || info.PID != oldPID {
			return
		}
		if !IsProcessAlive(oldPID) {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
}

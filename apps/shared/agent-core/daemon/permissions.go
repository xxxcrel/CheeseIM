package daemon

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"strings"
	"sync"
	"time"

	"github.com/cheeseim/agent-core/acp"
	"github.com/cheeseim/agent-core/store"
)

const (
	// PermissionNonceTTL 为审批 nonce 默认有效期（10 分钟）。
	PermissionNonceTTL = 10 * time.Minute
)

var (
	ErrPermissionNotFound = errors.New("permission request not found or expired")
	ErrPermissionDenied   = errors.New("only thread owner may approve this permission request")
	ErrInvalidDecision    = errors.New("decision must be once, session, or deny")
)

type pendingPermission struct {
	nonce          string
	conversationID string
	taskID         string
	toolKind       string
	toolTitle      string
	ownerUserID    string
	ownerOnly      bool
	expiresAt      time.Time
	resultCh       chan acp.PermissionDecision
}

type permissionRegistry struct {
	mu      sync.Mutex
	pending map[string]*pendingPermission
}

func newPermissionRegistry() *permissionRegistry {
	return &permissionRegistry{
		pending: make(map[string]*pendingPermission),
	}
}

func (r *permissionRegistry) register(conversationID, taskID, toolKind, toolTitle, ownerUserID string, ownerOnly bool) (*pendingPermission, error) {
	nonce, err := randomHex(12)
	if err != nil {
		return nil, err
	}
	p := &pendingPermission{
		nonce:          nonce,
		conversationID: conversationID,
		taskID:         taskID,
		toolKind:       toolKind,
		toolTitle:      toolTitle,
		ownerUserID:    ownerUserID,
		ownerOnly:      ownerOnly,
		expiresAt:      time.Now().Add(PermissionNonceTTL),
		resultCh:       make(chan acp.PermissionDecision, 1),
	}
	r.mu.Lock()
	r.pending[nonce] = p
	r.mu.Unlock()
	return p, nil
}

func (r *permissionRegistry) remove(nonce string) {
	r.mu.Lock()
	delete(r.pending, nonce)
	r.mu.Unlock()
}

func (r *permissionRegistry) resolve(nonce string, decision acp.PermissionDecision, actorUserID string, actorIsOwner bool) (*pendingPermission, error) {
	if decision != acp.DecisionOnce && decision != acp.DecisionSession && decision != acp.DecisionDeny {
		return nil, ErrInvalidDecision
	}
	r.mu.Lock()
	p, ok := r.pending[nonce]
	if !ok {
		r.mu.Unlock()
		return nil, ErrPermissionNotFound
	}
	if time.Now().After(p.expiresAt) {
		delete(r.pending, nonce)
		r.mu.Unlock()
		return nil, ErrPermissionNotFound
	}
	if p.ownerOnly {
		isMatchedOwner := actorIsOwner || (p.ownerUserID != "" && actorUserID != "" && actorUserID == p.ownerUserID)
		if !isMatchedOwner {
			r.mu.Unlock()
			return nil, ErrPermissionDenied
		}
	}
	delete(r.pending, nonce)
	r.mu.Unlock()

	select {
	case p.resultCh <- decision:
	default:
	}
	return p, nil
}

// isMutatingTool 判断工具是否属于写文件或终端执行类高风险操作。
func isMutatingTool(req acp.PermissionRequest) bool {
	kind := strings.ToLower(strings.TrimSpace(req.ToolCall.Kind))
	title := strings.ToLower(strings.TrimSpace(req.ToolCall.Title))
	switch kind {
	case "read", "search", "list", "think", "plan", "fetch":
		return false
	case "edit", "write", "delete", "move", "execute", "terminal", "bash", "shell", "command":
		return true
	}
	for _, kw := range []string{"write", "edit", "delete", "remove", "exec", "shell", "bash", "terminal", "command", "run "} {
		if strings.Contains(title, kw) {
			return true
		}
	}
	// 未知工具默认按需审批/高风险处理。
	return true
}

// normalizeToolPattern 为会话白名单生成稳定的工具匹配键。
func normalizeToolPattern(req acp.PermissionRequest) string {
	if k := strings.ToLower(strings.TrimSpace(req.ToolCall.Kind)); k != "" {
		return k
	}
	if t := strings.ToLower(strings.TrimSpace(req.ToolCall.Title)); t != "" {
		return t
	}
	return "unknown"
}

// evaluatePermissionPolicy 判定权限档位策略：
//   - Plan：拒绝所有写文件/终端工具；
//   - Auto：仅当 isPersonalThread && isOwner 时自动允许，群聊非拥有者触发强制降级为 Ask 且仅拥有者可批；
//   - Ask：命中会话白名单时自动放行，否则需要审批（群聊非拥有者触发仅拥有者可批）。
func evaluatePermissionPolicy(
	mode store.PermissionMode,
	isPersonalThread bool,
	isOwner bool,
	mutating bool,
	inAllowlist bool,
) (action string, ownerOnly bool) {
	if mode == store.PermissionPlan {
		if mutating {
			return "deny", false
		}
		return "allow", false
	}

	if mode == store.PermissionAuto {
		if isPersonalThread && isOwner {
			return "allow", false
		}
		// 群聊非拥有者触发强制降级为 Ask，且仅拥有者可批。
		ownerOnly = !isPersonalThread && !isOwner
		if inAllowlist && !ownerOnly {
			return "allow", false
		}
		return "ask", ownerOnly
	}

	// Ask 档位
	ownerOnly = !isPersonalThread && !isOwner
	if inAllowlist && !ownerOnly {
		return "allow", false
	}
	return "ask", ownerOnly
}

func randomHex(n int) (string, error) {
	buf := make([]byte, n)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf), nil
}

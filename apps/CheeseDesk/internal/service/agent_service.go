package service

import (
	"context"
	"fmt"
	"sync"

	"github.com/cheeseim/agent-core/daemon"
	"github.com/cheeseim/agent-core/store"
)

// AgentRuntimeInfo 描述当前内嵌在 CheeseDesk 中的本机 ACP 守护进程连接信息。
type AgentRuntimeInfo struct {
	HostKind  string `json:"hostKind"`
	Addr      string `json:"addr"`
	AuthToken string `json:"authToken"`
	WSURL     string `json:"wsUrl"`
	Running   bool   `json:"running"`
}

// AgentService 将共享 Go agent-core daemon 内嵌进 CheeseDesk 进程并暴露连接信息给前端。
type AgentService struct {
	mu     sync.RWMutex
	srv    *daemon.Server
	info   AgentRuntimeInfo
	lastEr error
}

// NewAgentService 创建内嵌 AgentService 实例。
func NewAgentService() *AgentService {
	return &AgentService{}
}

// Start 以 hostKind="cheesedesk" 启动内嵌 daemon.Server，自动触发旧 cheeseagentd 优雅让渡。
func (s *AgentService) Start(ctx context.Context) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.srv != nil {
		return nil
	}
	srv, err := daemon.NewServer(daemon.Config{
		HostKind: store.HostCheeseDesk,
	})
	if err != nil {
		s.lastEr = err
		return err
	}
	if err := srv.Start(ctx); err != nil {
		s.lastEr = err
		return err
	}
	s.srv = srv
	s.lastEr = nil
	s.info = AgentRuntimeInfo{
		HostKind:  string(store.HostCheeseDesk),
		Addr:      srv.Addr(),
		AuthToken: srv.AuthToken(),
		WSURL:     fmt.Sprintf("ws://%s/v1/events?token=%s", srv.Addr(), srv.AuthToken()),
		Running:   true,
	}
	return nil
}

// GetRuntimeInfo 返回本机内嵌 ACP daemon 地址与鉴权令牌，供前端直连 HTTP + WS 逐字流。
func (s *AgentService) GetRuntimeInfo() (AgentRuntimeInfo, error) {
	s.mu.RLock()
	defer s.mu.RUnlock()
	if s.srv == nil {
		if s.lastEr != nil {
			return AgentRuntimeInfo{Running: false}, s.lastEr
		}
		return AgentRuntimeInfo{Running: false}, nil
	}
	return s.info, nil
}

// Stop 优雅关闭内嵌 daemon.Server 并释放 runtime.json 租约。
func (s *AgentService) Stop() {
	s.mu.Lock()
	srv := s.srv
	s.srv = nil
	s.info.Running = false
	s.mu.Unlock()
	if srv != nil {
		_ = srv.Close()
	}
}

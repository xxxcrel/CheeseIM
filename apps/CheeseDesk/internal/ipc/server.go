package ipc

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sync"

	"github.com/cheeseim/cheesedesk/internal/core"
)

const (
	// EventIncomingNotification 向原生宿主推送需要展示的新消息系统通知摘要。
	EventIncomingNotification = "desk:incoming_notification"

	maxFrameBytes = 8 * 1024 * 1024
)

// Request 表示客户端通过本地 UDS 发送的 NDJSON RPC 请求。
type Request struct {
	ID     uint64          `json:"id"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params,omitempty"`
}

// Response 表示服务端返回的 RPC 响应。
// Result 使用 json.RawMessage，避免空切片、0、false 等零值被 omitempty 吞掉。
type Response struct {
	ID     uint64          `json:"id"`
	Result json.RawMessage `json:"result,omitempty"`
	Error  *RPCError       `json:"error,omitempty"`
}

// RPCError 描述标准化的本地 IPC 错误码与消息，并保留透传的业务数字码与 requestId。
type RPCError struct {
	Code       string `json:"code"`
	ErrorCode  int    `json:"errorCode,omitempty"`
	ErrorName  string `json:"errorName,omitempty"`
	RequestID  string `json:"requestId,omitempty"`
	HTTPStatus int    `json:"httpStatus,omitempty"`
	Kind       string `json:"kind,omitempty"`
	Message    string `json:"message"`
}

// EventFrame 表示服务端向已连接 UI 壳推送的异步事件帧。
type EventFrame struct {
	Event string `json:"event"`
	Data  any    `json:"data"`
}

// Server 通过 Unix Domain Socket 暴露 core.Runtime 的 RPC 方法与实时事件流。
type Server struct {
	rt         *core.Runtime
	socketPath string
	onShutdown func()

	mu       sync.Mutex
	listener net.Listener
	closed   bool
	conns    map[net.Conn]struct{}
	notifyMu sync.RWMutex
	notifs   map[chan EventFrame]struct{}
}

// NewServer 创建绑定到指定 socketPath 的本地 IPC 服务端。
func NewServer(rt *core.Runtime, socketPath string, onShutdown func()) *Server {
	s := &Server{
		rt:         rt,
		socketPath: socketPath,
		onShutdown: onShutdown,
		conns:      make(map[net.Conn]struct{}),
		notifs:     make(map[chan EventFrame]struct{}),
	}
	rt.SetIncomingNotificationHook(func(n core.IncomingNotification) {
		frame := EventFrame{
			Event: EventIncomingNotification,
			Data: map[string]string{
				"conversationId": n.ConversationID,
				"convTitle":      n.ConvTitle,
				"senderLabel":    n.SenderLabel,
				"body":           n.Body,
			},
		}
		s.notifyMu.RLock()
		for ch := range s.notifs {
			select {
			case ch <- frame:
			default:
			}
		}
		s.notifyMu.RUnlock()
	})
	return s
}

// Listen 绑定 Unix Domain Socket 并设置 0600 权限，准备接收客户端连接。
func (s *Server) Listen() error {
	dir := filepath.Dir(s.socketPath)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("create socket dir: %w", err)
	}
	_ = os.Remove(s.socketPath)

	ln, err := net.Listen("unix", s.socketPath)
	if err != nil {
		return fmt.Errorf("listen unix %s: %w", s.socketPath, err)
	}
	if err := os.Chmod(s.socketPath, 0o600); err != nil {
		_ = ln.Close()
		_ = os.Remove(s.socketPath)
		return fmt.Errorf("chmod socket %s: %w", s.socketPath, err)
	}

	s.mu.Lock()
	s.listener = ln
	s.mu.Unlock()
	return nil
}

// Serve 阻塞接收并处理本地客户端连接，直至 ctx 取消或 Close 被调用。
func (s *Server) Serve(ctx context.Context) error {
	s.mu.Lock()
	ln := s.listener
	s.mu.Unlock()
	if ln == nil {
		return errors.New("ipc server not listening")
	}

	go func() {
		<-ctx.Done()
		_ = s.Close()
	}()

	for {
		conn, err := ln.Accept()
		if err != nil {
			s.mu.Lock()
			closed := s.closed
			s.mu.Unlock()
			if closed || errors.Is(err, net.ErrClosed) {
				return nil
			}
			return err
		}
		s.mu.Lock()
		if s.closed {
			s.mu.Unlock()
			_ = conn.Close()
			return nil
		}
		s.conns[conn] = struct{}{}
		s.mu.Unlock()

		go s.handleConn(conn)
	}
}

// Close 关闭监听套接字与全部活跃连接，并清理 socket 文件。
func (s *Server) Close() error {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil
	}
	s.closed = true
	ln := s.listener
	conns := make([]net.Conn, 0, len(s.conns))
	for c := range s.conns {
		conns = append(conns, c)
	}
	s.conns = make(map[net.Conn]struct{})
	s.mu.Unlock()

	var firstErr error
	if ln != nil {
		if err := ln.Close(); err != nil && !errors.Is(err, net.ErrClosed) {
			firstErr = err
		}
	}
	for _, c := range conns {
		_ = c.Close()
	}
	_ = os.Remove(s.socketPath)
	return firstErr
}

func (s *Server) handleConn(conn net.Conn) {
	defer func() {
		s.mu.Lock()
		delete(s.conns, conn)
		s.mu.Unlock()
		_ = conn.Close()
	}()

	var writeMu sync.Mutex
	writeJSON := func(v any) error {
		payload, err := json.Marshal(v)
		if err != nil {
			return err
		}
		payload = append(payload, '\n')
		writeMu.Lock()
		defer writeMu.Unlock()
		_, err = conn.Write(payload)
		return err
	}

	eventsCh, cancelEvents := s.rt.Subscribe(256)
	defer cancelEvents()

	notifCh := make(chan EventFrame, 64)
	s.notifyMu.Lock()
	s.notifs[notifCh] = struct{}{}
	s.notifyMu.Unlock()
	defer func() {
		s.notifyMu.Lock()
		delete(s.notifs, notifCh)
		s.notifyMu.Unlock()
	}()

	done := make(chan struct{})
	defer close(done)

	go func() {
		for {
			select {
			case <-done:
				return
			case ev, ok := <-eventsCh:
				if !ok {
					return
				}
				if err := writeJSON(EventFrame{Event: ev.Type, Data: ev.Data}); err != nil {
					return
				}
			case nf := <-notifCh:
				if err := writeJSON(nf); err != nil {
					return
				}
			}
		}
	}()

	reader := bufio.NewReaderSize(conn, 64*1024)
	for {
		line, err := readLineLimited(reader, maxFrameBytes)
		if err != nil {
			if errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed) {
				return
			}
			_ = writeJSON(Response{
				Error: &RPCError{Code: "frame_error", Message: err.Error()},
			})
			return
		}
		if len(line) == 0 {
			continue
		}
		var req Request
		if err := json.Unmarshal(line, &req); err != nil {
			_ = writeJSON(Response{
				Error: &RPCError{Code: "invalid_json", Message: err.Error()},
			})
			continue
		}

		go func(r Request) {
			resp := s.dispatch(r)
			_ = writeJSON(resp)
		}(req)
	}
}

func readLineLimited(r *bufio.Reader, limit int) ([]byte, error) {
	var buf []byte
	for {
		chunk, isPrefix, err := r.ReadLine()
		if err != nil {
			return nil, err
		}
		if len(buf)+len(chunk) > limit {
			return nil, fmt.Errorf("frame exceeds %d bytes", limit)
		}
		buf = append(buf, chunk...)
		if !isPrefix {
			return buf, nil
		}
	}
}

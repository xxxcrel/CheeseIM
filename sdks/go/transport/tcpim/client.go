package tcpim

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"

	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	"github.com/cheeseim/cheeseim-go-sdk/types"
	gproto "google.golang.org/protobuf/proto"
)

const (
	defaultEventsBufferSize   = 16
	defaultMaxReliablePending = 256
	defaultMaxTypingPending   = 64
)

var (
	// ErrConnectSuperseded 表示连接建连期间已被更新的 Connect 或 Close 取代。
	ErrConnectSuperseded = errors.New("tcpim: connect superseded by newer connection or close")
	// ErrInvalidErrorPayload 表示命令 90 的错误载荷为空、损坏或缺少非零业务码。
	ErrInvalidErrorPayload = errors.New("tcpim: invalid error payload")
)

// DecodeCommandError 从命令 90 载荷解码 ProtoErrorResponse 并保留帧头 requestID。
func DecodeCommandError(requestID string, payload []byte) error {
	if len(payload) == 0 {
		return fmt.Errorf("%w: empty payload", ErrInvalidErrorPayload)
	}
	var resp pb.ProtoErrorResponse
	if err := gproto.Unmarshal(payload, &resp); err != nil {
		return fmt.Errorf("%w: %v", ErrInvalidErrorPayload, err)
	}
	if resp.GetCode() == 0 {
		return fmt.Errorf("%w: zero error code", ErrInvalidErrorPayload)
	}
	return types.NewIMError(int(resp.GetCode()), resp.GetMessage(), requestID, 0)
}

type DialFunc func(context.Context, string, string) (net.Conn, error)

// connSession 隔离单代 TCP 连接的 socket、写互斥锁与退出信号，防止旧连接退出污染新连接。
type connSession struct {
	gen       uint64
	conn      net.Conn
	done      chan struct{}
	writeMu   sync.Mutex
	closeOnce sync.Once
}

func (s *connSession) close() {
	if s == nil {
		return
	}
	s.closeOnce.Do(func() {
		close(s.done)
		_ = s.conn.Close()
	})
}

type Client struct {
	dial      DialFunc
	heartbeat time.Duration

	mu      sync.Mutex
	gen     uint64
	current *connSession

	events             chan Event
	maxReliablePending int

	qmu                sync.Mutex
	reliable           []Event
	typing             map[string]Event
	typingOrder        []string
	pendingForceLogout *Event
	pendingDisconnect  bool
	overflowPending    bool
	overflowDropped    int
	notify             chan struct{}
	pumpRunning        bool
	pumpStop           chan struct{}
	pumpDone           chan struct{}
}

type EventKind string

const (
	EventAuthSuccess EventKind = "auth_success"
	EventAck         EventKind = "ack"
	EventMessage     EventKind = "message"
	EventDelivery    EventKind = "delivery"
	EventRead        EventKind = "read"
	EventRevoke      EventKind = "revoke"
	EventTyping      EventKind = "typing"
	EventRoster      EventKind = "roster"
	EventForceLogout  EventKind = "force_logout"
	EventServerGoaway EventKind = "server_goaway"
	EventDisconnect  EventKind = "disconnect"
	EventOverflow    EventKind = "overflow"
	EventError       EventKind = "error"
)

type Event struct {
	Kind         EventKind
	RequestID    string
	UserID       string
	Ack          *pb.ProtoChatSendAck
	Message      *pb.ProtoMessage
	Delivery     *pb.ProtoChatDeliveryNotify
	Read         *pb.ProtoChatReadNotify
	Revoke       *pb.ProtoChatRevokeNotify
	Typing       *pb.ProtoChatTypingNotify
	ForceLogout  *pb.ProtoForceLogoutNotify
	ServerGoaway *ServerGoawayNotify
	DroppedCount int
	Err          error
}

func NewClient(dial DialFunc, heartbeat time.Duration) *Client {
	if dial == nil {
		dial = defaultDial
	}
	if heartbeat <= 0 {
		heartbeat = 30 * time.Second
	}
	return &Client{
		dial:               dial,
		heartbeat:          heartbeat,
		events:             make(chan Event, defaultEventsBufferSize),
		maxReliablePending: defaultMaxReliablePending,
		typing:             make(map[string]Event),
		notify:             make(chan struct{}, 1),
	}
}

func (c *Client) Events() <-chan Event {
	return c.events
}

func (c *Client) Connect(ctx context.Context, address, token string) (string, error) {
	c.mu.Lock()
	c.gen++
	attemptGen := c.gen
	c.mu.Unlock()

	conn, err := c.dial(ctx, "tcp", address)
	if err != nil {
		return "", err
	}

	authPayload, err := gproto.Marshal(&pb.ProtoAuthRequest{Token: token})
	if err != nil {
		_ = conn.Close()
		return "", fmt.Errorf("marshal auth request: %w", err)
	}
	frame, err := EncodeFrame(TCPAuthReq, "auth", time.Now().UnixMilli(), authPayload)
	if err != nil {
		_ = conn.Close()
		return "", err
	}
	if _, err := conn.Write(frame); err != nil {
		_ = conn.Close()
		return "", fmt.Errorf("write auth frame: %w", err)
	}

	authMessage, err := c.awaitAuth(ctx, conn)
	if err != nil {
		_ = conn.Close()
		return "", err
	}

	sess := &connSession{
		gen:  attemptGen,
		conn: conn,
		done: make(chan struct{}),
	}

	c.mu.Lock()
	if c.gen != attemptGen {
		c.mu.Unlock()
		sess.close()
		return "", ErrConnectSuperseded
	}
	prev := c.current
	c.current = sess
	c.mu.Unlock()

	if prev != nil {
		prev.close()
	}
	c.stopEventPump()
	c.drainEvents()

	go c.readLoopSession(sess)
	go c.heartbeatLoopSession(sess)
	c.emitForSession(sess, Event{Kind: EventAuthSuccess, RequestID: "auth", UserID: authMessage.GetUserId()})
	return authMessage.GetUserId(), nil
}

// RefreshToken 在已建立的长连接上发送新 IM Token 的 AUTH 帧，实现不断线在线续期。
func (c *Client) RefreshToken(requestID, token string) error {
	if token == "" {
		return errors.New("tcpim: token is empty")
	}
	return c.sendProto(TCPAuthReq, requestID, &pb.ProtoAuthRequest{Token: token})
}

func (c *Client) SendChatMessage(requestID string, message *pb.ProtoMessage) error {
	if message == nil {
		return errors.New("tcpim: message is nil")
	}
	return c.sendProto(TCPSendMsgReq, requestID, message)
}

// AckDelivery confirms the highest message sequence accepted by this device.
func (c *Client) AckDelivery(requestID string, command *pb.ProtoChatDeliveryAckCommand) error {
	if command == nil {
		return errors.New("tcpim: delivery ack is nil")
	}
	return c.sendProto(CommandChatDelivery, requestID, command)
}

// RevokeMessage requests a server-authorized message mutation.
func (c *Client) RevokeMessage(requestID string, command *pb.ProtoChatRevokeCommand) error {
	if command == nil {
		return errors.New("tcpim: revoke command is nil")
	}
	return c.sendProto(CommandChatRevoke, requestID, command)
}

// SendTyping publishes a short-lived, best-effort typing signal.
func (c *Client) SendTyping(requestID string, command *pb.ProtoChatTypingCommand) error {
	if command == nil {
		return errors.New("tcpim: typing command is nil")
	}
	return c.sendProto(CommandChatTyping, requestID, command)
}

func (c *Client) sendProto(commandType byte, requestID string, message gproto.Message) error {
	payload, err := gproto.Marshal(message)
	if err != nil {
		return fmt.Errorf("marshal command: %w", err)
	}
	frame, err := EncodeFrame(commandType, requestID, time.Now().UnixMilli(), payload)
	if err != nil {
		return err
	}
	c.mu.Lock()
	sess := c.current
	c.mu.Unlock()
	if sess == nil {
		return errors.New("tcpim: not connected")
	}
	sess.writeMu.Lock()
	defer sess.writeMu.Unlock()
	_, err = sess.conn.Write(frame)
	return err
}

// Close 主动关闭当前连接并终止后台事件派发协程；调用方未消费 Events 时也不会死锁。
func (c *Client) Close() error {
	c.mu.Lock()
	c.gen++
	sess := c.current
	c.current = nil
	c.mu.Unlock()

	if sess != nil {
		sess.close()
	}
	c.stopEventPump()
	c.drainEvents()
	return nil
}

func (c *Client) drainEvents() {
	for {
		select {
		case <-c.events:
		default:
			return
		}
	}
}

func (c *Client) isCurrent(sess *connSession) bool {
	if sess == nil {
		return false
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.current == sess
}

func (c *Client) heartbeatLoopSession(sess *connSession) {
	ticker := time.NewTicker(c.heartbeat)
	defer ticker.Stop()
	for {
		select {
		case <-ticker.C:
			frame, err := EncodeFrame(TCPHeartbeatReq, "heartbeat", time.Now().UnixMilli(), nil)
			if err != nil {
				c.emitForSession(sess, Event{Kind: EventError, Err: err})
				return
			}
			sess.writeMu.Lock()
			_, err = sess.conn.Write(frame)
			sess.writeMu.Unlock()
			if err != nil {
				return
			}
		case <-sess.done:
			return
		}
	}
}

// readLoop 保留供包内测试直调单连接读循环使用。
func (c *Client) readLoop(conn net.Conn) {
	c.mu.Lock()
	c.gen++
	sess := &connSession{
		gen:  c.gen,
		conn: conn,
		done: make(chan struct{}),
	}
	prev := c.current
	c.current = sess
	c.mu.Unlock()
	if prev != nil {
		prev.close()
	}
	c.readLoopSession(sess)
}

func (c *Client) readLoopSession(sess *connSession) {
	defer func() {
		sess.close()
		c.mu.Lock()
		wasCurrent := c.current == sess
		if wasCurrent {
			c.current = nil
		}
		c.mu.Unlock()
		if wasCurrent {
			c.emit(Event{Kind: EventDisconnect})
		}
	}()

	for {
		frame, err := readFrame(sess.conn)
		if err != nil {
			if !errors.Is(err, io.EOF) {
				c.emitForSession(sess, Event{Kind: EventError, Err: err})
			}
			return
		}
		c.handleFrameForSession(sess, frame)
	}
}

func (c *Client) handleFrameForSession(sess *connSession, frame Frame) {
	if !c.isCurrent(sess) {
		return
	}
	switch frame.CommandType {
	case TCPAuthSuccess:
		var message pb.ProtoAuthResponse
		if err := gproto.Unmarshal(frame.Payload, &message); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventAuthSuccess, RequestID: frame.RequestID, UserID: message.GetUserId()})
	case CommandChatSendAck:
		var ack pb.ProtoChatSendAck
		if err := gproto.Unmarshal(frame.Payload, &ack); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventAck, RequestID: frame.RequestID, Ack: &ack})
	case CommandChatRecv:
		var message pb.ProtoMessage
		if err := gproto.Unmarshal(frame.Payload, &message); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventMessage, RequestID: frame.RequestID, Message: &message})
	case TCPFriendApplicationNotify, TCPFriendApplicationProcessed, TCPFriendInfoChangeNotify:
		var message pb.ProtoMessage
		if err := gproto.Unmarshal(frame.Payload, &message); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventRoster, RequestID: frame.RequestID, Message: &message})
	case CommandChatDeliveryNotify:
		var notify pb.ProtoChatDeliveryNotify
		if err := gproto.Unmarshal(frame.Payload, &notify); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventDelivery, RequestID: frame.RequestID, Delivery: &notify})
	case CommandChatReadNotify:
		var notify pb.ProtoChatReadNotify
		if err := gproto.Unmarshal(frame.Payload, &notify); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventRead, RequestID: frame.RequestID, Read: &notify})
	case CommandChatRevokeNotify:
		var notify pb.ProtoChatRevokeNotify
		if err := gproto.Unmarshal(frame.Payload, &notify); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventRevoke, RequestID: frame.RequestID, Revoke: &notify})
	case CommandChatTypingNotify:
		var notify pb.ProtoChatTypingNotify
		if err := gproto.Unmarshal(frame.Payload, &notify); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventTyping, RequestID: frame.RequestID, Typing: &notify})
	case CommandForceLogout:
		var notify pb.ProtoForceLogoutNotify
		if err := gproto.Unmarshal(frame.Payload, &notify); err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventForceLogout, RequestID: frame.RequestID, ForceLogout: &notify})
	case CommandServerGoaway:
		notify, err := DecodeServerGoawayNotify(frame.Payload)
		if err != nil {
			c.emitForSession(sess, Event{Kind: EventError, Err: err})
			return
		}
		c.emitForSession(sess, Event{Kind: EventServerGoaway, RequestID: frame.RequestID, ServerGoaway: notify})
	case CommandError:
		c.emitForSession(sess, Event{
			Kind:      EventError,
			RequestID: frame.RequestID,
			Err:       DecodeCommandError(frame.RequestID, frame.Payload),
		})
	}
}

func (c *Client) emitForSession(sess *connSession, event Event) {
	if !c.isCurrent(sess) {
		return
	}
	c.emit(event)
}

// emit 通过有界可靠队列 + 粘性生命周期/溢出标记 + typing 合并投递事件，永不静默丢弃可靠事件或阻塞调用方。
func (c *Client) emit(event Event) {
	c.qmu.Lock()
	if !c.hasBacklogLocked() {
		select {
		case c.events <- event:
			c.qmu.Unlock()
			return
		default:
		}
	}

	switch event.Kind {
	case EventTyping:
		c.enqueueTypingLocked(event)
	case EventForceLogout:
		ev := event
		c.pendingForceLogout = &ev
	case EventDisconnect:
		c.pendingDisconnect = true
	case EventOverflow:
		dropped := event.DroppedCount
		if dropped <= 0 {
			dropped = 1
		}
		c.overflowPending = true
		c.overflowDropped += dropped
	default:
		limit := c.maxReliablePending
		if limit <= 0 {
			limit = defaultMaxReliablePending
		}
		if len(c.reliable) < limit {
			c.reliable = append(c.reliable, event)
		} else {
			c.overflowPending = true
			c.overflowDropped++
		}
	}
	c.ensurePumpLocked()
	c.qmu.Unlock()

	select {
	case c.notify <- struct{}{}:
	default:
	}
}

func (c *Client) enqueueTypingLocked(event Event) {
	key := ""
	if event.Typing != nil {
		key = event.Typing.GetConversationId()
	}
	if _, exists := c.typing[key]; !exists {
		if len(c.typingOrder) >= defaultMaxTypingPending {
			oldest := c.typingOrder[0]
			c.typingOrder = c.typingOrder[1:]
			delete(c.typing, oldest)
		}
		c.typingOrder = append(c.typingOrder, key)
	}
	c.typing[key] = event
}

func (c *Client) hasBacklogLocked() bool {
	return c.pendingForceLogout != nil ||
		len(c.reliable) > 0 ||
		c.overflowPending ||
		c.pendingDisconnect ||
		len(c.typingOrder) > 0
}

func (c *Client) popNextEventLocked() (Event, bool) {
	if c.pendingForceLogout != nil {
		ev := *c.pendingForceLogout
		c.pendingForceLogout = nil
		return ev, true
	}
	if len(c.reliable) > 0 {
		ev := c.reliable[0]
		copy(c.reliable, c.reliable[1:])
		c.reliable[len(c.reliable)-1] = Event{}
		c.reliable = c.reliable[:len(c.reliable)-1]
		return ev, true
	}
	if c.overflowPending {
		dropped := c.overflowDropped
		c.overflowPending = false
		c.overflowDropped = 0
		return Event{Kind: EventOverflow, DroppedCount: dropped}, true
	}
	if c.pendingDisconnect {
		c.pendingDisconnect = false
		return Event{Kind: EventDisconnect}, true
	}
	if len(c.typingOrder) > 0 {
		key := c.typingOrder[0]
		c.typingOrder = c.typingOrder[1:]
		ev := c.typing[key]
		delete(c.typing, key)
		return ev, true
	}
	return Event{}, false
}

func (c *Client) ensurePumpLocked() {
	if c.pumpRunning {
		return
	}
	stop := make(chan struct{})
	done := make(chan struct{})
	c.pumpRunning = true
	c.pumpStop = stop
	c.pumpDone = done
	go c.eventPump(stop, done)
}

func (c *Client) eventPump(stop <-chan struct{}, done chan<- struct{}) {
	defer close(done)
	for {
		c.qmu.Lock()
		ev, ok := c.popNextEventLocked()
		c.qmu.Unlock()
		if !ok {
			select {
			case <-stop:
				return
			case <-c.notify:
				continue
			}
		}
		select {
		case c.events <- ev:
		case <-stop:
			return
		}
	}
}

func (c *Client) stopEventPump() {
	c.qmu.Lock()
	running := c.pumpRunning
	stop := c.pumpStop
	done := c.pumpDone
	c.pumpRunning = false
	c.pumpStop = nil
	c.pumpDone = nil
	c.reliable = nil
	clear(c.typing)
	c.typingOrder = nil
	c.pendingForceLogout = nil
	c.pendingDisconnect = false
	c.overflowPending = false
	c.overflowDropped = 0
	c.qmu.Unlock()
	if running && stop != nil {
		close(stop)
		<-done
	}
}

func defaultDial(ctx context.Context, network, address string) (net.Conn, error) {
	var dialer net.Dialer
	return dialer.DialContext(ctx, network, address)
}

func (c *Client) awaitAuth(ctx context.Context, conn net.Conn) (*pb.ProtoAuthResponse, error) {
	if deadline, ok := ctx.Deadline(); ok {
		if err := conn.SetDeadline(deadline); err != nil {
			return nil, err
		}
		defer func() {
			_ = conn.SetDeadline(time.Time{})
		}()
	}

	for {
		frame, err := readFrame(conn)
		if err != nil {
			return nil, err
		}
		switch frame.CommandType {
		case TCPAuthSuccess:
			var response pb.ProtoAuthResponse
			if err := gproto.Unmarshal(frame.Payload, &response); err != nil {
				return nil, fmt.Errorf("unmarshal auth response: %w", err)
			}
			return &response, nil
		case CommandError:
			return nil, DecodeCommandError(frame.RequestID, frame.Payload)
		}
	}
}

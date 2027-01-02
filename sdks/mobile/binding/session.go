package binding

import (
	"encoding/json"
	"fmt"
	"sync"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/engine"
	"github.com/cheeseim/cheeseim-mobile/store"
)

type requestKey struct {
	epoch     int64
	requestID string
}

type queuedRequest struct {
	env       RequestEnvelope
	cancelled bool
	completed bool
}

type bindingSession struct {
	id      int64
	baseDir string

	mu            sync.Mutex
	closed        bool
	epoch         int64
	currentUserID string
	currentMeta   store.AccountMeta
	localStore    *store.MobileSQLiteStore
	requests      map[requestKey]*queuedRequest
	queue         chan *queuedRequest
	stopCh        chan struct{}
	workerDone    chan struct{}

	coalescer *eventCoalescer
}

func newBindingSession(id int64, cfg Config, sink EventSink) *bindingSession {
	capSize := cfg.QueueCapacity
	if capSize <= 0 {
		capSize = DefaultQueueCapacity
	}
	window := time.Duration(cfg.CoalesceMs) * time.Millisecond
	if window <= 0 {
		window = CoalesceWindowMs * time.Millisecond
	}
	s := &bindingSession{
		id:         id,
		baseDir:    cfg.BaseDir,
		requests:   make(map[requestKey]*queuedRequest),
		queue:      make(chan *queuedRequest, capSize),
		stopCh:     make(chan struct{}),
		workerDone: make(chan struct{}),
		coalescer:  newEventCoalescer(sink, window),
	}
	go s.runWorker()
	return s
}

func (s *bindingSession) submit(env RequestEnvelope) error {
	if env.Version != 0 && env.Version != ProtocolVersion {
		return fmt.Errorf("%w: unsupported version=%d", ErrInvalidRequest, env.Version)
	}
	if env.RequestID == "" || env.Operation == "" {
		return fmt.Errorf("%w: requestID and operation required", ErrInvalidRequest)
	}

	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return ErrClosed
	}
	if env.SessionEpoch < s.epoch {
		s.mu.Unlock()
		return ErrStaleEpoch
	}
	key := requestKey{epoch: env.SessionEpoch, requestID: env.RequestID}
	if _, exists := s.requests[key]; exists {
		s.mu.Unlock()
		return nil
	}
	item := &queuedRequest{env: env}
	select {
	case s.queue <- item:
		s.requests[key] = item
		s.mu.Unlock()
		return nil
	default:
		s.mu.Unlock()
		return ErrQueueFull
	}
}

func (s *bindingSession) cancel(requestID string) error {
	if requestID == "" {
		return nil
	}
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil
	}
	var toComplete []*queuedRequest
	for k, item := range s.requests {
		if k.requestID == requestID && !item.completed {
			item.cancelled = true
			item.completed = true
			toComplete = append(toComplete, item)
		}
	}
	s.mu.Unlock()

	for _, item := range toComplete {
		s.emitResult(item.env.SessionEpoch, item.env.RequestID, false, true, nil, nil)
	}
	return nil
}

func (s *bindingSession) close() {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		<-s.workerDone
		s.coalescer.close()
		return
	}
	s.closed = true
	close(s.stopCh)
	// 完成所有未终结请求，保证每个 (sessionEpoch, requestID) 至多完成一次。
	var pending []*queuedRequest
	for _, item := range s.requests {
		if !item.completed {
			item.cancelled = true
			item.completed = true
			pending = append(pending, item)
		}
	}
	st := s.localStore
	s.localStore = nil
	s.mu.Unlock()

	for _, item := range pending {
		s.emitResult(item.env.SessionEpoch, item.env.RequestID, false, true, nil, nil)
	}

	<-s.workerDone
	if st != nil {
		_ = st.Close()
	}
	s.coalescer.close()
}

func (s *bindingSession) runWorker() {
	defer close(s.workerDone)
	for {
		select {
		case <-s.stopCh:
			return
		case item := <-s.queue:
			s.process(item)
		}
	}
}

func (s *bindingSession) process(item *queuedRequest) {
	s.mu.Lock()
	if s.closed || item.cancelled || item.completed || item.env.SessionEpoch < s.epoch {
		s.mu.Unlock()
		return
	}
	s.mu.Unlock()

	payload, err := s.dispatch(item.env)

	s.mu.Lock()
	if item.completed || item.cancelled || (item.env.Operation != OpLogout && item.env.SessionEpoch < s.epoch) {
		s.mu.Unlock()
		return
	}
	item.completed = true
	s.mu.Unlock()

	if err != nil {
		s.emitResult(item.env.SessionEpoch, item.env.RequestID, false, false, nil, err)
		return
	}
	s.emitResult(item.env.SessionEpoch, item.env.RequestID, true, false, payload, nil)
}

func (s *bindingSession) dispatch(env RequestEnvelope) (json.RawMessage, error) {
	switch env.Operation {
	case OpOpenLocal:
		return s.handleOpenLocal(env)
	case OpConnect:
		return s.handleConnect(env)
	case OpResume:
		return s.handleResume(env)
	case OpConversations:
		return s.handleConversations(env)
	case OpMessages:
		return s.handleMessages(env)
	case OpEnqueueText:
		return s.handleEnqueueText(env)
	case OpMarkRead:
		return s.handleMarkRead(env)
	case OpLogout:
		return s.handleLogout(env)
	case OpGetDraft:
		return s.handleGetDraft(env)
	case OpSetDraft:
		return s.handleSetDraft(env)
	default:
		return nil, fmt.Errorf("%w: %s", ErrUnsupportedOperation, env.Operation)
	}
}

func (s *bindingSession) handleOpenLocal(env RequestEnvelope) (json.RawMessage, error) {
	var meta store.AccountMeta
	if err := json.Unmarshal(env.Payload, &meta); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	st, err := store.OpenForAccount(s.baseDir, meta)
	if err != nil {
		return nil, err
	}

	s.mu.Lock()
	if s.closed || env.SessionEpoch < s.epoch {
		s.mu.Unlock()
		_ = st.Close()
		return nil, ErrStaleEpoch
	}
	old := s.localStore
	s.localStore = st
	s.epoch = env.SessionEpoch
	s.currentUserID = meta.UserID
	s.currentMeta = st.Meta()
	s.coalescer.setEpoch(env.SessionEpoch)
	s.mu.Unlock()

	if old != nil {
		_ = old.Close()
	}

	out, _ := json.Marshal(s.currentMeta)
	return out, nil
}

func (s *bindingSession) handleConnect(env RequestEnvelope) (json.RawMessage, error) {
	if _, err := s.requireStore(); err != nil {
		return nil, err
	}
	// 在线 AUTH 阶段需由宿主在生产接入时配合受控 TLS 传输执行；此处确认本地代际与状态切换语义。
	out, _ := json.Marshal(map[string]any{
		"state":        "connected",
		"sessionEpoch": env.SessionEpoch,
	})
	return out, nil
}

func (s *bindingSession) handleResume(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	pending, err := st.ListPendingOutbox(0)
	if err != nil {
		return nil, err
	}
	out, _ := json.Marshal(map[string]any{
		"state":        "resumed",
		"pendingCount": len(pending),
	})
	return out, nil
}

func (s *bindingSession) handleConversations(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	var req struct {
		After string `json:"after"`
		Limit int    `json:"limit"`
	}
	if len(env.Payload) > 0 {
		_ = json.Unmarshal(env.Payload, &req)
	}
	page, err := st.ListConversationsPage(req.After, req.Limit)
	if err != nil {
		return nil, err
	}
	return json.Marshal(page)
}

func (s *bindingSession) handleMessages(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	var req struct {
		ConversationID string              `json:"conversationID"`
		Window         store.MessageWindow `json:"window"`
	}
	if err := json.Unmarshal(env.Payload, &req); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	page, err := st.ListMessagesWindow(req.ConversationID, req.Window)
	if err != nil {
		return nil, err
	}
	return json.Marshal(page)
}

func (s *bindingSession) handleEnqueueText(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	var req store.EnqueueTextRequest
	if err := json.Unmarshal(env.Payload, &req); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	if req.SenderID == "" {
		s.mu.Lock()
		req.SenderID = s.currentUserID
		s.mu.Unlock()
	}
	msg, _, created, err := st.EnqueueText(req)
	if err != nil {
		return nil, err
	}
	s.coalescer.emit(EventEnvelope{
		Type:           EventMessagesChanged,
		SessionEpoch:   env.SessionEpoch,
		ConversationID: msg.ConversationID,
		AffectedIDs:    []string{msg.LocalID},
	})
	return json.Marshal(map[string]any{
		"localID": msg.LocalID,
		"created": created,
		"message": msg,
	})
}

func (s *bindingSession) handleMarkRead(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	var req struct {
		ConversationID string `json:"conversationID"`
		ThroughSeq     int64  `json:"throughSeq"`
	}
	if err := json.Unmarshal(env.Payload, &req); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	conv, err := st.MarkConversationRead(req.ConversationID, req.ThroughSeq)
	if err != nil {
		return nil, err
	}
	return json.Marshal(conv)
}

func (s *bindingSession) handleLogout(env RequestEnvelope) (json.RawMessage, error) {
	s.mu.Lock()
	old := s.localStore
	s.localStore = nil
	s.currentUserID = ""
	s.epoch = env.SessionEpoch + 1
	s.coalescer.setEpoch(s.epoch)
	s.mu.Unlock()
	if old != nil {
		_ = old.Close()
	}
	return json.Marshal(map[string]any{"loggedOut": true, "newEpoch": env.SessionEpoch + 1})
}

func (s *bindingSession) handleGetDraft(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	var req struct {
		ConversationID string `json:"conversationID"`
	}
	if err := json.Unmarshal(env.Payload, &req); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	d, ok, err := st.GetDraft(req.ConversationID)
	if err != nil {
		return nil, err
	}
	return json.Marshal(map[string]any{"found": ok, "draft": d})
}

func (s *bindingSession) handleSetDraft(env RequestEnvelope) (json.RawMessage, error) {
	st, err := s.requireStore()
	if err != nil {
		return nil, err
	}
	var req struct {
		ConversationID string `json:"conversationID"`
		Content        string `json:"content"`
	}
	if err := json.Unmarshal(env.Payload, &req); err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidRequest, err)
	}
	if err := st.SetDraft(req.ConversationID, req.Content); err != nil {
		return nil, err
	}
	return json.Marshal(map[string]any{"ok": true})
}

func (s *bindingSession) requireStore() (*store.MobileSQLiteStore, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.localStore == nil {
		return nil, ErrNotOpened
	}
	return s.localStore, nil
}

func (s *bindingSession) emitResult(epoch int64, requestID string, ok, cancelled bool, payload json.RawMessage, err error) {
	ev := EventEnvelope{
		Type:         EventRequestResult,
		SessionEpoch: epoch,
		RequestID:    requestID,
		OK:           ok,
		Cancelled:    cancelled,
		Error:        errorToPayload(requestID, err),
		Payload:      payload,
	}
	s.coalescer.emit(ev)
}

// unused compile guard to ensure engine package reference stays aligned when extended.
var _ = engine.ErrNotLoggedIn

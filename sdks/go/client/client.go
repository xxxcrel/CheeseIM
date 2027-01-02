package client

import (
	"context"
	"crypto/tls"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/cheeseim/cheeseim-go-sdk/auth"
	pb "github.com/cheeseim/cheeseim-go-sdk/proto"
	"github.com/cheeseim/cheeseim-go-sdk/social"
	imsync "github.com/cheeseim/cheeseim-go-sdk/sync"
	"github.com/cheeseim/cheeseim-go-sdk/transport/httpapi"
	"github.com/cheeseim/cheeseim-go-sdk/transport/tcpim"
	"github.com/cheeseim/cheeseim-go-sdk/types"
)

// IMError 导出共享结构化业务错误类型，便于直接通过 client 包做 errors.As 提取。
type IMError = types.IMError

type Config struct {
	APIBaseURL string
	TCPAddr    string
	DeviceID   string
	Platform   string
	Timeout    time.Duration
	// Dial 可选；自定义底层拨号函数（优先级高于 TLSConfig）。
	Dial tcpim.DialFunc
	// TLSConfig 可选；配置且未指定 Dial 时自动启用强制校验证书链与主机名的 NewTLSDialer。
	TLSConfig *tls.Config
	// TokenProvider 可选；配置后 LoginWithProvider 与 Reconnect 自动回调业务后端获取最新 IM Token。
	TokenProvider func(ctx context.Context) (string, error)
}

const (
	defaultClientEventsBufferSize   = 32
	defaultClientMaxReliablePending = 256
	defaultClientMaxTypingPending   = 64
)

type Client struct {
	cfg                Config
	httpClient         *httpapi.Client
	tcpClient          *tcpim.Client
	authService        *auth.AuthService
	social             *social.RosterService
	sync               *imsync.Service
	events             chan types.Event
	maxReliablePending int
	sessionMu          sync.RWMutex
	accessToken        string
	currentUser        string
	stopChan           chan struct{}

	qmu                sync.Mutex
	reliable           []types.Event
	typing             map[string]types.Event
	typingOrder        []string
	pendingForceLogout *types.Event
	pendingDisconnect  bool
	overflowPending    bool
	overflowDropped    int
	notify             chan struct{}
	pumpRunning        bool
	pumpStop           chan struct{}
	pumpDone           chan struct{}

	mediaCacheMu  sync.RWMutex
	mediaURLCache map[string]types.MediaDownloadGrant
}

func New(cfg Config) *Client {
	httpClient := httpapi.New(cfg.APIBaseURL, cfg.Timeout)
	dial := cfg.Dial
	if dial == nil && cfg.TLSConfig != nil {
		dial = tcpim.NewTLSDialer(cfg.TLSConfig)
	}
	tcpClient := tcpim.NewClient(dial, 30*time.Second)
	authService := auth.NewAuthService(tcpClient)
	return &Client{
		cfg:                cfg,
		httpClient:         httpClient,
		tcpClient:          tcpClient,
		authService:        authService,
		social:             social.NewRosterService(httpClient),
		events:             make(chan types.Event, defaultClientEventsBufferSize),
		maxReliablePending: defaultClientMaxReliablePending,
		typing:             make(map[string]types.Event),
		notify:             make(chan struct{}, 1),
	}
}

func (c *Client) Events() <-chan types.Event {
	return c.events
}

func (c *Client) CurrentUserID() string {
	c.sessionMu.RLock()
	defer c.sessionMu.RUnlock()
	return c.currentUser
}

// LoginWithToken 使用业务后端签发的 IM Token 直连网关并拉取初始会话与社交数据。
func (c *Client) LoginWithToken(ctx context.Context, imToken string) (types.BootstrapData, error) {
	c.stopRealtimeLoop()
	c.stopEventPump()
	c.drainEvents()
	session, err := c.authService.LoginWithToken(ctx, imToken, c.cfg.TCPAddr)
	if err != nil {
		return types.BootstrapData{}, err
	}
	return c.bootstrap(ctx, session)
}

// LoginWithProvider 通过配置的 TokenProvider 获取 IM Token 后登录。
func (c *Client) LoginWithProvider(ctx context.Context) (types.BootstrapData, error) {
	if c.cfg.TokenProvider == nil {
		return types.BootstrapData{}, fmt.Errorf("sdk: TokenProvider is not configured")
	}
	token, err := c.cfg.TokenProvider(ctx)
	if err != nil {
		return types.BootstrapData{}, err
	}
	return c.LoginWithToken(ctx, token)
}

// RefreshToken 在已建立的长连接上使用新 IM Token 原地续期，无需断线重连。
func (c *Client) RefreshToken(newToken string) error {
	token := strings.TrimSpace(newToken)
	if token == "" {
		return fmt.Errorf("sdk: newToken required")
	}
	opID := fmt.Sprintf("a%015x", time.Now().UnixNano()&0x0fffffffffffffff)
	if err := c.tcpClient.RefreshToken(opID, token); err != nil {
		return err
	}
	c.sessionMu.Lock()
	c.accessToken = token
	c.sessionMu.Unlock()
	if c.sync != nil {
		c.sync.SetAccessToken(token)
	}
	return nil
}

// Logout 主动退出当前会话：先停止本地实时监听并关闭长连接、清空残留事件，再通知服务端吊销当前 IM Token，
// 避免服务端踢出旧连接时下发的 FORCE_LOGOUT 残留在事件通道中污染下次登录。
func (c *Client) Logout(ctx context.Context) error {
	token := c.accessTokenSnapshot()
	closeErr := c.Close()
	if token != "" && c.httpClient != nil {
		_ = c.httpClient.Logout(ctx, token)
	}
	return closeErr
}

func (c *Client) Reconnect(ctx context.Context) (types.BootstrapData, error) {
	token := c.accessTokenSnapshot()
	if c.cfg.TokenProvider != nil {
		fresh, err := c.cfg.TokenProvider(ctx)
		if err != nil {
			return types.BootstrapData{}, err
		}
		token = fresh
	}
	session, err := c.authService.Reconnect(ctx, token, c.cfg.TCPAddr)
	if err != nil {
		return types.BootstrapData{}, err
	}
	return c.bootstrap(ctx, session)
}

// PullMessages 拉取消息，由应用层调用
func (c *Client) PullMessages(ctx context.Context, ranges []types.SeqRange, limitPerConversation int64) ([]types.PulledConversationMessages, error) {
	if c.sync == nil {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	return c.sync.PullMessages(ctx, ranges, limitPerConversation)
}

// GetSyncedMaxSeq 获取已同步的最大序列号
func (c *Client) GetSyncedMaxSeq(conversationID string) int64 {
	if c.sync == nil {
		return 0
	}
	return c.sync.GetSyncedMaxSeq(conversationID)
}

// GetServerMaxSeq 获取服务端最大序列号快照
func (c *Client) GetServerMaxSeq(conversationID string) int64 {
	if c.sync == nil {
		return 0
	}
	return c.sync.GetServerMaxSeq(conversationID)
}

// UpdateSyncedMaxSeq 更新已同步的最大序列号
func (c *Client) UpdateSyncedMaxSeq(conversationID string, seq int64) {
	if c.sync == nil {
		return
	}
	c.sync.UpdateSyncedMaxSeq(conversationID, seq)
}

// GetConversationCursor 获取会话元数据同步游标。
func (c *Client) GetConversationCursor() types.ConversationSyncCursor {
	if c.sync == nil {
		return types.ConversationSyncCursor{}
	}
	return c.sync.GetConversationCursor()
}

// UpdateConversationCursor 设置会话元数据同步游标。
func (c *Client) UpdateConversationCursor(cursor types.ConversationSyncCursor) {
	if c.sync == nil {
		c.sync = imsync.NewService(c.social)
	}
	c.sync.UpdateConversationCursor(cursor)
}

// SyncConversations 同步会话元数据增量并更新 SDK 本地游标。
func (c *Client) SyncConversations(ctx context.Context) (types.ConversationSyncResult, error) {
	if c.sync == nil {
		return types.ConversationSyncResult{}, fmt.Errorf("sdk client not initialized")
	}
	result, err := c.social.SyncConversations(ctx, c.accessTokenSnapshot(), c.sync.GetConversationCursor())
	if err != nil {
		return types.ConversationSyncResult{}, err
	}
	c.sync.UpdateConversationCursor(result.ConversationSyncCursor)
	return result, nil
}

// SyncConversationMutations 按会话游标增量拉取持久化消息 mutation（撤回）记录。
func (c *Client) SyncConversationMutations(
	ctx context.Context,
	conversationID string,
	cursor types.MessageMutationSyncCursor,
	limit int,
) (types.MessageMutationSyncResult, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.MessageMutationSyncResult{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.SyncConversationMutations(ctx, token, conversationID, cursor, limit)
}

// CheckPendingSendStatus 按会话批量核对停留在 broker_accepted 状态的本地 pending 消息。
func (c *Client) CheckPendingSendStatus(
	ctx context.Context,
	conversationID string,
	clientMsgIDs []string,
) (types.PendingSendStatusResponse, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.PendingSendStatusResponse{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.CheckPendingSendStatus(ctx, token, conversationID, clientMsgIDs)
}

// GetConversationMaxSeqs 拉取服务端最新会话 maxSeq 快照，用于事件溢出后的末尾消息收敛。
func (c *Client) GetConversationMaxSeqs(ctx context.Context) ([]types.ReadSnapshot, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	snapshots, err := c.httpClient.GetConversationMaxSeqs(ctx, token)
	if err != nil {
		return nil, err
	}
	if c.sync != nil {
		c.sync.UpdateServerMaxSeqs(snapshots)
	}
	return snapshots, nil
}

// GetConversationMaxSeqsPage 分页拉取服务端最新会话 maxSeq 快照。
func (c *Client) GetConversationMaxSeqsPage(ctx context.Context, conversationIDs []string, cursor string, limit int) (types.ReadSnapshotPage, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.ReadSnapshotPage{}, fmt.Errorf("sdk client not initialized")
	}
	page, err := c.httpClient.GetConversationMaxSeqsPage(ctx, token, conversationIDs, cursor, limit)
	if err != nil {
		return types.ReadSnapshotPage{}, err
	}
	if c.sync != nil && len(page.Items) > 0 {
		c.sync.UpdateServerMaxSeqs(page.Items)
	}
	return page, nil
}

// DeleteConversation 删除当前用户维度的会话元数据；历史消息仍保留在服务端。
func (c *Client) DeleteConversation(ctx context.Context, conversationID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.social.DeleteConversation(ctx, token, conversationID)
}

// SetConversationSettings 更新指定会话的置顶、免打扰/屏蔽或草稿设置。
func (c *Client) SetConversationSettings(ctx context.Context, req types.ConversationSettingsUpdate) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.SetConversationSettings(ctx, token, req)
}

// ListBlacklist 查询当前用户黑名单列表。
func (c *Client) ListBlacklist(ctx context.Context) ([]string, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.ListBlacklist(ctx, token)
}

// BlockUser 拉黑指定用户。
func (c *Client) BlockUser(ctx context.Context, targetUserID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.BlockUser(ctx, token, targetUserID)
}

// UnblockUser 取消拉黑指定用户。
func (c *Client) UnblockUser(ctx context.Context, targetUserID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UnblockUser(ctx, token, targetUserID)
}

// GetUserSettings 获取当前用户全局消息接收选项。
func (c *Client) GetUserSettings(ctx context.Context) (types.UserSettings, error) {
	token := c.accessTokenSnapshot()
	if token == "" {
		return types.UserSettings{}, fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.GetUserSettings(ctx, token)
}

// UpdateUserSettings 更新当前用户全局消息接收选项。
func (c *Client) UpdateUserSettings(ctx context.Context, receiveOpt int) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.UpdateUserSettings(ctx, token, receiveOpt)
}

// KickoffDevice 踢下线当前用户的指定设备。
func (c *Client) KickoffDevice(ctx context.Context, deviceID string) error {
	token := c.accessTokenSnapshot()
	if token == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.KickoffDevice(ctx, token, deviceID)
}

// KickoffAll 强制当前用户全端下线。
func (c *Client) KickoffAll(ctx context.Context) error {
	token := c.accessTokenSnapshot()
	userID := c.CurrentUserID()
	if token == "" || userID == "" {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.httpClient.KickoffAll(ctx, token, userID)
}

// OpenConversation 打开会话，拉取历史消息（降级实现，供参考）
func (c *Client) OpenConversation(ctx context.Context, conversationID string, limit int) ([]types.Message, error) {
	if c.sync == nil {
		return nil, fmt.Errorf("sdk client not initialized")
	}
	serverMax := c.sync.GetServerMaxSeq(conversationID)
	beginSeq := serverMax - int64(limit) + 1
	if beginSeq < 1 {
		beginSeq = 1
	}
	ranges := []types.SeqRange{
		{ConversationID: conversationID, BeginSeq: beginSeq, EndSeq: serverMax},
	}
	pulled, err := c.sync.PullMessages(ctx, ranges, int64(limit))
	if err != nil {
		return nil, err
	}
	for _, conv := range pulled {
		if conv.ConversationID == conversationID {
			return conv.Messages, nil
		}
	}
	return nil, nil
}

func (c *Client) SendText(requestID, conversationID, text string) (types.Message, error) {
	currentUser := c.CurrentUserID()
	receiverID, groupID, chatType, err := resolveChatTarget(conversationID, currentUser)
	if err != nil {
		return types.Message{}, err
	}
	message := &pb.ProtoMessage{
		ClientMsgId: requestID,
		ReceiverId:  receiverID,
		GroupId:     groupID,
		Content:     []byte(text),
		ContentType: 101,
		ChatType:    chatType,
		SendTime:    time.Now().UnixMilli(),
	}
	if err := c.tcpClient.SendChatMessage(requestID, message); err != nil {
		return types.Message{}, err
	}
	return types.Message{
		ClientMsgID: requestID,
		SenderID:    currentUser,
		ReceiverID:  receiverID,
		GroupID:     groupID,
		ChatType:    chatType,
		ContentType: 101,
		Content:     []byte(text),
		SendTime:    message.GetSendTime(),
	}, nil
}

func (c *Client) AddFriend(ctx context.Context, friendUserID, message string) error {
	return c.httpClient.AddFriend(ctx, c.accessTokenSnapshot(), friendUserID, message)
}

func (c *Client) ListIncomingFriendRequests(ctx context.Context) ([]types.FriendRequest, error) {
	return c.httpClient.ListIncomingFriendRequests(ctx, c.accessTokenSnapshot())
}

func (c *Client) ListFriends(ctx context.Context) ([]types.Friend, error) {
	return c.httpClient.ListFriends(ctx, c.accessTokenSnapshot())
}

// ListGroups 查询当前用户所属群列表。
func (c *Client) ListGroups(ctx context.Context) ([]types.Group, error) {
	return c.httpClient.ListGroups(ctx, c.accessTokenSnapshot())
}

// Close 关闭长连接、停止实时事件循环并清空当前会话内存态与残留缓冲事件。
func (c *Client) Close() error {
	c.stopRealtimeLoop()
	var tcpErr error
	if c.tcpClient != nil {
		tcpErr = c.tcpClient.Close()
	}
	c.clearSession()
	c.stopEventPump()
	c.drainEvents()
	return tcpErr
}

func (c *Client) stopRealtimeLoop() {
	c.sessionMu.Lock()
	stop := c.stopChan
	c.stopChan = nil
	c.sessionMu.Unlock()
	if stop != nil {
		close(stop)
	}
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

func (c *Client) ListOutgoingFriendRequests(ctx context.Context) ([]types.FriendRequest, error) {
	return c.httpClient.ListOutgoingFriendRequests(ctx, c.accessTokenSnapshot())
}

func (c *Client) AcceptFriendRequest(ctx context.Context, friendUserID string) error {
	return c.httpClient.AcceptFriendRequest(ctx, c.accessTokenSnapshot(), friendUserID)
}

func (c *Client) RejectFriendRequest(ctx context.Context, friendUserID string) error {
	return c.httpClient.RejectFriendRequest(ctx, c.accessTokenSnapshot(), friendUserID)
}

func (c *Client) CancelFriendRequest(ctx context.Context, friendUserID string) error {
	return c.httpClient.CancelFriendRequest(ctx, c.accessTokenSnapshot(), friendUserID)
}

func (c *Client) MarkRead(ctx context.Context, conversationID string, readSeq int64) error {
	if c.sync == nil {
		return fmt.Errorf("sdk client not initialized")
	}
	return c.sync.MarkRead(ctx, conversationID, readSeq)
}

// AckDelivered confirms a per-device high watermark after the application has accepted the message locally.
func (c *Client) AckDelivered(conversationID string, deliveredSeq int64) error {
	if conversationID == "" || deliveredSeq <= 0 {
		return fmt.Errorf("conversationID and positive deliveredSeq required")
	}
	opID := fmt.Sprintf("d%015x", time.Now().UnixNano()&0x0fffffffffffffff)
	return c.AckDeliveredWithOperationID(opID, conversationID, deliveredSeq)
}

// AckDeliveredWithOperationID 使用稳定操作 ID 重试送达高水位，服务端按 opId 幂等处理。
func (c *Client) AckDeliveredWithOperationID(opID, conversationID string, deliveredSeq int64) error {
	if opID == "" || conversationID == "" || deliveredSeq <= 0 {
		return fmt.Errorf("operationID, conversationID and positive deliveredSeq required")
	}
	return c.tcpClient.AckDelivery(opID, &pb.ProtoChatDeliveryAckCommand{
		ConversationId:  conversationID,
		MaxDeliveredSeq: deliveredSeq,
		DeviceId:        c.cfg.DeviceID,
		OpId:            opID,
	})
}

// RevokeMessage requests revocation of a server message in the given conversation.
func (c *Client) RevokeMessage(conversationID, serverMsgID, reason string) error {
	if conversationID == "" || serverMsgID == "" {
		return fmt.Errorf("conversationID and serverMsgID required")
	}
	opID := fmt.Sprintf("r%015x", time.Now().UnixNano()&0x0fffffffffffffff)
	return c.tcpClient.RevokeMessage(opID, &pb.ProtoChatRevokeCommand{
		ConversationId: conversationID,
		ServerMsgId:    serverMsgID,
		OpId:           opID,
		Reason:         reason,
	})
}

// SendTyping publishes a best-effort typing state. START uses a short server-clamped TTL.
func (c *Client) SendTyping(conversationID string, action types.TypingAction) error {
	if conversationID == "" || (action != types.TypingActionStart && action != types.TypingActionStop) {
		return fmt.Errorf("conversationID and valid typing action required")
	}
	opID := fmt.Sprintf("t%015x", time.Now().UnixNano()&0x0fffffffffffffff)
	return c.tcpClient.SendTyping(opID, &pb.ProtoChatTypingCommand{
		ConversationId: conversationID,
		Action:         int32(action),
		TtlSeconds:     4,
	})
}

func (c *Client) bootstrap(ctx context.Context, session auth.AuthSession) (types.BootstrapData, error) {
	data, err := c.social.LoadInitialData(ctx, session.AccessToken)
	if err != nil {
		return types.BootstrapData{}, err
	}
	c.sessionMu.Lock()
	c.accessToken = session.AccessToken
	c.currentUser = session.UserID
	c.sessionMu.Unlock()
	if c.sync == nil {
		c.sync = imsync.NewService(c.social)
	} else {
		c.sync.Reset()
	}
	c.sync.SetAccessToken(session.AccessToken)
	c.sync.Bootstrap(data)
	c.restartRealtimeLoop()
	return data, nil
}

func (c *Client) restartRealtimeLoop() {
	c.sessionMu.Lock()
	prev := c.stopChan
	stop := make(chan struct{})
	c.stopChan = stop
	c.sessionMu.Unlock()
	if prev != nil {
		close(prev)
	}
	go c.realtimeLoop(stop)
}

func (c *Client) realtimeLoop(stop <-chan struct{}) {
	events := c.authService.Events()
	if events == nil {
		return
	}
	for {
		select {
		case <-stop:
			return
		case event, ok := <-events:
			if !ok {
				c.emit(types.Event{Kind: types.EventKindDisconnected})
				return
			}
			c.handleTransportEvent(event)
		}
	}
}

func (c *Client) handleTransportEvent(event tcpim.Event) {
	switch event.Kind {
	case tcpim.EventAck:
		if event.Ack == nil {
			return
		}
		c.emit(types.Event{Kind: types.EventKindAck, RequestID: event.RequestID, SendAck: &types.SendAck{
			ClientMsgID: event.Ack.GetClientMsgId(), ServerMsgID: event.Ack.GetServerMsgId(),
			AcceptedAt: event.Ack.GetAcceptedAt(), AcceptedState: int32(event.Ack.GetAcceptedState()),
		}})
	case tcpim.EventDelivery:
		if event.Delivery == nil {
			return
		}
		c.emit(types.Event{Kind: types.EventKindDeliveryUpdated, RequestID: event.RequestID,
			ConversationID: event.Delivery.GetConversationId(), Delivery: &types.DeliveryUpdate{
				ConversationID: event.Delivery.GetConversationId(), RecipientID: event.Delivery.GetRecipientId(),
				DeviceID: event.Delivery.GetDeviceId(), DeliveredSeq: event.Delivery.GetDeliveredSeq(),
				UpdatedAt: event.Delivery.GetUpdatedAt(),
			}})
	case tcpim.EventRead:
		if event.Read == nil {
			return
		}
		c.emit(types.Event{Kind: types.EventKindReadUpdated, RequestID: event.RequestID,
			ConversationID: event.Read.GetConversationId(), Read: &types.ReadUpdate{
				ConversationID: event.Read.GetConversationId(), ReaderID: event.Read.GetReaderId(),
				ReadSeq: event.Read.GetReadSeq(), UpdatedAt: event.Read.GetUpdatedAt(),
			}})
	case tcpim.EventRevoke:
		if event.Revoke == nil {
			return
		}
		c.emit(types.Event{Kind: types.EventKindRevokeUpdated, RequestID: event.RequestID,
			ConversationID: event.Revoke.GetConversationId(), Revoke: &types.RevokeUpdate{
				ConversationID: event.Revoke.GetConversationId(), ServerMsgID: event.Revoke.GetServerMsgId(),
				OperatorUserID: event.Revoke.GetOperatorUserId(), OperatorName: event.Revoke.GetOperatorName(),
				TargetSenderID: event.Revoke.GetTargetSenderId(), TargetSenderName: event.Revoke.GetTargetSenderName(),
				RevokedAt: event.Revoke.GetRevokedAt(), MutationVersion: event.Revoke.GetMutationVersion(),
			}})
	case tcpim.EventTyping:
		if event.Typing == nil {
			return
		}
		c.emit(types.Event{Kind: types.EventKindTypingUpdated, RequestID: event.RequestID,
			ConversationID: event.Typing.GetConversationId(), Typing: &types.TypingUpdate{
				ConversationID: event.Typing.GetConversationId(), SenderID: event.Typing.GetSenderId(),
				Action: types.TypingAction(event.Typing.GetAction()), ExpiresAt: event.Typing.GetExpiresAt(),
			}})
	case tcpim.EventRoster:
		c.emit(types.Event{Kind: types.EventKindRosterUpdated, RequestID: event.RequestID})
	case tcpim.EventForceLogout:
		if event.ForceLogout == nil {
			return
		}
		c.clearSession()
		if c.tcpClient != nil {
			_ = c.tcpClient.Close()
		}
		c.emit(types.Event{Kind: types.EventKindForcedLogout, RequestID: event.RequestID, ForceLogout: &types.ForceLogout{
			Reason: event.ForceLogout.GetReason(), SessionID: event.ForceLogout.GetSessionId(),
			DeviceID: event.ForceLogout.GetDeviceId(), OccurredAt: event.ForceLogout.GetOccurredAt(),
		}})
	case tcpim.EventServerGoaway:
		if event.ServerGoaway == nil {
			return
		}
		goaway := &types.ServerGoaway{
			Reason:              event.ServerGoaway.Reason,
			ReconnectDelayMinMs: event.ServerGoaway.ReconnectDelayMinMs,
			ReconnectDelayMaxMs: event.ServerGoaway.ReconnectDelayMaxMs,
			DeadlineInMs:        event.ServerGoaway.DeadlineInMs,
			EndpointHints:       append([]string(nil), event.ServerGoaway.EndpointHints...),
		}
		// 排空迁移通知不清空本地会话与 Token，由上层或连接管理器按延迟窗口平滑重连。
		c.emit(types.Event{Kind: types.EventKindServerGoaway, RequestID: event.RequestID, ServerGoaway: goaway})
	case tcpim.EventDisconnect:
		c.emit(types.Event{Kind: types.EventKindDisconnected})
	case tcpim.EventOverflow:
		c.emit(types.Event{Kind: types.EventKindOverflow, DroppedCount: event.DroppedCount})
	case tcpim.EventError:
		c.emit(types.Event{Kind: types.EventKindError, RequestID: event.RequestID, Err: event.Err})
	case tcpim.EventMessage:
		// 直接把收到的消息转发给应用层，不做任何业务处理
		if event.Message == nil {
			return
		}
		message := toSDKMessage(event.Message)
		conversationID := resolveConversationID(message)
		c.emit(types.Event{
			Kind:           types.EventKindRealtime,
			RequestID:      event.RequestID,
			ConversationID: conversationID,
			Message:        &message,
		})
	}
}

func (c *Client) accessTokenSnapshot() string {
	c.sessionMu.RLock()
	defer c.sessionMu.RUnlock()
	return c.accessToken
}

func (c *Client) clearSession() {
	c.sessionMu.Lock()
	c.accessToken = ""
	c.currentUser = ""
	c.sessionMu.Unlock()
	if c.sync != nil {
		c.sync.SetAccessToken("")
		c.sync.Reset()
	}
}

// emit 通过有界可靠队列 + 粘性生命周期/溢出标记 + typing 合并投递事件，防止慢消费静默丢弃可靠事件。
func (c *Client) emit(event types.Event) {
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
	case types.EventKindTypingUpdated:
		c.enqueueTypingLocked(event)
	case types.EventKindForcedLogout:
		ev := event
		c.pendingForceLogout = &ev
	case types.EventKindDisconnected:
		c.pendingDisconnect = true
	case types.EventKindOverflow:
		dropped := event.DroppedCount
		if dropped <= 0 {
			dropped = 1
		}
		c.overflowPending = true
		c.overflowDropped += dropped
	default:
		limit := c.maxReliablePending
		if limit <= 0 {
			limit = defaultClientMaxReliablePending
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

func (c *Client) enqueueTypingLocked(event types.Event) {
	if c.typing == nil {
		c.typing = make(map[string]types.Event)
	}
	key := event.ConversationID
	if key == "" && event.Typing != nil {
		key = event.Typing.ConversationID
	}
	if _, exists := c.typing[key]; !exists {
		if len(c.typingOrder) >= defaultClientMaxTypingPending {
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

func (c *Client) popNextEventLocked() (types.Event, bool) {
	if c.pendingForceLogout != nil {
		ev := *c.pendingForceLogout
		c.pendingForceLogout = nil
		return ev, true
	}
	if len(c.reliable) > 0 {
		ev := c.reliable[0]
		copy(c.reliable, c.reliable[1:])
		c.reliable[len(c.reliable)-1] = types.Event{}
		c.reliable = c.reliable[:len(c.reliable)-1]
		return ev, true
	}
	if c.overflowPending {
		dropped := c.overflowDropped
		c.overflowPending = false
		c.overflowDropped = 0
		return types.Event{Kind: types.EventKindOverflow, DroppedCount: dropped}, true
	}
	if c.pendingDisconnect {
		c.pendingDisconnect = false
		return types.Event{Kind: types.EventKindDisconnected}, true
	}
	if len(c.typingOrder) > 0 {
		key := c.typingOrder[0]
		c.typingOrder = c.typingOrder[1:]
		ev := c.typing[key]
		delete(c.typing, key)
		return ev, true
	}
	return types.Event{}, false
}

func (c *Client) ensurePumpLocked() {
	if c.pumpRunning {
		return
	}
	if c.notify == nil {
		c.notify = make(chan struct{}, 1)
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
	if c.typing != nil {
		clear(c.typing)
	}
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

func toSDKMessage(message *pb.ProtoMessage) types.Message {
	return types.Message{
		Sequence:    message.GetSeq(),
		ClientMsgID: message.GetClientMsgId(),
		ServerMsgID: message.GetServerMsgId(),
		SenderID:    message.GetSenderId(),
		ReceiverID:  message.GetReceiverId(),
		GroupID:     message.GetGroupId(),
		ContentType: message.GetContentType(),
		ChatType:    message.GetChatType(),
		Content:     message.GetContent(),
		SendTime:    message.GetSendTime(),
		CreateTime:  message.GetCreateTime(),
		Status:      message.GetStatus(),
		Platform:    message.GetPlatformCode(),
		UniqueID:    message.GetUniqueId(),
		Source:      message.GetSource(),
		Attributes:  message.GetAttributes(),
	}
}

func resolveChatTarget(conversationID, currentUserID string) (string, string, int32, error) {
	switch {
	case strings.HasPrefix(conversationID, "g:"):
		return "", conversationID[2:], 2, nil
	case strings.HasPrefix(conversationID, "s:"):
		parts := strings.Split(conversationID, ":")
		if len(parts) != 3 {
			return "", "", 0, fmt.Errorf("invalid direct conversation: %s", conversationID)
		}
		a, b := parts[1], parts[2]
		if a == currentUserID {
			return b, "", 1, nil
		}
		if b == currentUserID {
			return a, "", 1, nil
		}
		return b, "", 1, nil
	default:
		return "", "", 0, fmt.Errorf("unsupported conversation: %s", conversationID)
	}
}

// resolveConversationID 从消息中解析会话 ID
func resolveConversationID(message types.Message) string {
	switch message.ChatType {
	case 2:
		if message.GroupID != "" {
			return "g:" + message.GroupID
		}
	case 1:
		if message.SenderID != "" && message.ReceiverID != "" {
			if message.SenderID <= message.ReceiverID {
				return "s:" + message.SenderID + ":" + message.ReceiverID
			}
			return "s:" + message.ReceiverID + ":" + message.SenderID
		}
	}
	return ""
}
